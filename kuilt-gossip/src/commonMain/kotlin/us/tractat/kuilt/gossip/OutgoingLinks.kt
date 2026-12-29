package us.tractat.kuilt.gossip

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.PeerId

private val logger = KotlinLogging.logger("us.tractat.kuilt.gossip.OutgoingLinks")

/**
 * A [GossipSeam]'s relay frames on their way out: a queue and a sender for each neighbour, so one
 * that stops reading holds up only itself. Frames to one neighbour go in the order they were offered.
 *
 * A neighbour has a lane only while something waits for it. [offer] runs a new lane's sender in the
 * caller until it first suspends, so a fabric that takes a frame at once has it before [offer]
 * returns.
 *
 * **Each queue is limited**, in frames and in bytes, and a full one drops its oldest frame. The
 * oldest, because a later frame from the same origin is what shows a receiver that one is missing.
 *
 * @param send hands one frame to the fabric. It may suspend for as long as it likes, or throw.
 */
internal class OutgoingLinks(
    private val maxFrames: Int = MAX_FRAMES,
    private val maxBytes: Long = MAX_BYTES,
    private val send: suspend (PeerId, ByteArray) -> Unit,
) {
    private sealed interface Waiting {
        class Frame(val bytes: ByteArray, val entry: RelayEntry?) : Waiting

        /** Completes with true once everything ahead of it has been sent, or its neighbour has left, and with false if it was given up. */
        class Barrier(val reached: CompletableDeferred<Boolean>) : Waiting
    }

    /** Guarded by [lock], but for [job]. */
    private class Lane(val job: Job) {
        val waiting = ArrayDeque<Waiting>()
        var frames = 0
        var bytes = 0L
        var hasDropped = false
    }

    private val lock = reentrantLock()
    private val lanes = mutableMapOf<PeerId, Lane>()
    private var scope: CoroutineScope? = null

    /** Senders run in [scope] from now on. Nothing is accepted before this, or after [close]. */
    fun open(scope: CoroutineScope) = lock.withLock { this.scope = scope }

    /**
     * Queues [bytes] for [peer], and never waits. With an [entry], it replaces a waiting frame of the
     * same author, unless that one has the higher counter.
     */
    fun offer(
        peer: PeerId,
        bytes: ByteArray,
        entry: RelayEntry? = null,
    ) {
        var firstDrop = false
        val opened = lock.withLock {
            val senders = scope ?: return
            val known = lanes[peer]
            val lane = known ?: Lane(Job(senders.coroutineContext.job)).also { lanes[peer] = it }
            lane.add(Waiting.Frame(bytes, entry))
            if (lane.trim() && !lane.hasDropped) {
                lane.hasDropped = true
                firstDrop = true
            }
            if (known == null) senders to lane else null
        }
        if (firstDrop) logger.warn { "gossip: the queue for $peer is full, dropping its oldest frames until it catches up" }
        opened?.let { (senders, lane) ->
            // Outside the lock: the sender starts in this call, and sends.
            (senders + lane.job).launch(start = CoroutineStart.UNDISPATCHED) { drain(peer, lane) }
        }
    }

    private fun Lane.add(frame: Waiting.Frame) {
        val author = frame.entry?.author
        val index = if (author == null) -1 else waiting.indexOfFirst { it is Waiting.Frame && it.entry?.author == author }
        if (index < 0) {
            waiting.addLast(frame)
            frames++
            bytes += frame.bytes.size
            return
        }
        val older = waiting[index] as Waiting.Frame
        // Two broadcasts at once can arrive here the wrong way round.
        if (older.entry != null && frame.entry != null && older.entry.counter >= frame.entry.counter) return
        waiting[index] = frame
        bytes += frame.bytes.size - older.bytes.size
    }

    /** Drops the oldest frames while over a limit, but keeps one however big it is. True if any went. */
    private fun Lane.trim(): Boolean {
        var dropped = false
        while (frames > 1 && (frames > maxFrames || bytes > maxBytes)) {
            val oldest = waiting.removeAt(waiting.indexOfFirst { it is Waiting.Frame }) as Waiting.Frame
            frames--
            bytes -= oldest.bytes.size
            dropped = true
        }
        return dropped
    }

    private suspend fun drain(
        peer: PeerId,
        lane: Lane,
    ) {
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                when (val next = takeNext(peer, lane) ?: return) {
                    is Waiting.Barrier -> next.reached.complete(true)
                    is Waiting.Frame -> {
                        sendOne(peer, next.bytes)
                        // The first frame goes out in the caller of [offer]. Later ones must not, or
                        // other callers could keep that one sending for them without end. With none
                        // waiting the lane ends at once, so the next [offer] sends in its caller too.
                        if (lock.withLock { lane.waiting.isNotEmpty() }) yield()
                    }
                }
            }
        } finally {
            discard(peer, lane, hasLeft = false)
        }
    }

    private suspend fun sendOne(
        peer: PeerId,
        bytes: ByteArray,
    ) {
        try {
            send(peer, bytes)
        } catch (failure: Throwable) {
            // A cancellation of the fabric's own is a failed send like any other.
            currentCoroutineContext().ensureActive()
            logger.debug(failure) { "gossip: dropping a frame to $peer" }
        }
    }

    /** What [lane] sends next. When nothing is left, `null`, and the lane is no longer listed. */
    private fun takeNext(
        peer: PeerId,
        lane: Lane,
    ): Waiting? = lock.withLock {
        val next = lane.waiting.removeFirstOrNull()
        if (next is Waiting.Frame) {
            lane.frames--
            lane.bytes -= next.bytes.size
        }
        if (next == null && lanes[peer] === lane) lanes.remove(peer)
        next
    }

    /** Ends [lane], with whatever still waits in it. [hasLeft] says whether that is because [peer] did. */
    private fun discard(
        peer: PeerId,
        lane: Lane,
        hasLeft: Boolean,
    ) {
        val left = lock.withLock {
            if (lanes[peer] === lane) lanes.remove(peer)
            lane.waiting.toList().also { lane.waiting.clear() }
        }
        // Outside the lock: either can run a waiter's code here and now.
        lane.job.cancel()
        left.forEach { if (it is Waiting.Barrier) it.reached.complete(hasLeft) }
    }

    /** Ends the lane of every neighbour not in [linked], and its send with it. They have left. */
    fun keepOnly(linked: Set<PeerId>) {
        val gone = lock.withLock { lanes.filterKeys { it !in linked } }
        gone.forEach { (peer, lane) -> discard(peer, lane, hasLeft = true) }
    }

    /** Ends every lane, and accepts nothing more. */
    fun close() {
        val all = lock.withLock {
            scope = null
            lanes.toMap()
        }
        all.forEach { (peer, lane) -> discard(peer, lane, hasLeft = false) }
    }

    /** Waits until every frame offered to [peer] before this call has been sent, dropped or given up. */
    suspend fun awaitSent(peer: PeerId) {
        val reached = lock.withLock { lanes[peer]?.addBarrier() }
        reached?.await()
    }

    /** [awaitSent] for every neighbour. False if frames were given up, though not for a neighbour that has left. */
    suspend fun awaitAllSent(): Boolean {
        val barriers = lock.withLock { lanes.values.map { it.addBarrier() } }
        return barriers.map { it.await() }.all { it }
    }

    private fun Lane.addBarrier() =
        CompletableDeferred<Boolean>().also { waiting.addLast(Waiting.Barrier(it)) }

    companion object {
        /** Bounds what small frames cost beyond their bytes. [GossipSeam.broadcast]'s KDoc says the number. */
        const val MAX_FRAMES: Int = 1024

        /** 8 MiB. The links share each frame's array, so eight stuck links cost about what one does. */
        const val MAX_BYTES: Long = 8L * 1024 * 1024
    }
}
