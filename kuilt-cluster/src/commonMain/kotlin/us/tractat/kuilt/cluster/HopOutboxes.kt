package us.tractat.kuilt.cluster

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private val log = KotlinLogging.logger("us.tractat.kuilt.cluster.HopOutboxes")

/** How much may wait for one hop, in bytes. It is far more than a relay holds for a hop that reads. */
internal const val MAX_WAITING_BYTES: Int = 4 * 1024 * 1024

/** What a waiting frame counts for beside its own bytes, so that empty ones have a limit too. */
internal const val WAITING_FRAME_COST: Int = 64

/**
 * Lets a relay hand each frame on without waiting for the hop it goes to, so that a hop which has stopped reading holds
 * up nobody else (#4735).
 *
 * A relay reads one channel for all its hops. If it waits for one of them, it reads nothing for the others.
 *
 * The frames for one hop go one at a time, in order. While one is on its way, the later ones wait here, up to
 * [maxWaitingBytes] for each hop, or one frame if that is larger. [whenFull] says what happens then. Each frame counts
 * for [WAITING_FRAME_COST] more than its size.
 *
 * @param deliver gives one frame to one hop, and may wait. What it throws is logged, and the frame is lost.
 */
internal class HopOutboxes<H : Any>(
    private val whenFull: WhenFull,
    private val maxWaitingBytes: Int = MAX_WAITING_BYTES,
    private val deliver: suspend (H, ByteArray) -> Unit,
) {
    enum class WhenFull {
        /**
         * Lose the largest frame, and of several the one that has waited longest. For a sender that sends its large
         * frames again when they are lost, and may not do so for the small ones.
         */
        LoseLargest,

        /** Keep the relay waiting until there is room. For frames that nobody sends again. */
        Wait,
    }

    private class Waiting {
        val frames = ArrayDeque<ByteArray>()
        var bytes = 0L

        /** Completed when a frame leaves, for a relay that waits for room. */
        var room = CompletableDeferred<Unit>()

        fun add(frame: ByteArray) {
            frames.addLast(frame)
            bytes += costOf(frame)
        }

        fun take(): ByteArray? = frames.removeFirstOrNull()?.also { bytes -= costOf(it) }

        /** Undo the last [add]. */
        fun takeBack() {
            bytes -= costOf(frames.removeLast())
        }

        fun loseLargest() {
            val largest = frames.indices.maxBy { frames[it].size }
            bytes -= costOf(frames.removeAt(largest))
        }

        private fun costOf(frame: ByteArray): Long = frame.size.toLong() + WAITING_FRAME_COST
    }

    private val lock = reentrantLock()

    /** One entry for each hop that has a frame on its way. A hop with none has no entry. */
    private val busy = mutableMapOf<H, Waiting>()

    /**
     * Send [frame] to [hop] after the frames sent there before.
     *
     * Call it from the relay's own coroutine only. What it starts there ends with the relay.
     */
    suspend fun send(hop: H, frame: ByteArray) {
        while (true) {
            var first = false
            val room = lock.withLock {
                val waiting = busy[hop]
                when {
                    waiting == null -> {
                        busy[hop] = Waiting()
                        first = true
                        null
                    }
                    put(hop, waiting, frame) -> null
                    else -> waiting.room
                }
            }
            if (first) {
                // Undispatched, so a hop that does not wait has the frame before this returns.
                CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) { sendAll(hop, frame) }
            }
            if (room == null) return
            room.await()
        }
    }

    /** Add [frame] to what waits. Returns whether it is dealt with, and false if the relay is to wait. Under [lock]. */
    private fun put(hop: H, waiting: Waiting, frame: ByteArray): Boolean {
        waiting.add(frame)
        var lost = 0
        while (waiting.frames.size > 1 && waiting.bytes > maxWaitingBytes) {
            if (whenFull == WhenFull.Wait) {
                waiting.takeBack()
                return false
            }
            waiting.loseLargest()
            lost++
        }
        if (lost > 0) log.debug { "relay: $hop does not keep up, $lost waiting frames lost" }
        return true
    }

    private suspend fun sendAll(hop: H, first: ByteArray) {
        var next: ByteArray? = first
        while (next != null) {
            currentCoroutineContext().ensureActive()
            try {
                deliver(hop, next)
            } catch (fatal: Error) {
                throw fatal
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                log.debug(failure) { "relay: a frame for $hop was lost" }
            }
            next = takeNext(hop)
        }
    }

    private fun takeNext(hop: H): ByteArray? {
        val (next, room) = lock.withLock {
            val waiting = busy.getValue(hop)
            val next = waiting.take()
            if (next == null) busy.remove(hop)
            val room = waiting.room
            waiting.room = CompletableDeferred()
            next to room
        }
        // Outside the lock, since it can run the relay at once.
        room.complete(Unit)
        return next
    }
}
