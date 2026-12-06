package us.tractat.kuilt.websocket

import io.ktor.websocket.CloseReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * What a [KtorHubLinkLoom]'s failed dial throws: which close codes it reads as a hub's refusal
 * ([hubRefusalOf]), how it reads the code off the link ([settledCode]), and what it does with a
 * failure that names none ([dialFailure]).
 */
class HubRefusalTest {
    /** The codes are wire values, written out here as numbers so a change to the enum cannot move both sides. */
    @Test
    fun theWireCodesAreFixed() {
        assertEquals(
            mapOf<HubCloseCode, Short>(
                HubCloseCode.GraphMalformed to 4400,
                HubCloseCode.PersonaUnproven to 4403,
                HubCloseCode.GraphTimeout to 4408,
                HubCloseCode.GraphTooLarge to 4413,
                HubCloseCode.Busy to 4503,
            ),
            HubCloseCode.entries.associateWith { it.code },
        )
    }

    /** On a dial that sent a persona's graph, every hub code is its own refusal. */
    @Test
    fun everyHubCodeIsItsOwnRefusalOnAPersonaDial() {
        val codes = listOf<Short>(4400, 4403, 4408, 4413, 4503)
        assertAll(
            *codes.map { code -> { assertEquals(code, hubRefusalOf(code, sentGraph = true)?.code, "$code on a persona dial") } }.toTypedArray(),
        )
    }

    /**
     * A hub sends its codes only to a dial that claimed a persona, so on a dial as the device no code
     * is a refusal: a 4403 there is someone else's, and reading it as the hub's would invent a reason.
     */
    @Test
    fun noHubCodeIsARefusalOnADeviceDial() {
        val codes = listOf<Short>(4400, 4403, 4408, 4413, 4503, TOO_BIG)
        assertAll(
            *codes.map { code -> { assertNull(hubRefusalOf(code, sentGraph = false), "$code on a device dial") } }.toTypedArray(),
        )
    }

    /** Ktor's 1009, a frame past the session's limit, is the graph frame refused for its size. */
    @Test
    fun tooBigIsTheGraphOnAPersonaDial() {
        assertEquals(HubCloseCode.GraphTooLarge, hubRefusalOf(TOO_BIG, sentGraph = true))
    }

    /** A normal close, an internal error, an unassigned application code, and no close frame at all name no refusal. */
    @Test
    fun anyOtherCloseIsNoRefusal() {
        val others = listOf<Short?>(1000, 1001, 1011, 4000, 4401, 4999, null)
        val rows = others.flatMap { code -> listOf(true, false).map { graph -> code to graph } }
        assertAll(*rows.map { (code, graph) -> { assertNull(hubRefusalOf(code, graph), "$code, graph sent: $graph") } }.toTypedArray())
    }

    /**
     * OkHttp fails a session's `closeReason` when its socket fails, with the socket's own exception.
     * Reading the code must answer "none" then, not throw that exception in place of the dial's
     * failure. A reason settled normally is read, and one never settled is none, after the bound.
     */
    @Test
    fun aCloseReasonTheEngineFailedNamesNoCode(): TestResult = runTest {
        val failed = CompletableDeferred<CloseReason?>().apply { completeExceptionally(IOException("the socket failed")) }
        val settled = CompletableDeferred<CloseReason?>(CloseReason(4403, "persona not proven for this key"))
        val never = CompletableDeferred<CloseReason?>()
        val codes = listOf(failed.settledCode(), settled.settledCode(), never.settledCode())
        assertAll(
            { assertNull(codes[0], "a failed reason names no code") },
            { assertEquals<Short?>(4403, codes[1], "a settled reason is read") },
            { assertNull(codes[2], "an unsettled one is none") },
        )
    }

    /**
     * A `CancellationException` reaching the dial's catch while the caller is still active was minted
     * by a callee (OkHttp closes a session's outgoing channel with one). Rethrown as it is, it would
     * cancel the caller rather than fail it, so it leaves as an [IOException] whose cause it is.
     */
    @Test
    fun aCalleeMintedCancellationLeavesAsAnIOException() {
        val minted = CancellationException("the session's outgoing channel closed")
        val wrapped = dialFailure(minted, code = null, sentGraph = true)
        assertAll(
            { assertIs<IOException>(wrapped, "got $wrapped") },
            { assertSame(minted, wrapped.cause, "the minted cancellation is its cause") },
        )
    }

    /** The hub's own refusal wins over whatever the dial failed with, and any other failure is thrown as it is. */
    @Test
    fun aRefusalIsReadFirstAndAnyOtherFailureIsKept() {
        val minted = CancellationException("minted")
        val other = IllegalStateException("the handshake ran out of frames")
        assertAll(
            { assertEquals(HubCloseCode.Busy, assertIs<HubLinkRefusedException>(dialFailure(minted, 4503, sentGraph = true)).code) },
            { assertSame(other, dialFailure(other, code = null, sentGraph = true)) },
            { assertSame(other, dialFailure(other, code = 4403, sentGraph = false), "a device dial reads no refusal") },
        )
    }

    private companion object {
        const val TOO_BIG: Short = 1009
    }
}
