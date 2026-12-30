package us.tractat.kuilt.core

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext

/**
 * This context, with a dispatcher on which a wait ends in time even while the app keeps every core busy (#4978).
 *
 * **Only [Dispatchers.Default] is replaced, and only on Apple.** There a coroutine that has waited gets no turn on it for as long as the app has work of a higher
 * priority for each core, and work that an app starts from its main thread is that. The new dispatcher hands everything to a serial queue of its own.
 * A context that names no dispatcher counts as one with [Dispatchers.Default], which is where its coroutines would run.
 *
 * Any other dispatcher comes back as it is: a test's, an app's own, and also a view of the default one such as
 * `Dispatchers.Default.limitedParallelism(1)`. Off Apple the whole context comes back.
 *
 * **It is for a wait whose lateness makes a peer act,** and for nothing else. Each call makes a queue of its own, so a scope calls it once and
 * keeps the result.
 *
 * - **One thing at a time runs there.** So nothing on it may block its thread, or its own timers stop.
 * - **No code of the app's may run there:** no collector of a flow, no callback. Where the work after the wait may call some, only the wait goes there.
 *   The exception is a transport that the app wrote itself: a link calls its [us.tractat.kuilt.core.fabric.Connection] there.
 *
 * What it wakes on [Dispatchers.Default] gets a turn as well while the app's own work suspends or yields now and then. If that never does, only what stays on
 * the queue goes on.
 */
@CoreInternalApi
public fun CoroutineContext.keepingTime(): CoroutineContext {
    val dispatcher = this[ContinuationInterceptor] ?: Dispatchers.Default
    return if (dispatcher === Dispatchers.Default) timeKeeper()?.let { this + it } ?: this else this
}

/**
 * This context, with timers that the system may not hold back (#4978). It changes only what [keepingTime] has put there, and stays on the same queue.
 *
 * Apple's systems let a timer fire late, to wake the processor once for several. How late depends on the device and on how the program was started.
 *
 * **Each such timer costs a wake-up of its own, and so some battery.** It is for a wait that is short beside what depends on it: a tenth of a second late,
 * and somebody acts. A ping every 5 s with 15 s to spare is none.
 */
@CoreInternalApi
public fun CoroutineContext.withStrictTimers(): CoroutineContext = this[ContinuationInterceptor]?.let(::strictly)?.let { this + it } ?: this

/** A new dispatcher whose waits end in time, or `null` where [Dispatchers.Default] is one already. */
internal expect fun timeKeeper(): CoroutineDispatcher?

/** [dispatcher] with strict timers if it is a [timeKeeper], and otherwise `null`. */
internal expect fun strictly(dispatcher: ContinuationInterceptor): CoroutineDispatcher?
