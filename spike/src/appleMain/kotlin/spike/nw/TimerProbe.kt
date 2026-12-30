@file:OptIn(ExperimentalForeignApi::class)

package spike.nw

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.convert
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import platform.darwin.DISPATCH_SOURCE_TYPE_TIMER
import platform.darwin.DISPATCH_TIMER_STRICT
import platform.darwin.DISPATCH_TIME_FOREVER
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.dispatch_after
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import platform.darwin.dispatch_queue_attr_make_with_qos_class
import platform.darwin.dispatch_queue_create
import platform.darwin.dispatch_queue_t
import platform.darwin.dispatch_resume
import platform.darwin.dispatch_source_cancel
import platform.darwin.dispatch_source_create
import platform.darwin.dispatch_source_set_event_handler
import platform.darwin.dispatch_source_set_timer
import platform.darwin.dispatch_time
import platform.posix.QOS_CLASS_USER_INITIATED
import platform.posix.pthread_set_qos_class_self_np
import platform.posix.qos_class_self
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * How late a wait of 100 ms ends while the app keeps the processor busy, for each way that an app on an Apple device can wait.
 *
 * | Way | Who keeps the time | Where it goes on |
 * |---|---|---|
 * | `delay` | the one timer thread of kotlinx.coroutines | `Dispatchers.Default` |
 * | `timer-thread` | the same | on that thread itself |
 * | `main` | the main run loop | the main thread |
 * | `queue` | libdispatch | a serial queue of our own |
 * | `delay-initiated` | the timer thread | the global queue for work that a person waits for |
 * | `global` | libdispatch | the global queue, which is `Dispatchers.Default` |
 *
 * `dispatch` is no wait. It is how long a coroutine takes to start on `Dispatchers.Default` when the serial queue hands it over.
 *
 * Its end is timed on the serial queue. `raise` first gives the timer thread the priority of work that a person waits for.
 */
internal class TimerProbe(private val seconds: Int, private val raise: Boolean, private val say: (String) -> Unit) {
    private val queue = dispatch_queue_create("spike.timers", null)
    private val ways = listOf("delay", "delay-initiated", "timer-thread", "main", "queue", "global", "dispatch").associateWith { Lateness() }

    /** [atEnd] is called on a queue of this probe's own. */
    fun start(scope: CoroutineScope, atEnd: () -> Unit) {
        scope.launch(Dispatchers.Unconfined) {
            delay(1)
            if (raise) raiseThisThread()
            say("QOS timer-thread=${qos_class_self()}")
            tick("timer-thread")
        }
        scope.launch(Dispatchers.Default) {
            say("QOS default=${qos_class_self()}")
            tick("delay")
        }
        scope.launch(Initiated) { tick("delay-initiated") }
        scope.launch(Dispatchers.Main) { tick("main") }
        again("queue", queue) {
            val from = TimeSource.Monotonic.markNow()
            scope.launch(Dispatchers.Default) { ways.getValue("dispatch").ended(from.elapsedNow()) }
        }
        again("global", dispatch_get_global_queue(0, 0u)) {}
        after(seconds * 1_000L, queue) {
            ways.forEach { (name, lateness) -> say("TIMER $name ${lateness.summary()}") }
            atEnd()
        }
    }

    private suspend fun tick(way: String) {
        while (true) {
            val from = ways.getValue(way).began()
            delay(PAUSE)
            ways.getValue(way).ended(from.elapsedNow() - PAUSE)
        }
    }

    private fun again(way: String, on: dispatch_queue_t, also: () -> Unit) {
        val from = ways.getValue(way).began()
        after(PAUSE.inWholeMilliseconds, on) {
            ways.getValue(way).ended(from.elapsedNow() - PAUSE)
            also()
            again(way, on, also)
        }
    }

