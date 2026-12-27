package us.tractat.kuilt.scale

import kotlinx.coroutines.flow.StateFlow
import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.test.FakeSeam
import kotlin.test.Test
import kotlin.test.assertEquals
import us.tractat.kuilt.test.testCapability
import us.tractat.kuilt.test.testCapabilityFlow

class MeteredSeamRelayTest {
    @Test
    fun aMeteredSeamSaysWhetherTheSeamUnderItRelays() {
        for (reach in Reach.entries) {
            val base = object : Seam by FakeSeam() {
                override val capability: StateFlow<TransportCapability> = testCapabilityFlow(testCapability(reach = reach))
            }
            assertEquals(reach, MeteredSeam(base).capability.value.reach)
        }
    }
}
