package us.tractat.kuilt.test.fabric

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.composite.CompositeLoom
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.testCapability
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** A `GossipSeam` as a ply is refused: a composite sends by `sendTo`, and a device two hops away would hear nothing (#4518). */
@OptIn(ExperimentalCoroutinesApi::class)
class CompositeOverRelayTest {
    @Test
    fun aGossipSeamIsRefusedAsAPly() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val mesh = backgroundScope.inMemoryGossipMeshOf(MeshShape.line(3))
        runCurrent()
        val loom = CompositeLoom(listOf(PlyId("mesh") to given(mesh.seams.first())), StandardTestDispatcher(testScheduler))
        assertFailsWith<IllegalArgumentException> { loom.host(Pattern("room")) }
    }

    /** A loom that gives out a seam made earlier. */
    private fun given(seam: Seam): Loom = object : Loom {
        override fun capability(): TransportCapability = testCapability()

        override suspend fun weave(rendezvous: Rendezvous): Seam = seam
    }
}
