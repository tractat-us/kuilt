@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/**
 * A voter vacates, restarts, and is back before the eviction loop reaches his vacate, so he keeps his
 * seat (#3684).
 *
 * He comes back through [gameJoin], as a **new** [GamePresence] on a new link under the same peer id.
 * `StaleDetectorEvictionTest` covers the same board taking its own vacate back. The new board starts
 * empty, which puts two things in the take-back's way:
 * - It numbers its deltas from 1 again, so the host must not drop them as duplicates (#3692).
 * - His device's wall clock went back meanwhile, so its first declaration loses to the old vacate. He has to hear
 *   of that vacate and declare again above it.
 *
 * The host is held in the middle of evicting Ada, which keeps the loop from Xavier's vacate until the
 * test lets it go. Everything happens within a few [FRAME_TIME]s, long before anti-entropy or a loss
 * window could change the answer.
 */
class RejoinBeforeEvictionTest {

    @Test
    fun `a voter who rejoins through gameJoin keeps his seat`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val boards = mutableListOf<Pair<Seam, GamePresence>>()
            val table = riggedTable(seatCount = 3, seated = 3, ReturnPolicy.FullMembership) { raw, seed ->
                boards += raw to liveBoard(raw, seed)
                NodeId(raw.selfId.value)
            }
            val (ada, xavier) = table.peers
            val (oldSeam, oldBoard) = boards.last()
            val monitor = assertNotNull(table.session.livenessMonitor, "rig: the host monitors its voters")
            val hostPresence = assertNotNull(table.session.lobbyPresence, "rig: the host has a lobby presence")
            fun vacating() = xavier.value in hostPresence.vacaters().map { it.value }

            // Ada's eviction is held before it commits, and the loop with it.
            val commit = CompletableDeferred<Unit>()
            table.node.onChange = { commit.await() }
            table.session.lose(ada)
            advance(FRAME_TIME)
            assertEquals(1, table.node.attempts.size, "rig: Ada's eviction is in flight")

            // Xavier leaves, and the watcher's two steps follow: his detector stops, his vacate is queued.
            val stopped = assertNotNull(monitor.detectorJobForTest(xavier), "rig: a detector watches Xavier")
            oldBoard.declareVacate()
            advance(FRAME_TIME)
            assertTrue(vacating(), "rig: the host sees Xavier vacating when his vacate is queued")
            stopped.cancel()
            monitor.requestEvictionForTest(EvictionRequest.Vacated(xavier))
            oldSeam.close()
            advance(FRAME_TIME)
            assertTrue(vacating(), "rig: and still does once his old link is gone")

            val newSeam = table.loom.weave(Rendezvous.Existing(InMemoryTag("xavier-again"), selfId = PeerId(xavier.value)))
            assertEquals(xavier.value, newSeam.selfId.value, "rig: he is back under the same id")
            backgroundScope.launch {
                backgroundScope.gameJoin(
                    newSeam,
                    raftConfig = fastRaftConfig(seed = REJOIN_SEED),
                    presenceClock = monotonic(),
                    presenceRandom = Random(REJOIN_SEED),
                    presenceWallClock = STOPPED_WALL_CLOCK,
                )
            }
            advance(FRAME_TIME)
            val vacatingWhenActedOn = vacating()

            commit.complete(Unit)
            advance(FRAME_TIME)
            val rewatched = monitor.detectorJobForTest(xavier)
            val voters = table.node.membership.value.voters

            assertAll(
                { assertFalse(vacatingWhenActedOn, "his take-back reached the host before the loop acted") },
                { assertEquals(setOf(table.hostId, xavier), voters, "so he keeps his seat, and Ada is gone") },
                { assertNotSame(stopped, rewatched, "and the loop starts a detector for him again") },
                { assertTrue(rewatched?.isActive == true, "which is running") },
            )
        }

    private companion object {
        const val REJOIN_SEED = 9L
    }
}
