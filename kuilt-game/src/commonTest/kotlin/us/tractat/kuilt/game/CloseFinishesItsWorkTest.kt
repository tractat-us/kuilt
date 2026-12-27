package us.tractat.kuilt.game

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.NamedMux
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.test.FakeRaftNode
import us.tractat.kuilt.session.LeaveReason
import us.tractat.kuilt.session.Room
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertIsNot
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

private val STEP = 2.milliseconds

/** A [Seam] whose close suspends first. With no suspension point, a cancelled caller would close it anyway. */
private class SlowCloseSeam(private val fake: FakeSeam) : Seam by fake {
    override suspend fun close(reason: CloseReason) {
        delay(STEP)
        fake.close(reason)
    }
}

/** A [Room] whose leave suspends first, for the same reason as [SlowCloseSeam]. */
private class SlowLeaveRoom(private val room: Room) : Room by room {
    override suspend fun leave(reason: LeaveReason) {
        delay(STEP)
        room.leave(reason)
    }
}

/**
 * [GameSession.close] and [RoomGameSession.close] do all of their work whatever happens to the caller,
 * and whatever the node's own close does (#3027).
 */
class CloseFinishesItsWorkTest {

    private class Table(val node: RiggedNode, val seam: FakeSeam, val session: GameSession) {
        var nodeClosed = false

        fun assertAllClosed() = assertAll(
            { assertTrue(nodeClosed, "the node's close ran to its end") },
            { assertIs<SeamState.Torn>(seam.state.value, "the fabric is closed") },
        )
    }

    private fun TestScope.table(): Table {
        val seam = FakeSeam()
        val slow = SlowCloseSeam(seam)
        val node = RiggedNode(FakeRaftNode(NodeId(seam.selfId.value)))
        val table = Table(node, seam, GameSession(node, slow, NamedMux(slow, backgroundScope)))
        node.onClose = {
            delay(STEP)
            table.nodeClosed = true
        }
        assertIsNot<SeamState.Torn>(seam.state.value, "rig: the fabric is open")
        return table
    }

    /** Runs [close] in a job that was cancelled before the call, and returns once that job has ended. */
    private suspend fun CoroutineScope.fromACancelledJob(close: suspend () -> Unit) {
        var cancelledFirst = false
        launch {
            coroutineContext.job.cancel()
            cancelledFirst = coroutineContext.job.isCancelled
            close()
        }.join()
        assertTrue(cancelledFirst, "rig: the job was cancelled before the call")
    }

    @Test
    fun `a cancelled job still closes the node and the fabric`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = table()

            fromACancelledJob { table.session.close() }

            table.assertAllClosed()
        }

    @Test
    fun `a caller that times out during the close still closes the node and the fabric`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = table()

            assertFailsWith<TimeoutCancellationException> { withTimeout(STEP / 2) { table.session.close() } }

            table.assertAllClosed()
        }

    @Test
    fun `a node whose close throws still has its fabric closed`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = table()
            table.node.onClose = { error("node close failed") }

            val failure = assertFailsWith<IllegalStateException> { table.session.close() }

            assertAll(
                { assertEquals("node close failed", failure.message, "the caller gets the node's failure") },
                { assertIs<SeamState.Torn>(table.seam.state.value, "the fabric is closed") },
            )
        }

    private class RoomTable(val node: RiggedNode, val probe: Seam, val session: RoomGameSession)

    private suspend fun TestScope.roomTable(): RoomTable {
        val room = adopt3PeerMeshRoom(backgroundScope, fastHeartbeat) { Instant.fromEpochMilliseconds(0L) }.hostRoom
        val probe = room.channel("probe")
        val node = RiggedNode(FakeRaftNode(NodeId(room.selfId.value)))
        val session = RoomGameSession(node, SlowLeaveRoom(room), NamedMux(room.channel("app"), backgroundScope), lobby = null)
        assertIsNot<SeamState.Torn>(probe.state.value, "rig: the room is live")
        return RoomTable(node, probe, session)
    }

    @Test
    fun `a cancelled job still leaves the room`() =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            val table = roomTable()

            fromACancelledJob { table.session.close() }

            assertIs<SeamState.Torn>(table.probe.state.value, "the room was left")
        }

    @Test
    fun `a node whose close throws still has its room left`() =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            val table = roomTable()
            table.node.onClose = { error("node close failed") }

            val failure = assertFailsWith<IllegalStateException> { table.session.close() }

            assertAll(
                { assertEquals("node close failed", failure.message, "the caller gets the node's failure") },
                { assertIs<SeamState.Torn>(table.probe.state.value, "the room was left") },
            )
        }
}
