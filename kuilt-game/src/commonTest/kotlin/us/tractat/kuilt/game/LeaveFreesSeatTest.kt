@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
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

    /** Two leaves with a "present" between them, all before the watcher runs: the second is still news to it. */
    @Test
    fun `a leave that follows another at once is reported`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val t = seated(seatCount = 2, livenessConfig = null)
            val seen = mutableListOf<Set<String>>()
            backgroundScope.launch { t.xavierBoard.vacating.collect { leaves -> seen += leaves.keys.map { it.value }.toSet() } }
            runCurrent()

            t.xavierBoard.declareVacate()
            runCurrent()
            t.xavierBoard.declarePresent()
            t.xavierBoard.declareVacate()
            runCurrent()

            assertEquals(listOf(emptySet(), setOf(t.xavier.value), setOf(t.xavier.value)), seen)
        }

    /** Only a leader can free a seat. One that does not lead yet goes on watching the seat, and frees it once it leads. */
    @Test
    fun `a leave while the host does not lead frees the seat once it leads`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val t = seated(seatCount = 2, fastLivenessConfig())
            t.table.node.setRole(RaftRole.Follower)

            t.xavierBoard.declareVacate()
            advance(FRAME_TIME)
            val whileFollowing = t.voters()
            t.table.node.setRole(RaftRole.Leader)
            advance(PAST_THE_WINDOW)

            assertAll(
                { assertEquals(setOf(t.table.hostId, t.xavier), whileFollowing, "rig: a host that does not lead evicts nobody") },
                { assertEquals(setOf(t.table.hostId), t.voters(), "his seat is free one window after the host leads") },
            )
        }

    /** A host that never leads frees nothing. It tries no change, and watches the seat for as long as it is there. */
    @Test
    fun `a host that never leads leaves the seat alone and goes on watching it`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val t = seated(seatCount = 2, fastLivenessConfig())
            t.table.node.setRole(RaftRole.Follower)

            t.xavierBoard.declareVacate()
            val watched = (1..WINDOWS).map {
                advance(PAST_THE_WINDOW)
                t.table.session.livenessMonitor?.detectorJobForTest(t.xavier)?.isActive
            }

            assertAll(
                { assertEquals(setOf(t.table.hostId, t.xavier), t.voters(), "he keeps his seat") },
                { assertEquals(emptyList(), t.table.node.attempts, "the host asks for no change") },
                { assertEquals(List(WINDOWS) { true }, watched, "and a detector watches him after each window") },
                { t.table.hostScope.assertSurvived() },
            )
        }

    private class Seated(val table: RiggedTable, val xavierBoard: GamePresence) {
        val xavier: NodeId = table.peers.last()

        fun voters(): Set<NodeId> = table.node.membership.value.voters

        fun xavierIsSeated(): Boolean = xavier in voters()
    }

    /** A full table of [seatCount], with Xavier in the last seat. */
    private suspend fun TestScope.seated(seatCount: Int, livenessConfig: HeartbeatConfig?): Seated {
        val boards = mutableListOf<GamePresence>()
        val table = riggedTable(seatCount, seated = seatCount, ReturnPolicy.FullMembership, livenessConfig = livenessConfig) { raw, seed ->
            boards += liveBoard(raw, seed)
            NodeId(raw.selfId.value)
        }
        return Seated(table, assertNotNull(boards.lastOrNull(), "rig: Xavier has a board"))
    }

    private companion object {
        const val WINDOWS = 5

        val HOUR_WINDOW = HeartbeatConfig(interval = 5.milliseconds, timeout = 10.milliseconds, reconnectWindow = 1.hours)
    }
}
