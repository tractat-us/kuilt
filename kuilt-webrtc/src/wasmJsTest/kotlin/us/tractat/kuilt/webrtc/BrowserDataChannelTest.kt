package us.tractat.kuilt.webrtc

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: a real RTCPeerConnection in the test's browser, which runs on real time
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import us.tractat.kuilt.conformance.CancelledCallerFixture
import us.tractat.kuilt.conformance.ConnectionSendConformanceSuite
import us.tractat.kuilt.conformance.StalledLinkFixture
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.webrtc.internal.BrowserRtcFacadeFactory
import us.tractat.kuilt.webrtc.internal.DataChannelConnection
import us.tractat.kuilt.webrtc.internal.HandshakeRunner
import us.tractat.kuilt.webrtc.internal.RtcPeerConnectionFacade
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Two peer connections in one page, each a real one. Everything else here runs over a fake. */
class BrowserDataChannelTest {
    @Test
    fun twoRealPeerConnectionsMeetAndPart(): TestResult = onRealTime {
        val (annsSignals, bobsSignals) = PairedSignalingChannels.pair()
        val (ann, bob) = listOf(
            async { factory(annsSignals).weave(HOST_AS_ANN) },
            async { factory(bobsSignals).weave(Rendezvous.Existing(TAG, selfId = PeerId("bob"))) },
        ).awaitAll()
        val budget = assertNotNull(ann.maxPayloadBytes)
        val both = setOf(PeerId("ann"), PeerId("bob"))
        // More small frames than one window holds, and one as large as the link allows, which is many messages of this browser.
        val frames = List(5_000) { byteArrayOf((it shr 8).toByte(), it.toByte()) } + ByteArray(budget) { it.toByte() }
        val arriving = async { bob.incoming.take(frames.size).toList() }
        frames.forEach { ann.broadcast(it) }
        val got = arriving.await()
        ann.capability.first { it.availability == FabricAvailability.Available }
        assertAll(
            { assertEquals(listOf(both, both), listOf(ann.peers.value, bob.peers.value)) },
            { assertTrue(frames.indices.all { frames[it].contentEquals(got[it].toByteArray()) }, "each frame once, in order") },
        )
        ann.close()
        assertIs<SeamState.Torn>(bob.state.first { it is SeamState.Torn })
    }

    private fun factory(signals: SignalingChannel) = WebRTCPeerLinkFactory(signals, "room", IceConfig.NoServers)
}

/** A real data channel that this end closed. */
class ClosedDataChannelSendConformanceTest : ConnectionSendConformanceSuite() {
    override suspend fun deadLink(): Connection = realTime {
        val (near, far) = openPair()
        DataChannelConnection(near).also {
            near.close()
            far.close()
        }
    }

    override fun cancelledCaller(): CancelledCallerFixture = CancelledCallerFixture.Observes

    override suspend fun stalledLink(): StalledLinkFixture = unreadDataChannel()
}

/** A real data channel whose far end closed. */
class DataChannelClosedByTheFarEndSendConformanceTest : ConnectionSendConformanceSuite() {
    override suspend fun deadLink(): Connection = realTime {
        val (near, far) = openPair()
        far.close()
        near.incomingBytes.toList()
        DataChannelConnection(near)
    }

    override fun cancelledCaller(): CancelledCallerFixture = CancelledCallerFixture.Observes

    override suspend fun stalledLink(): StalledLinkFixture = unreadDataChannel()
}

private val TAG = object : Tag {
    override val sessionName = "bob"
    override val peerKey = "room"
}

/** Nobody collects what the far end of it gets. */
private suspend fun unreadDataChannel(): StalledLinkFixture = realTime {
    StalledLinkFixture.NeverWaits(DataChannelConnection(openPair().first), "the browser takes each message at once, into a buffer of its own")
}

/** Two real peer connections whose data channel is open. */
private suspend fun CoroutineScope.openPair(): Pair<RtcPeerConnectionFacade, RtcPeerConnectionFacade> {
    val (nearSignals, farSignals) = PairedSignalingChannels.pair()
    val near = BrowserRtcFacadeFactory().create(IceConfig.NoServers, hostInitiated = true)
    val far = BrowserRtcFacadeFactory().create(IceConfig.NoServers, hostInitiated = false)
    listOf(
        async { HandshakeRunner.runHost(near, nearSignals.open("room")) },
        async { HandshakeRunner.runJoiner(far, farSignals.open("room")) },
    ).awaitAll()
    return near to far
}

/** The browser keeps real time, and the greeting's limit must too. */
private suspend fun <T> realTime(body: suspend CoroutineScope.() -> T): T = withContext(Dispatchers.Default) { coroutineScope(body) }

private fun onRealTime(body: suspend CoroutineScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) { realTime(body) }
