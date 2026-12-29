@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The host sees a leave as it arrives and frees the seat, long before the reconnect window ends (#4843).
 *
 * The window is an hour here, so no detector can free a seat in its place.
 */
class LeaveFreesSeatTest {

    @Test
    fun `a leave frees the seat at once`() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val t = seated(seatCount = 2, HOUR_WINDOW)
        advance(1.seconds)
        assertTrue(t.xavierIsSeated(), "rig: he is seated before he leaves")

        t.xavierBoard.declareVacate()
        advance(FRAME_TIME)

        assertEquals(setOf(t.table.hostId), t.voters())
    }

    /** The host was busy when he left, so he could take it back. Then he leaves for good. */
    @Test
    fun `a second leave frees the seat of a player who took the first one back`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val t = seated(seatCount = 3, HOUR_WINDOW)
            val commit = CompletableDeferred<Unit>()
            t.table.node.onChange = { commit.await() }
            t.table.session.lose(t.table.peers.first())
            advance(FRAME_TIME)
            assertEquals(1, t.table.node.attempts.size, "rig: Ada's eviction is in flight")

            t.xavierBoard.declareVacate()
            advance(FRAME_TIME)
            t.xavierBoard.declarePresent()
            advance(FRAME_TIME)
            commit.complete(Unit)
            advance(FRAME_TIME)
            val afterTheFirst = t.voters()

            t.xavierBoard.declareVacate()
            advance(FRAME_TIME)

            assertAll(
                { assertEquals(setOf(t.table.hostId, t.xavier), afterTheFirst, "rig: he took the first leave back") },
                { assertEquals(setOf(t.table.hostId), t.voters(), "and the second one frees his seat") },
            )
        }

    /** Only a leader can free a seat. One that does not lead goes on watching the seat, and frees it once it leads. */
    @Test
    fun `a leave while the host does not lead frees the seat once it leads`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val t = seated(seatCount = 2, fastLivenessConfig())
            t.table.node.setRole(RaftRole.Follower)

            t.xavierBoard.declareVacate()
            advance(PAST_THE_WINDOW)
            val whileFollowing = t.voters()
            val watching = t.table.session.livenessMonitor?.detectorJobForTest(t.xavier)?.isActive
            t.table.node.setRole(RaftRole.Leader)
            advance(PAST_THE_WINDOW * 2)

            assertAll(
                { assertEquals(setOf(t.table.hostId, t.xavier), whileFollowing, "rig: a host that does not lead evicts nobody") },
                { assertEquals(true, watching, "and it still watches him") },
                { assertEquals(setOf(t.table.hostId), t.voters(), "so his seat is free once the host leads") },
            )
        }

    private class Seated(val table: RiggedTable, val xavierBoard: GamePresence) {
        val xavier: NodeId = table.peers.last()

        fun voters(): Set<NodeId> = table.node.membership.value.voters

        fun xavierIsSeated(): Boolean = xavier in voters()
    }

    /** A full table of [seatCount], with Xavier in the last seat. */
    private suspend fun TestScope.seated(seatCount: Int, livenessConfig: HeartbeatConfig): Seated {
        val boards = mutableListOf<GamePresence>()
        val table = riggedTable(seatCount, seated = seatCount, ReturnPolicy.FullMembership, livenessConfig = livenessConfig) { raw, seed ->
            boards += liveBoard(raw, seed)
            NodeId(raw.selfId.value)
        }
        return Seated(table, assertNotNull(boards.lastOrNull(), "rig: Xavier has a board"))
    }

    private companion object {
        val HOUR_WINDOW = HeartbeatConfig(interval = 5.milliseconds, timeout = 10.milliseconds, reconnectWindow = 1.hours)
    }
}
