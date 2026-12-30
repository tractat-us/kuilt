@file:OptIn(CoreInternalApi::class, ExperimentalForeignApi::class, ObsoleteWorkersApi::class)

package us.tractat.kuilt.test

import kotlinx.atomicfu.atomic
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import platform.Foundation.NSProcessInfo
import platform.posix.QOS_CLASS_USER_INITIATED
import platform.posix.pthread_set_qos_class_self_np
import us.tractat.kuilt.core.CoreInternalApi
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.TransferMode
import kotlin.native.concurrent.Worker
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** What an app's own work does between two turns. */
@CoreInternalApi
public enum class BusyWork {
    /** It yields every millisecond, as a computation split into coroutines does. */
    YIELDS,

    /** It never does. */
    NEVER_YIELDS,
}

/**
 * Runs [body] while an app computes on every core (#4978): twice as many coroutines on [Dispatchers.Default] as there are cores. A plain `delay` on that
 * dispatcher does not end meanwhile.
 *
 * All of it starts from one thread, which stands in for the app's main thread and has the priority that a main thread hands on. [body] runs there too, in an
 * event loop of its own. So its own waits end in time, and it can watch what happens elsewhere.
 *
 * **It takes the whole machine for as long as [body] runs.** So a test with it is gated, and [body] takes a few seconds at most. The app stops by itself
 * after ten, and then this fails, as it does if the app got no work done.
 */
@CoreInternalApi
public fun whileAppIsBusy(work: BusyWork, body: suspend CoroutineScope.() -> Unit) {
    val main = Worker.start(name = "an app's main thread")
    try {
        main.execute(TransferMode.SAFE, { { busyApp(work, body) } }) { run ->
            pthread_set_qos_class_self_np(QOS_CLASS_USER_INITIATED, 0)
            // ALLOW-runCatching: a worker's own thread, not a coroutine. The caller's thread throws it again just below.
            runCatching(run)
        }.result.getOrThrow()
    } finally {
        main.requestTermination().result
    }
}

private fun busyApp(work: BusyWork, body: suspend CoroutineScope.() -> Unit): Unit = runBlocking {
    val app = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val stopped = atomic(false)
    val began = TimeSource.Monotonic.markNow()
    // The limit is the app's own. If [body] hangs, nothing else would give the machine back.
    val over = { stopped.value || began.elapsedNow() > LONGEST }
    val turns = atomic(0L)
    val cores = NSProcessInfo.processInfo.activeProcessorCount.toInt()
    try {
        repeat(2 * cores) { app.launch { compute(work, over, onTurn = { turns.incrementAndGet() }) } }
        delay(HEAD_START)
        body()
        check(turns.value >= cores) { "the app had ${turns.value} turns on $cores cores, so it was not busy" }
        check(began.elapsedNow() < LONGEST) { "the app stopped after $LONGEST, before the body ended" }
    } finally {
        stopped.value = true
        app.coroutineContext.job.cancelAndJoin()
    }
}

private suspend fun compute(work: BusyWork, over: () -> Boolean, onTurn: () -> Unit) {
    while (!over()) {
        onTurn()
        val began = TimeSource.Monotonic.markNow()
        while (!over() && (work == BusyWork.NEVER_YIELDS || began.elapsedNow() < TURN)) Unit
        yield()
    }
}

private val LONGEST = 10.seconds
private val TURN = 1.milliseconds
private val HEAD_START = 100.milliseconds
