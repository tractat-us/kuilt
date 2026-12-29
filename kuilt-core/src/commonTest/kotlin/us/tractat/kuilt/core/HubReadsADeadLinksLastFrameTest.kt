@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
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

/**
 * A member who has come back on a new link keeps it when the hub reads what the old, dead one had sent (#4721).
 *
 * An old link that is alive and speaks again does take over: `HubWritesToTheLinkLastHeardTest`.
 */
class HubReadsADeadLinksLastFrameTest {
    private val phone = PeerId("phone")
    private val server = PeerId("server")

    /** The loom reads a link one frame at a time, so the last frame waits while the other room decides about the first. */
    @Test
    fun aReturningMemberOutlivesTheOldLinksLastFrame(): TestResult = test {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val source = InMemoryConnectionSource()
        val gate = CompletableDeferred<Boolean>()
        val policy = RoomAuthorizer { _, name -> if (name == "slow") gate.await() else true }
        val loom = MuxServerLoom(source, backgroundScope, server, policy, dispatcher, random = Random(0))
        val room = loom.host(Pattern("table"))
        loom.host(Pattern("slow"))
        val read = room.read(this)

        suspend fun dial(): Pair<Seam, NamedMux> {
            val (hubs, mine) = connectionPair()
            source.offer(hubs)
            val base = peerMesh(LinkMemory(phone), listOf(mine), dispatcher, Random(1))
            return base to NamedMux(base, backgroundScope)
        }

        val (oldLink, old) = dial()
        old.channel("table").say("first")
        old.channel("slow").say("wait")
        old.channel("table").say("last words")
        runCurrent()
        oldLink.close()
        val (_, new) = dial()
        val heard = new.channel("table").read(this)
        new.channel("table").say("back")
        runCurrent()
        val readBefore = read.toList()

        gate.complete(false)
        runCurrent()
        val here = room.peers.value
        if (phone in here) room.sendTo(phone, "hello".encodeToByteArray())
        runCurrent()

        assertAll(
            { assertEquals(listOf("first", "back"), readBefore, "rig: the last frame had not reached the room") },
            { assertEquals(listOf("first", "back", "last words"), read, "and it did") },
            { assertEquals(setOf(server, phone), here) },
            { assertEquals(listOf("hello"), heard) },
        )
    }

    /** Once passed over, a dead link stays so. The member has left by its new link, and a last frame does not undo that. */
    @Test
    fun aDeadLinksFrameDoesNotBringBackAMemberWhoHasLeftSince(): TestResult = test {
        val hub = RoomHubSeam("table", server, RoomAuthorizer.AllowAll)
        val read = hub.read(this)
        val old = Link(lost = true)
        val new = Link()
        hub.hears("back", on = new)
        hub.hears("late", on = old)
        hub.deregister(phone, new)
        hub.hears("later", on = old)
        runCurrent()
        assertAll(
            { assertEquals(listOf("back", "late", "later"), read) },
            { assertEquals(setOf(server), hub.peers.value) },
        )
    }

    /** The hub tells a link the room's id before it registers it, and the link can die in between. */
    @Test
    fun aLinkThatDiesWhileItIsToldTheRoomsIdDoesNotTakeThePlace(): TestResult = test {
        for (announcementFails in listOf(false, true)) {
            val hub = RoomHubSeam("table", server, RoomAuthorizer.AllowAll)
            val read = hub.read(this)
            val old = Link()
            old.wire = SpokeWire.ReadsRoomIds { _, _ ->
                old.lost = true
                !announcementFails
            }
            val new = Link()
            hub.hears("back", on = new)
            hub.hears("late", on = old)
            hub.deregister(phone, old)
            runCurrent()
            assertAll(
                { assertEquals(listOf("back", "late"), read, "announcement fails: $announcementFails") },
                { assertEquals(setOf(server, phone), hub.peers.value, "announcement fails: $announcementFails") },
            )
        }
    }

    /** The hub has asked whether the link lives, and it dies before the member is listed. The end of the id's wait came too early to find anybody. */
    @Test
    fun aLinkThatDiesJustBeforeItsMemberIsListedDoesNotStay(): TestResult = test {
        val hub = RoomHubSeam("table", server, RoomAuthorizer.AllowAll)
        val read = hub.read(this)
        var waitIsOver = {}
        var answeredAlive = 0
        val link = object : OutboundSender {
            override suspend fun send(payload: ByteArray) = Unit
            override val wire: SpokeWire = SpokeWire.ReadsRoomIds { _, onOver ->
                waitIsOver = onOver
                true
            }
            override val lost: Boolean
                get() {
                    if (answeredAlive > 0) return true
                    // "Alive", and then it dies: what a second thread does.
                    answeredAlive++
                    waitIsOver()
                    return false
                }
        }
        hub.hears("hello", on = link)
        runCurrent()
        assertAll(
            { assertEquals(1, answeredAlive, "rig") },
            { assertEquals(setOf(server), hub.peers.value) },
            { assertEquals(listOf("hello"), read) },
        )
    }

    /** Somebody else can take the free id while the dead link is told the room's. The late frame is then not theirs. */
    @Test
    fun aDeadLinksFrameIsNotCreditedToWhoeverTookTheIdMeanwhile(): TestResult = test {
        val hub = RoomHubSeam("table", server, RoomAuthorizer.AllowAll)
        val read = hub.read(this)
        val next = Link()
        val old = Link()
        old.wire = SpokeWire.ReadsRoomIds { _, _ ->
            old.lost = true
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { hub.hears("mine now", on = next, principal = Principal("mallory")) }
            true
        }
        hub.hears("late", on = old, principal = Principal("alice"))
        runCurrent()
        assertAll(
            { assertEquals(listOf("mine now"), read) },
            { assertEquals(mapOf(phone to Principal("mallory")), hub.attestedPrincipals.value) },
        )
    }

    /** A room with a chosen id never reads a client that cannot read that id, whoever else is here under the same name. */
    @Test
    fun aRefusedOldClientsFrameIsNotReadBecauseItsLinkIsDead(): TestResult = test {
        val hub = RoomHubSeam(
            HubControl.RoomId("table", PeerId("chosen")),
            linkId = server,
            oldClients = ChosenHostId.OldClients.TellNothing,
            authorizer = RoomAuthorizer.AllowAll,
            onClose = {},
        )
        val read = hub.read(this)
        val updated = Link().also { it.wire = SpokeWire.ReadsRoomIds { _, _ -> true } }
        val old = Link(lost = true)
        hub.hears("back", on = updated)
        repeat(2) { hub.hears("late", on = old) }
        runCurrent()
        assertEquals(listOf("back"), read)
    }

    private class Link(override var lost: Boolean = false) : OutboundSender {
        override var wire: SpokeWire = SpokeWire.Legacy
        override suspend fun send(payload: ByteArray) = Unit
    }

    private suspend fun RoomHubSeam.hears(what: String, on: OutboundSender, principal: Principal? = null) =
        deliver(phone, Swatch(payload = what.encodeToByteArray(), sender = phone), on, principal)

    private suspend fun Seam.say(what: String) = broadcast(what.encodeToByteArray())

    private fun Seam.read(scope: TestScope): List<String> = mutableListOf<String>().also { read ->
        scope.backgroundScope.launch { incoming.collect { read += it.decodeToString() } }
    }

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP, testBody = body)
}
