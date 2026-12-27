package us.tractat.kuilt.warp

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.test.FakeSeam
import kotlin.test.Test
import kotlin.test.assertEquals
import us.tractat.kuilt.test.testCapability
import us.tractat.kuilt.test.testCapabilityFlow

/** A view that kept the default would hide a relay from `CompositeLoom`, which must refuse one (#4518). */
class PerPeerSeamRelayTest {
    @Test
    fun aViewSaysWhetherTheSeamUnderItRelays() {
        for (reach in Reach.entries) {
            val base = object : Seam by FakeSeam() {
                override val capability: StateFlow<TransportCapability> = testCapabilityFlow(testCapability(reach = reach))
            }
            assertEquals(reach, PerPeerSeam(base, PeerId("peer"), MutableSharedFlow()).capability.value.reach)
            assertEquals(reach, RawIncomingProxy(base, MutableSharedFlow()).capability.value.reach)
        }
    }
}
