package us.tractat.kuilt.nw

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel

/**
 * What a critical section has decided to wake, kept back until its lock is free. A coroutine resumed under the
 * lock could, on an eager dispatcher, run its caller's code there.
 */
internal class Wakeups {
    private val pending = mutableListOf<() -> Unit>()

    operator fun plusAssign(wake: () -> Unit) {
        pending += wake
    }

    fun run() {
        pending.forEach { it() }
    }
}

/**
 * The frames waiting to go out on one link, in order, limited to [maxQueuedBytes] (#4368).
 *
 * One coroutine, the link's writer, takes them with [next]. A sender offers a frame with [offer] and waits if
 * there is no room. Nothing is dropped while the link is up: when another link replaces this one, [moveTo]
 * hands over everything the writer has not started on.
 *
 * **Every member but [awaitWork] and [Waiter.admitted] is guarded by `NwSeam`'s lock**, the same one that says which
 * link a peer is on. So choosing a link and queueing on it are one step, and so are replacing a link and moving its queue.
 * There is no second lock to order against it. Nothing here suspends under it, and whoever must be woken goes into
 * the caller's [Wakeups].
 */
internal class NwOutbox(private val maxQueuedBytes: Int) {

    /** What the writer is to do next. */
    sealed interface Work {
        class Frame(val bytes: ByteArray) : Work

        /** A [us.tractat.kuilt.core.Seam.flush] waits for the writer to get here. `false` if it never will. */
        class Barrier : Work {
            val reached = CompletableDeferred<Boolean>()
        }

        /** The [echo], which is about this link alone. It holds nothing up, so it is not followed by [finished]. */
        class Echo(val drops: NwDropCount) : Work

        /** Every frame is out and the link is retired: the goodbye is due. */
        data object Goodbye : Work

        /** The link is gone. */
        data object End : Work
    }

    /** A sender whose frame did not fit. */
    class Waiter(val frame: Work.Frame) {
        /** `true` once the frame is queued, `false` if the link went first. */
        val admitted = CompletableDeferred<Boolean>()

        /** Where it waits, which [moveTo] changes. */
        internal var waitsAt: NwOutbox? = null
    }

    private val queue = ArrayDeque<Work>()
    private val waiters = ArrayDeque<Waiter>()

    /** What the writer is on. A frame counts against the limit until all of it is out. */
    private var started: Work? = null

    /** The last piece of [started] has been handed over, so all of it may reach the far end. */
    private var lastPieceOut = false
    private var goodbyeDue = false
    private var echoDue: Work.Echo? = null
    private var ended = false

    /** Another link has taken over from this one ([moveTo]). */
    private var replaced = false

    /** Set by [barLastPiece]. */
    private var lastPieceBarred = false

    /** The link this one replaced, whose started frame goes out ahead of everything here. */
    private var follows: NwOutbox? = null
    private var follower: NwOutbox? = null

    private val work = Channel<Unit>(Channel.CONFLATED)

    /** Bytes held here, the frame being written included and waiting senders' frames not. */
    var queuedBytes: Int = 0
        private set

    // ── senders ───────────────────────────────────────────────────────────────

    /**
     * Queue [frame] and return `null`, or return the [Waiter] it must wait on. Senders are served in the order they
     * came, so a stream of small frames cannot keep a large one out.
     */
    fun offer(frame: Work.Frame, wakes: Wakeups): Waiter? {
        if (!ended && waiters.isEmpty() && fits(frame)) {
            enqueue(frame, wakes)
            return null
        }
        return Waiter(frame).also {
            if (ended) {
                it.admitted.complete(false)
            } else {
                it.waitsAt = this
                waiters += it
            }
        }
    }

    /** A frame larger than the whole limit goes in alone. */
    private fun fits(frame: Work.Frame): Boolean =
        queuedBytes == 0 || queuedBytes.toLong() + frame.size <= maxQueuedBytes

    private fun enqueue(work: Work, wakes: Wakeups) {
        queuedBytes += work.size
        queue += work
        signal(wakes)
    }

    /** Queue a marker behind every frame queued so far. */
    fun barrier(wakes: Wakeups): Work.Barrier = Work.Barrier().also {
        if (ended) it.reached.complete(false) else enqueue(it, wakes)
    }

    // ── the writer ────────────────────────────────────────────────────────────

    /** Suspends until there may be something for [next]. Not under the lock. */
    suspend fun awaitWork(): Unit = work.receive()

    /** Take the next thing to do, or `null` if there is nothing yet. Follow a frame or a goodbye with [finished]. */
    fun next(): Work? {
        val work = when {
            ended -> Work.End
            echoDue != null -> echoDue.also { echoDue = null }
            follows != null -> null
            queue.isNotEmpty() -> queue.removeFirst()
            goodbyeDue -> Work.Goodbye
            else -> null
        }
        if (work is Work.Frame || work is Work.Goodbye) {
            started = work
            lastPieceOut = false
        }
        return work
    }

    /** Whether the writer may hand over the next piece of its frame, the last one if [last]. */
    fun startPiece(last: Boolean, wakes: Wakeups): Piece {
        if (ended) return Piece.LinkGone
        if (last && lastPieceBarred && cutOff(wakes)) return Piece.CutOff
        lastPieceOut = last
        return Piece.Go
    }

    enum class Piece {
        Go,

        /** The link has gone, and whoever saw it go deals with it. */
        LinkGone,

        /** This queue has just been [cut off][cutOff], and the caller must disconnect the link. */
        CutOff,
    }

