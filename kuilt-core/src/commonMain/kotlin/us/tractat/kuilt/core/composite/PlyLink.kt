package us.tractat.kuilt.core.composite

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import us.tractat.kuilt.core.PayloadTooLarge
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

        /** The refusal with the largest budget, of the plies that found the frame too large. */
        var tooLarge: PayloadTooLarge? = null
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

        fun refusedForSize(refusal: PayloadTooLarge) {
            val largest = tooLarge
            if (largest == null || refusal.budgetBytes > largest.budgetBytes) tooLarge = refusal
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
        set(value) {
            field = value
            sendsUntilAsked = 0
            askEvery = 1
        }

    private var sendsUntilAsked = 0
    private var askEvery = 1

    sealed class Entry(val size: Int)

    /** A payload for this link's peer. [number] is its place in the count of the peer's run [far]. */
    class Copy(val bytes: ByteArray, val number: Long, val far: Long, val recipient: SendCall.Recipient) : Entry(bytes.size)

    /** Our hello. Its words are put together only when the ply is given it, so they are never out of date. */
    private class Greeting(val asking: Boolean) : Entry(CONTROL_BYTES)

    /** Says that no number below [from] is still to come on this link. It stands where a [Copy] was that will not come. */
    private class Start(val from: Long, val first: Long, val far: Long) : Entry(CONTROL_BYTES) {
        val bytes: ByteArray get() = PlyFrame.encode(PlyFrame.Start(from, first, far))
    }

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

    /**
     * Something asked for another try while the ply had a frame. If the ply then refuses that one, it is given it once more:
     * whatever it was that asked, a peer that is back for one, may have come after the ply made up its mind (#4557).
     */
    private var askedMeanwhile = false
    private var ended = false
    private val work = Channel<Unit>(Channel.CONFLATED)

    // ── callers ───────────────────────────────────────────────────────────────

    fun offer(entry: Entry, wakes: Wakeups) {
        (entry as? Copy)?.recipient?.copyAdded()
        withoutRoom += entry
        unblock()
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

    /**
     * [ask], on the first send, then after 1 more, 2, 4 and so on, up to [MAX_SENDS_UNASKED]. A far end that is not listening
     * would get a question with every frame for the others. One that comes up later says hello itself.
     */
    fun askSometimes(wakes: Wakeups) {
        if (far != null || !introduced || sendsUntilAsked-- > 0) return retry(wakes)
        sendsUntilAsked = askEvery - 1
        askEvery = minOf(askEvery * 2, MAX_SENDS_UNASKED)
        ask(wakes)
    }

    private fun greet(asking: Boolean, wakes: Wakeups) {
        val waiting = (queue.asSequence() + withoutRoom).any { it is Greeting && it.asking == asking }
        if (waiting) retry(wakes) else offer(Greeting(asking), wakes)
    }

    /**
     * Say which number comes next on this link. See [PlyFrame.Start]. It takes the place of any that stand last in line, since
     * the far end needs only the latest. So a peer that gives itself one new name after another, on a link
     * that has stalled, cannot fill the queue with them.
     */
    fun start(from: Long, first: Long, far: Long, wakes: Wakeups) {
        val line = if (withoutRoom.isEmpty()) queue else withoutRoom
        while (line.lastOrNull() is Start) line.removeLast()
        queuedBytes = sizeOfQueue()
        offer(Start(from, first, far), wakes)
    }

    /** For [PlyLinkTable.describe]. */
    fun describe(): String =
        "link $name in use for run ${far?.run?.run}, queue ${queue.size} ($queuedBytes bytes), without room ${withoutRoom.size}, " +
            "with the ply: ${started != null}, blocked $blocked, asked meanwhile $askedMeanwhile, introduced $introduced"

    private fun sizeOfQueue(): Long = queue.sumOf { it.size.toLong() } + (started?.size ?: 0)

    /** Give the ply another chance to take what it refused. */
    fun retry(wakes: Wakeups) {
        val wasBlocked = blocked
        unblock()
        if (wasBlocked) admit(wakes)
    }

    private fun unblock() {
        blocked = false
        askedMeanwhile = started != null
    }

    /** Take back [entry], if the ply has not taken it. A [Copy] leaves a mark, or its peer would wait for its number. */
    fun withdraw(entry: Entry, wakes: Wakeups) {
        if (entry === started) {
            startedWithdrawn = true
            attempt?.let { wakes += { it.cancel() } }
            return
        }
        if (!takeOut(entry, queue)) takeOut(entry, withoutRoom)
        queuedBytes = sizeOfQueue()
        admit(wakes)
    }

    private fun takeOut(entry: Entry, line: ArrayDeque<Entry>): Boolean {
        val at = line.indexOf(entry)
        if (at < 0) return false
        if (entry is Copy) {
            line[at] = markFor(entry)
            joinStarts(line, at)
            joinStarts(line, at - 1)
        } else {
            line.removeAt(at)
        }
        return true
    }

    private fun markFor(copy: Copy) = Start(from = copy.number + 1, first = 0, copy.far)

    /** Two starts in a row say no more than one. So however many copies are withdrawn, the marks do not pile up. */
    private fun joinStarts(line: ArrayDeque<Entry>, at: Int) {
        val one = line.getOrNull(at) as? Start ?: return
        val next = line.getOrNull(at + 1) as? Start ?: return
        if (one.far != next.far) return
        line[at] = Start(maxOf(one.from, next.from), maxOf(one.first, next.first), one.far)
        line.removeAt(at + 1)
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
                is Start -> entry.bytes
            }
            if (bytes == null) {
                pass(entry, wakes)
                continue
            }
            started = entry
            startedWithdrawn = false
            askedMeanwhile = false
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

    /** The ply has taken [next]'s frame, or refused it, perhaps because it is [tooLarge]. */
    fun finished(takenByPly: Boolean, wakes: Wakeups, tooLarge: PayloadTooLarge? = null) {
        attempt = null
        val entry = started ?: return
        started = null
        if (entry is Copy && tooLarge != null) entry.recipient.refusedForSize(tooLarge)
        if (entry !is Copy && !takenByPly) return blockOn(entry, wakes)
        queuedBytes -= entry.size
        when (entry) {
            is Copy -> {
                entry.recipient.copyEnded(takenByPly, wakes)
                if (!takenByPly) {
                    queue.addFirst(markFor(entry))
                    queuedBytes += CONTROL_BYTES
                    joinStarts(queue, 0)
                }
            }
            is Greeting -> introduced = true
            is Start, is Barrier -> Unit
        }
        admit(wakes)
    }

    /**
     * A hello or a start that the ply refused keeps its place. No [Copy] can go before it, so those are refused too. The
     * writer calls [next] after this, so a link that is not [blocked] has its next try at once.
     */
    private fun blockOn(refused: Entry, wakes: Wakeups) {
        withoutRoom.forEach { (it as? Copy)?.recipient?.copyHasRoom(wakes) }
        val behind = queue + withoutRoom
        queue.clear()
        withoutRoom.clear()
        queue += refused
        for (entry in behind) {
            when (entry) {
                is Barrier -> pass(entry, wakes)
                is Copy -> {
                    entry.recipient.copyEnded(takenByPly = false, wakes)
                    queue += markFor(entry)
                }
                is Greeting, is Start -> queue += entry
            }
            joinStarts(queue, queue.lastIndex - 1)
        }
        queuedBytes = sizeOfQueue()
        blocked = !askedMeanwhile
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
                is Greeting, is Start -> Unit
            }
        }
        queue.clear()
        withoutRoom.clear()
        queuedBytes = 0
    }

    internal companion object {
        /** As in `:kuilt-nw`: a few of the largest frames, and seconds of a slow radio. */
        const val MAX_QUEUED_BYTES: Int = 4 * 1024 * 1024

        const val MAX_SENDS_UNASKED: Int = 64

        /** What a hello or a start counts for in the queue. */
        private const val CONTROL_BYTES = 64
    }
}