    private fun after(milliseconds: Long, on: dispatch_queue_t, block: () -> Unit) {
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW.convert(), milliseconds * 1_000_000), on, block)
    }

    private object Initiated : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED.convert(), 0u)) { block.run() }
        }
    }

    private class Lateness {
        private val lock = reentrantLock()
        private val late = mutableListOf<Duration>()
        private var waiting: TimeSource.Monotonic.ValueTimeMark? = null

        fun began(): TimeSource.Monotonic.ValueTimeMark = TimeSource.Monotonic.markNow().also { lock.withLock { waiting = it } }

        fun ended(by: Duration): Unit = lock.withLock {
            waiting = null
            late += by
        }

        /** A wait that has not ended yet counts too: a frozen timer has no other sign. */
        fun summary(): String = lock.withLock {
            val open = waiting?.let { (it.elapsedNow() - PAUSE).coerceAtLeast(ZERO) } ?: ZERO
            val sorted = late.sorted()
            "ended=${late.size} median=${sorted.getOrNull(late.size / 2)?.inWholeMilliseconds}ms worst=${maxOf(open, sorted.lastOrNull() ?: ZERO).inWholeMilliseconds}ms"
        }
    }

    companion object {
        private val PAUSE = 100.milliseconds

        fun raiseThisThread() {
            pthread_set_qos_class_self_np(QOS_CLASS_USER_INITIATED, 0)
        }
    }
}

/**
 * How late a dispatch timer fires, plain and strict (#4978). The system may hold back a plain one, though it has a leeway of 0, to wake the processor once for
 * several. A strict one it should not. Both are on a serial queue like the one that kuilt's own timers have.
 *
 * **One kind after the other, and nothing else waits meanwhile.** Any other wake-up would let the held-back timer fire too, and it would look punctual.
 *
 * It waits 50 ms, as a Raft leader does between two heartbeats, and 1 s, as a link's clock does.
 */
internal class StrictTimerProbe(private val say: (String) -> Unit) {
    private val queue = dispatch_queue_create("spike.strict", dispatch_queue_attr_make_with_qos_class(null, QOS_CLASS_USER_INITIATED, 0))
    private val waits = listOf(50.milliseconds to 60, 1.seconds to 6)

    /** [load] says in the lines what else the app does. [atEnd] is called on this probe's queue. */
    fun start(load: String, atEnd: () -> Unit) {
        val rounds = waits.flatMap { (wait, times) -> listOf(Round(wait, times, strict = false), Round(wait, times, strict = true)) }
        run(rounds, load, atEnd)
    }

    private class Round(val wait: Duration, val times: Int, val strict: Boolean)

    private fun run(rounds: List<Round>, load: String, atEnd: () -> Unit) {
        val round = rounds.firstOrNull() ?: return atEnd()
        measure(round, emptyList()) { late ->
            val sorted = late.sorted()
            val kind = if (round.strict) "strict" else "plain"
            say("STRICT-TIMER $load wait=${round.wait.inWholeMilliseconds} $kind median=${sorted[late.size / 2].tenths()}ms worst=${sorted.last().tenths()}ms of ${late.size}")
            run(rounds.drop(1), load, atEnd)
        }
    }

    private fun measure(round: Round, late: List<Duration>, then: (List<Duration>) -> Unit) {
        if (late.size == round.times) return then(late)
        val from = TimeSource.Monotonic.markNow()
        val timer = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0u, if (round.strict) DISPATCH_TIMER_STRICT.convert() else 0u, queue)
        dispatch_source_set_timer(timer, dispatch_time(DISPATCH_TIME_NOW.convert(), round.wait.inWholeNanoseconds), DISPATCH_TIME_FOREVER, 0u)
        dispatch_source_set_event_handler(timer) {
            val by = from.elapsedNow() - round.wait
            dispatch_source_cancel(timer)
            measure(round, late + by, then)
        }
        dispatch_resume(timer)
    }

    private fun Duration.tenths(): String = (inWholeMicroseconds / 100).let { "${it / 10}.${it % 10}" }
}
