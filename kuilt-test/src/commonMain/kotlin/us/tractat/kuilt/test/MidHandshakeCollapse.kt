package us.tractat.kuilt.test

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.PeerId
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Consumer-level invariant: an **establishment await** over a controllable seam must **abort**
 * (throw within a bound) when membership drains mid-handshake — it must **never suspend forever**.
 *
 * ## What it models — the [#1466] hardware failure
 *
 * A *membership drain* is distinct from a *transport tear*: `Seam.peers` collapses to `{self}`
 * while `Seam.state` stays [us.tractat.kuilt.core.SeamState.Woven] — the co-elector simply left
 * the roster, no `close()` and no `Torn` latch. A consumer that only wakes on a seam **tear**
 * (the transport-death half) silently suspends forever on this event; that is exactly how #1466
 * shipped green. [FakeSeam.removePeer] reproduces the drain precisely (removes a remote from `peers`, leaves
 * `state` [us.tractat.kuilt.core.SeamState.Woven]) — this helper drives it.
 *
 * ## The protocol it drives
 *
 * 1. Launch [establish] in a caught driver coroutine so a thrown exception is captured, not
 *    propagated to (and cancelling) the test scope.
 * 2. [runCurrent] — let [establish] subscribe to `incoming` / broadcast its first handshake frame
 *    and suspend at the mid-handshake point (awaiting a `Freeze`, a `FreezeAck`, etc.).
 * 3. Drain membership: [FakeSeam.removePeer] drops [drainedPeer] from `peers` — the seam stays
 *    **Woven** (no tear). This is the collapse.
 * 4. Assert [establish] resolves by **throwing** [E] within [timeout]. Running out of [timeout]
 *    means [establish] suspended past the bound — the very hang this invariant forbids — and is
 *    reported as a loud [AssertionError], never a silent timeout. A `TimeoutCancellationException`
 *    that [establish] throws from a bound of its own is a throw, reported as the wrong exception.
 *
 * Runs under [TestScope]; pair with `runTest(timeout = TEST_WEDGE_BACKSTOP)` and a
 * `StandardTestDispatcher`.
 *
 * This does not depend on `kotlin-test` (not a `commonMain` dependency of `:kuilt-test`); it raises a
 * plain [AssertionError] on failure, which every kotlin-test runner surfaces identically.
 *
 * @param seam the controllable seam the consumer establishes over — must be the same [FakeSeam]
 *   [establish] reads, so [drainedPeer]'s removal is observed by the in-flight handshake.
 * @param drainedPeer the co-elector to drop mid-handshake (the elected host, or the awaited member).
 *   Must be a **remote** — [FakeSeam.removePeer] refuses [seam]'s own `selfId` (#2546), since
 *   `Seam.peers` holds it in every state and the event modelled here is somebody else leaving. A
 *   `selfId` here throws [IllegalArgumentException] out of this helper rather than draining anything.
 * @param E the terminal exception [establish] must throw on the collapse (e.g. `LobbyTornException`).
 *
 * [#1466]: https://github.com/tractat-us/kuilt/issues/1466
 */
public suspend inline fun <reified E : Throwable> TestScope.assertAbortsOnMidHandshakeCollapse(
    seam: FakeSeam,
    drainedPeer: PeerId,
    timeout: Duration = 5.seconds,
    crossinline establish: suspend () -> Unit,
) {
    // A Result, so a thrown cancellation is recorded as a value rather than cancelling the deferred.
    val outcome = CompletableDeferred<Result<Unit>>()
    val driver = launch {
        val result = try {
            establish()
            Result.success(Unit)
        } catch (e: Throwable) {
            // Rethrows only when the DRIVER was cancelled. A `TimeoutCancellationException` that
            // [establish] leaks from a `withTimeout` of its own is a throw, and is recorded as one (#4406).
            currentCoroutineContext().ensureActive()
            Result.failure(e)
        }
        outcome.complete(result)
    }

    // Let establish() subscribe / broadcast its first handshake frame and suspend mid-2PC.
    runCurrent()

    // The collapse: peer leaves the roster while the seam stays Woven (NO tear). #1466.
    seam.removePeer(drainedPeer)

    // `withTimeoutOrNull` answers null only when THIS bound ran out (#4406): a caller's own shorter
    // timeout propagates as the caller's, never reported as a hang. The driver is cancelled on every
    // path, that one included, so no establishment outlives the helper.
    val result = try {
        withTimeoutOrNull(timeout) { outcome.await() }
    } finally {
        driver.cancel()
    } ?: throw AssertionError(
        "establishment SUSPENDED past $timeout on a mid-handshake membership drain — it must " +
            "abort by throwing ${E::class.simpleName} within the bound, never hang (see #1466)",
    )
    val thrown: Throwable? = result.exceptionOrNull() // null: establish() resolved normally

    if (thrown == null) {
        throw AssertionError(
            "establishment resolved normally on a mid-handshake membership drain — " +
                "expected it to throw ${E::class.simpleName} (a drained co-elector cannot form a session)",
        )
    }
    // A cancellation is never the abort, whatever [E] is: `CancellationException` extends
    // `IllegalStateException`, so an `E` of that type or a supertype would otherwise accept a leaked
    // `TimeoutCancellationException` as a pass (#4406).
    if (thrown is CancellationException || thrown !is E) {
        throw AssertionError(
            "establishment threw ${thrown::class.simpleName} on a mid-handshake membership drain — " +
                "expected ${E::class.simpleName}",
            thrown,
        )
    }
}
