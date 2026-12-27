package us.tractat.kuilt.gossip

import kotlin.test.assertEquals
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.testCapability
import us.tractat.kuilt.test.testCapabilityFlow
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertSame
import kotlin.time.Instant

/** The overlay and its view of one peer run on the base's links, so they say what it does. Only the overlay floods. */
class GossipSeamCapabilityTest {
    @Test
    fun theOverlayAndItsPeerViewsSayWhatTheBaseSays() {
        val base = object : Seam by FakeSeam() {
            override val capability: StateFlow<TransportCapability> =
                testCapabilityFlow(testCapability(availability = FabricAvailability.Unavailable("radio off")))
        }
        val gossip = GossipSeam(base = base, random = Random(7L), clock = { Instant.fromEpochMilliseconds(0L) })
        assertEquals(base.capability.value.copy(reach = Reach.FLOODED), gossip.capability.value)
        assertSame(base.capability, PerPeerSeam(base, PeerId("peer"), MutableSharedFlow()).capability)
    }
}
