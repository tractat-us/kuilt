package us.tractat.kuilt.core.composite

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import us.tractat.kuilt.core.PeerId

/**
 * What a locked section has decided to wake, kept until the lock is free. A coroutine resumed under the lock could,
 * on an eager dispatcher, run its caller's code there.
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
 * One `broadcast` or `sendTo` of a [CompositeSeam], and what its caller still waits for: a ply that has taken the frame
 * for each recipient, and room in every queue it was put in (#4518).
 *
 * Every member but [settled] is guarded by the seam's lock.
 */
internal class SendCall {
    /** Completes once the caller may go. */
    val settled = CompletableDeferred<Unit>()

    private var recipientsLeft = 0
    private var copiesWithoutRoom = 0
    private var sealed = false

    /** Every copy is in its queue. Until this is called the caller is not let go. */
    fun seal(wakes: Wakeups) {
        sealed = true
        settleIfDone(wakes)
    }

    private fun settleIfDone(wakes: Wakeups) {
        if (sealed && recipientsLeft == 0 && copiesWithoutRoom == 0) wakes += { settled.complete(Unit) }
    }

    /** One peer the frame is for, with a copy on each link that reaches it. */
    inner class Recipient {
        /** Whether a ply has taken a copy. */
        var taken = false
            private set
        private var copiesLeft = 0
        private var waiting = true

        init {
            recipientsLeft++
        }

        fun copyAdded() {
            copiesLeft++
            copiesWithoutRoom++
        }

        fun copyHasRoom(wakes: Wakeups) {
            copiesWithoutRoom--
            settleIfDone(wakes)
        }

        /** A ply has taken a copy, or never will. */
        fun copyEnded(takenByPly: Boolean, wakes: Wakeups) {
            copiesLeft--
            if (takenByPly) taken = true
            if (waiting && (taken || copiesLeft == 0)) {
                waiting = false
                recipientsLeft--
                settleIfDone(wakes)
            }
        }
    }
}

/**
 * One ply's connection to one peer: the frames waiting to go out on it, in order, up to [maxQueuedBytes] (#4518).
 *
 * One coroutine, the link's writer, takes them with [next] and hands them to the ply. A frame that does not fit keeps
 * its place in line, and its caller waits. So a slow ply holds up its own writer, and a caller only once it is that
 * far behind.
 *
 * Every member but [awaitWork] is guarded by the seam's lock, so a call takes its number and its place in every queue as
 * one step. Nothing here suspends under it, and whoever must be woken goes into the caller's [Wakeups].
 */
internal class PlyLink(val transportId: PeerId, private val maxQueuedBytes: Int = MAX_QUEUED_BYTES) {

    sealed class Entry(val size: Int)

    /** A frame for this link's peer. [recipient] is `null` for one that no caller waits for. */
    class Copy(val bytes: ByteArray, val recipient: SendCall.Recipient?) : Entry(bytes.size)

    /** A flush waits for the writer to get here, or for the link to end. */
    class Barrier : Entry(0) {
        val passed = CompletableDeferred<Unit>()
    }

    /** Admitted, in order. */
    private val queue = ArrayDeque<Entry>()

    /** What came after there was no more room, in order. */
    private val withoutRoom = ArrayDeque<Entry>()

    /** What the ply is being given now. It counts against the limit until the ply has taken it. */
    private var started: Copy? = null
    private var attempt: Job? = null
    private var startedWithdrawn = false

    private var queuedBytes = 0L
    private var announcement: Copy? = null
    private var ended = false
    private val work = Channel<Unit>(Channel.CONFLATED)

    // ── callers ───────────────────────────────────────────────────────────────

    fun offer(entry: Entry, wakes: Wakeups) {
        val recipient = (entry as? Copy)?.recipient
        recipient?.copyAdded()
        withoutRoom += entry
        if (ended) endAll(wakes) else admit(wakes)
    }

    /** Queue [bytes], which say who this composite is, unless the same words are waiting already. */
    fun announce(bytes: ByteArray, wakes: Wakeups) {
        if (announcement != null) return
        offer(Copy(bytes, recipient = null).also { announcement = it }, wakes)
    }

    /** Take back [entry], if the ply has not taken it. */
    fun withdraw(entry: Entry, wakes: Wakeups) {
        when {
            entry === started -> {
                startedWithdrawn = true
                attempt?.let { wakes += { it.cancel() } }
            }
            queue.remove(entry) -> {
                queuedBytes -= entry.size
                admit(wakes)
            }
            else -> if (withoutRoom.remove(entry)) admit(wakes)
        }
    }

    /** A frame larger than the whole limit goes in alone. */
    private fun admit(wakes: Wakeups) {
        while (true) {
            val first = withoutRoom.firstOrNull() ?: break
            if (queuedBytes > 0 && queuedBytes + first.size > maxQueuedBytes) break
            queue += withoutRoom.removeFirst()
            queuedBytes += first.size
            (first as? Copy)?.recipient?.copyHasRoom(wakes)
        }
        if (queue.isNotEmpty()) wakes += { work.trySend(Unit) }
    }

    // ── the writer ────────────────────────────────────────────────────────────

    /** Suspends until there may be something for [next]. `false` once the link has ended. Not under the lock. */
    suspend fun awaitWork(): Boolean = work.receiveCatching().isSuccess

    /** The next frame for the ply, or `null` if there is none now. Follow it with [finished]. */
    fun next(wakes: Wakeups): Copy? {
        while (true) {
            when (val entry = queue.removeFirstOrNull() ?: return null) {
                is Barrier -> wakes += { entry.passed.complete(Unit) }
                is Copy -> {
                    if (entry === announcement) announcement = null
                    started = entry
                    startedWithdrawn = false
                    return entry
                }
            }
        }
    }

    /** The ply is being given [next]'s frame, by [job]. */
    fun underWay(job: Job, wakes: Wakeups) {
        attempt = job
        if (ended || startedWithdrawn) wakes += { job.cancel() }
    }

    /** The ply has taken [next]'s frame, or refused it. */
    fun finished(takenByPly: Boolean, wakes: Wakeups) {
        attempt = null
        val copy = started ?: return
        started = null
        queuedBytes -= copy.size
        copy.recipient?.copyEnded(takenByPly, wakes)
        admit(wakes)
    }

    /** The peer has left the ply, or the ply has left the composite. What is queued goes with it. */
    fun end(wakes: Wakeups) {
        if (ended) return
        ended = true
        attempt?.let { wakes += { it.cancel() } }
        started?.recipient?.copyEnded(takenByPly = false, wakes)
        started = null
        endAll(wakes)
        wakes += { work.close() }
    }

    private fun endAll(wakes: Wakeups) {
        withoutRoom.forEach { (it as? Copy)?.recipient?.copyHasRoom(wakes) }
        (queue + withoutRoom).forEach { entry ->
            when (entry) {
                is Barrier -> wakes += { entry.passed.complete(Unit) }
                is Copy -> entry.recipient?.copyEnded(takenByPly = false, wakes)
            }
        }
        queue.clear()
        withoutRoom.clear()
        queuedBytes = 0
    }

    internal companion object {
        /** As in `:kuilt-nw`: a few of the largest frames, and seconds of a slow radio. */
        const val MAX_QUEUED_BYTES: Int = 4 * 1024 * 1024
    }
}
