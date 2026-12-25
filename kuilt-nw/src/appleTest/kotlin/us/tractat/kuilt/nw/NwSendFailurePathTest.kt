package us.tractat.kuilt.nw

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Pins the **emission** half of #2455: `RealNwApi.send` must report an immediately-known failure by
 * throwing [NwSendFailedException], rather than logging the dead id at debug and returning normally.
 *
 * Before the fix this binding had no failure path at all, so `NwSeam.sendTo`/`broadcast`'s
 * `.onFailure { … removeByConn(connId) }` was unreachable against the real fabric: a frame written onto a
 * connection the remote had already destroyed was silently discarded, and "no send error in the log" was
 * evidence of nothing. This is the half no fake can prove — `NwSeamTest`'s
 * `aSendOntoALinkTheRemoteAlreadyDestroyedEvictsThePeer` proves the seam's REACTION under virtual time,
 * but only against `FakeNwApi`, which is why it could sit green while this binding could not fail.
 *
 * Both cases run with no live `nw_connection` and no socket: an unknown id needs no registry entry at all,
 * and a closed one is produced by [RealNwApi.registerInertConnectionForTest] plus the production
 * [RealNwApi.driveCloseForTest] path — so nothing arms an async GCD callback that could outlive the test.
 */
class NwSendFailurePathTest {

    private companion object {
        const val ROOM_KEY = "send-failure-secret"
        const val SERVICE_TYPE = "_kuilt._tcp"
        val FRAME = byteArrayOf(1, 2, 3, 4)
    }

    @Test
    fun sendToAnUnknownConnectionIdThrows() = runTest {
        val api = RealNwApi(NwPsk.derive(ROOM_KEY, SERVICE_TYPE))

        val failure = assertFailsWith<NwSendFailedException> {
            api.send(NwConnectionId("nw-never-registered"), FRAME)
        }

        assertTrue(
            "nw-never-registered" in (failure.message ?: ""),
            "the failure must name the connection the caller addressed — was '${failure.message}'",
        )
    }

    @Test
    fun sendToAConnectionThisBindingAlreadyClosedThrows() = runTest {
        // The field shape (#2425): the connection existed, then died. The registry entry is gone, so the
        // send has nowhere to go — and before #2455 that returned normally, which is how 182 bytes went
        // onto a destroyed connection with nothing recording a failure and no retry.
        val api = RealNwApi(NwPsk.derive(ROOM_KEY, SERVICE_TYPE))
        val id = api.registerInertConnectionForTest(endpoint = null)
        api.markClosingForTest(id)
        api.driveCloseForTest(id, failed = false)

        // Precondition: this id really is closed, so the assertion below cannot pass for the trivial
        // reason that it was never registered — the closed case is a distinct code path from the unknown one.
        assertTrue(
            api.connectionStates.value[id] is NwConnState.Closed,
            "rig check: the connection must be latched Closed before the send, was ${api.connectionStates.value[id]}",
        )

        assertFailsWith<NwSendFailedException> { api.send(id, FRAME) }
    }

    /**
     * A close ends a send in flight by itself (#4368). Over a real link Network.framework also fails the
     * completion of a send it drops, which hides this half, so here the connection is never started and its
     * completion does not come.
     */
    @Test
    fun aCloseFailsASendWhoseCompletionHasNotCome() = runTest {
        val api = RealNwApi(NwPsk.derive(ROOM_KEY, SERVICE_TYPE))
        val id = api.registerInertConnectionForTest(endpoint = null)
        val sending = api.startSend(id, FRAME)
        val inFlight = api.sendsInFlight()

        api.driveCloseForTest(id, failed = false)

        assertFailsWith<NwSendFailedException> { sending.await() }
        assertEquals(1, inFlight, "rig: the send must have been waiting when the connection closed")
    }

    @Test
    fun anErroredSendCompletionEscalatesToAFailedCloseCarryingTheSendReason() = runTest {
        // The ASYNCHRONOUS half. An errored `nw_connection_send` completion fails the `send` waiting on it, but
        // that caller may have been cancelled, so the error is also escalated into the close path, which is
        // what `NwSeam` already treats as authoritative. Before the fix this was a single `log.debug` and
        // the connection stayed in the registry, so the seam kept writing to a link the transport had
        // already given up on.
        val api = RealNwApi(NwPsk.derive(ROOM_KEY, SERVICE_TYPE))
        val id = api.registerInertConnectionForTest(endpoint = null)

        // POSIX(1) EPIPE(32) — a write to a connection whose peer is gone.
        api.driveSendCompletionErrorForTest(id, domain = 1, code = 32, byteCount = FRAME.size)
        // The escalation cancels; run the `cancelled` handler's close, as `onState` would.
        api.driveCloseForTest(id, failed = true)

        // Two independently-keyed receipts, so removing either half of `onSendCompletionError` reds on its
        // own: `send:32` can only come from the `escalateClose`, and the captured (domain, code) only from
        // the `captureFailure`. `assertAll` so one missing half never hides the other.
        assertAll(
            {
                assertEquals(
                    NwConnState.Closed("send:32"),
                    api.connectionStates.value[id],
                    "the send failure must reach the seam as a close NAMING the send — not as a debug line",
                )
            },
            {
                assertEquals(
                    NwConnectionFailure(id, domain = 1, code = 32),
                    api.lastConnectionFailure.value,
                    "the decoded (domain, code) must be captured, so a capture says WHY the send failed",
                )
            },
        )
    }

    @Test
    fun anErroredSendCompletionOnAGracefullyClosingConnectionDoesNotClobberTheGracefulReason() = runTest {
        // The guard that makes escalation safe to run on every errored completion: our OWN `disconnect`
        // provokes an ECANCELED send completion, and escalating THAT would turn the contractual graceful
        // `reason = null` close into a spurious failed one. `escalateClose` refuses a connection already
        // marked closing (#1479); this pins that the send path inherits the refusal rather than
        // re-deriving it.
        val api = RealNwApi(NwPsk.derive(ROOM_KEY, SERVICE_TYPE))
        val id = api.registerInertConnectionForTest(endpoint = null)
        api.markClosingForTest(id) // as `disconnect` does, before the cancel lands

        api.driveSendCompletionErrorForTest(id, domain = 1, code = 89, byteCount = FRAME.size) // ECANCELED
        api.driveCloseForTest(id, failed = false)

        assertEquals(
            NwConnState.Closed(null),
            api.connectionStates.value[id],
            "a send error racing our own graceful cancel must stay graceful — was ${api.connectionStates.value[id]}",
        )
    }
}
