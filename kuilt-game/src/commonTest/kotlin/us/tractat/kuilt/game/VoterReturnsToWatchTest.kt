@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A voter leaves and comes back through [gameSpectate] while the host still has him seated (#3684).
 *
 * He asked for the gallery, so coming back does not take his vacate back: his seat goes, and then he
 * gets a place in the gallery. He is never a voter and a learner at once. [GamePresenceRejoinTest] has
 * the easier order, where his seat came free before he returned.
 */
class VoterReturnsToWatchTest {

    /** His vacate waits behind Ada's eviction, which is held, and he is back before the loop reaches it. */
    @Test
    fun `his queued vacate still frees his seat and then he is in the gallery`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val t = seated(seatCount = 3, maxSpectators = 1)
            val ada = t.table.peers.first()
            val commit = CompletableDeferred<Unit>()
            t.table.node.onChange = { commit.await() }
            t.table.session.lose(ada)
            advance(FRAME_TIME)
            assertEquals(1, t.table.node.attempts.size, "rig: Ada's eviction is in flight")

            leave(t)
            returnToWatch(t)
            assertTrue(t.xavier in t.table.node.membership.value.voters, "rig: he is seated as he comes back")

            commit.complete(Unit)
            advance(FRAME_TIME)

            t.assertOnlyWatching(voters = setOf(t.table.hostId))
        }

    /** His link went and he never said that he leaves. A spectator answers no pings, so his detector loses him, and that frees the seat. */
    @Test
    fun `a voter who did not leave is in the gallery once his detector loses him`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val t = seated(seatCount = 2, maxSpectators = 1)
            t.oldSeam.close()
            returnToWatch(t)
            assertTrue(t.xavier in t.table.node.membership.value.voters, "rig: he is seated as he comes back")

            advance(PAST_THE_WINDOW)

            t.assertOnlyWatching(voters = setOf(t.table.hostId))
        }

    /**
     * With no liveness monitor nobody acts on a leave, so he keeps the seat he had. He takes no place in
     * the gallery for it: the one place there is goes to the next spectator.
     */
    @Test
    fun `with no monitor he keeps his seat and the gallery its place`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val t = seated(seatCount = 2, maxSpectators = 1, livenessConfig = null)
            leave(t)
            returnToWatch(t)
            advance(PAST_THE_WINDOW)
            val whileAlone = t.table.node.membership.value
            val turnedAwayWhileAlone = t.turnedAway

            val spectator = spectatingPeer(t.table.loom.join(InMemoryTag("spectator")), seed = 9L)
            advance(UNTIL_TURNED_AWAY)

            assertAll(
                { assertEquals(setOf(t.table.hostId, t.xavier), whileAlone.voters, "he keeps his seat") },
                { assertEquals(emptySet(), whileAlone.learners, "and is not in the gallery as well") },
                { assertEquals(setOf(spectator), t.table.node.membership.value.learners, "whose place is still free") },
                { assertFalse(turnedAwayWhileAlone, "and he was not turned away while it was") },
                { assertTrue(t.turnedAway, "a gallery the newcomer filled does turn him away, waiting or not") },
            )
        }

    /** A closed gallery turns him away. It does not wait for his seat to come free. */
    @Test
    fun `a closed gallery turns him away while he is still seated`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val t = seated(seatCount = 2, maxSpectators = 0)
            t.oldSeam.close()
            returnToWatch(t)
            advance(UNTIL_TURNED_AWAY)

            assertAll(
                { assertTrue(t.xavier in t.table.node.membership.value.voters, "rig: he is still seated") },
                { assertTrue(t.turnedAway, "gameSpectate says the gallery is closed") },
            )
        }

    private class Seated(val table: RiggedTable, val oldSeam: Seam, val oldBoard: GamePresence) {
        val xavier = NodeId(oldSeam.selfId.value)
        /** His [gameSpectate] threw [SpectatorsClosedException]. */
        var turnedAway = false

        val hostPresence = assertNotNull(table.session.lobbyPresence, "rig: the host has a lobby presence")

        fun assertOnlyWatching(voters: Set<NodeId>) {
            val config = table.node.membership.value
            assertAll(
                { assertEquals(voters, config.voters, "his seat is free") },
                { assertEquals(setOf(xavier), config.learners, "and he is in the gallery") },
                {
                    assertEquals(
                        emptyList(),
                        table.node.attempts.filter { (it.voters intersect it.learners).isNotEmpty() },
                        "nobody was ever a voter and a learner at once",
                    )
                },
                { table.hostScope.assertSurvived() },
            )
        }
    }

    /** A full table of [seatCount], with Xavier in the last seat. */
    private suspend fun TestScope.seated(
        seatCount: Int,
        maxSpectators: Int,
        livenessConfig: HeartbeatConfig? = fastLivenessConfig(),
    ): Seated {
        val boards = mutableListOf<Pair<Seam, GamePresence>>()
        val table = riggedTable(seatCount, seated = seatCount, ReturnPolicy.FullMembership, maxSpectators, livenessConfig) { raw, seed ->
            boards += raw to liveBoard(raw, seed)
            NodeId(raw.selfId.value)
        }
        val (seam, board) = boards.last()
        return Seated(table, seam, board)
    }

    private suspend fun TestScope.leave(t: Seated) {
        t.oldBoard.declareVacate()
        advance(FRAME_TIME)
        assertTrue(t.oldBoard.replica in t.hostPresence.vacaters(), "rig: the host sees him vacating")
        t.oldSeam.close()
    }

    /** He comes back through the real [gameSpectate], and the host sees what he asked for. */
    private suspend fun TestScope.returnToWatch(t: Seated) {
        val seam = t.table.loom.weave(Rendezvous.Existing(InMemoryTag("again"), selfId = t.oldSeam.selfId))
        backgroundScope.launch {
            try {
                backgroundScope.gameSpectate(
                    seam,
                    raftConfig = fastRaftConfig(seed = 7L),
                    presenceClock = monotonic(),
                    presenceRandom = Random(7L),
                    presenceWallClock = virtualWallClock(),
                )
            } catch (_: SpectatorsClosedException) {
                t.turnedAway = true
            }
        }
        advance(FRAME_TIME)
        assertTrue(t.oldBoard.replica in t.hostPresence.spectators(), "rig: the host sees him as a spectator")
    }

    private companion object {
        /** A closed gallery is an answer once no leader has spoken for an election timeout. */
        val UNTIL_TURNED_AWAY = fastRaftConfig(seed = 7L).electionTimeoutMax + FRAME_TIME
    }
}
