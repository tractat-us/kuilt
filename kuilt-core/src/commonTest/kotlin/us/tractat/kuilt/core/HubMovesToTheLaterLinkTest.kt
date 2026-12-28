@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A member who came back on a later link stays when the older one ends, though the hub heard from the
 * older one last (#4739). The hub cannot tell that the older one is dead until its teardown, so a frame
 * it still had in hand gives that link the place back.
 */
class HubMovesToTheLaterLinkTest {
    private val phone = PeerId("phone")
    private val server = PeerId("server")

    @Test
    fun aMemberStaysOnHerLaterLinkWhenTheOlderOneEnds(): TestResult = test {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val source = InMemoryConnectionSource()
        val loom = MuxServerLoom(source, backgroundScope, server, RoomAuthorizer.AllowAll, dispatcher, random = Random(0))
        val room = loom.host(Pattern("table"))
        val read = room.read(this)
        val rosters = mutableListOf<Set<PeerId>>()
        backgroundScope.launch { room.peers.collect { rosters += it } }

        suspend fun dial(): Pair<Seam, Seam> {
            val (hubs, mine) = connectionPair()
            source.offer(hubs)
            val base = peerMesh(LinkMemory(phone), listOf(mine), dispatcher, Random(1))
            return base to NamedMux(base, backgroundScope).channel("table")
        }

        val (olderLink, older) = dial()
        older.broadcast("first".encodeToByteArray())
        runCurrent()
        val (_, later) = dial()
        val heard = later.read(this)
        later.broadcast("back".encodeToByteArray())
        runCurrent()
        older.broadcast("still in hand".encodeToByteArray())
        runCurrent()
        olderLink.close()
        runCurrent()
        room.sendTo(phone, "hello".encodeToByteArray())
        runCurrent()

        assertAll(
            { assertEquals(listOf("first", "back", "still in hand"), read, "rig: the older link spoke last") },
            { assertEquals(listOf(setOf(server), setOf(server, phone)), rosters, "she came once and never left") },
            { assertEquals(listOf("hello"), heard) },
        )
    }

    /** The later link is the one she is on. When it ends she has gone, though the hub may not know yet that the older one is dead. */
    @Test
    fun aMemberLeavesWhenHerLatestLinkEnds(): TestResult = test {
        val hub = hub()
        val older = Link()
        val later = Link()
        hub.hears(on = older)
        hub.hears(on = later)
        hub.deregister(phone, later)
        assertEquals(setOf(server), hub.peers.value)
    }

    @Test
    fun theLatestLinkThatIsStillAliveGetsThePlace(): TestResult = test {
        val hub = hub()
        val (older, second, third, dead) = List(4) { Link() }
        listOf(older, second, third, dead, older).forEach { hub.hears(on = it) }
        dead.lost = true
        hub.deregister(phone, older)
        hub.sendTo(phone, byteArrayOf(1))
        assertEquals(listOf(0, 0, 1, 0), listOf(older, second, third, dead).map { it.sent })
    }

    @Test
    fun aSendThatFindsTheOlderLinkDeadMovesHerToTheLaterOne(): TestResult = test {
        val hub = hub()
        val older = Link()
        val later = Link()
        listOf(older, later, older).forEach { hub.hears(on = it) }
        older.lost = true
        assertFailsWith<PeerNotConnected> { hub.sendTo(phone, byteArrayOf(1)) }
        val after = hub.peers.value
        // Read, and does not take the place back.
        hub.hears(on = older)
        hub.sendTo(phone, byteArrayOf(2))
        hub.deregister(phone, older)
        assertAll(
            { assertEquals(setOf(server, phone), after) },
            { assertEquals(1, later.sent) },
            { assertEquals(setOf(server, phone), hub.peers.value) },
        )
    }

    /** An id its verified holder leaves goes to nobody else, not even to a later link that had it while it was free. */
    @Test
    fun aLinkOfAnotherPrincipalDoesNotGetThePlace(): TestResult = test {
        val hub = hub()
        val alice = Principal("alice")
        val (older, later, stranger) = List(3) { Link() }
        hub.hears(on = older, principal = alice)
        hub.hears(on = later, principal = alice)
        hub.deregister(phone, later)
        hub.hears(on = stranger)
        val whileFree = hub.peers.value
        hub.hears(on = older, principal = alice)
        val held = hub.attestedPrincipals.value
        hub.deregister(phone, older)
        assertAll(
            { assertEquals(setOf(server, phone), whileFree, "rig: the stranger had the id") },
            { assertEquals(mapOf(phone to alice), held, "rig: and alice took it back") },
            { assertEquals(setOf(server), hub.peers.value) },
            { assertEquals(emptyMap(), hub.attestedPrincipals.value) },
        )
    }

    @Test
    fun aVerifiedMemberStaysVerifiedOnHerLaterLink(): TestResult = test {
        val hub = hub()
        val alice = Principal("alice")
        val older = Link()
        val later = Link()
        listOf(older, later, older).forEach { hub.hears(on = it, principal = alice) }
        hub.deregister(phone, older)
        assertEquals(mapOf(phone to alice), hub.attestedPrincipals.value)
    }

    /** The hub asks a link whether it is dead outside its lock, so that link's own teardown can come in between. */
    @Test
    fun aLaterLinkThatEndsWhileItIsChosenDoesNotGetThePlace(): TestResult = test {
        val hub = hub()
        val older = Link()
        val later = Link()
        listOf(older, later, older).forEach { hub.hears(on = it) }
        later.whenAsked = { hub.deregister(phone, later) }
        hub.deregister(phone, older)
        assertEquals(setOf(server), hub.peers.value)
    }

    private fun hub() = RoomHubSeam("table", server, RoomAuthorizer.AllowAll)

    private class Link : OutboundSender {
        var sent = 0
        var whenAsked: () -> Unit = {}
        override var lost: Boolean = false
            get() {
                val ask = whenAsked
                whenAsked = {}
                ask()
                return field
            }

        override suspend fun send(payload: ByteArray) {
            check(!lost) { "the link is dead" }
            sent++
        }
    }

    private suspend fun RoomHubSeam.hears(on: OutboundSender, principal: Principal? = null) =
        deliver(phone, Swatch(payload = byteArrayOf(0), sender = phone), on, principal)

    private fun Seam.read(scope: TestScope): List<String> = mutableListOf<String>().also { read ->
        scope.backgroundScope.launch { incoming.collect { read += it.decodeToString() } }
    }

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP, testBody = body)
}
