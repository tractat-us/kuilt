@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // virtual time

package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real loopback sockets, which no test scheduler can drive
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.nw.NwLoom
import us.tractat.kuilt.nw.NwPeerTag
import us.tractat.kuilt.nw.NwWeaveReturn
import us.tractat.kuilt.test.assertAll
import java.net.InetAddress
import java.nio.channels.AsynchronousChannelGroup
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What the public factories of the desktop and of Android both come down to, over an [InMemoryNetwork] and loopback. */
class NwFabricTest {
    private val network = InMemoryNetwork(withdrawal = 200.milliseconds)

    private fun loom(name: String, weaveReturns: NwWeaveReturn = NwWeaveReturn.OnFirstPeer): NwLoom = loomOver(
        network, SERVICE_TYPE, ROOM_KEY, PeerId(name), DeliveryPolicy.Reliable, weaveTimeout = 30.seconds, NwLoom.DEFAULT_WOVEN_PATH_GRACE, weaveReturns,
        NwLoom.DEFAULT_MAX_QUEUED_BYTES, NwLoom.DEFAULT_STALL_BOUND, NwLoom.DEFAULT_REPLACEMENT_BOUND, InetAddress.getLoopbackAddress(),
    )

    @Test
    fun aClosedLoomLeavesNothingBehind() = runBlocking {
        withContext(Dispatchers.Default) {
            withTimeout(60.seconds) {
                val others = socketThreads()
                val looms = listOf(loom("one"), loom("two"))
                val seams = looms.map { async { it.host(Pattern("table")) } }.awaitAll()
                val heard = async { seams[1].incoming.first() }
                seams[0].broadcast("hello".encodeToByteArray())
                assertEquals("hello", heard.await().toByteArray().decodeToString())
                val ours = socketThreads() - others
                assertNotEquals(emptySet(), ours, "the rig: the looms run on threads of this name")
                // Closed with the advertisement still up, so the group has to wait for its withdrawal.
                looms.forEach { it.close() }
                awaitEnd(ours) // which also takes every socket being closed: a group ends no sooner
                seams.forEach { it.close() }
            }
        }
    }

    /** Whoever owns the scope can end the wait for a peer that does not close (#4784). */
    @Test
    fun aClosedLoomWaitsForItsPeersInItsOwnScope() = onLoopback {
        val group = AsynchronousChannelGroup.withFixedThreadPool(2, daemons)
        val owner = Job(scope.coroutineContext.job)
        val loom = socketNwLoom(
            SERVICE_TYPE, ROOM_KEY, network, InetAddress.getLoopbackAddress(), group, scope + owner, SecureRandom(), PeerId("loom"),
            weaveReturns = NwWeaveReturn.AtOnce,
        )
        val seam = loom.host(Pattern("table"))
        val peer = sockets(keyFor(ROOM_KEY)).dial(network.awaitListed("loom").addresses.single())
        delay(200.milliseconds) // for the loom to have the link too
        seam.close()
        loom.close()
        delay(500.milliseconds)
        val waited = owner.children.any { it.isActive }

        owner.cancelAndJoin()
        group.shutdown()
        val ended = withContext(Dispatchers.IO) { group.awaitTermination(3, TimeUnit.SECONDS) } // the wait itself takes 10 s
        peer.drop()
        group.shutdownNow()
        assertAll({ assertTrue(waited, "the peer has not closed") }, { assertTrue(ended, "a socket was still open") })
    }

    /**
     * A loom built to weave alone returns before anybody is there, and stays reachable: a second loom that only
     * then starts weaving joins it (#4384). The deadline around the lone weave is a third of the loom's weave
     * timeout, so a weave that waited for its first peer could only end by running into it.
     */
    @Test
    fun aLoomThatWeavesAloneReturnsAtOnceAndIsFoundLater() = runBlocking {
        withContext(Dispatchers.Default) {
            val looms = listOf(loom("first", NwWeaveReturn.AtOnce), loom("later"))
            try {
                val first = withTimeout(10.seconds) { looms[0].host(Pattern("lobby")) }
                val aloneAtReturn = first.peers.value
                val later = withTimeout(60.seconds) { looms[1].host(Pattern("lobby")) }
                withTimeout(60.seconds) { first.peers.first { it.size == 2 } }
                assertAll(
                    { assertEquals(setOf(PeerId("first")), aloneAtReturn, "the lone weave returned with no peer") },
                    { assertEquals(setOf(PeerId("first"), PeerId("later")), first.peers.value, "the later loom joined it") },
                    { assertEquals(setOf(PeerId("first"), PeerId("later")), later.peers.value) },
                )
                listOf(first, later).forEach { it.close() }
            } finally {
                looms.forEach { it.close() }
            }
        }
    }

    @Test
    fun theSourceListsWhoeverHasAnIdAndSaysWhenTheyLeave() = runTest {
        val source = discoverySourceOver(network, SERVICE_TYPE)
        val found = mutableListOf<NwPeerTag>()
        val gone = mutableListOf<String>()
        backgroundScope.launch { source.discoveries().toList(found) }
        backgroundScope.launch { source.departures().toList(gone) }
        runCurrent()
        network.list(SERVICE_TYPE, FoundPeer("phone (2)", peerId = null, addresses = emptyList()))
        runCurrent()
        val beforeItsId = found.toList()
        network.list(SERVICE_TYPE, FoundPeer("phone (2)", peerId = "phone", addresses = emptyList()))
        runCurrent()
        network.unlist("phone (2)")
        advanceTimeBy(10.seconds)
        assertAll(
            { assertEquals(emptyList(), beforeItsId) },
            { assertEquals(listOf(NwPeerTag(peerKey = "phone", sessionName = "phone (2)")), found) },
            { assertEquals(listOf("phone"), gone) },
        )
    }
}
