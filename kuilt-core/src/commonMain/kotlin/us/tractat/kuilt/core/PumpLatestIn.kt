package us.tractat.kuilt.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * [pumpIn] for work that a newer item makes obsolete: collect this flow in [scope] as a **long-lived
 * pump**, and abandon an item's [body] when the next item arrives.
 *
 * Use it where [body] holds something until it is cancelled, or runs for longer than the item stays
 * true: replicators bound to one round of a game, a countdown to a deadline that can move. [pumpIn] runs
 * its items one after another, so there it would never reach the second round. Use it in place of
 * `collectLatest`, which an exception from either half kills, and which says nothing at all when a callee
 * inside its body throws a [CancellationException] of its own.
 *
 * @sample us.tractat.kuilt.core.samplePumpLatestIn
 *
 * ### The old item is finished before the new one starts
 * Each item's [body] runs in a coroutine of its own. The next item cancels that coroutine **and waits for
 * it to end**, so every `finally` in the old body has completed before the new body's first statement. A
 * body may therefore release in `finally` what the next one is about to acquire. The cost is that a body
 * which is slow to clean up, or ignores its cancellation, holds the next item back for that long.
 *
 * Every item's body is started, however fast the items come: it runs at once, up to its first suspension,
 * before the flow is asked for another. When the flow completes, the last body is left to finish, and the
 * pump ends after it.
 *
 * ### What is reported
 * The guards are [pumpIn]'s, for the reasons its KDoc gives, applied to one item's coroutine:
 *
 * - **An item that was replaced is not a failure.** Nothing it throws while being cancelled is reported,
 *   a throw from its cleanup included, unless it is an [Error].
 * - **A throw from the current [body] is [PumpFailure.ITEM].** So is a [CancellationException] that a callee
 *   minted, such as an expired `withTimeout`: the item's own coroutine was not cancelled. After
 *   [PumpVerdict.CONTINUE] the pump waits for the next item.
 * - **A throw from the flow is [PumpFailure.UPSTREAM].** It cancels the running body and waits for it, then
 *   reports, so nothing is reported after it. The pump's [Job] completes normally.
 * - **Cancelling [scope]** cancels the collection and the running body, and reports nothing.
 * - **An [Error]**, from [body], the flow or [onFailure], is rethrown and never reported. The pump's [Job]
 *   fails with it.
 *
 * [onFailure] is never called twice at once. What it throws is absorbed and read as [PumpVerdict.CONTINUE],
 * as in [pumpIn].
 *
 * ### [PumpVerdict.STOP] does not wait for another item
 * A body can fail long after its item arrived, while the flow is idle. So a stop cancels the collection
 * where it is parked, which lets go of a hot flow at once. [scope] and its other coroutines are untouched,
 * nothing more is reported, and [body] is not called again. The pump's [Job] completes normally once the
 * flow has let that cancellation through.
 *
 * @param scope the scope the pump runs in. Cancelling it cancels the pump.
 * @param onFailure invoked with which half failed and the throwable, and returns whether the pump goes
 *   on. Required and non-suspending, as in [pumpIn].
 * @param name what this pump is called in a coroutine dump or census. The coroutine running [body] carries
 *   it too, so a body that is stuck can be traced to its pump. Make it distinct per pump instance.
 * @param start how the pump's coroutine is started. [CoroutineStart.UNDISPATCHED] leaves the pump
 *   subscribed to a hot flow before `pumpLatestIn` returns, within the limits [pumpIn] states. Unlike
 *   [pumpIn], a pump started that way in an already-cancelled scope never reaches [body].
 * @param body the per-item work, cancelled when the next item arrives.
 * @return the pump's [Job].
 */
public fun <T> Flow<T>.pumpLatestIn(
    scope: CoroutineScope,
    onFailure: (PumpFailure, Throwable) -> PumpVerdict,
    name: String,
    start: CoroutineStart = CoroutineStart.DEFAULT,
    body: suspend (T) -> Unit,
): Job = scope.launch(CoroutineName(name), start) {
    val pump = this
    // The collection is a child rather than this coroutine itself, so that a STOP can cancel it wherever
    // it is parked and still leave the pump's own Job to complete normally. UNDISPATCHED, so whether it
    // has subscribed when `pumpLatestIn` returns is decided by [start] alone.
    launch(start = CoroutineStart.UNDISPATCHED) { collectLatestItems(pump, onFailure, body) }
}

/** Runs as the pump's collection coroutine; each item's body is a sibling of it, launched in [pump]. */
private suspend fun <T> Flow<T>.collectLatestItems(
    pump: CoroutineScope,
    onFailure: (PumpFailure, Throwable) -> PumpVerdict,
    body: suspend (T) -> Unit,
) {
    val collection = currentCoroutineContext().job
    var current: Job? = null
    try {
        collect { value ->
            current?.cancelAndJoin()
            // Asked on every item, because a flow that catches what `emit` throws comes back here after a
            // STOP, and must not reach the body again.
            collection.ensureActive()
            current = pump.launchItem(value, collection, onFailure, body)
        }
    } catch (error: Error) {
        throw error
    } catch (failure: Throwable) {
        // Cancelled, by the scope or by a STOP → rethrow. Anything else came from the flow, a
        // `CancellationException` it minted itself included.
        collection.ensureActive()
        current?.cancelAndJoin()
        reportPumpFailure(onFailure, PumpFailure.UPSTREAM, failure)
    }
}

/**
 * One item's coroutine. UNDISPATCHED, so the body of every item is started even when the next is already
 * waiting, as `collectLatest` does.
 */
private fun <T> CoroutineScope.launchItem(
    value: T,
    collection: Job,
    onFailure: (PumpFailure, Throwable) -> PumpVerdict,
    body: suspend (T) -> Unit,
): Job = launch(start = CoroutineStart.UNDISPATCHED) {
    try {
        body(value)
    } catch (error: Error) {
        throw error
    } catch (failure: Throwable) {
        // This item's own job decides. Cancelled → it was replaced, or the pump is ending, and there is
        // nothing to report. Still active → the failure is the item's, a callee-minted
        // `CancellationException` included.
        currentCoroutineContext().ensureActive()
        if (reportPumpFailure(onFailure, PumpFailure.ITEM, failure) == PumpVerdict.STOP) {
            collection.cancel(CancellationException("pumpLatestIn stopped by its onFailure"))
        }
    }
}