    /** All of what [next] gave out has been taken by the transport. */
    fun finished(wakes: Wakeups) {
        val done = started ?: return
        started = null
        if (done is Work.Goodbye) goodbyeDue = false
        queuedBytes -= done.size
        admitWaiters(wakes)
        letFollowerGo(wakes, resend = null)
    }

    /** The link that replaced this one may write. It starts with [resend], a frame this one could not finish. */
    private fun letFollowerGo(wakes: Wakeups, resend: Work.Frame?) {
        val next = follower ?: return
        follower = null
        next.follows = null
        if (next.ended) return
        if (resend != null) {
            next.queue.addFirst(resend)
            next.queuedBytes += resend.size
        }
        next.signal(wakes)
    }

    /**
     * Send [drops] back to the far end ([NwFrameType.Echo]) as the next thing on this link, ahead of the queue and of
     * the goodbye. It stays with this link if another replaces it, and does not wait for the one this link replaced.
     */
    fun echo(drops: NwDropCount, wakes: Wakeups) {
        echoDue = Work.Echo(drops)
        signal(wakes)
    }

    fun oweGoodbye(wakes: Wakeups) {
        goodbyeDue = true
        signal(wakes)
    }

    // ── a link replaced, a link gone ──────────────────────────────────────────

    /**
     * Another link to the same peer has won. Everything the writer has not started on goes to the front of
     * [winner], and so do the senders waiting for room.
     *
     * The frame it has started on cannot move, since part of it may be out, and a goodbye in the middle of a frame
     * would be read as part of it. It stays to be finished here, and [winner] writes nothing until it is, or
     * until this link [ends][end].
     *
     * Returns `true` if [winner] now waits for this link. If it waits for an older one that this link was itself
     * waiting for, that wait began earlier and goes on.
     */
    fun moveTo(winner: NwOutbox, wakes: Wakeups): Boolean {
        replaced = true
        val moved = queuedBytes - (started?.size ?: 0)
        winner.queue.addAll(0, queue)
        winner.queuedBytes += moved
        queuedBytes -= moved
        queue.clear()
        waiters.forEach { it.waitsAt = winner }
        winner.waiters.addAll(0, waiters)
        waiters.clear()
        val ahead = if (started != null) this else follows
        follows = null
        winner.follows = ahead
        ahead?.follower = winner
        winner.admitWaiters(wakes)
        winner.signal(wakes)
        return ahead === this
    }

    /**
     * The link is gone, and what is queued with it. If another link has replaced it, the frame it was part-way
     * through goes out again there, first, unless its last piece had been handed over: then the far end may have
     * all of it, and sending it again could deliver it twice.
     *
     * Returns the frame a replaced link took down with it: one that may have arrived, or that has no link left to go
     * out on again. In the first case its peer may still be there, on the link that replaced this one, so nobody else
     * would say that it is missing. In the second that link has gone too, and the peer may have gone with it.
     */
    fun end(wakes: Wakeups): Dropped? {
        if (ended) return null
        ended = true
        val dropped = (started as? Work.Frame)
            ?.takeIf { replaced && (lastPieceOut || follower?.ended != false) }
            ?.let { Dropped(it.bytes.size, mayHaveArrived = lastPieceOut) }
        val unfinished = (started as? Work.Frame)?.takeUnless { lastPieceOut }
        started = null
        queuedBytes = 0
        val barriers = queue.filterIsInstance<Work.Barrier>()
        val refused = waiters.toList()
        queue.clear()
        waiters.clear()
        refused.forEach { it.waitsAt = null }
        wakes += {
            barriers.forEach { it.reached.complete(false) }
            refused.forEach { it.admitted.complete(false) }
        }
        signal(wakes)
        letFollowerGo(wakes, resend = unfinished)
        return dropped
    }

    /** See [end]. */
    class Dropped(val bytes: Int, val mayHaveArrived: Boolean)

    // ── a replaced link that takes too long ───────────────────────────────────

    /**
     * From here on, cut this link off sooner than hand over the last piece of its frame, if another link waits for
     * it. A last piece may not be sent again once it is handed over, so the time to choose is before.
     */
    fun barLastPiece() {
        lastPieceBarred = true
    }

    /**
     * [End][end] this queue if another link is still waiting for the frame it is on, which then goes out there from
     * its start. `true` if so, and the caller must disconnect the link. `false` if nothing waits any more, or if the
     * last piece is out: the frame is then as good as sent, and the stall bound limits what is left.
     */
    fun cutOff(wakes: Wakeups): Boolean {
        if (ended || lastPieceOut || follower?.ended != false) return false
        end(wakes)
        return true
    }

    private fun admitWaiters(wakes: Wakeups) {
        while (waiters.isNotEmpty() && fits(waiters.first().frame)) {
            val next = waiters.removeFirst()
            next.waitsAt = null
            enqueue(next.frame, wakes)
            wakes += { next.admitted.complete(true) }
        }
    }

    private fun signal(wakes: Wakeups) {
        wakes += { work.trySend(Unit) }
    }

    private val Work.size: Int get() = if (this is Work.Frame) bytes.size else 0

    companion object {
        /** [waiter]'s sender has gone. Its frame is either queued already, and stays, or is never sent. */
        fun withdraw(waiter: Waiter, wakes: Wakeups) {
            val at = waiter.waitsAt ?: return
            waiter.waitsAt = null
            at.waiters -= waiter
            at.admitWaiters(wakes)
        }
    }
}
