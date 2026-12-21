@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // virtual time

package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real loopback sockets, which no test scheduler can drive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.nw.NwLoom
import us.tractat.kuilt.nw.NwPeerTag
import us.tractat.kuilt.test.assertAll
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The two public factories, over an [InMemoryNetwork] and loopback, or without touching a network at all. */
class DesktopNwFabricTest {
    private val network = InMemoryNetwork(withdrawal = 200.milliseconds)

    private fun loom(name: String): NwLoom = desktopNwLoom(
        SERVICE_TYPE, ROOM_KEY, PeerId(name), DeliveryPolicy.Reliable, weaveTimeout = 30.seconds, NwLoom.DEFAULT_WOVEN_PATH_GRACE, network, InetAddress.getLoopbackAddress(),
    )

    private fun socketThreads(): Set<Thread> = Thread.getAllStackTraces().keys.filter { it.name.startsWith(SOCKET_THREADS) }.toSet()

    /** By identity, because other tests in this JVM may have looms of their own. */
    private suspend fun awaitEnd(threads: Set<Thread>) = withTimeout(20.seconds) { while (threads.any { it.isAlive }) delay(20.milliseconds) }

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

    @Test
    fun aLoomThatNeverWoveCanBeClosedToo() = runBlocking {
        val others = socketThreads()
        val loom = desktopNwLoom(SERVICE_TYPE, ROOM_KEY)
        val ours = socketThreads() - others
        assertIs<FabricAvailability.Unknown>(loom.availability())
        loom.close()
        assertIs<FabricAvailability.Unavailable>(loom.availability())
        awaitEnd(ours)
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
