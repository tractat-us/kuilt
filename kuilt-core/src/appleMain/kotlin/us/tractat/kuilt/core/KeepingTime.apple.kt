@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class, InternalCoroutinesApi::class, ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.autoreleasepool
import kotlinx.cinterop.convert
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Runnable
import platform.darwin.DISPATCH_SOURCE_TYPE_TIMER
import platform.darwin.DISPATCH_TIMER_STRICT
import platform.darwin.DISPATCH_TIME_FOREVER
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.dispatch_async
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
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext

private const val NANOS_PER_MILLI = 1_000_000L

internal actual fun timeKeeper(): CoroutineDispatcher? = SerialQueueDispatcher(newQueue(), strict = false)

internal actual fun strictly(dispatcher: ContinuationInterceptor): CoroutineDispatcher? = (dispatcher as? SerialQueueDispatcher)?.strictly()

private fun newQueue(): dispatch_queue_t = dispatch_queue_create(
    "us.tractat.kuilt.timed",
    dispatch_queue_attr_make_with_qos_class(null, QOS_CLASS_USER_INITIATED, relative_priority = 0),
)

/**
 * Runs everything on a serial dispatch [queue] of its own, with the priority of work that a person waits for. With [strict] the system may not hold back its
 * timers to group them with others ([withStrictTimers]). A leeway of 0 alone does not say so.
 *
 * **Why a queue of its own.** libdispatch gives such a queue a thread though every core is busy, and the global queues only as many threads as there are
 * cores. **Why that priority.** What the queue wakes on a global queue takes it along. Without one it would have that of the coroutine library's timer
 * thread, which is lower than that of work from an app's main thread.
 *
 * **Why timers of its own.** That thread is an ordinary one. On a Mac with 36 busy cores it woke up to 91 ms late, and a timer on such a queue at most
 * 15 ms (2026-12-30, waits of 50 ms). A leader that waits 50 ms between two heartbeats has 100 ms to spare. [Delay] is the coroutines library's own
 * interface, and marked as internal. Its Swing, JavaFX and Android dispatchers are built on it from outside.
 *
 * **Why some are strict.** The system holds a timer back to group it with others, busy or not, and only a strict one is exempt. On a virtual Mac with three
 * cores, waits of 50 ms ended up to 183 ms late with an ordinary timer, and at most 13 ms late with a strict one (2026-12-30).
 *
 * Measured on a Mac with 36 cores on 2026-12-30, with 72 blocks of an app's work on the default global queue for 3 s. A timer thread with the default
 * priority handed something over every 100 ms, and this is how late it ran at worst:
 *
 * | Handed to | The app's work yields every 1 ms | It never yields |
 * |---|---|---|
 * | the default global queue | not once | not once |
 * | the user-initiated global queue | 1 ms | not once |
 * | a serial queue with no priority | 61 ms | 60 ms |
 * | a serial queue with this priority | 8 ms | 2 ms |
 * | a serial queue with no priority, and from there to the default global queue | not once | not once |
 * | a serial queue with this priority, and from there to the default global queue | 9 ms | not once |
 */
private class SerialQueueDispatcher(private val queue: dispatch_queue_t, private val strict: Boolean) : CoroutineDispatcher(), Delay {
    fun strictly(): SerialQueueDispatcher = if (strict) this else SerialQueueDispatcher(queue, strict = true)

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        // A queue empties its own pool only now and then.
        dispatch_async(queue) { autoreleasepool { block.run() } }
    }

    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
        val timer = after(timeMillis) { with(continuation) { resumeUndispatched(Unit) } }
        continuation.invokeOnCancellation { timer.dispose() }
    }

    override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle = after(timeMillis, block::run)

    /** Runs [then] on the queue once, unless the handle is disposed of before. */
    private fun after(timeMillis: Long, then: () -> Unit): DisposableHandle {
        val timer = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0u, if (strict) DISPATCH_TIMER_STRICT.convert() else 0u, queue)
        val wait = timeMillis.coerceIn(0, Long.MAX_VALUE / NANOS_PER_MILLI) * NANOS_PER_MILLI
        dispatch_source_set_timer(timer, dispatch_time(DISPATCH_TIME_NOW, wait), DISPATCH_TIME_FOREVER, leeway = 0u)
        dispatch_source_set_event_handler(timer) {
            // Without this the timer would keep itself and [then] for good.
            dispatch_source_cancel(timer)
            autoreleasepool(then)
        }
        dispatch_resume(timer)
        return DisposableHandle { dispatch_source_cancel(timer) }
    }

    override fun toString(): String = if (strict) "Dispatchers.Default, keeping time strictly" else "Dispatchers.Default, keeping time"
}
