@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Spool
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.partition.RoomId
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Where a [SeamReader] delivers each frame, and what it does when its stream ends or a delivery sticks (#4334). */
class SeamReaderTest {

    @Test
    fun `the lobby hears everything until dismissed and the room everything from its opening`() = runTest {
        val rig = rig()

        rig.hears("1")
        rig.open()
        rig.hears("2")
        rig.reader.dismissLobby()
        rig.hears("3")

        assertAll(
            { assertEquals(listOf("1", "2"), rig.lobby, "the lobby") },
            { assertEquals(listOf("2", "3"), rig.room, "the room") },
        )
    }

    @Test
    fun `a stream that ended is followed by the one after it once the seam is woven again`() = runTest {
        val rig = rig()
        rig.open()
        rig.hears("1")
        rig.wire.drop()
        runCurrent()
        val readingsAfterDrop = rig.wire.readings

        rig.wire.reconnect()
        rig.hears("2")
        val heardBeforeAsked = rig.room.toList()
        rig.resumes()

        assertAll(
            { assertEquals(1, readingsAfterDrop, "a stream that ended is not read again unasked") },
            { assertEquals(listOf("1"), heardBeforeAsked, "rig: the second stream needs a reading of its own") },
            { assertEquals(listOf("1", "2"), rig.room) },
        )
    }

    /** The room can say the seam is healed before the reader has seen the old stream out. */
    @Test
    fun `a stream still being read out when the seam heals is finished and then followed`() = runTest {
        val rig = rig()
        rig.open()
        val busy = CompletableDeferred<Unit>()
        rig.beforeRoomTakes = { busy.await() }
        rig.hears("1", "2")

        rig.wire.drop()
        rig.wire.reconnect()
        rig.hears("3")
        rig.resumes()
        advanceTimeBy(LIMIT - 1.seconds)
        busy.complete(Unit)
        runCurrent()

        assertEquals(listOf("1", "2", "3"), rig.room)
    }

    /** The seam says [us.tractat.kuilt.core.SeamState.Woven] throughout, as one that heals between two looks does. */
    @Test
    fun `a delivery stuck on a dead connection is given up for the new one`() = runTest {
        val rig = rig()
        rig.open()
        rig.beforeRoomTakes = { if (it != "new") awaitCancellation() }
        rig.hears("1", "2", "3")

        rig.wire.drop()
        rig.wire.reconnect()
        rig.hears("new")
        rig.resumes()
        advanceTimeBy(LIMIT)
        val heardWithinLimit = rig.room.toList()
        runCurrent()

        assertAll(
            { assertEquals(emptyList(), heardWithinLimit, "the limit is given in full") },
            { assertEquals(listOf("new"), rig.room, "what was left of the dead connection's stream is not waited for") },
        )
    }

    @Test
    fun `each stuck delivery on a link that healed in place costs that one frame`() = runTest {
        val rig = rig()
        rig.open()
        rig.beforeRoomTakes = { if (it == "stuck") awaitCancellation() }
        rig.hears("1", "stuck", "2", "stuck", "3")

        rig.resumes()
        advanceTimeBy(LIMIT * 2 + 1.seconds)

        assertEquals(listOf("1", "2", "3"), rig.room)
    }

    /** Each frame takes less than the limit, and all of them together much more. */
    @Test
    fun `a slow consumer that keeps moving is not given up on`() = runTest {
        val rig = rig()
        rig.open()
        rig.beforeRoomTakes = { delay(LIMIT - 1.seconds) }
        val said = List(6) { "$it" }
        rig.hears(*said.toTypedArray())

        rig.resumes()
        advanceTimeBy(LIMIT * said.size)

        assertEquals(said, rig.room)
    }

    /** The limit runs out as the frame is taken, and by then the reader has gone on to the next one. */
    @Test
    fun `a frame taken just as the limit runs out does not cost the one after it`() = runTest {
        val rig = rig()
        rig.open()
        rig.beforeRoomTakes = { delay(LIMIT) }
        val said = List(6) { "$it" }
        rig.hears(*said.toTypedArray())

        rig.resumes()
        advanceTimeBy(LIMIT * (said.size + 1))

        assertEquals(said, rig.room)
    }

    @Test
    fun `back-pressure is left alone when no resume is waiting`() = runTest {
        val rig = rig()
        rig.open()
        rig.resumes().complete(Unit)
        runCurrent()
        val busy = CompletableDeferred<Unit>()
        rig.beforeRoomTakes = { busy.await() }
        rig.hears("1", "2")

        advanceTimeBy(LIMIT * 10)
        busy.complete(Unit)
        runCurrent()

        assertEquals(listOf("1", "2"), rig.room)
    }

    /** Each resume in place leaves the reader told of a stream it has not collected, so it looks once more at the end. */
    @Test
    fun `a stream that ends after several resumes in place is collected once more and its successor still is`() = runTest {
        val rig = rig()
        rig.open()
        repeat(3) { rig.resumes().complete(Unit) }
        runCurrent()
        val readingsInPlace = rig.wire.readings

        rig.wire.drop()
        runCurrent()
        val readingsAfterDrop = rig.wire.readings
        rig.wire.reconnect()
        rig.hears("new")
        rig.resumes()

        assertAll(
            { assertEquals(1, readingsInPlace, "a link that heals in place goes on being read") },
            { assertEquals(2, readingsAfterDrop, "one look at the stream that ended, not one for each resume") },
            { assertEquals(listOf("new"), rig.room) },
        )
    }

    @Test
    fun `a reader that has stopped delivers nothing and opens no room`() = runTest {
        val rig = rig()
        rig.hears("1")
        rig.reader.stop()
        rig.open()
        rig.hears("2")

        val unread = SeamReader(FakeSeam(), backgroundScope)
        unread.stop()
        unread.openRoom(onFailure = {}) { rig.room += "late" }
        runCurrent()

        assertAll(
            { assertEquals(listOf("1"), rig.lobby) },
            { assertEquals(emptyList(), rig.room) },
        )
    }

    /** One throw ends the only reader of the seam, so both the lobby and the room are told rather than left deaf (#4340). */
    @Test
    fun `a delivery that throws stops the reader and tells the lobby and the room why`() = runTest {
        val rig = rig()
        rig.open()
        rig.beforeLobbyTakes = { if (it == "bad") throw IllegalStateException("boom") }
        rig.hears("1", "bad", "2")
        rig.resumes()

        assertAll(
            { assertEquals(listOf("1"), rig.room, "nothing is delivered after the throw") },
            { assertEquals(listOf("boom"), rig.lobbyFailures.map { it.message }, "the lobby is told once") },
            { assertEquals(listOf("boom"), rig.roomFailures.map { it.message }, "the room is told once") },
            { assertEquals(1, rig.wire.readings, "a reader that failed is not started again by a resume") },
        )
    }

    @Test
    fun `a stream that throws stops the reader and tells the room why`() = runTest {
        val wire = object : Seam by FakeSeam(selfId = ME, initialPeers = setOf(ME, ANN)) {
            override val incoming: Flow<Swatch> = flow { throw IllegalStateException("stream broke") }
        }
        val reader = SeamReader(wire, backgroundScope)
        val failures = mutableListOf<Throwable>()
        reader.openRoom(onFailure = { failures += it }) { }
        runCurrent()

        assertEquals(listOf("stream broke"), failures.map { it.message })
    }

    @Test
    fun `a room opened on a reader that has already failed is told at once`() = runTest {
        val rig = rig()
        rig.beforeLobbyTakes = { throw IllegalStateException("boom") }
        rig.hears("1")
        val toldBeforeOpening = rig.roomFailures.toList()
        rig.open()

        assertAll(
            { assertEquals(listOf("boom"), rig.lobbyFailures.map { it.message }, "rig: the reader failed in the lobby") },
            { assertEquals(emptyList(), toldBeforeOpening) },
            { assertEquals(listOf("boom"), rig.roomFailures.map { it.message }) },
        )
    }

    /** The room's half of #4340: a reader that fails ends the room, which says why, rather than going quiet. */
    @Test
    fun `a room of either role whose reader fails ends and reports why`() = runTest {
        val outcomes = SessionRole.entries.associateWith { role ->
            val wire = FakeSeam(selfId = ME, initialPeers = setOf(ME, ANN))
            val reader = SeamReader(wire, backgroundScope)
            reader.readFor(onFailure = {}) { throw IllegalStateException("boom") }
            val room = roomOn(reader, role)
            val events = mutableListOf<MembershipEvent>()
            backgroundScope.launch { room.events.collect { events += it } }
            room.start()
            runCurrent()
            val stateBefore = wire.state.value

            wire.deliver(ANN, "hi".encodeToByteArray())
            runCurrent()

            Triple(stateBefore, events.filterIsInstance<MembershipEvent.Left>(), wire.state.value)
        }

        assertAll(
            *outcomes.flatMap { (role, outcome) ->
                val (before, left, after) = outcome
                listOf(
                    { assertEquals(SeamState.Woven, before, "rig: the $role room was running before the throw") },
                    {
                        val reason = left.singleOrNull { it.peerId == ME }?.reason
                        assertTrue(reason is LeaveReason.Error && "boom" in reason.message, "the $role room says it ended, and why: $left")
                    },
                    {
                        val reason = (after as? SeamState.Torn)?.reason
                        assertTrue(reason is CloseReason.Error && "boom" in reason.throwable.message.orEmpty(), "the $role room closed its seam on the error: $after")
                    },
                )
            }.toTypedArray(),
        )
    }

    /**
     * The room's side of the rule that nothing is held for it: what it sends next invites an answer, so
     * [SeamRoom.start] must not return, or let another coroutine run, with the room still closed.
     */
    @Test
    fun `a room of either role is open by the time start returns`() = runTest {
        val notOpen = SessionRole.entries.filter { role ->
            val reader = SeamReader(FakeSeam(selfId = ME, initialPeers = setOf(ME, ANN)), backgroundScope)
            roomOn(reader, role).start()
            runCatchingCancellable { reader.openRoom(onFailure = {}) { } }.isSuccess
        }

        assertEquals(emptyList(), notOpen, "a seam is read for one room, so an open one refuses another")
    }

    private suspend fun TestScope.roomOn(reader: SeamReader, role: SessionRole) = SeamRoom(
        reader = reader,
        role = role,
        admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()).takeIf { role == SessionRole.Host },
        scope = backgroundScope,
        clock = virtualClock(),
        device = RoomDevice.of(fakeKeyStore(0), actAs = ActAs.Device),
        heartbeatConfig = HeartbeatConfig(),
        roomId = RoomId("room-1"),
    )

    private class Rig(private val test: TestScope, val wire: Reconnecting) {
        val reader = SeamReader(wire, test.backgroundScope)
        val lobby = mutableListOf<String>()
        val room = mutableListOf<String>()
        var beforeRoomTakes: suspend (String) -> Unit = {}

        val lobbyFailures = mutableListOf<Throwable>()
        val roomFailures = mutableListOf<Throwable>()
        var beforeLobbyTakes: suspend (String) -> Unit = {}

        fun open() = reader.openRoom(onFailure = { roomFailures += it }) { frame ->
            val text = frame.decodeToString()
            beforeRoomTakes(text)
            room += text
        }

        suspend fun hears(vararg frames: String) {
            frames.forEach { wire.say(it) }
            test.runCurrent()
        }

        /** A resume on the healed seam, waiting for the far side's answer until the returned deferred completes. */
        fun resumes(): CompletableDeferred<Unit> {
            val answered = CompletableDeferred<Unit>()
            test.backgroundScope.launch { reader.readingHealedStream(LIMIT) { answered.await() } }
            test.runCurrent()
            return answered
        }
    }

    private fun TestScope.rig(): Rig = Rig(this, Reconnecting()).also { rig ->
        rig.reader.readFor(onFailure = { rig.lobbyFailures += it }) { frame ->
            val text = frame.decodeToString()
            rig.beforeLobbyTakes(text)
            rig.lobby += text
        }
        runCurrent()
    }

    /**
     * A seam whose `incoming` is the current connection's, read from when it is collected, and ends with it,
     * as a `MuxClientLoom` handle's does. Until [drop], it is also any seam that heals in place.
     */
    private class Reconnecting : Seam by FakeSeam(selfId = ME, initialPeers = setOf(ME, ANN)) {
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
        val LIMIT = 5.seconds
    }
}
