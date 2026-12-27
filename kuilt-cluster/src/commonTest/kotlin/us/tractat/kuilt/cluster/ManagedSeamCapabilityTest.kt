@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.cluster

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import us.tractat.kuilt.test.testCapability

/** [ManagedSeam] says what the link in use says, and that it cannot tell while it has none. */
class ManagedSeamCapabilityTest {

    @Test
    fun itFollowsTheSeamInUseAndNoOther() = runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val managed = ManagedSeam(scope = backgroundScope, selfId = PeerId("client"))
        assertIs<FabricAvailability.Unknown>(managed.capability.value.availability, "there is no link yet")

        val first = Watching(UP)
        managed.swap(first)
        assertEquals(UP, managed.capability.value)
        first.capability.value = DOWN
        assertEquals(DOWN, managed.capability.value)

        managed.swap(Watching(UP))
        first.capability.value = testCapability(emptySet(), FabricAvailability.Unavailable("the old link"))
        assertEquals(UP, managed.capability.value, "the link before it is not heard")

        managed.close()
        assertIs<FabricAvailability.Unknown>(managed.capability.value.availability, "after the close")
    }

    private class Watching(
        initial: TransportCapability,
        override val capability: MutableStateFlow<TransportCapability> = MutableStateFlow(initial),
    ) : Seam by FakeSeam()

    private companion object {
        val UP = testCapability(emptySet(), FabricAvailability.Available)
        val DOWN = testCapability(emptySet(), FabricAvailability.Unavailable("radio off"))
    }
}
