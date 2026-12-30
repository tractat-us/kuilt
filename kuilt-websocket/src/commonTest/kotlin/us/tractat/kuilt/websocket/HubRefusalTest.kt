package us.tractat.kuilt.websocket

import io.ktor.utils.io.InternalAPI
import io.ktor.websocket.CloseReason
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketExtension
import io.ktor.websocket.WebSocketSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: what is tested is that the wait is not on the test's own clock
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.fabric.MeshLimits
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.milliseconds

/**
 * What a [KtorHubLinkLoom]'s failed dial throws: which close codes it reads as a hub's refusal
 * ([hubRefusalOf]), how it reads the code off the link ([settledCode]), and what it does with a
 * failure that names none ([dialFailure]).
 */
class HubRefusalTest {
    /** The codes are wire values, written out here as numbers so a change to the enum cannot move both sides. */
    @Test
    fun theWireCodesAreFixed() {
        // wire vectors: the codes a hub refuses with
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
        // end of wire vectors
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

    /**
     * The hub refuses while Ktor's writer still has the persona's graph in hand, as on a slow uplink. Ktor then ends
     * `incoming` first and settles the code only once the writer gets on. The greeting cuts the link at that end.
     */
    @OptIn(InternalAPI::class) // Ktor's own session, started as its client engines start it
    @Test
    fun aRefusalIsReadThoughTheGreetingCutsTheLink(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val raw = RawSession(coroutineContext.minusKey(Job))
        val session = DefaultWebSocketSession(raw)
        session.start(emptyList())
        val dialling = async {
            runCatchingCancellable {
                session.meshWithHub(byteArrayOf(1), PeerId("a"), StandardTestDispatcher(testScheduler), Random(1), DeliveryPolicy.Reliable, MeshLimits())
            }
        }
        runCurrent()
        raw.incoming.send(Frame.Close(CloseReason(HubCloseCode.PersonaUnproven.code, "")))
        runCurrent()
        val settledEarly = session.closeReason.isCompleted
        backgroundScope.launch { for (written in raw.outgoing) Unit }
        val failure = dialling.await().exceptionOrNull()
        assertAll(
            { assertFalse(settledEarly, "rig: Ktor cannot know the code while its writer is stuck") },
            { assertEquals(HubCloseCode.PersonaUnproven, assertIs<HubLinkRefusedException>(failure).code) },
        )
    }

    /** The caller is on `runTest`'s virtual clock and the session is not, as when an app's test dials a real hub. */
    @Test
    fun aRefusalIsWaitedForOnTheLoomsClock(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val real = Dispatchers.Default
        val session = SessionThatIsOver(coroutineContext.minusKey(Job))
        val settling = CoroutineScope(real).launch {
            delay(200.milliseconds)
            session.closeReason.complete(CloseReason(HubCloseCode.Busy.code, ""))
        }
        val failure = runCatchingCancellable {
            session.meshWithHub(byteArrayOf(1), PeerId("a"), real, Random(1), DeliveryPolicy.Reliable, MeshLimits())
        }.exceptionOrNull()
        settling.join()
        assertEquals(HubCloseCode.Busy, assertIs<HubLinkRefusedException>(failure).code)
    }

    /** It takes no frame any more, and why it ended is settled only later. */
    private class SessionThatIsOver(context: CoroutineContext) : RawSession(context), DefaultWebSocketSession {
        override val closeReason = CompletableDeferred<CloseReason?>()
        override val outgoing = Channel<Frame>().apply { close() }
        override var pingIntervalMillis = 0L
        override var timeoutMillis = 0L

        @InternalAPI
        override fun start(negotiatedExtensions: List<WebSocketExtension<*>>) = Unit
    }

    /** What is under Ktor's own session: a wire whose writes wait until the test reads them. */
    private open class RawSession(context: CoroutineContext) : WebSocketSession {
        override val coroutineContext: CoroutineContext = context + Job()
        override val incoming = Channel<Frame>(Channel.UNLIMITED)
        override val outgoing = Channel<Frame>(Channel.RENDEZVOUS)
        override val extensions: List<WebSocketExtension<*>> = emptyList()
        override var masking = false
        override var maxFrameSize = Long.MAX_VALUE
        override suspend fun flush() = Unit

        @Deprecated("Use cancel() instead.", level = DeprecationLevel.ERROR)
        override fun terminate() = Unit
    }

    private companion object {
        const val TOO_BIG: Short = 1009
    }
}
