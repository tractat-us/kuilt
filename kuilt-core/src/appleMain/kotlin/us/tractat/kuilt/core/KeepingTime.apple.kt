@file:OptIn(ExperimentalForeignApi::class)

package us.tractat.kuilt.core

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.autoreleasepool
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import platform.darwin.dispatch_async
import platform.darwin.dispatch_queue_attr_make_with_qos_class
import platform.darwin.dispatch_queue_create
import platform.posix.QOS_CLASS_USER_INITIATED
import kotlin.coroutines.CoroutineContext

internal actual fun timeKeeper(): CoroutineDispatcher? = SerialQueueDispatcher()

/**
 * Runs everything on a serial dispatch queue of its own, with the priority of work that a person waits for.
 *
 * **Why a queue of its own.** libdispatch gives such a queue a thread though every core is busy, and the global queues only as many threads as there are
 * cores. **Why that priority.** What the queue wakes on a global queue takes it along. Without one it would have that of the coroutine library's timer
 * thread, which is lower than that of work from an app's main thread.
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
private class SerialQueueDispatcher : CoroutineDispatcher() {
    private val queue = dispatch_queue_create(
        "us.tractat.kuilt.timed",
        dispatch_queue_attr_make_with_qos_class(null, QOS_CLASS_USER_INITIATED, relative_priority = 0),
    )

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        // A queue empties its own pool only now and then.
        dispatch_async(queue) { autoreleasepool { block.run() } }
    }

    override fun toString(): String = "Dispatchers.Default, keeping time"
}
