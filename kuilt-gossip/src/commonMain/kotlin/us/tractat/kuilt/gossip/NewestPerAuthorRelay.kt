package us.tractat.kuilt.gossip

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Swatch
import kotlin.time.Duration

private val logger = KotlinLogging.logger("us.tractat.kuilt.gossip.NewestPerAuthorRelay")

/**
 * The [RelayPolicy.NewestPerAuthor] half of a [GossipSeam]: which payloads are new, and the queues
 * they wait in for their check. It sends nothing itself.
 *
 * [offer] is the inbound loop's side and never waits. [run] is the worker's, and the only caller of
 * the app's `verify`. [keepTime] runs beside both. [admitOwn] is called by whoever broadcasts.
 *
 * @param tick how often [keepTime] looks for authors to forget.
 */
internal class NewestPerAuthorRelay(
    private val policy: RelayPolicy.NewestPerAuthor,
    private val tick: Duration,
) {
    /** A payload that passed `read`, waiting for its check. [arrived] is the frame it came in. */
    class Pending(
        val entry: RelayEntry,
        val payload: ByteArray,
        val link: PeerId,
        val arrived: Swatch,
    )

    private val counters = AuthorCounters(policy.maxAuthors, policy.forgetAfter, tick)
    private val waiting = LinkQueues()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** How many authors' counters are held. Test-only window onto the bound. */
    val trackedAuthors: Int get() = counters.size

    /** Queues [arrived] for its check, unless it is no gossip frame, unreadable, or not new. */
    suspend fun offer(
        arrived: Swatch,
        linked: Set<PeerId>,
    ) {
        val link = arrived.sender ?: return
        val payload = GossipFrame.tryDecode(arrived)?.payload ?: return
        val entry = refusingThrows("read", link) { policy.read(payload) } ?: return
        if (!counters.isNew(entry)) return
        waiting.add(Pending(entry, payload, link, arrived), linked)
        wake.trySend(Unit)
    }

    /** Checks what is waiting, one frame at a time, and hands each genuine new one to [onNew]. */
    suspend fun run(onNew: suspend (Pending) -> Unit) {
        while (true) {
            val next = waiting.next()
            if (next == null) {
                wake.receive()
                continue
            }
            if (isGenuineAndNew(next)) onNew(next)
            // `verify` need not suspend, and on one thread a run of forgeries would then hold up the
            // heartbeats until every queue was empty.
            yield()
        }
    }

    private suspend fun isGenuineAndNew(next: Pending): Boolean {
        // Again, because a copy from another link may have been accepted while this one waited.
        if (!counters.isNew(next.entry)) return false
        val genuine = refusingThrows("verify", next.link) { policy.verify(next.payload) } ?: false
        return genuine && counters.raise(next.entry)
    }

    /**
     * Raises the counter for a payload this device is about to broadcast. `null` when it is not new.
     *
     * @throws IllegalArgumentException if `read` refuses [payload]: so would every neighbour.
     */
    fun admitOwn(payload: ByteArray): RelayEntry? {
        val entry = requireNotNull(policy.read(payload)) { "the relay policy's read refuses this payload" }
        return entry.takeIf { counters.raise(it, own = true) }
    }

    /**
     * Counts time, and forgets the authors whose time is up. In a coroutine of its own: a loop that
     * can be made to wait would count what it missed all at once, and forget an author too soon.
     */
    suspend fun keepTime() {
        var now = Duration.ZERO
        while (true) {
            delay(tick)
            now += tick
            counters.advanceTo(now)
        }
    }

    /** [block]'s answer, or `null` if it threw: a frame must not be able to stop the relay. */
    private suspend fun <T : Any> refusingThrows(
        what: String,
        link: PeerId,
        block: suspend () -> T?,
    ): T? =
        try {
            block()
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            logger.debug(failure) { "gossip relay: $what threw on a frame from $link; refusing it" }
            null
        }
}

/**
 * The highest counter accepted from each author. Locked, because broadcasts, the inbound loop and the
 * worker all use it.
 */
private class AuthorCounters(
    private val maxAuthors: Int,
    private val forgetAfter: Duration,
    private val tick: Duration,
) {
    private class Highest(
        val counter: Long,
        val roseBy: Duration,
    )

    private val lock = reentrantLock()
    private val highest = mutableMapOf<RelayAuthor, Highest>()

    // The next tick. A counter that rises now is held for [forgetAfter] from there, and each tick takes
    // at least its full length to come, so running late can only hold it longer.
    private var nextTick = tick

    val size: Int get() = lock.withLock { highest.size }

    fun isNew(entry: RelayEntry): Boolean = lock.withLock { accepts(entry, own = false) }

    /** Records [entry] if it is still new. One step, so two callers can't both be told it is. */
    fun raise(
        entry: RelayEntry,
        own: Boolean = false,
    ): Boolean =
        lock.withLock {
            accepts(entry, own).also { if (it) highest[entry.author] = Highest(entry.counter, nextTick) }
        }

    private fun accepts(
        entry: RelayEntry,
        own: Boolean,
    ): Boolean {
        val known = highest[entry.author] ?: return own || highest.size < maxAuthors
        return entry.counter > known.counter
    }

    fun advanceTo(now: Duration) {
        lock.withLock {
            nextTick = now + tick
            highest.entries.removeAll { now - it.value.roseBy >= forgetAfter }
        }
    }
}

/**
 * Frames waiting for a check, by the link they came from. [next] serves the links in turn, so a link
 * that floods fills only its own places. Locked: the inbound loop adds and the worker takes.
 */
private class LinkQueues {
    private val lock = reentrantLock()

    // In turn order: the next link to serve is first. No link is held with an empty queue.
    private val queues = linkedMapOf<PeerId, ArrayDeque<NewestPerAuthorRelay.Pending>>()

    // Links with a queue here and no link any more, in the order they were found gone.
    private val departed = linkedSetOf<PeerId>()

    fun add(
        frame: NewestPerAuthorRelay.Pending,
        linked: Set<PeerId>,
    ): Unit =
        lock.withLock {
            val queue = queues.getOrPut(frame.link) { ArrayDeque() }
            if (queue.size == RelayPolicy.NewestPerAuthor.LINK_QUEUE_CAPACITY) queue.removeFirst()
            queue.addLast(frame)
            // A device's last word often arrives just before its link goes, so a departed link's
            // queue is kept. Only a few, or links that come and go could fill memory.
            departed.retainAll { it in queues && it !in linked }
            departed += queues.keys - linked
            if (departed.size > MAX_DEPARTED_LINKS) {
                val first = departed.iterator().next()
                departed -= first
                queues -= first
            }
        }

    fun next(): NewestPerAuthorRelay.Pending? =
        lock.withLock {
            val link = queues.keys.firstOrNull() ?: return@withLock null
            val queue = queues.remove(link) ?: return@withLock null
            val frame = queue.removeFirst()
            // Back in at the end, behind every other link that is waiting.
            if (queue.isNotEmpty()) queues[link] = queue
            frame
        }

    private companion object {
        const val MAX_DEPARTED_LINKS = 8
    }
}
