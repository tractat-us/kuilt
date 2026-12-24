package us.tractat.kuilt.test.fabric

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@OptIn(ExperimentalCoroutinesApi::class)
class PartialMeshHarnessTest {

    @Test
    fun bridgedClustersAreTwoCliquesAndTwoBridgeEdges() {
        val shape = MeshShape.bridgedClusters(3)
        assertAll(
            { assertEquals(7, shape.size) },
            { assertEquals(setOf(0 to 1, 0 to 2, 1 to 2, 3 to 4, 3 to 5, 4 to 5, 2 to 6, 3 to 6), shape.edges) },
        )
    }

    @Test
    fun aLinkHasNoDirection() {
        val shape = MeshShape(3, setOf(0 to 1, 1 to 0, 2 to 1))
        assertAll(
            { assertEquals(setOf(0 to 1, 1 to 2), shape.edges, "both orders name one link, held smaller first") },
            { assertEquals(setOf(0 to 1), shape.without(2, 1).edges, "either order removes it") },
            { assertFailsWith<IllegalArgumentException> { shape.without(0, 2) } },
        )
    }

    @Test
    fun linkRefusesAnExistingOrImpossibleLink() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val mesh = backgroundScope.inMemoryGossipMeshOf(MeshShape.line(3))
        runCurrent()
        assertFailsWith<IllegalArgumentException>("already linked") { mesh.link(1, 0) }
        assertFailsWith<IllegalArgumentException>("to itself") { mesh.link(1, 1) }
        assertFailsWith<IllegalArgumentException>("off the mesh") { mesh.link(0, 3) }
    }

    @Test
    fun eachDeviceSeesOnlyItsOwnLinksUntilANewOneForms() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val mesh = backgroundScope.inMemoryGossipMeshOf(MeshShape.line(4).without(2, 1))
        runCurrent()
        assertEquals(ids(0, 1), mesh.seams[1].peers.value, "the split keeps device 2 off device 1's roster")

        mesh.link(1, 2)
        runCurrent()
        assertAll(
            { assertEquals(ids(0, 1, 2), mesh.seams[1].peers.value) },
            { assertEquals(ids(1, 2, 3), mesh.seams[2].peers.value) },
            { assertEquals(ids(2, 3), mesh.seams[3].peers.value, "a new link elsewhere does not reach the end") },
        )
    }

    @Test
    fun aBroadcastCrossesEveryHopOfALine() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val mesh = backgroundScope.inMemoryGossipMeshOf(MeshShape.line(4))
        runCurrent()
        val received = mutableListOf<Pair<PeerId?, String>>()
        backgroundScope.launch { mesh.seams[3].incoming.collect { received += it.sender to it.decodeToString() } }
        runCurrent()

        mesh.seams[0].broadcast("hello".encodeToByteArray())
        runCurrent()

        assertEquals(listOf<Pair<PeerId?, String>>(PeerId("device-0") to "hello"), received, "the far end gets it once, stamped with its origin")
    }

    private fun ids(vararg indices: Int): Set<PeerId> = indices.map { PeerId("device-$it") }.toSet()
}
