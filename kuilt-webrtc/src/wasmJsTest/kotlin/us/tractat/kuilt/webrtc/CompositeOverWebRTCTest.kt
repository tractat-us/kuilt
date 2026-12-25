package us.tractat.kuilt.webrtc

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.core.composite.CompositeLoom
import kotlin.test.Test
import kotlin.test.assertContentEquals

class CompositeOverWebRTCTest {
    /**
     * What a room's joiner does: it waits for `Woven`, and then says its first hello to whoever is there. A composite
     * may send that by `sendTo`, to the peers that its ply lists, so by then the ply has to list the real one.
     */
    @Test
    fun aBroadcastMadeAsSoonAsTheCompositeIsWovenIsHeard() = runTest {
        val (hostFacades, joinerFacades) = PairedFacadeFactory.pair()
        val (hostSignals, joinerSignals) = PairedSignalingChannels.pair()
        fun over(facades: PairedFacadeFactory, signals: SignalingChannel): Loom = CompositeLoom(
            listOf(PlyId("webrtc") to WebRTCPeerLinkFactory(signals, "room", IceConfig.NoServers, facades)),
            dispatcher = StandardTestDispatcher(testScheduler),
        )
        val hosting = async { over(hostFacades, hostSignals).host(Pattern("host")) }
        val joiner = over(joinerFacades, joinerSignals).join(
            object : Tag {
                override val sessionName = "joiner"
                override val peerKey = "room"
            },
        )
        val host = hosting.await()
        joiner.state.first { it is SeamState.Woven }
        joiner.broadcast("hello".encodeToByteArray())
        assertContentEquals("hello".encodeToByteArray(), host.incoming.first().toByteArray())
        joiner.close()
        host.close()
    }
}
