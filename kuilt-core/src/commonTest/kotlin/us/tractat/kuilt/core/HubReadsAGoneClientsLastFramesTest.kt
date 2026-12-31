@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.Mesh
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * A client says its last words, flushes and closes. The room hears them, however far behind the hub's reader is (#4993).
 *
 * The reader is held up by a second room, whose authorizer has not answered yet.
 */
class HubReadsAGoneClientsLastFramesTest {

    /** One frame past the inbox, so the link's reader is held up with the last one as the link ends. */
    @Test
    fun lastWordsBehindAFullInboxReachTheRoom(): TestResult = lastWordsBehind(DeliveryPolicy.DEFAULT_CAPACITY)

    /** The control: one fewer, and all of it is in the inbox when the link ends. */
    @Test
    fun lastWordsInTheInboxReachTheRoom(): TestResult = lastWordsBehind(DeliveryPolicy.DEFAULT_CAPACITY - 1)

    private fun lastWordsBehind(frames: Int): TestResult = test {
        val hub = Hub(this)
        val phone = hub.join(seed = 1)
        phone.holdUpTheReader()
        repeat(frames) { phone.says("$it") }
        phone.says("goodbye")
        val flushed = phone.link.flush(5.seconds)
        phone.link.close()
        runCurrent()
        hub.gate.complete(false)
        runCurrent()

        assertAll(
            { assertEquals(FlushOutcome.Drained, flushed, "rig: all of it had left the phone") },
            { assertEquals("goodbye", hub.read.lastOrNull()) },
            { assertEquals(frames + 1, hub.read.size) },
            { assertEquals(setOf(SERVER), hub.room.peers.value, "and the phone has left") },
            { assertEquals(emptySet(), hub.loom.connectedPeers.value, "its link is torn down") },
        )
    }

    /** The old link has frames left to read as the phone comes back on a new one. They are read, and she neither leaves nor moves back. */
    @Test
    fun aPhoneThatIsBackBeforeItsOldLinkIsReadStays(): TestResult = test {
        val hub = Hub(this)
        val old = hub.join(seed = 1)
        old.says("hello")
        old.holdUpTheReader()
        repeat(DeliveryPolicy.DEFAULT_CAPACITY) { old.says("$it") }
        old.says("last")
        old.link.flush(5.seconds)
        old.link.close()
        runCurrent()
        val new = hub.join(seed = 2)
        new.says("back")
        runCurrent()
        val readBefore = hub.read.toList()
        val rosters = mutableListOf<Set<PeerId>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { hub.room.peers.collect { rosters += it } }

        hub.gate.complete(false)
        runCurrent()
        hub.room.sendTo(PHONE, "welcome".encodeToByteArray())
        runCurrent()
        val rostersWhileBack = rosters.toList()
        new.link.close()
        runCurrent()

        assertAll(
            { assertEquals(listOf("hello", "back"), readBefore, "rig: the old link's last frames were unread as the phone came back") },
            { assertEquals("last", hub.read.last()) },
            { assertEquals(listOf(setOf(SERVER, PHONE)), rostersWhileBack, "it never left") },
            { assertEquals(listOf("welcome"), new.heard, "the room sends to the new link") },
            { assertEquals(setOf(SERVER), hub.room.peers.value, "control: the new link's end takes it out") },
        )
    }

    /** The link breaks without a word, and more waits for the reader than its inbox holds. The phone leaves all the same. */
    @Test
    fun aPhoneWhoseLinkBreaksLeavesTheRoom(): TestResult = test {
        val hub = Hub(this)
        val phone = hub.join(seed = 1)
        phone.says("hello")
        phone.holdUpTheReader()
        repeat(DeliveryPolicy.DEFAULT_CAPACITY + 1) { phone.says("$it") }
        runCurrent()
        val listedBefore = hub.room.peers.value.toSet()
        phone.breakLink()
        runCurrent()
        hub.gate.complete(false)
        runCurrent()

        assertAll(
            { assertEquals(setOf(SERVER, PHONE), listedBefore, "rig: it was in the room") },
            { assertEquals(setOf(SERVER), hub.room.peers.value) },
            { assertEquals(emptySet(), hub.loom.connectedPeers.value) },
        )
    }

    // ── rig ──────────────────────────────────────────────────────────────────────

    private class Hub(private val test: TestScope, private val source: InMemoryConnectionSource, val loom: MuxServerLoom, val room: Seam, val gate: CompletableDeferred<Boolean>) {
        val read = mutableListOf<String>()

        init {
            test.backgroundScope.launch { room.incoming.collect { read += it.decodeToString() } }
        }

        suspend fun join(seed: Int): Phone {
            val (hubEnd, mine) = connectionPair()
            val hubs = Breakable(hubEnd)
            source.offer(hubs)
            val link = peerMesh(PHONE, listOf(mine), StandardTestDispatcher(test.testScheduler), Random(seed))
            return Phone(test, link, breakLink = { hubs.broken.complete(Unit) })
        }
    }

    /** The hub's end of a link that can fail under its reader, as a reset socket does. */
    private class Breakable(private val delegate: Connection) : Connection by delegate {
        val broken = CompletableDeferred<Unit>()

        override val incoming: Flow<ByteArray> = channelFlow {
            val breaking = launch {
                broken.await()
                error("the link broke")
            }
            delegate.incoming.collect { send(it) }
            breaking.cancel()
        }
    }

    private suspend fun Hub(test: TestScope): Hub {
        val source = InMemoryConnectionSource()
        val gate = CompletableDeferred<Boolean>()
        val authorizer = RoomAuthorizer { _, name -> if (name == SLOW) gate.await() else true }
        val loom = MuxServerLoom(source, test.backgroundScope, SERVER, authorizer, StandardTestDispatcher(test.testScheduler), random = Random(0))
        val room = loom.host(Pattern(TABLE))
        loom.host(Pattern(SLOW))
        return Hub(test, source, loom, room, gate)
    }

    private class Phone(test: TestScope, val link: Mesh, val breakLink: () -> Unit) {
        private val mux = NamedMux(link, test.backgroundScope)
        private val table = mux.channel(TABLE)
        val heard = mutableListOf<String>()

        init {
            test.backgroundScope.launch { table.incoming.collect { heard += it.decodeToString() } }
        }

        suspend fun says(words: String) = table.broadcast(words.encodeToByteArray())

        suspend fun holdUpTheReader() = mux.channel(SLOW).broadcast("wait".encodeToByteArray())
    }

    private fun test(body: suspend TestScope.() -> Unit): TestResult =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP, testBody = body)

    private companion object {
        val PHONE = PeerId("phone")
        val SERVER = PeerId("server")
        const val TABLE = "table"
        const val SLOW = "slow"
    }
}
