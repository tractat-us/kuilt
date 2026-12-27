package us.tractat.kuilt.webrtc

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.webrtc.internal.RtcPeerConnectionFacade
import us.tractat.kuilt.webrtc.internal.RtcPeerConnectionFacadeFactory
import kotlin.JsFun
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The relay lets two peers into a room, so a dial that fails must give its place back: the next one needs it. */
@OptIn(ExperimentalCoroutinesApi::class)
class FailedDialTest {
    @BeforeTest
    fun fakeTheSockets() = installFakeWebSocket()

    @AfterTest
    fun restoreTheSockets() = restoreWebSocket()

    /** The caller's limit is shorter than the handshake's, and is the caller's own. */
    @Test
    fun aCallersOwnTimeoutStaysACancellation() = runTest {
        val dial = Dial(NeverOpensFacade())
        assertFailsWith<TimeoutCancellationException> { withTimeout(1.seconds) { dial.weave() } }
        dial.assertNothingLeftOpen()
    }

    @Test
    fun aDialThatNobodyAnswersLeavesNothingOpen() = runTest {
        val dial = Dial(NeverOpensFacade())
        assertFailsWith<WebRTCUnreachableException> { dial.weave() }
        dial.assertNothingLeftOpen()
    }

    @Test
    fun anOfferThatFailsLeavesNothingOpen() = runTest {
        val facade = NeverOpensFacade()
        val dial = Dial(facade, object : RtcPeerConnectionFacade by facade {
            override suspend fun createOffer(): String = throw IllegalStateException("no offer")
        })
        assertEquals("no offer", runCatchingCancellable { dial.weave() }.exceptionOrNull()?.message)
        dial.assertNothingLeftOpen()
    }

    @Test
    fun aPeerConnectionThatCannotBeMadeLeavesNoSignalingOpen() = runTest {
        val dial = Dial(NeverOpensFacade(), facade = null)
        assertEquals("no peer connection", runCatchingCancellable { dial.weave() }.exceptionOrNull()?.message)
        assertEquals(1, dial.signalingClosed)
    }

    @Test
    fun aRelayDialThatIsCancelledClosesItsSocket() = runTest {
        val dialling = launch { WebSocketSignalingChannel("wss://relay").open("room") }
        runCurrent()
        val before = openSockets()
        dialling.cancelAndJoin()
        assertEquals(listOf(1, 0), listOf(before, openSockets()))
    }

    @Test
    fun aRelayThatNamesNoRoleGivesItsSocketBack() = runTest {
        val wrong = role { say(SignalingMessageCodec.encode(SignalingMessage.Offer(sdp = "too soon"))) }
        val gone = role { hangUp() }
        val cancelled = role { }
        assertAll(
            { assertEquals(Ended(byItself = true, socketsLeft = 0), wrong, "a first frame that is no role") },
            { assertEquals(Ended(byItself = true, socketsLeft = 0), gone, "a relay that hangs up") },
            { assertEquals(Ended(byItself = false, socketsLeft = 0), cancelled, "a caller that stops waiting") },
        )
    }

    private data class Ended(val byItself: Boolean, val socketsLeft: Int)

    /** How an `openWithRole` ends that gets no role: by [act], or by its caller. */
    private suspend fun TestScope.role(act: () -> Unit): Ended {
        val waiting = async { runCatchingCancellable { WebSocketSignalingChannel("wss://relay").openWithRole("room") } }
        runCurrent()
        accept()
        runCurrent()
        check(openSockets() == 1 && waiting.isActive) { "rig: it waits for its role" }
        act()
        runCurrent()
        val byItself = waiting.isCompleted
        waiting.cancelAndJoin()
        return Ended(byItself, openSockets())
    }

    /** A host's weave over a relay session that says whether it was closed. [facade] null is a factory that throws. */
    private class Dial(private val connection: NeverOpensFacade, private val facade: RtcPeerConnectionFacade? = connection) {
        var signalingClosed: Int = 0
            private set

        private val signaling = object : SignalingChannel {
            override suspend fun open(room: String): SignalingSession {
                val session = PairedSignalingChannels.pair().first.open(room)
                return object : SignalingSession by session {
                    // A close that suspends: a cancelled caller must still get through it.
                    override suspend fun close() {
                        yield()
                        session.close()
                        signalingClosed++
                    }
                }
            }
        }
        private val facades = object : RtcPeerConnectionFacadeFactory {
            override fun create(iceConfig: IceConfig, hostInitiated: Boolean) =
                facade ?: throw IllegalStateException("no peer connection")
        }

        suspend fun weave(): Seam = WebRTCPeerLinkFactory(signaling, "room", facadeFactory = facades).host(Pattern("ann"))

        fun assertNothingLeftOpen() = assertAll(
            { assertEquals(1, signalingClosed, "the signaling session is closed once") },
            { assertTrue(connection.closed, "the peer connection is closed") },
        )
    }
}

@JsFun(
    """() => {
        const kept = globalThis.WebSocket;
        const sockets = [];
        globalThis.WebSocket = class { constructor() { this.open = true; sockets.push(this); } send() {} close() { this.open = false; } };
        globalThis.__kuiltFakeSockets = { kept, sockets };
    }""",
)
private external fun installFakeWebSocket()

@JsFun("() => { globalThis.WebSocket = globalThis.__kuiltFakeSockets.kept; delete globalThis.__kuiltFakeSockets; }")
private external fun restoreWebSocket()

@JsFun("() => globalThis.__kuiltFakeSockets.sockets.filter(s => s.open).length")
private external fun openSockets(): Int

@JsFun("() => globalThis.__kuiltFakeSockets.sockets.at(-1).onopen()")
private external fun accept()

@JsFun("(text) => globalThis.__kuiltFakeSockets.sockets.at(-1).onmessage({ data: text })")
private external fun say(text: String)

@JsFun("() => globalThis.__kuiltFakeSockets.sockets.at(-1).onclose()")
private external fun hangUp()
