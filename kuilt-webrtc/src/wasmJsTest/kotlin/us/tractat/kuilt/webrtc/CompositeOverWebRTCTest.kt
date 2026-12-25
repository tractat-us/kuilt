package us.tractat.kuilt.webrtc

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.core.composite.CompositeLoom
import us.tractat.kuilt.webrtc.internal.RtcPeerConnectionFacade
import us.tractat.kuilt.webrtc.internal.RtcPeerConnectionFacadeFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

class CompositeOverWebRTCTest {
    /**
     * What a room's joiner does: it waits for `Woven`, and then says its first hello to whoever is there. A composite
     * may send that by `sendTo`, to the peers that its ply lists, so by then the ply has to list the real one.
     *
     * The host's id takes a second to cross. The second broadcast is made once the peers have met, and shows a lost
     * hello as a wrong first frame.
     */
    @Test
    fun aBroadcastMadeAsSoonAsTheCompositeIsWovenIsHeard() = runTest {
        val (hostFacades, joinerFacades) = PairedFacadeFactory.pair()
        val (hostSignals, joinerSignals) = PairedSignalingChannels.pair()
        fun over(facades: RtcPeerConnectionFacadeFactory, signals: SignalingChannel): Loom = CompositeLoom(
            listOf(PlyId("webrtc") to WebRTCPeerLinkFactory(signals, "room", IceConfig.NoServers, facades)),
            dispatcher = StandardTestDispatcher(testScheduler),
        )
        val hosting = async { over(SlowToSay(hostFacades), hostSignals).host(Pattern("host")) }
        val joiner = over(joinerFacades, joinerSignals).join(
            object : Tag {
                override val sessionName = "joiner"
                override val peerKey = "room"
            },
        )
        joiner.state.first { it is SeamState.Woven }
        joiner.broadcast("hello".encodeToByteArray())
        val host = hosting.await()
        joiner.peers.first { host.selfId in it }
        joiner.broadcast("again".encodeToByteArray())
        assertEquals("hello", host.incoming.first().toByteArray().decodeToString())
        joiner.close()
        host.close()
    }
}

/** Every frame takes a second to leave. */
private class SlowToSay(private val facades: RtcPeerConnectionFacadeFactory) : RtcPeerConnectionFacadeFactory {
    override fun create(iceConfig: IceConfig, hostInitiated: Boolean): RtcPeerConnectionFacade {
        val facade = facades.create(iceConfig, hostInitiated)
        return object : RtcPeerConnectionFacade by facade {
            override suspend fun sendBytes(bytes: ByteArray) {
                delay(1.seconds)
                facade.sendBytes(bytes)
            }
        }
    }
}
