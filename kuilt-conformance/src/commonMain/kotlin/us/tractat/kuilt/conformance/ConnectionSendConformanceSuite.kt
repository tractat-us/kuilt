package us.tractat.kuilt.conformance

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What [Connection.send] owes its caller once the link behind it has died, and once this end cuts it with [Connection.abort].
 *
 * The link is gone, so the frame cannot go anywhere. The only question is how the caller hears
 * about it, and the answer has to be an ordinary exception. `MeshSeam` and `LinkSeam` both evict a
 * dead link from the failure of `send`, through a guard that rethrows any `CancellationException`,
 * so a link that reports its death as a cancellation is never evicted, and the coroutine that
 * tried to send is cancelled rather than failed. Nothing logs it and nothing handles it.
 *
 * Subclass this once per real transport **and per way that transport can die**, and return from
 * [deadLink] a link that really has died. There is no in-memory reference binding on purpose:
 * `connectionPair` drops a frame sent after a close and returns normally, so it cannot reach the
 * failure this suite is about. A bare `session.send` over a closed Ktor session could, and did,
 * which is why the bindings are real sessions and real sockets.
 *
 * A radio that no test machine has is the exception. Its binding may stand on a fake of the radio, and then holds only
 * what the [Connection] itself does with what the radio says.
 *
 * ## A peer that stops reading
 *
 * [stalledLink] is for the other case: the link is alive, and its far end reads nothing. A send then waits, on most
 * transports for ever. A mesh cuts such a link with [Connection.abort], which has to end that send with an ordinary failure.
 *
 * ## What it does not reach
 *
 * Nothing here sends into a link that dies by itself *while* the send is suspended. Nothing calls [Connection.close],
 * and nothing collects [Connection.incoming].
 */
public abstract class ConnectionSendConformanceSuite {

    /**
     * A real link that has died, already past the point where the transport knows it.
     *
     * Non-nullable, and with no "cannot reach this" opt-out: a transport with no way to die is not
     * something this suite can say anything about, so the answer for one is not to subclass it.
     * A binding whose fixture hands back a healthy link fails loudly, because
     * [sendIntoADeadLinkFailsALiveCallerWithAnOrdinaryException] requires the send to fail.
     *
     * The binding owns the link's lifetime and releases it after the test. It must not parent the
     * transport's coroutines to the calling coroutine, which is the test's own job.
     */
    protected abstract suspend fun deadLink(): Connection

    /** What this transport's `send` can do for a caller that is already cancelled. */
    protected abstract fun cancelledCaller(): CancelledCallerFixture

    /**
     * A live link whose far end reads nothing, and what a send on it does: it [waits][StalledLinkFixture.Waits], or it
     * [never does][StalledLinkFixture.NeverWaits]. The binding owns it, as it does [deadLink].
     */
    protected abstract suspend fun stalledLink(): StalledLinkFixture

    /**
     * A caller that nobody cancelled hears about a dead link through an ordinary exception.
     *
     * This is the obligation `Seam.sendTo` and [Connection.send] both state. Reds on a bare
     * `session.send` over a closed Ktor session, which throws the session's own cancellation.
     */
    @Test
    public fun sendIntoADeadLinkFailsALiveCallerWithAnOrdinaryException(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) { assertLiveCallerGetsAnOrdinaryFailure(deadLink()) }

    /**
     * The converse, and what stops a fix for the first property overshooting: converting every
     * cancellation into a plain exception would hide the caller's own, and the caller would then
     * carry on as though it were still running.
     */
    @Test
    public fun sendIntoADeadLinkLeavesACancelledCallerCancelled(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) { assertCancelledCallerOutcome(deadLink(), cancelledCaller()) }

    /**
     * An abort ends a send that waits for a peer which has stopped reading, and that send throws an ordinary failure.
     *
     * Reds on an `abort` that waits for the peer as a close may, on one that leaves the send to the transport, and on a
     * transport whose own cancellation reaches the caller of `send`.
     *
     * In real time, since a real transport is what holds the send.
     */
    @Test
    public fun anAbortEndsASendThatWaitsWithAnOrdinaryException(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) { assertAnAbortEndsAWaitingSend(stalledLink()) }
}

