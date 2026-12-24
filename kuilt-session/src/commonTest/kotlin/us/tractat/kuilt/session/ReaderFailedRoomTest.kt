@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.session.partition.RoomId
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** How a joiner's room ends when its [SeamReader] fails, beside its other endings (#4340). */
class ReaderFailedRoomTest {

    /**
     * A reader that has failed tells a room as it opens, and on an eager dispatcher the room ends inside
     * [SeamRoom.start], before `start` has launched its loops. Those loops must not run on the ended room.
     */
    @Test
    fun `a room whose reader failed before it opened runs none of its loops`() = runTest {
        val roomJob = Job(backgroundScope.coroutineContext[Job])
        val eager = CoroutineScope(backgroundScope.coroutineContext + roomJob + UnconfinedTestDispatcher(testScheduler))
        val wire = FakeSeam(selfId = ME, initialPeers = setOf(ME, HOST))
        val reader = SeamReader(wire, eager)
        reader.readFor(onFailure = {}) { throw IllegalStateException("boom") }
        wire.deliver(HOST, "hi".encodeToByteArray())
        // With somewhere to weave again, a torn watcher left running would set out to resume the ended room.
        val room = joinerOn(reader, eager, reweave = { FakeSeam(selfId = ME, initialPeers = setOf(ME, HOST)) })
        val events = mutableListOf<MembershipEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { room.events.collect { events += it } }

        room.start()
        advanceTimeBy(HEARTBEAT.reconnectWindow * 2)
        runCurrent()

        assertAll(
            { assertEquals(listOf(MembershipEvent.Left::class), events.map { it::class }, "the room's one event is its ending: $events") },
            { assertEquals(emptyList(), wire.broadcasts.map { it.decodeToString() }, "an ended room says no Hello") },
            { assertEquals(emptyList(), roomJob.children.filter { it.isActive }.toList(), "nothing of the ended room is left running") },
        )
    }

    /** The same rule from the other side: a room left before it starts starts nothing. */
    @Test
    fun `a room left before it starts runs none of its loops`() = runTest {
        val roomJob = Job(backgroundScope.coroutineContext[Job])
        val scope = CoroutineScope(backgroundScope.coroutineContext + roomJob)
        val wire = FakeSeam(selfId = ME, initialPeers = setOf(ME, HOST))
        val room = joinerOn(SeamReader(wire, scope), scope)
        room.leave()

        room.start()
        advanceTimeBy(HEARTBEAT.reconnectWindow * 2)
        runCurrent()

        assertEquals(emptyList(), roomJob.children.filter { it.isActive }.toList(), "nothing of the left room is running")
    }

    /** Which of two endings claimed first, and the one that arrives in its window. */
    private enum class Rival(val claim: String, val terminal: (MembershipEvent) -> Boolean) {
        HostLost("host-lost", { it is MembershipEvent.HostLost }),
        Superseded("superseded", { it is MembershipEvent.Left && it.reason is LeaveReason.Superseded }),
        AdmissionFailed("admission-failed", { it is MembershipEvent.AdmissionFailed }),
    }

    private suspend fun SeamRoom.endFor(rival: Rival) = when (rival) {
        Rival.HostLost -> markHostLostForTest(Instant.fromEpochMilliseconds(0L), FailureReason.Unrecoverable)
        Rival.Superseded -> endSupersededForTest(PeerId("successor"))
        Rival.AdmissionFailed -> failAdmissionForTest(AdmissionFailure.TimedOut, Instant.fromEpochMilliseconds(0L))
    }

    private class Ended(val events: List<MembershipEvent>) {
        val terminal = events.filter { it is MembershipEvent.HostLost || it is MembershipEvent.AdmissionFailed || (it is MembershipEvent.Left && it.peerId == ME) }
    }

    /** A joiner whose reader throws on the frame `failReader` delivers; [order] says what ends it, and when. */
    private suspend fun TestScope.endedRoom(order: suspend (room: SeamRoom, failReader: suspend () -> Unit) -> Unit): Ended {
        val wire = FakeSeam(selfId = ME, initialPeers = setOf(ME, HOST))
        val reader = SeamReader(wire, backgroundScope)
        reader.readFor(onFailure = {}) { throw IllegalStateException("boom") }
        val room = joinerOn(reader, backgroundScope)
        val events = mutableListOf<MembershipEvent>()
        backgroundScope.launch { room.events.collect { events += it } }
        room.start()
        runCurrent()
        order(room) {
            wire.deliver(HOST, "hi".encodeToByteArray())
            runCurrent()
        }
        runCurrent()
        return Ended(events)
    }

    @Test
    fun `an ending claimed first is kept when the reader fails in its window`() = runTest {
        val outcomes = Rival.entries.associateWith { rival ->
            var claimed = emptyList<String>()
            endedRoom { room, failReader ->
                room.endingClaimedForTest = { ending ->
                    claimed = claimed + ending
                    if (ending == rival.claim) failReader()
                }
                room.endFor(rival)
            }.let { it to claimed }
        }

        assertAll(
            *outcomes.flatMap { (rival, outcome) ->
                val (ended, claimed) = outcome
                listOf(
                    { assertEquals(listOf(rival.claim), claimed, "rig: $rival claimed, and the reader's ending did not") },
                    { assertEquals(1, ended.terminal.size, "$rival: one ending: ${ended.terminal}") },
                    { assertEquals(true, ended.terminal.singleOrNull()?.let(rival.terminal), "$rival: its own ending: ${ended.terminal}") },
                )
            }.toTypedArray(),
        )
    }

    @Test
    fun `a reader failure claimed first is kept when another ending arrives in its window`() = runTest {
        val outcomes = Rival.entries.associateWith { rival ->
            var claimed = emptyList<String>()
            endedRoom { room, failReader ->
                room.endingClaimedForTest = { ending ->
                    claimed = claimed + ending
                    if (ending == READER_FAILED_CLAIM) room.endFor(rival)
                }
                failReader()
            }.let { it to claimed }
        }

        assertAll(
            *outcomes.flatMap { (rival, outcome) ->
                val (ended, claimed) = outcome
                listOf(
                    { assertEquals(listOf(READER_FAILED_CLAIM), claimed, "rig: the reader's ending claimed, and $rival did not") },
                    {
                        val reason = (ended.terminal.singleOrNull() as? MembershipEvent.Left)?.reason
                        assertEquals(true, reason is LeaveReason.Error, "$rival: the one ending is the reader's: ${ended.terminal}")
                    },
                )
            }.toTypedArray(),
        )
    }

    private suspend fun TestScope.joinerOn(
        reader: SeamReader,
        scope: CoroutineScope,
        reweave: (suspend () -> us.tractat.kuilt.core.Seam)? = null,
    ) = SeamRoom(
        reader = reader,
        role = SessionRole.Joiner,
        scope = scope,
        clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) },
        device = RoomDevice.of(fakeKeyStore(0), actAs = ActAs.Device),
        heartbeatConfig = HEARTBEAT,
        roomId = RoomId("room-1"),
        reweave = reweave?.let { weave -> suspend { reader.seam.viewOf(weave()) } },
    )

    private companion object {
        val ME = PeerId("me")
        val HOST = PeerId("host")
        val HEARTBEAT = HeartbeatConfig()
        const val READER_FAILED_CLAIM = "reader-failed"
    }
}
