package us.tractat.kuilt.test.fabric

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.composite.CompositeLoom
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A composite over a ply that relays, on a line of three devices, as it is before the numbering in
 * `docs/architecture/composite-order.md` (#4518). That design changes the second half: the far device hears nothing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CompositeOverRelayTest {
    @Test
    fun aDeviceTwoHopsAwayIsNotListedAndHearsBroadcastsAllTheSame() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val mesh = backgroundScope.inMemoryGossipMeshOf(MeshShape.line(3))
        runCurrent()
        val (near, middle, far) = mesh.seams.map { CompositeLoom(listOf(PlyId("mesh") to given(it)), dispatcher).host(Pattern("room")) }
        val heardFarAway = mutableListOf<Pair<Any?, Int>>()
        backgroundScope.launch { far.incoming.collect { heardFarAway += it.sender to it.toByteArray().single().toInt() } }
        runCurrent()

        near.broadcast(byteArrayOf(7))
        runCurrent()

        assertAll(
            { assertEquals(setOf(near.selfId, middle.selfId), near.peers.value) },
            { assertEquals(setOf(far.selfId, middle.selfId), far.peers.value) },
            { assertEquals(listOf<Pair<Any?, Int>>(near.selfId to 7), heardFarAway, "from a peer that it does not list") },
        )
        assertFailsWith<PeerNotConnected> { near.sendTo(far.selfId, byteArrayOf(8)) }
        listOf(near, middle, far).forEach { it.close() }
    }

    /** A loom that gives out a seam made earlier. */
    private fun given(seam: Seam): Loom = object : Loom {
        override suspend fun weave(rendezvous: Rendezvous): Seam = seam
    }
}
