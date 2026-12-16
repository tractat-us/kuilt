package us.tractat.kuilt.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Spool
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.liveness.HeartbeatPartitionDetector
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/** Where a [SeamReader] delivers each frame, before and after its room opens (#4334). */
class SeamReaderTest {

    @Test
    fun `each kind of frame goes where it belongs before and after the room opens`() = runTest {
        val rig = rig(setOf(ANN))

        rig.hears(ANN, LOBBY_FRAME, PING, admission("hello"), MOVE)
        rig.open()
        rig.hears(ANN, LOBBY_FRAME, PING, admission("proof"), MOVE)
        rig.reader.dismissLobby()
        rig.hears(ANN, PING)

        assertAll(
            { assertEquals(listOf(LOBBY_FRAME, PING, admission("hello"), MOVE, PING), rig.lobby, "the lobby: everything, then heartbeats until dismissed") },
            { assertEquals(listOf(admission("hello"), LOBBY_FRAME, PING, admission("proof"), MOVE, PING), rig.room, "the room: what was held, then everything") },
        )
    }

    @Test
    fun `the room gets the newest admission frame from each sender in the order they arrived`() = runTest {
        val rig = rig(setOf(ANN, BOB))

        rig.hears(ANN, admission("ann hello"))
        rig.hears(BOB, admission("bob hello"))
        rig.hears(ANN, admission("ann goodbye"))
        rig.open()

        assertEquals(listOf(admission("bob hello"), admission("ann goodbye")), rig.room)
    }

    @Test
    fun `a listed sender's frame is forgotten when it leaves`() = runTest {
        val rig = rig(setOf(ANN, BOB))
        rig.hears(ANN, admission("ann"))
        rig.hears(BOB, admission("bob"))

        rig.wire.removePeer(ANN)
        runCurrent()
        rig.open()

        assertEquals(listOf(admission("bob")), rig.room)
    }

    @Test
    fun `a sender listed after its frame landed is forgotten when it leaves and one never listed is kept`() = runTest {
        val rig = rig(emptySet())
        rig.hears(ANN, admission("ann"))
        rig.hears(BOB, admission("bob"))

        rig.wire.addPeer(ANN)
        runCurrent()
        rig.wire.removePeer(ANN)
        runCurrent()
        rig.open()

        assertEquals(listOf(admission("bob")), rig.room)
    }

    @Test
    fun `at most 64 strangers are held and they never push out a listed sender`() = runTest {
        val rig = rig(setOf(ANN))
        rig.hears(ANN, admission("ann"))

        repeat(STRANGERS + 3) { rig.hears(PeerId("stranger-$it"), admission("$it")) }
        rig.open()

        assertEquals(listOf(admission("ann")) + (3 until STRANGERS + 3).map { admission("$it") }, rig.room)
    }

    /** A frame read while the room is still being given the held ones waits for them, though it is read at once. */
    @Test
    fun `a frame that lands while the held ones are handed over comes after them`() = runTest {
        val rig = rig(setOf(ANN, BOB))
        rig.hears(ANN, admission("ann hello"))
        rig.hears(BOB, admission("bob hello"))
        val slow = CompletableDeferred<Unit>()
        rig.beforeRoomTakes = { slow.await() }

        backgroundScope.launch { rig.open() }
        runCurrent()
        rig.hears(ANN, admission("ann proof"), PING)
        val beforeRelease = rig.room.toList()
        slow.complete(Unit)
        runCurrent()

        assertAll(
            { assertEquals(emptyList(), beforeRelease, "rig: the hand-over was held up") },
            { assertEquals(listOf("ann hello", "bob hello", "ann proof").map(::admission) + PING, rig.room) },
        )
    }

    @Test
    fun `a room cancelled while the held frames are handed over does not stop the reader`() = runTest {
        val rig = rig(setOf(ANN))
        rig.hears(ANN, admission("hello"))
        rig.beforeRoomTakes = { CompletableDeferred<Unit>().await() }
        val opening = backgroundScope.async { rig.open() }
        runCurrent()
        rig.hears(ANN, MOVE)

        rig.beforeRoomTakes = {}
        opening.cancelAndJoin()
        runCurrent()

        assertEquals(listOf(MOVE), rig.room)
    }

