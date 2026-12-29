package us.tractat.kuilt.core

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

/**
 * What a `flush` found: whether a close from this end can still throw away the frames you already sent.
 *
 * A send that returned has only been *accepted*. It may still be waiting in a queue on this device,
 * and a `close` straight after it can throw it away. `flush` is how a caller waits for that queue to
 * pass the frames it already sent, without paying that wait on every close.
 *
 * **[Drained] never means the other peer received anything.** See it for the one thing it does say. A
 * caller that needs receipt needs an acknowledgement of its own.
 *
 * Every arm except [Drained] means "not proven". None of them says a frame was lost, and [TimedOut]
 * in particular leaves every frame queued and still on its way.
 *
 * @see Seam.flush
 * @see us.tractat.kuilt.core.fabric.LinkTraits.flush
 */
public sealed interface FlushOutcome {
    /**
     * A `close` of this seam or connection that follows goes out behind every send accepted before
     * `flush` was called, so it cannot be what throws those frames away on this device. That is the whole
     * promise, and two things stay outside it:
     *
     * - **The frames may not have left this process.** They can still be in the transport library's own
     *   queue: a WebSocket frame can sit in Ktor's. So close the seam itself. Closing the `HttpClient`,
     *   cancelling the session or exiting straight after can still lose them (read from Ktor's source,
     *   not run).
     * - **The link can still die on the way**, and the far side can still crash before reading.
     *
     * A far side that is slow, or still sending, is covered: a seam goes on reading when its own send fails on the link
     * your close ended (#3111). One that runs an older kuilt stops there, and can lose what it had not read yet.
     *
     * **A peer that left before the barrier does not count against the answer.** It took its frames with it, so no close can lose them.
     * [Seam.peers] tells who left. One that leaves and comes back in between shows there too, for whoever collects it.
     *
     * **Some links wait for more, and you must not build on it.** Where the transport can't tell and the link is
     * [Paced][us.tractat.kuilt.core.fabric.Paced], the far end's kuilt has reported that it read those frames, which is how such a
     * link knows that a close can't lose them. The app there may not have seen them. So a flush there takes a round trip and up to
     * 0.1 s more, and a far app that has stopped reading holds it up until that link is let go.
     */
    public data object Drained : FlushOutcome

    /**
     * This implementation has no way to tell, so nothing was proven and nothing should be inferred.
     *
     * The alternative would be to report success for a queue that nobody looked at. A link answers it when its
     * traits say [us.tractat.kuilt.core.fabric.Flush.No] and it isn't [Paced][us.tractat.kuilt.core.fabric.Paced].
     *
     * **Class delegation forwards `inner`'s answer,** and that can be [Drained]. That is right for a decorator with no queue of its own,
     * and wrong for one with a queue, which has to override `flush` (see [Seam.flush]).
     */
    public data object Unsupported : FlushOutcome

    /**
     * The barrier was not confirmed within the timeout. The link stays up, nothing is dropped, and the
     * frames carry on: call `flush` again, or close and accept that they may be lost.
     */
    public data object TimedOut : FlushOutcome

    /**
     * The link ended, or failed, before the barrier was confirmed — including a seam that was already
     * [SeamState.Torn] when `flush` was called. Some frames may have left and some may not.
     *
     * A value rather than a throw, so a teardown path can branch on it without a guard.
     *
     * @property cause what stopped the flush. For diagnostics, not for rethrowing.
     */
    public data class Failed(val cause: Throwable) : FlushOutcome
}

/**
 * Run [drain] under [timeout], with the two things every `flush` implementation has to get right.
 *
 * - **The timeout becomes [FlushOutcome.TimedOut] rather than a cancellation.** A bare `withTimeout`
 *   would throw `TimeoutCancellationException` at the caller without cancelling it, and a caller's
 *   guard would then rethrow that and cancel itself in silence (the obligation on [Seam.close]).
 * - **Anything [drain] throws becomes [FlushOutcome.Failed], and only the caller's own cancellation
 *   propagates.** A cancellation minted by a callee is a failure like any other.
 *
 * [kotlin.time.Duration.INFINITE] runs [drain] with no timer at all, rather than a timer for the
 * end of time: under `runTest` that timer fires as soon as the test goes idle, which would turn an
 * unbounded wait on a real socket into an instant [FlushOutcome.TimedOut]. A timeout of zero or less
 * reports [FlushOutcome.TimedOut] without running [drain].
 *
 * Public because it is the shape a third-party fabric needs too: `SeamStateGate` stayed `internal`
 * and four fabrics outside its module then hand-rolled it, three of them wrongly (#1803).
 *
 * @sample us.tractat.kuilt.core.flushWithinSample
 */
