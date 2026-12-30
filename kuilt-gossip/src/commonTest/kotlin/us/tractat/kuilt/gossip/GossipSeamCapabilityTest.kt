package us.tractat.kuilt.gossip

import kotlin.test.assertEquals
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.fabric.FeatureSupport
import us.tractat.kuilt.core.fabric.LinkFeatures
import us.tractat.kuilt.core.fabric.Paced
import us.tractat.kuilt.core.fabric.Replaceable
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.testCapability
import us.tractat.kuilt.test.testCapabilityFlow
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Instant

/** The overlay and its view of one peer run on the base's links, so they say what it does. Only the overlay floods, and it does not pace. */
class GossipSeamCapabilityTest {
    /** The base has every feature, as a mesh has. */
    private val base = object : Seam by FakeSeam() {
        override val capability: StateFlow<TransportCapability> = testCapabilityFlow(
            testCapability(availability = FabricAvailability.Unavailable("radio off"), features = LinkFeatures.of { FeatureSupport.Shared }),
        )
    }
    private val gossip = GossipSeam(base = base, random = Random(7L), clock = { Instant.fromEpochMilliseconds(0L) })

    @Test
    fun theOverlayAndItsPeerViewsSayWhatTheBaseSays() {
        val says = gossip.capability.value
        assertAll(
            { assertEquals(base.capability.value.copy(reach = Reach.FLOODED, features = says.features), says) },
            { assertEquals(FeatureSupport.Shared, says.features[Replaceable]) },
            { assertSame(base.capability, PerPeerSeam(base, PeerId("peer"), MutableSharedFlow()).capability) },
        )
    }

    /** A broadcast drops the oldest frames queued for a slow neighbour. So the overlay must not pass on that the links keep it (#4963). */
    @Test
    fun theOverlayDoesNotSayThatItPaces() {
        assertIs<FeatureSupport.None>(gossip.capability.value.features[Paced])
    }
}