    /** As a `MuxClientLoom` handle's stream does: it ends with its connection, and the healed one is another. */
    @Test
    fun `a stream that ended is followed by the one after it once the seam is woven again`() = runTest {
        val wire = Reconnecting()
        val rig = rig(wire, wire.peersSeam)
        rig.open()
        wire.say("1")
        wire.drop()
        runCurrent()
        val readingsAfterDrop = wire.readings

        wire.reconnect()
        wire.say("2")
        runCurrent()
        val heardBeforeAsked = rig.room.toList()
        rig.reader.readHealedStream()
        runCurrent()

        assertAll(
            { assertEquals(1, readingsAfterDrop, "a stream that ended is not read again unasked") },
            { assertEquals(listOf("1"), heardBeforeAsked, "rig: the second stream needs a reading of its own") },
            { assertEquals(listOf("1", "2"), rig.room) },
        )
    }

    /** The room can say the seam is healed before the reader has seen the old stream out. */
    @Test
    fun `a stream still being read out when the seam heals is finished and then followed`() = runTest {
        val wire = Reconnecting()
        val rig = rig(wire, wire.peersSeam)
        rig.open()
        val busy = CompletableDeferred<Unit>()
        rig.beforeRoomTakes = { busy.await() }
        wire.say("1")
        wire.say("2")
        runCurrent()

        wire.drop()
        wire.reconnect()
        wire.say("3")
        rig.reader.readHealedStream()
        runCurrent()
        busy.complete(Unit)
        runCurrent()

        assertEquals(listOf("1", "2", "3"), rig.room)
    }

    @Test
    fun `a reader that has stopped delivers nothing and opens no room`() = runTest {
        val rig = rig(setOf(ANN))
        rig.hears(ANN, admission("hello"))

        rig.reader.stop()
        rig.open()
        rig.hears(ANN, MOVE)
        val unread = SeamReader(FakeSeam())
        unread.stop()
        unread.openRoom({ rig.room += "late" }, backgroundScope)
        runCurrent()

        assertEquals(emptyList(), rig.room)
    }

    private class Rig(val test: TestScope, val wire: FakeSeam, val reader: SeamReader) {
        val lobby = mutableListOf<String>()
        val room = mutableListOf<String>()
        var beforeRoomTakes: suspend () -> Unit = {}

        suspend fun hears(from: PeerId, vararg frames: String) {
            frames.forEach { wire.deliver(from, it.encodeToByteArray()) }
            test.runCurrent()
        }

        suspend fun open() {
            reader.openRoom({ beforeRoomTakes(); room += it.decodeToString() }, test.backgroundScope)
            test.runCurrent()
        }
    }

    private fun TestScope.rig(others: Set<PeerId>): Rig {
        val wire = FakeSeam(selfId = ME, initialPeers = others + ME)
        return rig(wire, wire)
    }

    private fun TestScope.rig(wire: Seam, fake: FakeSeam): Rig {
        val rig = Rig(this, fake, SeamReader(wire))
        rig.reader.readFor({ rig.lobby += it.decodeToString() }, backgroundScope)
        runCurrent()
        return rig
    }

    /** A seam whose `incoming` is the current connection's, read from when it is collected, and ends with it. */
    private class Reconnecting(val peersSeam: FakeSeam = FakeSeam(selfId = ME, initialPeers = setOf(ME, ANN))) : Seam by peersSeam {
        private var connection = Spool<Swatch>(DeliveryPolicy.Reliable)
        var readings = 0
            private set

        override val incoming: Flow<Swatch> = flow {
            readings++
            emitAll(connection.incoming)
        }

        suspend fun say(text: String) = connection.deliver(Swatch(text.encodeToByteArray(), ANN, 0L))

        fun drop() = connection.close()

        fun reconnect() {
            connection = Spool(DeliveryPolicy.Reliable)
        }
    }

    private companion object {
        val ME = PeerId("me")
        val ANN = PeerId("ann")
        val BOB = PeerId("bob")
        const val STRANGERS = 64
        val LOBBY_FRAME = RoomFramePrefix.Lobby.byte.toInt().toChar() + "reopen"
        /** An application frame, so it must not start with the byte of any other kind. */
        const val MOVE = "move"
        const val PING = HeartbeatPartitionDetector.PING_PREFIX

        fun admission(text: String) = RoomFramePrefix.Admit.byte.toInt().toChar() + text
    }
}
