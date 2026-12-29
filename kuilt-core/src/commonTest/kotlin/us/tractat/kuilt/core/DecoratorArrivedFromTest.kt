@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.composite.CompositeLoom
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.SteppedConnection
import us.tractat.kuilt.test.fabric.steppedConnectionPair
import us.tractat.kuilt.test.testCapability
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val KIB = 1024

/**
 * A seam over other seams passes on what they count of a peer, under its own id for it (#3620). The views of one seam are held to that by
 * `SingleSeamConformanceSuite`.
 */
class DecoratorArrivedFromTest {
    private val phone = PeerId("phone")
    private val server = PeerId("server")

    @Test
    fun aCompositeCountsEveryPlyAndGoesOnWhenOneIsGone() = test {
        val (hostA, joinerA) = steppedConnectionPair(256 * KIB)
        val (hostB, joinerB) = steppedConnectionPair(256 * KIB)
        val hosting = async { composite("host", hostA, hostB) }
        val joining = async { composite("joiner", joinerA, joinerB) }
        val host = hosting.await()
        val joiner = joining.await()
        backgroundScope.launch { host.incoming.collect { } }
        runCurrent()
        val counts = mutableListOf(host.arrivedFrom(joiner.selfId))
        joiner.sendTo(host.selfId, ByteArray(100 * KIB))
        runCurrent()
        counts += host.arrivedFrom(joiner.selfId)
        joinerA.abort()
        runCurrent()
        counts += host.arrivedFrom(joiner.selfId)
        joiner.sendTo(host.selfId, ByteArray(100 * KIB))
        runCurrent()
        counts += host.arrivedFrom(joiner.selfId)
        val numbers = counts.map { checkNotNull(it) { "it can tell all along: $counts" } }
        assertAll(
            { assertEquals(setOf(host.selfId, joiner.selfId), host.peers.value, "rig: still here, on the second ply") },
            { assertTrue(numbers[1] >= numbers[0] + 100 * KIB, "the frame on the first ply counts: $numbers") },
            { assertTrue(numbers[2] >= numbers[1], "a ply that goes takes nothing with it: $numbers") },
            { assertTrue(numbers[3] >= numbers[2] + 100 * KIB, "the frame on the second ply counts: $numbers") },
            { assertEquals(null, host.arrivedFrom(PeerId("joiner-a")), "a ply's own id is no peer here") },
            { assertEquals(null, host.arrivedFrom(host.selfId)) },
        )
        host.close()
        joiner.close()
    }

    @Test
    fun aTieredSeamCountsBothTiers() = test {
        val near = FakeSeam(server, setOf(server, phone))
        val far = FakeSeam(server, setOf(server, phone))
        val tiered = tieredSeam(near, far, backgroundScope)
        runCurrent()
        val counts = mutableListOf(tiered.arrivedFrom(phone))
        near.setArrived(phone, 10)
        counts += tiered.arrivedFrom(phone)
        far.setArrived(phone, 5)
        counts += tiered.arrivedFrom(phone)
        near.setArrived(phone, null)
        counts += tiered.arrivedFrom(phone)
        far.setArrived(phone, 6)
        counts += tiered.arrivedFrom(phone)
        assertEquals(listOf(null, 10L, 15L, 15L, 16L), counts)
    }

    /** She dials again, and the room moves to the later link and back as she speaks on them. */
    @Test
    fun aRoomGoesOnCountingWhenAMemberMovesToAnotherLink() = test {
        val hub = RoomHubSeam("table", server, RoomAuthorizer.AllowAll)
        val older = Counting(100)
        val later = Counting(7)
        suspend fun hears(on: Counting) = hub.deliver(phone, Swatch(payload = byteArrayOf(0), sender = phone), on, principal = null)
        val before = hub.arrivedFrom(phone)
        hears(older)
        val counts = mutableListOf(hub.arrivedFrom(phone))
        hears(later)
        counts += hub.arrivedFrom(phone)
        later.arrived = 9
        counts += hub.arrivedFrom(phone)
        hub.deregister(phone, older)
        counts += hub.arrivedFrom(phone)
        hub.deregister(phone, later)
        assertAll(
            { assertEquals(null, before) },
            { assertEquals(listOf<Long?>(100, 107, 109, 109), counts) },
            { assertEquals(null, hub.arrivedFrom(phone), "she has left") },
        )
    }

    /** The whole way: a server's room over a paced link, and the room at the other end. */
    @Test
    fun aHubsRoomAndItsGuestCountWhatTheirLinkBrings() = test {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val source = InMemoryConnectionSource()
        val room = MuxServerLoom(source, backgroundScope, server, RoomAuthorizer.AllowAll, dispatcher, random = Random(0)).host(Pattern("table"))
        backgroundScope.launch { room.incoming.collect { } }
        val (hubs, mine) = steppedConnectionPair(256 * KIB)
        source.offer(hubs)
        val guest = NamedMux(peerMesh(LinkMemory(phone), listOf(mine), dispatcher, Random(1)), backgroundScope).channel("table")
        backgroundScope.launch { guest.incoming.collect { } }
        guest.broadcast(byteArrayOf(1))
        runCurrent()
        val (atServer, atPhone) = room.arrivedFrom(phone) to guest.arrivedFrom(server)
        guest.sendTo(server, ByteArray(100 * KIB))
        runCurrent()
        val (after, afterAtPhone) = room.arrivedFrom(phone) to guest.arrivedFrom(server)
        room.sendTo(phone, ByteArray(50 * KIB))
        runCurrent()
        assertAll(
            { assertTrue(checkNotNull(after) - checkNotNull(atServer) in 100L * KIB..101L * KIB, "was $atServer, then $after") },
            { assertEquals(checkNotNull(atPhone), afterAtPhone, "what the phone sent is not what came to it") },
            { assertTrue(checkNotNull(guest.arrivedFrom(server)) - checkNotNull(atPhone) in 50L * KIB..51L * KIB) },
        )
    }

    private class Counting(override var arrived: Long?) : OutboundSender {
        override suspend fun send(payload: ByteArray) = Unit
    }

    private suspend fun TestScope.composite(id: String, a: SteppedConnection, b: SteppedConnection): Seam {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val plies = listOf("a" to a, "b" to b).map { (ply, link) -> async { PlyId(ply) to given(mesh("$id-$ply", link)) } }
        return CompositeLoom(plies.map { it.await() }, dispatcher = dispatcher).host(Pattern(id))
    }

    private suspend fun TestScope.mesh(id: String, link: Connection): Seam =
        peerMesh(LinkMemory(PeerId(id)), listOf(link), StandardTestDispatcher(testScheduler), Random(id.hashCode()))

    /** A loom that gives out a seam made earlier. */
    private fun given(seam: Seam): Loom = object : Loom {
        override fun capability(): TransportCapability = testCapability()

        override suspend fun weave(rendezvous: Rendezvous): Seam = seam
    }

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP, testBody = body)
}
