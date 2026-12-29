package us.tractat.kuilt.nearby

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

private val log = KotlinLogging.logger("us.tractat.kuilt.nearby.RadioEvents")

/** More waits than may, so whoever reads these events is told that some are missing. */
internal class RadioEventsOverflowException(message: String) : Exception(message)

/**
 * One kind of event on its way from the radio's callback thread to whoever collects [events]. **[tell] never waits, and nothing is lost
 * silently** (#4657): a radio callback may not wait, and a frame or a disconnect that goes missing leaves a session that looks well.
 *
 * Each collector has a queue of its own, from the moment that it starts to collect. A queue in which more than [mostWaiting] bytes wait is
 * given up, and its collector gets a [RadioEventsOverflowException] after what still fitted. The other collectors go on.
 *
 * @param weigh how many bytes an event holds, besides itself.
 */
internal class RadioEvents<T : Any>(
    private val name: String,
    private val mostWaiting: Long = MOST_WAITING,
    private val weigh: (T) -> Int = { 0 },
) {
    private val lock = reentrantLock()
    private val queues = mutableListOf<Queue>()

    val events: Flow<T> = flow {
        val queue = Queue()
        lock.withLock { queues += queue }
        try {
            for (event in queue.waiting) {
                queue.weight.addAndGet(-event.weight)
                emit(event)
            }
        } finally {
            lock.withLock { queues -= queue }
        }
    }

    /** Hand [event] to everybody who collects now. The lock keeps the order the same for all of them. */
    fun tell(event: T): Unit = lock.withLock {
        // A copy, since a collector may run right here, and end.
        queues.toList().forEach { it.add(event) }
    }

    private val T.weight: Long get() = weigh(this).toLong() + EVENT_BYTES

    private inner class Queue {
        /** Bounded by [mostWaiting], and not by a number of events. */
        val waiting = Channel<T>(Channel.UNLIMITED)
        val weight = atomic(0L)

        fun add(event: T) {
            val total = weight.addAndGet(event.weight)
            if (total <= mostWaiting) {
                waiting.trySend(event) // It fails only for a collector that has ended.
                return
            }
            val overflow = RadioEventsOverflowException("$total bytes of $name events waited for a reader, and at most $mostWaiting may")
            // Only the first one closes the queue.
            if (waiting.close(overflow)) log.error { "nearby.radio.overflow stream=$name: ${overflow.message}. It gets no more of them" }
        }
    }

    internal companion object {
        /** A session reads at once, so this much waits only when its thread is stuck. */
        const val MOST_WAITING: Long = 4L * 1024 * 1024

        /** About what an event takes besides its payload. */
        const val EVENT_BYTES: Long = 64
    }
}
