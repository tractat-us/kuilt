package us.tractat.kuilt.core.fabric

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.PeerId
import kotlin.time.Duration

/**
 * Puts what one peer sent on several links in the order it was sent (#4572). `docs/architecture/nw-send.md`, *What had
 * arrived on an older link comes first*, has the rule and the figures.
 *
 * A peer writes to one link at a time, and moves on to a newer one. So its links stand in a line, oldest first, and the
 * app gets the frames of the first link only. **A link leaves the line when its reader is through with it** ([leave]),
 * and not when it is closed or lost: what had arrived on it is still to come.
 *
 * **The other links' frames are held,** up to [capacity] in all, and go to the app one at a time once their link is
 * first. What arrives meanwhile goes behind them.
 *
 * **When the hold is full a link's reader waits,** and so its far end is told of no progress. A far end cuts a link that
 * shows none for its `stallBound`. So the hold takes one more frame after each [extraEvery], while the app goes on
 * ([AppInbox.awaitAppAfter]). An app that has stopped gets no such frame, and the far end finds out.
 *
 * Waiting here is safe, since only a newer link's reader ever waits. The older link's goes on, and what it waits for is
 * the app alone.
 *
 * Its methods are safe to call from several threads. Each link's frames come from its one reader.
 *
 * @param L the links, compared with `==`.
 * @param onFull called when the hold fills up, with the number of frames in it, and not again until it has been empty. Must not
 *   suspend or throw.
 * @param onRefused the app's own [us.tractat.kuilt.core.DeliveryPolicy] refused a held frame of this link, with this failure.
 * @param onEmpty every link has left. One may have joined again by the time this is called.
 */
internal class PeerArrivals<L : Any>(
    private val peer: PeerId,
    private val capacity: Int,
    private val extraEvery: Duration,
    private val inbox: AppInbox,
    private val scope: CoroutineScope,
    private val onFull: (held: Int) -> Unit = {},
    private val onRefused: (link: L, why: Exception) -> Unit = { _, _ -> },
    private val onEmpty: () -> Unit = {},
) {
    private class Place<L>(val link: L) {
        val held = ArrayDeque<ByteArray>()

        /** The link's reader is through, or its far end has said goodbye. */
        var read = false

        /** See [oweWhatIsInLine]. */
        var owed = false
    }

    private val lock = reentrantLock()

    // All of these are guarded by [lock].
    private val line = mutableListOf<Place<L>>()
    private var held = 0

    /** [onFull] was called, and the hold has not been empty since. */
    private var full = false

    /** A coroutine is giving the app what the first link had held. Until it is done, new frames go behind. */
    private var emptying = false

    /** Goes up whenever a frame that waits may find room. */
    private val changes = MutableStateFlow(0L)

    /** How many frames are held. */
    val heldFrames: Int get() = lock.withLock { held }

    /** Whether every link has left. */
    val isEmpty: Boolean get() = lock.withLock { line.isEmpty() }

    /** The peer has left in good order. The app is to get what it had sent, whatever becomes of a link on which the peer comes back. */
    fun oweWhatIsInLine(): Unit = lock.withLock { line.forEach { it.owed = true } }

    /** Whether something is left from before the peer last left in good order. */
    val owes: Boolean get() = lock.withLock { line.any { it.owed } }

    /** [link] is the newest: the peer's next frames are on it. */
    fun joinLast(link: L): Unit = lock.withLock { line += Place(link) }

    /**
     * [link] opened, and lost to [live], which was there before. The peer wrote to it earlier, if at all. Among the older links its place is
     * before the first that [isNewer] than itself.
     */
    fun joinBefore(live: L, link: L, isNewer: (L) -> Boolean): Unit = lock.withLock {
        val at = line.indexOfFirst { it.link == live || isNewer(it.link) }
        line.add(if (at < 0) line.size else at, Place(link))
    }

    /**
     * The reader of [link] is through with it, or the far end has said goodbye there. The link leaves the line once what it had held is with
     * the app. Calling it twice changes nothing.
     */
    fun leave(link: L) {
        lock.withLock {
            line.firstOrNull { it.link == link }?.read = true
            advance()
        }
        if (isEmpty) onEmpty()
    }

    /** The next frame of [link]. Returns once the app or the hold has it. */
    suspend fun take(link: L, frame: ByteArray) {
        var extra = false
        while (true) {
            var filled = 0
            val toApp = lock.withLock {
                val place = line.firstOrNull { it.link == link }
                when {
                    // The far end wrote on after its goodbye, as a broadcast that had picked the link before the swap does.
                    // While the link is in line the frame has its place there, and after that nothing older is left.
                    place == null -> true
                    place === line[0] && !emptying -> true
                    held < capacity || extra -> {
                        place.held.addLast(frame)
                        held++
                        return
                    }
                    else -> {
                        if (!full) filled = held
                        full = true
                        false
                    }
                }
            }
            if (toApp) return inbox.deliver(peer, frame)
            if (filled > 0) onFull(filled)
            extra = !roomWithin(link)
        }
    }

    /** Wait for room. Returns false once [extraEvery] has gone by without any, and the app goes on. */
    private suspend fun roomWithin(link: L): Boolean {
        val mark = inbox.deliveredSoFar
        withTimeoutOrNull(extraEvery) { awaitRoom(link) }?.let { return true }
        return coroutineScope {
            val room = launch { awaitRoom(link) }
            val app = launch { inbox.awaitAppAfter(mark) }
            select {
                room.onJoin { true }
                app.onJoin { false }
            }.also {
                room.cancel()
                app.cancel()
            }
        }
    }

    private suspend fun awaitRoom(link: L) {
        changes.first { lock.withLock { held < capacity || (!emptying && line.firstOrNull()?.link == link) } }
    }

    /** Let whoever is first now have the app. MUST be called with [lock] held. */
    private fun advance() {
        while (!emptying && line.isNotEmpty() && line[0].let { it.read && it.held.isEmpty() }) line.removeAt(0)
        if (!emptying && line.firstOrNull()?.held?.isNotEmpty() == true) {
            emptying = true
            scope.launch { empty() }
        }
        changes.update { it + 1 }
    }

    /** Give the app what the first link held, one frame at a time, until there is none. */
    private suspend fun empty() {
        while (true) {
            val next = lock.withLock {
                val first = line[0]
                val frame = first.held.removeFirstOrNull()
                if (frame == null) {
                    emptying = false
                    advance()
                    null
                } else {
                    held--
                    if (held == 0) full = false
                    changes.update { it + 1 }
                    first.link to frame
                }
            }
            if (next == null) {
                if (isEmpty) onEmpty()
                return
            }
            val (link, frame) = next
            try {
                inbox.deliver(peer, frame)
            } catch (refusal: Exception) {
                currentCoroutineContext().ensureActive()
                // What is behind it cannot be delivered either, and must not come after a gap.
                lock.withLock { drop(link) }
                onRefused(link, refusal)
            }
        }
    }

    private fun drop(link: L) {
        val place = line.firstOrNull { it.link == link } ?: return
        held -= place.held.size
        if (held == 0) full = false
        place.held.clear()
    }
}