public suspend fun flushWithin(timeout: Duration, drain: suspend () -> FlushOutcome): FlushOutcome =
    try {
        if (timeout == Duration.INFINITE) {
            drain()
        } else {
            withTimeoutOrNull(timeout) { drain() } ?: FlushOutcome.TimedOut
        }
    } catch (failure: Throwable) {
        currentCoroutineContext().ensureActive()
        FlushOutcome.Failed(failure)
    }

/**
 * [Seam.flush] for a caller that asks only whether its frames have left this device, and not whether a close could still lose them.
 * It never waits for a far end to say that it has read them, so one slow app cannot hold up what is for everybody. Where the transport
 * can't tell, it returns [FlushOutcome.Unsupported] once this end's own queues have passed those frames.
 *
 * Use [Seam.flush] before a close.
 *
 * It reaches the links as an element of the coroutine context, so a decorator that only passes `flush` on needs to know nothing of it.
 * **One that asks from a coroutine of another scope loses it.** That costs a longer wait and never a false answer: this then waits as
 * [Seam.flush] does, for a far app too, until that reads on or the stall bound of its link lets it go.
 */
@CoreInternalApi
public suspend fun Seam.flushFromThisDevice(timeout: Duration): FlushOutcome = withContext(ThisDeviceOnly) { flush(timeout) }

/** Whether the flush that runs here was asked for with [flushFromThisDevice]. For a link, and for a test's stand-in for one. */
@CoreInternalApi
public suspend fun asksOnlyThisDevice(): Boolean = currentCoroutineContext()[ThisDeviceOnly] != null

private object ThisDeviceOnly : CoroutineContext.Element, CoroutineContext.Key<ThisDeviceOnly> {
    override val key: CoroutineContext.Key<*> get() = this
}

/**
 * [Seam.flush] for a seam that hands its frames on to other seams: [drain] asks them, and a tear of this seam ends
 * the wait as [FlushOutcome.Failed]. Closing a view does not close what it is a view of, so the seam below cannot be
 * relied on to end the wait.
 */
internal suspend fun Seam.flushBelow(timeout: Duration, drain: suspend () -> FlushOutcome): FlushOutcome =
    flushWithin(timeout) {
        coroutineScope {
            val closed = FlushOutcome.Failed(SeamTorn("Seam for $selfId is closed"))
            val torn = async { state.first { it is SeamState.Torn } }
            val answer = async { drain() }
            select<FlushOutcome> {
                torn.onAwait { closed }
                // What tears the seam can also be what ends the wait below it.
                answer.onAwait { if (state.value is SeamState.Torn) closed else it }
            }.also {
                torn.cancel()
                answer.cancel()
            }
        }
    }

/**
 * Flush every one of these seams, all at once, and give the least certain answer, because a frame may have gone
 * through any of them. Each is waited for whatever the others say: a caller about to close must not lose what a
 * healthy seam still holds because another one failed.
 */
internal suspend fun List<Seam>.flushAll(): FlushOutcome =
    leastCertain(map { seam -> { seam.flush(Duration.INFINITE) } }) ?: FlushOutcome.Failed(IllegalStateException("no link is up"))

/** Run all of [flushes] at once, wait for every one, and give the least certain answer. `null` if there are none. */
internal suspend fun leastCertain(flushes: List<suspend () -> FlushOutcome>): FlushOutcome? = coroutineScope {
    flushes.map { flush -> async { flushWithin(Duration.INFINITE, flush) } }.awaitAll()
}.maxByOrNull { it.doubt }

/** How little an answer proves, least first. */
private val FlushOutcome.doubt: Int
    get() = when (this) {
        FlushOutcome.Drained -> 0
        FlushOutcome.Unsupported -> 1
        FlushOutcome.TimedOut -> 2
        is FlushOutcome.Failed -> 3
    }
