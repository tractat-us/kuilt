package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import us.tractat.kuilt.core.PayloadTooLarge

/**
 * What a queued frame costs beyond its own bytes: its objects, its array's header and its place in the queue. Measured at about 125 bytes on
 * a 64-bit JVM. Without it 4 MiB of tiny frames held 25 MiB of memory.
 */
internal const val QUEUED_FRAME_OVERHEAD_BYTES: Int = 128

/**
 * What waits to be sent to one peer, in order, limited to [maxQueuedBytes] (#4572). A mesh has one for each peer, and a session of
 * two has one (#4834). `docs/architecture/nw-send.md`,
 * part 1, has the rules.
 *
 * **It belongs to the peer and not to a link.** One coroutine, the peer's writer, takes a frame with [next] and gives it to the link
 * that is live by then. So nothing has to move when a link is replaced.
 *
 * **It lasts as long as the peer is in `peers`.** [end] throws away what is left. A peer that comes back gets a new one.
 *
 * **A sender whose frame does not fit waits,** in the order the senders came, so a stream of small frames cannot keep a large
 * one out.
 *
 * **Every member but [awaitWork] and the two waits of [Frame] is guarded by its owner's lock**. In a mesh that is the one that says which link a
 * peer is on. So choosing a link and putting a frame on it are one step. Nothing here suspends under it, and whoever must be woken goes
 * into the caller's [Wakeups].
 */
internal class PeerOutbox(private val maxQueuedBytes: Int) {
    private sealed interface Entry

    /** One frame for this peer. [bytes] is what goes on the wire. */
    class Frame(val bytes: ByteArray) : Entry {
        /** What it takes of the limit. */
        val cost: Int get() = bytes.size + QUEUED_FRAME_OVERHEAD_BYTES

        /** Completed once the frame has room here, or the peer has gone first. */
        val queued = CompletableDeferred<Unit>()

        /** How it ended. */
        val fate = CompletableDeferred<Fate>()

        /** The link's hold on it, while the writer waits for that link. */
        internal var given: GivenFrame? = null

        /** Its sender has left. It is not sent again if its link breaks. */
        internal var withdrawn = false

        /** The queue ended before the frame was sent. */
        internal var lost = false
    }

    /** What became of a [Frame]. */
    sealed interface Fate {
        /** A transport has all of it. */
        data object Sent : Fate

        /** The peer has gone, or the link broke when the frame may have been through. */
        data object Lost : Fate

        /** The link that was live when its turn came does not carry a frame so large. */
        class TooLarge(val refusal: PayloadTooLarge) : Fate
    }

    /** A [us.tractat.kuilt.core.Seam.flush] waits for the writer to get here, or for the peer to go. */
    private class Barrier : Entry {
        val reached = CompletableDeferred<Unit>()
    }

    private val queue = ArrayDeque<Entry>()
    private val waiting = ArrayDeque<Frame>()

    /** The frame that the writer is on. It counts against the limit until it is over. */
    private var inHand: Frame? = null
    private var ended = false
    private val work = Channel<Unit>(Channel.CONFLATED)

    /** The [cost][Frame.cost] of what is held here, the frame in hand included and those of waiting senders not. */
    var queuedBytes: Int = 0
        private set

    // ── senders ───────────────────────────────────────────────────────────────

    /** Put [frame] behind everything here. Its sender waits for [Frame.queued] or for [Frame.fate]. */
    fun offer(frame: Frame, wakes: Wakeups) {
        when {
            ended -> lose(frame, wakes)
            waiting.isEmpty() && fits(frame) -> enqueue(frame, wakes)
            else -> waiting += frame
        }
    }

    /**
     * The sender of [frame] has left. A frame that waits, here or for room, is gone. One that is with a link is the link's: the caller
     * [withdraws][GivenFrame.withdraw] what this returns, outside the lock.
     */
    fun withdraw(frame: Frame, wakes: Wakeups): GivenFrame? {
        frame.withdrawn = true
        if (frame === inHand) return frame.given
        if (!waiting.remove(frame) && queue.remove(frame)) queuedBytes -= frame.cost
        admitWaiting(wakes)
        return null
    }

