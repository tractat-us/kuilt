package us.tractat.kuilt.test

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.Seam
import kotlin.test.Test
import kotlin.test.assertEquals
import us.tractat.kuilt.core.TransportCapability

class DecoratorRelayTest {
    @Test
    fun aDecoratorSaysWhetherTheSeamUnderItRelays() = runTest {
        for (reach in Reach.entries) {
            val base = object : Seam by FakeSeam() {
                override val capability: StateFlow<TransportCapability> = testCapabilityFlow(testCapability(reach = reach))
            }
            assertEquals(reach, FaultySeam(base, backgroundScope).capability.value.reach)
            assertEquals(reach, FlakyLifecycleSeam(base, backgroundScope).capability.value.reach)
        }
    }
}
