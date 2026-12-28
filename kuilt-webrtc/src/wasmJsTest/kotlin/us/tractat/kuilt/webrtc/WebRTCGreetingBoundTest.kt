package us.tractat.kuilt.webrtc

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.fabric.HelloAbsentException
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.webrtc.internal.RtcPeerConnectionFacade
import us.tractat.kuilt.webrtc.internal.RtcPeerConnectionFacadeFactory
import kotlin.JsFun
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The greeting has as long as the handshake was given, however it was given. The channel opens at once, and nobody speaks. */
@OptIn(ExperimentalCoroutinesApi::class)
class WebRTCGreetingBoundTest {
    @BeforeTest
    fun fakeTheRelay() = installRelayThatMakesUsHost()

    @AfterTest
    fun restoreTheRelay() = removeRelay()

    @Test
    fun aConfiguredTimeoutIsTheGreetingsToo() = endsAt(90_000) {
        factory(PairedSignalingChannels.pair().first, configuredSeconds = 90).host(Pattern("ann"))
    }

    @Test
    fun theFactorysTimeoutHoldsWhereTheRelayGivesTheRole() = endsAt(4_000) {
        factory(relay(), configuredSeconds = 4).openWithServerRoleResult(Pattern("ann"))
    }

    @Test
    fun aTimeoutForOneCallIsTheGreetingsToo() = endsAt(3_000) {
        factory(relay(), configuredSeconds = 90).openWithServerRoleResult(Pattern("ann"), handshakeTimeoutMs = 3_000)
    }

    private fun relay() = WebSocketSignalingChannel("wss://relay")

    private fun factory(signaling: SignalingChannel, configuredSeconds: Int): WebRTCPeerLinkFactory {
        val facades = object : RtcPeerConnectionFacadeFactory {
            override fun create(iceConfig: IceConfig, hostInitiated: Boolean) = OpensAtOnce()
        }
        return WebRTCPeerLinkFactory(signaling, "room", facadeFactory = facades, handshakeTimeout = configuredSeconds.seconds)
    }

    private fun endsAt(expectedMs: Long, weave: suspend TestScope.() -> Unit): TestResult = runTest {
        val weaving = async { runCatchingCancellable { weave() } }
        runCurrent()
        advanceTimeBy(expectedMs.milliseconds)
        val early = weaving.isCompleted
        runCurrent()
        val late = !weaving.isCompleted
        weaving.cancel()
        assertAll({ assertFalse(early, "it ended early") }, { assertFalse(late, "it had not ended by $expectedMs ms") })
        assertIs<HelloAbsentException>(weaving.await().exceptionOrNull())
    }

    private class OpensAtOnce(rest: RtcPeerConnectionFacade = NeverOpensFacade()) : RtcPeerConnectionFacade by rest {
        override val incomingBytes: Flow<ByteArray> = flow { awaitCancellation() }
        override suspend fun awaitDataChannelOpen() = Unit
    }
}

/** A `WebSocket` that opens by itself and names its one client the host. */
@JsFun(
    """() => {
        const kept = globalThis.WebSocket;
        globalThis.WebSocket = class {
            set onopen(handler) { handler(); }
            set onmessage(handler) { handler({ data: '{"type":"role","host":true}' }); }
            send() {}
            close() {}
        };
        globalThis.__kuiltRemoveRelay = () => { globalThis.WebSocket = kept; delete globalThis.__kuiltRemoveRelay; };
    }""",
)
private external fun installRelayThatMakesUsHost()

@JsFun("() => globalThis.__kuiltRemoveRelay()")
private external fun removeRelay()
