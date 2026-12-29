@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, CoreInternalApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.CompletableDeferred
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
        phone.fillLink()
        phone.say("new", "hello")
        phone.say("old", "still here")
        runCurrent()
        assertEquals(listOf("still here"), old.read)
    }

    @Test
    fun theNewRoomHearsItAndListsItAtOnce(): TestResult = table {
        phone.fillLink()
        phone.say("new", "hello")
        runCurrent()
        assertAll(
            { assertEquals(listOf("hello"), new.read) },
            { assertEquals(setOf(SERVER, PHONE), new.seam.peers.value) },
        )
    }

    /** The phone reads the room's frames by its id, so the id has to come first. */
    @Test
    fun theRoomsIdStillComesBeforeEveryFrameOfTheRoom(): TestResult = table {
        phone.fillLink()
        phone.say("new", "hello")
        runCurrent()
        backgroundScope.launch { new.seam.sendTo(PHONE, "one".encodeToByteArray()) }
        backgroundScope.launch { new.seam.broadcast("two".encodeToByteArray()) }
        runCurrent()
        val before = phone.got.toList()
        phone.link.releaseAll()
        runCurrent()
        assertAll(
            { assertEquals(emptyList(), before, "rig: the link was still full") },
            { assertEquals(listOf("large", "id of new", "one", "two"), phone.got) },
        )
    }

    @Test
    fun aPhoneWhoseLinkDiesBehindTheLargeFrameLeavesTheNewRoomToo(): TestResult = table {
        phone.fillLink()
        phone.say("new", "hello")
        runCurrent()
        phone.seam.close()
        runCurrent()
        assertAll(
            { assertEquals(setOf(SERVER), new.seam.peers.value) },
            { assertEquals(setOf(SERVER), old.seam.peers.value) },
        )
    }

    /** The hub is still busy with what the phone sent before its link died. The phone leaves all the same, and its last words do not bring it back. */
    @Test
    fun itLeavesAtOnceAlthoughTheHubIsStillReading(): TestResult = table {
        phone.fillLink()
        phone.say("new", "hello")
        phone.say("slow", "wait")
        phone.say("new", "last words")
        runCurrent()
        val before = new.seam.peers.value
        phone.seam.close()
        runCurrent()
        val during = new.seam.peers.value
        val readDuring = new.read.toList()
        slowDecides.complete(false)
        runCurrent()
        assertAll(
            { assertEquals(setOf(SERVER, PHONE), before) },
            { assertEquals(listOf("hello"), readDuring, "rig: the hub had read everything") },
            { assertEquals(setOf(SERVER), during) },
            { assertEquals(listOf("hello", "last words"), new.read) },
            { assertEquals(setOf(SERVER), new.seam.peers.value) },
        )
    }

    /** The loom leaves its links open. A frame of the room that waits behind the id still goes, and so the id has to go too. */
    @Test
    fun aLoomThatClosesWhileTheIdWaitsStillSendsIt(): TestResult = table {
        phone.fillLink()
        phone.say("new", "hello")
        runCurrent()
        backgroundScope.launch { new.seam.broadcast("one".encodeToByteArray()) }
        runCurrent()
        val listed = new.seam.peers.value
        loom.close()
        runCurrent()
        phone.link.releaseAll()
        runCurrent()
        assertAll(
            { assertEquals(setOf(SERVER, PHONE), listed, "rig: listed while the id waits") },
            { assertEquals(listOf("large", "id of new", "one"), phone.got) },
        )
    }

    /** The room is closed and hosted again under the same id while the id waits. The one that waits does for both. */
    @Test
    fun itLeavesARoomThatWasHostedAgainAtOnceToo(): TestResult = table {
        phone.fillLink()
        phone.say("new", "hello")
        runCurrent()
        new.seam.close()
        val again = Room(loom.host(Pattern("new")), test)
        phone.say("new", "hello again")
        phone.say("slow", "wait")
        runCurrent()
        val before = again.seam.peers.value
        phone.seam.close()
        runCurrent()
        assertAll(
            { assertEquals(listOf("hello again"), again.read) },
            { assertEquals(setOf(SERVER, PHONE), before) },
            { assertEquals(setOf(SERVER), again.seam.peers.value) },
        )
    }

    /** The link refuses the id at once, so the room does not take the phone in, and does not read it. */
    @Test
    fun aPhoneWhoseLinkIsGoneBeforeItsFirstWordIsReadIsNotTakenIn(): TestResult = table {
        phone.say("slow", "wait")
        phone.say("new", "hello")
        runCurrent()
        phone.seam.close()
        runCurrent()
        val framesBefore = loom.framesReadForTest.value
        slowDecides.complete(false)
        runCurrent()
        assertAll(
            { assertEquals(framesBefore + 1, loom.framesReadForTest.value, "rig: the hub came to the word after the link had gone") },
            { assertEquals(emptyList(), new.read) },
        )
    }

    /** A phone with two links says a word on each in turn, and reads neither. Each time the room changes to the other link. */
    @Test
    fun aRoomsIdWaitsOnceOnALinkHoweverOftenThePhoneChangesLinks(): TestResult = table {
        val other = dial()
        for (phone in listOf(phone, other)) phone.fillLink()
        repeat(100) { for (phone in listOf(phone, other)) phone.say("new", "word $it") }
        runCurrent()
        for (phone in listOf(phone, other)) phone.link.releaseAll()
        runCurrent()
        assertAll(
            { assertEquals(200, new.read.size) },
            { assertEquals(listOf("large", "id of new"), phone.got) },
            { assertEquals(listOf("large", "id of new"), other.got) },
        )
    }

    private class Room(val seam: Seam, scope: TestScope) {
        val read = mutableListOf<String>()

        init {
            scope.backgroundScope.launch { seam.incoming.collect { read += it.decodeToString() } }
        }
    }

    private class Table(val test: TestScope) {
        val backgroundScope get() = test.backgroundScope
        private val dispatcher = StandardTestDispatcher(test.testScheduler) + LinkTime(test.testScheduler.timeSource)
        private val source = InMemoryConnectionSource()

        /** The hub reads nothing more on a link while this is open and the link has spoken in the room "slow". */
        val slowDecides = CompletableDeferred<Boolean>()
        private val policy = RoomAuthorizer { _, room -> room != "slow" || slowDecides.await() }
        val loom = MuxServerLoom(source, backgroundScope, SERVER, policy, dispatcher, random = Random(0))
        lateinit var old: Room
        lateinit var new: Room
        lateinit var phone: Phone

        suspend fun open() {
            old = Room(loom.host(Pattern("old")), test)
            new = Room(loom.host(Pattern("new")), test)
            loom.host(Pattern("slow"))
            phone = dial()
        }

        suspend fun dial(): Phone {
            val (hubs, mine) = connectionPair()
            val link = HoldableConnection(hubs)
            source.offer(link)
            return Phone(link, peerMesh(LinkMemory(PHONE), listOf(mine), dispatcher, Random(1))).also { it.greet() }
        }

        fun runCurrent() = test.runCurrent()

        inner class Phone(val link: HoldableConnection, val seam: Seam) {
            /** What it gets on its link, from the large frame on. */
            val got = mutableListOf<String>()

            suspend fun greet() {
                backgroundScope.launch { seam.incoming.collect { got += it.named() } }
                seam.broadcast(HubControl.encode(HubControl.Hello.THIS_BUILD))
            }

            suspend fun say(room: String, what: String) = seam.broadcast(NamedFrame.encode(room.encodeToByteArray(), what.encodeToByteArray()))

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
    }

    private fun table(body: suspend Table.() -> Unit): TestResult =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { Table(this).also { it.open() }.body() }

    private companion object {
        val SERVER = PeerId("server")
        val PHONE = PeerId("phone")

        fun Swatch.named(): String = when {
            HubControl.isControl(this) -> (HubControl.decode(this) as? HubControl.RoomId)?.let { "id of ${it.room}" } ?: "hello"
            toByteArray().size > LARGE -> "large"
            else -> NamedFrame.strip(this).decodeToString()
        }
    }
}