/**
 * What a transport's [Connection.send] does for a caller that is already cancelled.
 *
 * Two arms rather than a nullable hook, because the second is a real answer rather than a missing
 * one, and the suite checks each.
 */
public sealed interface CancelledCallerFixture {

    /** `send` observes the caller's cancellation, and the suite requires the caller to see it. */
    public data object Observes : CancelledCallerFixture

    /**
     * `send` blocks its thread and never suspends the caller, so no cancellation check lies on its
     * path. `:kuilt-stream`'s `framed()` over a blocking `Sink` has this shape: the transport's
     * failure reaches the caller as it stands, and the caller's cancellation lands at its next
     * suspension point.
     *
     * The suite checks the claim from the one side it can: a `send` declared this way that does
     * report a cancellation fails the suite, and the declaration should be [Observes]. It cannot
     * tell a transport with no check from one that has a check and lost what it found, which is why
     * [reason] exists: a sentence for a reader, unchecked beyond not being blank.
     */
    public data class NeverChecks(val reason: String) : CancelledCallerFixture
}

/**
 * What a [Connection.send] does while the far end reads nothing.
 *
 * Both arms carry the link, because the suite checks both: it sends until a send waits, or sees that none does.
 */
public sealed interface StalledLinkFixture {

    /** Once the transport's buffers are full, a send on [link] waits until the far end reads. */
    public class Waits(public val link: Connection) : StalledLinkFixture

    /**
     * No send on [link] ever waits for the far end, for [reason]. So [Connection.abort] has nothing to end.
     *
     * The suite sends 8 MiB and fails if one of the sends waits. [reason] is a sentence for a reader, unchecked beyond not
     * being blank.
     */
    public class NeverWaits(public val link: Connection, public val reason: String) : StalledLinkFixture
}

/** How many frames a dead link may swallow before the suite calls it healthy. */
private const val MAX_SENDS_BEFORE_REFUSAL = 100_000

/** A dead TCP link can take the first frames, because the kernel accepts them before the reset. */
private suspend fun Connection.sendUntilRefused(): Throwable? {
    repeat(MAX_SENDS_BEFORE_REFUSAL) {
        try {
            send(FRAME)
        } catch (failure: Throwable) {
            return failure
        }
        yield()
    }
    return null
}

private val FRAME = byteArrayOf(1)

/** The property [ConnectionSendConformanceSuite.sendIntoADeadLinkFailsALiveCallerWithAnOrdinaryException] asserts. */
internal suspend fun assertLiveCallerGetsAnOrdinaryFailure(link: Connection) {
    val failure = assertNotNull(
        link.sendUntilRefused(),
        "A dead link took $MAX_SENDS_BEFORE_REFUSAL frames without refusing one. Either deadLink() " +
            "handed back a healthy link, or this transport cannot report the failure at all.",
    )
    assertTrue(
        currentCoroutineContext().isActive,
        "The caller must be live for this to be a statement about a minted cancellation, and it is " +
            "not, so `send` cancelled it: $failure",
    )
    if (failure is CancellationException) {
        fail(
            "send reported a dead link as a cancellation to a live caller: $failure. The caller's " +
                "guard rethrows it, so the link is never evicted and the caller is cancelled silently.",
        )
    }
}

/** The property [ConnectionSendConformanceSuite.sendIntoADeadLinkLeavesACancelledCallerCancelled] asserts. */
internal suspend fun CoroutineScope.assertCancelledCallerOutcome(link: Connection, fixture: CancelledCallerFixture) {
    var callerWasCancelled = false
    var thrown: Throwable? = null
    launch {
        currentCoroutineContext().cancel(CancellationException("the caller's own cancellation"))
        callerWasCancelled = !currentCoroutineContext().isActive
        thrown = link.sendCatching()
    }.join()
    assertTrue(callerWasCancelled, "the rig never cancelled the caller, so nothing was tested")
    when (fixture) {
        CancelledCallerFixture.Observes ->
            assertIs<CancellationException>(thrown, "a cancelled caller's send into a dead link must report the cancellation")

        is CancelledCallerFixture.NeverChecks -> {
            assertTrue(fixture.reason.isNotBlank(), "NeverChecks needs a reason a reader can check")
            assertFalse(
                thrown is CancellationException,
                "this send reports a cancelled caller's cancellation, so it is Observes, not NeverChecks: $thrown",
            )
        }
    }
}

