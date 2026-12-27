@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.cluster

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import us.tractat.kuilt.test.testCapability
import us.tractat.kuilt.test.testCapabilityFlow

/** [ManagedSeam] drops a frame it has no link for, and otherwise hands it straight on: the link in use answers a flush. */
class ManagedSeamFlushTest {

    @Test
    fun aFlushIsAnsweredByTheSeamInUse() = runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val managed = ManagedSeam(scope = backgroundScope, selfId = PeerId("client"))
        assertIs<FlushOutcome.Failed>(managed.flush(Duration.INFINITE), "there is no link yet")

        managed.swap(InMemoryLoom().host(Pattern("cluster")))
        assertEquals(FlushOutcome.Drained, managed.flush(Duration.INFINITE))

        managed.close()
        assertIs<FlushOutcome.Failed>(managed.flush(Duration.INFINITE), "after the close")
    }

    @Test
    fun whetherItRelaysIsAnsweredByTheSeamInUse() = runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val managed = ManagedSeam(scope = backgroundScope, selfId = PeerId("client"))
        assertEquals(Reach.DIRECT, managed.capability.value.reach, "there is no link yet")
        managed.swap(Relay(InMemoryLoom().host(Pattern("cluster"))))
        assertEquals(Reach.FLOODED, managed.capability.value.reach)
        managed.close()
    }

    private class Relay(inner: Seam) : Seam by inner {
        override val capability: StateFlow<TransportCapability> = testCapabilityFlow(testCapability(reach = Reach.FLOODED))
    }
}
