package us.tractat.kuilt.core.composite

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.test.FakeSeam
import kotlin.test.Test
import kotlin.test.assertNotNull
import us.tractat.kuilt.test.testCapability

/**
 * A composite must learn a peer whose hello is the ply's very first inbound frame. That one may come before the ply is
 * registered, or before it has listed the peer, and is then ignored. The composite's own hello brings the answer.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CompositeAttachAnnounceOrderingTest {
    @Test
    fun learnsAPeerWhoseHelloIsThePlysFirstInboundFrame() = runTest {
        val target = PeerId("target-composite")
        val transport = PeerId("transport")
        val ply = FakeSeam(selfId = PeerId("ply-self"), initialPeers = setOf(PeerId("ply-self"), transport))
        // Its first hello is there before the composite collects `incoming`, and the answer to ours comes at once.
        ply.greet(transport, target)

        val loom = CompositeLoom(
            listOf(PlyId("ply") to FixedSeamLoom(AnsweringSeam(ply, mapOf(transport to target)))),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val host = loom.host(Pattern("host"))

        val learned = withTimeoutOrNull(2_000) { host.peers.first { target in it } }
        assertNotNull(learned, "composite must learn a peer whose hello is the ply's first inbound frame")
        host.close(CloseReason.Normal)
    }

    /** A [Loom] that hands back one prebuilt [Seam] (its inbound buffer may be preloaded). */
    private class FixedSeamLoom(private val seam: Seam) : Loom {
        override suspend fun weave(rendezvous: Rendezvous): Seam = seam
        override fun capability(): TransportCapability =
            testCapability(roles = emptySet(), availability = FabricAvailability.Available)
    }
}