private suspend fun Connection.sendCatching(): Throwable? =
    try {
        send(FRAME)
        null
    } catch (failure: Throwable) {
        failure
    }

/** Large enough to fill a socket's buffers soon, and cut to what the link takes. */
private const val STALLING_FRAME_BYTES = 64 * 1024

/** 256 MiB of them. More than any transport keeps for a peer that reads nothing. */
private const val MAX_SENDS_BEFORE_A_WAIT = 4_096

/** 8 MiB. A browser closes a data channel that has more than 16 MiB to send. */
private const val SENDS_THAT_MAY_NOT_WAIT = 128

/** Sends on one link. Run it on a scope of its own, since a send that nothing ends would keep the test from ending. */
private class SendingInALoop(private val link: Connection, private val times: Int) {
    private val done = atomic(0)
    val sent: Int get() = done.value

    /** Sends them. Completes with what ended the sends, or with `null` once all have returned. */
    suspend fun run(): Throwable? {
        val frame = ByteArray(minOf(STALLING_FRAME_BYTES, link.traits.sends.bytesOrNull ?: STALLING_FRAME_BYTES))
        return try {
            repeat(times) {
                link.send(frame)
                done.incrementAndGet()
            }
            null
        } catch (failure: Throwable) {
            failure
        }
    }

    /** Suspends until no send has returned for [quiet]. Returns whether one is still on its way then, in the [outcome] of [run]. */
    suspend fun untilOneWaits(outcome: Deferred<Throwable?>, quiet: Duration): Boolean {
        while (outcome.isActive) {
            val before = sent
            delay(quiet)
            if (sent == before) return outcome.isActive
        }
        return false
    }
}

/**
 * The property [ConnectionSendConformanceSuite.anAbortEndsASendThatWaitsWithAnOrdinaryException] asserts.
 *
 * @param quiet with no send returning for this long, one is waiting. If that is too short for a slow machine, the abort meets a send that is
 *   only slow, which it has to end just the same.
 * @param bound how long the abort and the send may each take after it. Passed only by a link that fails.
 */
internal suspend fun assertAnAbortEndsAWaitingSend(
    fixture: StalledLinkFixture,
    quiet: Duration = 500.milliseconds,
    bound: Duration = 5.seconds,
): Unit = withContext(Dispatchers.Default) {
    RealThreadTestScope(Dispatchers.Default).use { scope ->
        when (fixture) {
            is StalledLinkFixture.Waits -> {
                val sending = SendingInALoop(fixture.link, MAX_SENDS_BEFORE_A_WAIT)
                val outcome = scope.async { sending.run() }
                if (!sending.untilOneWaits(outcome, quiet)) {
                    fail("no send waited: after ${sending.sent} of them came ${outcome.await()}. Either the far end reads, or this link is NeverWaits")
                }
                val aborting = scope.async { fixture.link.abort() }
                assertNotNull(withTimeoutOrNull(bound) { aborting.await() }, "abort did not return within $bound, so it waits for the peer")
                assertNotNull(
                    withTimeoutOrNull(bound) { outcome.join() },
                    "a send still waits $bound after the abort. Whoever sends on this link is stuck for as long as the peer does not read",
                )
                val failure = assertNotNull(outcome.await(), "the send that was cut off returned as if it had worked")
                assertFalse(
                    failure is CancellationException,
                    "the abort reached the sender as a cancellation, and nobody cancelled the sender: $failure",
                )
            }

            is StalledLinkFixture.NeverWaits -> {
                assertTrue(fixture.reason.isNotBlank(), "NeverWaits needs a reason a reader can check")
                val sending = SendingInALoop(fixture.link, SENDS_THAT_MAY_NOT_WAIT)
                val outcome = scope.async { sending.run() }
                assertNotNull(
                    withTimeoutOrNull(bound) { outcome.join() },
                    "a send waited after ${sending.sent} had returned, so this link is Waits and not NeverWaits",
                )
                assertNull(outcome.await(), "rig: the link has to be alive")
            }
        }
    }
}
