@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.raft.ClusterConfig
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.raft.test.FakeRaftNode
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds

/**
 * A spectator whose declaration is on the host's board before he shows in `peers` gets no seat, in whatever order the host's
 * coroutines run (#4828). On a thread pool the one that carries `peers` can be first.
 */
class DeclaredSpectatorSeatTest {

    @Test
    fun `a declared spectator is not seated`() = repeat(200) { order ->
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val net = PresenceNet(backgroundScope)
            val board = GamePresence(net.open("host"), backgroundScope, true, monotonic(), Random(1), STOPPED_WALL_CLOCK)
            val watcher = GamePresence(net.open("x"), backgroundScope, true, monotonic(), Random(2), STOPPED_WALL_CLOCK)
            val self = NodeId("host")
            val node = RiggedNode(FakeRaftNode(self, initialRole = RaftRole.Leader, initialMembership = ClusterConfig.ofVoters(setOf(self))))
            val membership = HostMembership(node, self)
            val peers = MutableStateFlow(setOf(PeerId("host")))
            val seam = object : Seam by net.open("unused") {
                override val peers = peers
            }
            val pool = AnyOrder(Random(order))
            val scope = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext.job) + pool)
            scope.launch { admitVotersUntil(seam, membership, target = 2, board) }
            pool.runAll()

            watcher.declareSpectate()
            advance(1.seconds)
            assertEquals(setOf(ReplicaId("x")), board.spectators(), "rig: the host's board has it")
            peers.value = setOf(PeerId("host"), PeerId("x"))
            pool.runAll()

            assertFalse(NodeId("x") in membership.voters.value, "order $order")
            scope.cancel()
            pool.runAll()
        }
    }

    /** Runs what is queued in any order, as threads may. */
    private class AnyOrder(private val random: Random) : CoroutineDispatcher() {
        private val queue = mutableListOf<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue += block
        }

        fun runAll() {
            while (queue.isNotEmpty()) queue.removeAt(random.nextInt(queue.size)).run()
        }
    }
}