    /** The sender of [frame] has left while it waited for room. If it has room by now it stays. */
    fun withdrawIfWaiting(frame: Frame, wakes: Wakeups) {
        if (waiting.remove(frame)) admitWaiting(wakes)
    }

    /** What completes once everything that is queued now is over, or the peer has gone. */
    fun barrier(wakes: Wakeups): CompletableDeferred<Unit> {
        // One is enough at the same place, so flushes that give up do not pile up behind a frame that does not go.
        (queue.lastOrNull() as? Barrier)?.let { return it.reached }
        val barrier = Barrier()
        if (ended) barrier.reached.complete(Unit) else queue += barrier
        wakes += { work.trySend(Unit) }
        return barrier.reached
    }

    /** A frame larger than the whole limit goes in alone. */
    private fun fits(frame: Frame): Boolean =
        queuedBytes == 0 || queuedBytes.toLong() + frame.cost <= maxQueuedBytes

    private fun enqueue(frame: Frame, wakes: Wakeups) {
        queuedBytes += frame.cost
        queue += frame
        wakes += {
            frame.queued.complete(Unit)
            work.trySend(Unit)
        }
    }

    private fun admitWaiting(wakes: Wakeups) {
        while (waiting.isNotEmpty() && fits(waiting.first())) enqueue(waiting.removeFirst(), wakes)
    }

    // ── the writer ────────────────────────────────────────────────────────────

    /** Suspends until there may be something for [next]. Not under the lock. */
    suspend fun awaitWork(): Unit = work.receive()

    /** Whether the peer has gone, so that the writer has nothing left to do. */
    val isOver: Boolean get() = ended

    /** The frame to send now, or `null` if there is none yet. The writer follows it with [finish] or [again]. */
    fun next(wakes: Wakeups): Frame? {
        while (!ended) {
            when (val entry = queue.removeFirstOrNull() ?: return null) {
                is Frame -> return entry.also { inHand = it }
                is Barrier -> wakes += { entry.reached.complete(Unit) }
            }
        }
        return null
    }

    /** The frame in hand is over. Returns it if it was not sent, and its sender has not given up on it. */
    fun finish(fate: Fate, wakes: Wakeups): Frame? {
        val done = inHand ?: return null
        inHand = null
        queuedBytes -= done.cost
        wakes += { done.fate.complete(fate) }
        admitWaiting(wakes)
        return done.takeIf { fate != Fate.Sent && !it.withdrawn }
    }

    /** The link of the frame in hand broke before all of it was offered, and another one is live. The frame goes first there. */
    fun again(wakes: Wakeups) {
        val frame = inHand ?: return
        if (frame.withdrawn) {
            finish(Fate.Lost, wakes)
            return
        }
        inHand = null
        frame.given = null
        queue.addFirst(frame)
    }

    /** The peer has gone, and with it all that it had not been sent. Returns those frames, less those whose senders have given up on them. */
    fun end(wakes: Wakeups): List<Frame> {
        if (ended) return emptyList()
        ended = true
        val lost = (listOfNotNull(inHand) + queue.filterIsInstance<Frame>() + waiting).filterNot { it.withdrawn }
        inHand?.let { lose(it, wakes) }
        queue.forEach { entry ->
            when (entry) {
                is Frame -> lose(entry, wakes)
                is Barrier -> wakes += { entry.reached.complete(Unit) }
            }
        }
        waiting.forEach { lose(it, wakes) }
        inHand = null
        queue.clear()
        waiting.clear()
        queuedBytes = 0
        wakes += { work.trySend(Unit) }
        return lost
    }

    private fun lose(frame: Frame, wakes: Wakeups) {
        frame.lost = true
        wakes += {
            frame.queued.complete(Unit)
            frame.fate.complete(Fate.Lost)
        }
    }
}
