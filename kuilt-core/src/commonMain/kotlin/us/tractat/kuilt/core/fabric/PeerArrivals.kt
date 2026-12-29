package us.tractat.kuilt.core.fabric

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.PeerId
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Puts what one peer sent on several links in the order it was sent (#4572). `docs/architecture/nw-send.md`, *What had
 * arrived on an older link comes first*, has the rule and the figures.
 *
 * A peer writes to one link at a time, and moves on to a newer one. So its links stand in a line, oldest first, and the
 * app gets the frames of the first link only. **A link leaves the line when its reader is through with it** ([leave]),
 * and not when it is closed or lost: what had arrived on it is still to come.
 *
 * **The other links' frames are held,** up to [capacity] and [maxBytes] in all, or one larger frame, and go to the app one at a time once their link is
 * first. What arrives meanwhile goes behind them.
 *
 * **When the hold is full a link's reader waits,** and so its far end is told of no progress. A far end cuts a link that
 * shows none for its `stallBound`. So the hold takes one more frame after each [extraEvery], while the app goes on
 * ([AppInbox.awaitAppAfter]). An app that has stopped gets no such frame, and the far end finds out. While the hold is full only because a
 * link is still opening, that is at least every 300 ms: the app is not to blame then, and the far end's `stallBound` may be shorter than ours.
 *
 * **A link that is still opening may have been first.** The far end writes on a link once it has read our `Open` there, and this end learns
 * that only from the far end's `Open`. So as the first frame of a link is here, its frames are held until each link that is open to that doubt
 * has opened, or has failed ([settle]), or for [openingWait] ([waitFor]).
 *
 * **Links that begin to open after that first frame do not count.** The far end had this link when it wrote the frame, and before it read our
 * `Open` on the later one. So it writes there only if the later link is the newer one. A link that begins to open *before* the first frame does
 * count, also if this one was open already: the far end may have had that one first, and [MAX_WAITED_FOR] of them are waited for at most.
 *
 * Waiting here is safe, since only a newer link's reader ever waits. The older link's goes on, and what it waits for is
 * the app alone.
 *
 * Its methods are safe to call from several threads. Each link's frames come from its one reader.
 *
 * @param L the links, compared with `==`.
 * @param onFull called when the hold fills up, with the frames and the bytes in it, and not again until it has been empty. Must not
 *   suspend or throw.
 * @param openingWait how long the frames of a link wait at most for links that are still opening, from its first frame on.
 * @param onRefused the app's own [us.tractat.kuilt.core.DeliveryPolicy] refused a held frame of this link, with this failure.
 * @param onEmpty every link has left. One may have joined again by the time this is called.
 */
internal class PeerArrivals<L : Any>(
    private val peer: PeerId,
    private val capacity: Int,
    private val maxBytes: Long,
    private val extraEvery: Duration,
    private val inbox: AppInbox,
    private val scope: CoroutineScope,
    private val openingWait: Duration = Duration.ZERO,
    private val onFull: (frames: Int, bytes: Long) -> Unit = { _, _ -> },
    private val onRefused: (link: L, why: Exception) -> Unit = { _, _ -> },
    private val onEmpty: () -> Unit = {},
) {
    /** The place of [link]. One without a link is kept for whatever arrives on [opening], and the link behind it waits for that. */
    private class Place<L>(val link: L?, val opening: Any? = null) {
        val held = ArrayDeque<ByteArray>()

        /** The link's reader is through, or its far end has said goodbye. */
        var read = false

        /** See [oweWhatIsInLine]. */
        var owed = false

        /** A place that is kept for a link never is: it goes by [settle], or when the wait is over. */
        val isThrough: Boolean get() = read && held.isEmpty()
    }

    private val lock = reentrantLock()

    // All of these are guarded by [lock].
    private val line = mutableListOf<Place<L>>()
    private var held = 0
    private var heldBytes = 0L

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
    fun joinLast(link: L): Unit = lock.withLock {
        line += Place(link)
        advance()
    }

    /**
     * The first frame of [link] is here, and is still to be [take]n. The peer may have written before on [others], which have still to open.
     * [settle] is due for each. Those for which this peer's line has no room are not waited for ([MAX_WAITED_FOR]).
     */
    fun waitFor(link: L, others: Sequence<Any>) {
        val waits = lock.withLock {
            val at = line.indexOfFirst { it.link == link }
            // The peer has said goodbye here, and everything older is with the app.
            if (at < 0) return
            val room = MAX_WAITED_FOR - line.count { it.link == null }
            line.addAll(at, others.take(room).map { Place<L>(link = null, opening = it) }.toList())
        }
        if (!waits) return
        scope.launch {
            delay(openingWait)
            // Those of the older links too, since this one waits behind them. An older link has its own time only while that ends sooner.
            lock.withLock {
                val upTo = line.indexOfFirst { it.link == link }
                if (line.subList(0, maxOf(upTo, 0)).removeAll { it.link == null }) advance()
            }
        }
    }

    /**
     * [link] opened, and lost to [live], which was there before. The peer wrote to it earlier, if at all. Among the older links its place is
     * before the first that [isNewer] than itself. What stands for it in the line has to be settled after this and not before, or a frame of a
     * newer link slips through.
     */
    fun joinBefore(live: L, link: L, isNewer: (L) -> Boolean): Unit = lock.withLock {
        val at = line.indexOfFirst { place -> place.link?.let { it == live || isNewer(it) } == true }
        line.add(if (at < 0) line.size else at, Place(link))
        advance()
    }

    /** The link for which [opening] stands has its own place now, or will not open. */
    fun settle(opening: Any) {
        lock.withLock { if (line.removeAll { it.link == null && it.opening === opening }) advance() }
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
            var filled = 0 to 0L
            val toApp = lock.withLock {
                val place = line.firstOrNull { it.link == link }
                when {
                    // The far end wrote on after its goodbye, as a broadcast that had picked the link before the swap does.
                    // While the link is in line the frame has its place there, and after that nothing older is left.
                    place == null -> true
                    place === line[0] && !emptying -> true
                    holdHasRoom(frame.size) || extra -> {
                        place.held.addLast(frame)
                        held++
                        heldBytes += frame.size
                        return
                    }
                    else -> {
                        if (!full) filled = held to heldBytes
                        full = true
                        false
                    }
                }
            }
            if (toApp) return inbox.deliver(peer, frame)
            if (filled.first > 0) onFull(filled.first, filled.second)
            extra = !roomWithin(link, frame.size)
        }
    }

    /** Wait for room for [size] bytes. Returns false once [extraEvery] has gone by without any, or less if a link is still opening, and the app goes on. */
    private suspend fun roomWithin(link: L, size: Int): Boolean {
        val mark = inbox.movesSoFar
        val short = minOf(extraEvery, EXTRA_WHILE_OPENING)
        withTimeoutOrNull(short) { awaitRoom(link, size) }?.let { return true }
        // An older link may be first as this begins, and one that is still opening a moment later.
        withTimeoutOrNull(extraEvery - short) { changes.first { lock.withLock { hasRoom(link, size) || isOpeningFirst() } } }
        if (lock.withLock { hasRoom(link, size) }) return true
        return coroutineScope {
            val room = launch { awaitRoom(link, size) }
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

    private suspend fun awaitRoom(link: L, size: Int) {
        changes.first { lock.withLock { hasRoom(link, size) } }
    }

    /** MUST be called with [lock] held. */
    private fun holdHasRoom(size: Int): Boolean = held == 0 || (held < capacity && heldBytes + size <= maxBytes)

    /** MUST be called with [lock] held. */
    private fun hasRoom(link: L, size: Int): Boolean = holdHasRoom(size) || (!emptying && line.firstOrNull()?.link == link)

    /** Whether all that is held waits for a link that is still opening. MUST be called with [lock] held. */
    private fun isOpeningFirst(): Boolean = !emptying && line.firstOrNull()?.let { it.link == null } == true

    /** Let whoever is first now have the app. MUST be called with [lock] held. */
    private fun advance() {
        while (!emptying && line.firstOrNull()?.isThrough == true) line.removeAt(0)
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
                    heldBytes -= frame.size
                    if (held == 0) full = false
                    changes.update { it + 1 }
                    checkNotNull(first.link) to frame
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
        heldBytes -= place.held.sumOf { it.size.toLong() }
        if (held == 0) full = false
        place.held.clear()
    }
}

/**
 * How many places a peer's line keeps for links that are still opening. A pair of honest ends has two paths and a dial from each end, so four links.
 * The limit is there for a peer that opens thousands: each frame that arrives looks through the line.
 */
internal const val MAX_WAITED_FOR = 16

/** How often a hold that is full because a link is still opening takes one more frame, at least. */
private val EXTRA_WHILE_OPENING = 300.milliseconds
