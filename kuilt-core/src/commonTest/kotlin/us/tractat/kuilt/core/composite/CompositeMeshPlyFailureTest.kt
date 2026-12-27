package us.tractat.kuilt.core.composite

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.HoldableConnection
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.testCapability
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/** A composite goes on to its next ply only when one throws, so a mesh has to throw for a frame it lost (#4519). */
@OptIn(ExperimentalCoroutinesApi::class)
class CompositeMeshPlyFailureTest {
    @Test
    fun aFrameLostOnAStalledMeshGoesOnTheNextPlyOnce(): TestResult = lostOnTheFirstPly { it.hold() }

    @Test
    fun aFrameLostOnADeadMeshGoesOnTheNextPlyOnce(): TestResult = lostOnTheFirstPly {
        it.hold()
        testScope.launch { it.abort() }
    }

    private class Scope(val testScope: TestScope)

    private fun lostOnTheFirstPly(lose: Scope.(HoldableConnection) -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (hostA, joinerA) = connectionPair()
        val (hostB, joinerB) = connectionPair()
        val first = HoldableConnection(hostA)
        fun seams(id: String, a: Connection, b: Connection) = async {
            val plies = listOf("a" to a, "b" to b).map { (ply, link) ->
                async { PlyId(ply) to given(peerMesh(LinkMemory(PeerId("$id-$ply")), listOf(link), dispatcher, Random(id.hashCode()))) }
            }
            CompositeLoom(plies.map { it.await() }, dispatcher = dispatcher).host(Pattern(id))
        }
        val hosting = seams("host", first, hostB)
        val joining = seams("joiner", joinerA, joinerB)
        val host = hosting.await()
        val joiner = joining.await()
        val heard = mutableListOf<Int>()
        backgroundScope.launch { joiner.incoming.collect { heard += it.toByteArray().single().toInt() } }
        runCurrent()

        Scope(this).lose(first)
        val sending = launch { host.sendTo(joiner.selfId, byteArrayOf(1)) }
        sending.join()
        first.releaseAll()
        runCurrent()

        assertAll(
            { assertEquals(listOf(1), heard) },
            { assertEquals(setOf(host.selfId, joiner.selfId), host.peers.value, "still here, on the second ply") },
        )
        host.close()
        joiner.close()
    }

    /** A loom that gives out a seam made earlier. */
    private fun given(seam: Seam): Loom = object : Loom {
        override fun capability(): TransportCapability = testCapability()

        override suspend fun weave(rendezvous: Rendezvous): Seam = seam
    }
}
