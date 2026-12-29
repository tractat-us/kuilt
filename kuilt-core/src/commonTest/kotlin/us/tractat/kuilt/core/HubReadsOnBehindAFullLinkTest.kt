@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, CoreInternalApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.LinkTime
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.HoldableConnection
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/** More than the hub holds for one link, so nothing else has room until it has gone. */
private const val LARGE = 5 * 1024 * 1024

/**
 * A phone takes a large frame from one room, slowly, and says its first word in another. The hub has to tell it that room's id, and that
 * waits behind the large frame. Nothing the phone says may wait for it (#3620).
 */
class HubReadsOnBehindAFullLinkTest {
    @Test
    fun whatThePhoneSaysInAnotherRoomIsRead(): TestResult = table {
        fillLink()
        say("new", "hello")
        say("old", "still here")
        runCurrent()
        assertEquals(listOf("still here"), old.read)
    }

    @Test
    fun theNewRoomHearsItAndListsItAtOnce(): TestResult = table {
        fillLink()
        say("new", "hello")
        runCurrent()
        assertAll(
            { assertEquals(listOf("hello"), new.read) },
            { assertEquals(setOf(SERVER, PHONE), new.seam.peers.value) },
        )
    }

    /** The phone reads the room's frames by its id, so the id has to come first. */
    @Test
    fun theRoomsIdStillComesBeforeEveryFrameOfTheRoom(): TestResult = table {
        fillLink()
        say("new", "hello")
        backgroundScope.launch { new.seam.sendTo(PHONE, "one".encodeToByteArray()) }
        backgroundScope.launch { new.seam.broadcast("two".encodeToByteArray()) }
        runCurrent()
        val before = got.toList()
        link.releaseAll()
        runCurrent()
        assertAll(
            { assertEquals(emptyList(), before, "rig: the link was still full") },
            { assertEquals(listOf("large", "id of new", "one", "two"), got) },
        )
    }

    @Test
    fun aPhoneWhoseLinkDiesBehindTheLargeFrameLeavesTheNewRoomToo(): TestResult = table {
        fillLink()
        say("new", "hello")
        runCurrent()
        phone.close()
        runCurrent()
        assertAll(
            { assertEquals(setOf(SERVER), new.seam.peers.value) },
            { assertEquals(setOf(SERVER), old.seam.peers.value) },
        )
    }

    private class Room(val seam: Seam, scope: TestScope) {
        val read = mutableListOf<String>()

        init {
            scope.backgroundScope.launch { seam.incoming.collect { read += it.decodeToString() } }
        }
    }

    private class Table(val test: TestScope, val link: HoldableConnection, val phone: Seam, val old: Room, val new: Room) {
        val backgroundScope get() = test.backgroundScope

        /** What the phone gets on its link, from now on. */
        val got = mutableListOf<String>()

        suspend fun say(room: String, what: String) = phone.broadcast(NamedFrame.encode(room.encodeToByteArray(), what.encodeToByteArray()))

        fun runCurrent() = test.runCurrent()

        /** The large frame is on its way to the phone, and the link takes nothing more. */
        suspend fun fillLink() {
            say("old", "here")
            runCurrent()
            check(old.read == listOf("here"))
            old.read.clear()
            got.clear()
            link.hold()
            // A hub's send returns once the link has the frame.
            backgroundScope.launch { old.seam.broadcast(ByteArray(LARGE)) }
            runCurrent()
            check(link.parkedSends == 1) { "${link.parkedSends} sends are on the link, and the phone is in ${old.seam.peers.value}" }
        }
    }

    private fun table(body: suspend Table.() -> Unit): TestResult = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val dispatcher = StandardTestDispatcher(testScheduler) + LinkTime(testScheduler.timeSource)
        val source = InMemoryConnectionSource()
        val loom = MuxServerLoom(source, backgroundScope, SERVER, RoomAuthorizer.AllowAll, dispatcher, random = Random(0))
        val old = Room(loom.host(Pattern("old")), this)
        val new = Room(loom.host(Pattern("new")), this)
        val (hubs, mine) = connectionPair()
        val link = HoldableConnection(hubs)
        source.offer(link)
        val phone = peerMesh(LinkMemory(PHONE), listOf(mine), dispatcher, Random(1))
        val table = Table(this, link, phone, old, new)
        backgroundScope.launch { phone.incoming.collect { table.got += it.named() } }
        phone.broadcast(HubControl.encode(HubControl.Hello.THIS_BUILD))
        table.body()
    }

    private fun Swatch.named(): String = when {
        HubControl.isControl(this) -> (HubControl.decode(this) as? HubControl.RoomId)?.let { "id of ${it.room}" } ?: "hello"
        toByteArray().size > LARGE -> "large"
        else -> NamedFrame.strip(this).decodeToString()
    }

    private companion object {
        val SERVER = PeerId("server")
        val PHONE = PeerId("phone")
    }
}
