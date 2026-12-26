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
 *
 * @param name this end's own name for the link.
 * @param hello what this end says of itself at this moment. If `asking`, it leaves out the far end's name, so that the far
 *   end answers.
 */
internal class PlyLink(
    val transportId: PeerId,
    val name: Long,
    private val hello: (asking: Boolean) -> ByteArray,
    private val maxQueuedBytes: Int = MAX_QUEUED_BYTES,
) {
    /** Who is at the far end, once it has said [name] back. Until then the link carries no payload. */
    var far: Far? = null

    sealed class Entry(val size: Int)

    /** A payload for this link's peer. */
    class Copy(val bytes: ByteArray, val recipient: SendCall.Recipient) : Entry(bytes.size)

    /** Our hello. Its words are put together only when the ply is given it, so they are never out of date. */
    private class Greeting(val asking: Boolean) : Entry(GREETING_BYTES)

    /** A flush waits for the writer to get here, or for the link to end. */
    class Barrier : Entry(0) {
        val passed = CompletableDeferred<Unit>()
    }

    /** Admitted, in order. */
    private val queue = ArrayDeque<Entry>()

    /** What came after there was no more room, in order. */
    private val withoutRoom = ArrayDeque<Entry>()

    /** What the ply is being given now. It counts against the limit until the ply has taken it. */
    private var started: Entry? = null
    private var attempt: Job? = null
    private var startedWithdrawn = false

    private var queuedBytes = 0L

    /** The ply has taken a hello with our [name] in it. */
    private var introduced = false

    /** The ply has refused what is first in line, and it can go nowhere until something [retry]s it. */
    private var blocked = false
    private var ended = false
    private val work = Channel<Unit>(Channel.CONFLATED)

    // ── callers ───────────────────────────────────────────────────────────────

    fun offer(entry: Entry, wakes: Wakeups) {
        (entry as? Copy)?.recipient?.copyAdded()
        withoutRoom += entry
        blocked = false
        if (ended) endAll(wakes) else admit(wakes)
    }

    /** Say hello, unless one is waiting to be said already. */
    fun greet(wakes: Wakeups) = greet(asking = false, wakes)

    /**
     * Ask the far end to say our [name] back, if it has not. Not before the first hello has gone out: a new name is
     * answered anyway.
     */
    fun ask(wakes: Wakeups) {
        if (far == null && introduced) greet(asking = true, wakes) else retry(wakes)
    }

    private fun greet(asking: Boolean, wakes: Wakeups) {
        val waiting = (queue.asSequence() + withoutRoom).any { it is Greeting && it.asking == asking }
        if (waiting) retry(wakes) else offer(Greeting(asking), wakes)
    }

    /** Give the ply another chance to take what it refused. */
    fun retry(wakes: Wakeups) {
        if (!blocked) return
        blocked = false
        admit(wakes)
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
        if (!blocked && queue.isNotEmpty()) wakes += { work.trySend(Unit) }
    }

    // ── the writer ────────────────────────────────────────────────────────────

    /** Suspends until there may be something for [next]. `false` once the link has ended. Not under the lock. */
    suspend fun awaitWork(): Boolean = work.receiveCatching().isSuccess

    /** The next frame for the ply, or `null` if there is none now. Follow it with [finished]. */
    fun next(wakes: Wakeups): ByteArray? {
        while (!blocked) {
            val entry = queue.removeFirstOrNull() ?: return null
            val bytes = when (entry) {
                is Barrier -> null
                is Copy -> entry.bytes
                is Greeting -> hello(entry.asking)
            }
            if (bytes == null) {
                pass(entry, wakes)
                continue
            }
            started = entry
            startedWithdrawn = false
            return bytes
        }
        return null
    }

    private fun pass(entry: Entry, wakes: Wakeups) {
        if (entry is Barrier) wakes += { entry.passed.complete(Unit) }
    }

    /** The ply is being given [next]'s frame, by [job]. */
    fun underWay(job: Job, wakes: Wakeups) {
        attempt = job
        if (ended || startedWithdrawn) wakes += { job.cancel() }
    }

    /** The ply has taken [next]'s frame, or refused it. */
    fun finished(takenByPly: Boolean, wakes: Wakeups) {
        attempt = null
        val entry = started ?: return
        started = null
        if (entry is Greeting && !takenByPly) return blockOn(entry, wakes)
        queuedBytes -= entry.size
        when (entry) {
            is Copy -> entry.recipient.copyEnded(takenByPly, wakes)
            is Greeting -> introduced = true
            is Barrier -> Unit
        }
        admit(wakes)
    }

    /** A hello that the ply refused keeps its place. What is behind it cannot go before it, so that is refused too. */
    private fun blockOn(greeting: Greeting, wakes: Wakeups) {
        withoutRoom.forEach { (it as? Copy)?.recipient?.copyHasRoom(wakes) }
        val behind = queue + withoutRoom
        queue.clear()
        withoutRoom.clear()
        queue += greeting
        for (entry in behind) {
            when (entry) {
                is Copy -> entry.recipient.copyEnded(takenByPly = false, wakes)
                is Barrier -> pass(entry, wakes)
                is Greeting -> if (entry.asking != greeting.asking) queue += entry
            }
        }
        queuedBytes = queue.sumOf { it.size.toLong() }
        blocked = true
    }

    /** The peer has left the ply, or the ply has left the composite. What is queued goes with it. */
    fun end(wakes: Wakeups) {
        if (ended) return
        ended = true
        far = null
        attempt?.let { wakes += { it.cancel() } }
        (started as? Copy)?.recipient?.copyEnded(takenByPly = false, wakes)
        started = null
        endAll(wakes)
        wakes += { work.close() }
    }

    private fun endAll(wakes: Wakeups) {
        withoutRoom.forEach { (it as? Copy)?.recipient?.copyHasRoom(wakes) }
        (queue + withoutRoom).forEach { entry ->
            when (entry) {
                is Barrier -> pass(entry, wakes)
                is Copy -> entry.recipient.copyEnded(takenByPly = false, wakes)
                is Greeting -> Unit
            }
        }
        queue.clear()
        withoutRoom.clear()
        queuedBytes = 0
    }

    internal companion object {
        /** As in `:kuilt-nw`: a few of the largest frames, and seconds of a slow radio. */
        const val MAX_QUEUED_BYTES: Int = 4 * 1024 * 1024

        /** What a hello counts for in the queue. It is small, and there are at most two. */
        private const val GREETING_BYTES = 64
    }
}
