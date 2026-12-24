package us.tractat.kuilt.raft.test

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.raft.ClusterConfig
import us.tractat.kuilt.raft.LogEntry
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftNode
import us.tractat.kuilt.raft.raftNode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds

/**
 * The sim's bounded awaits report a timeout as theirs only when their OWN bound ran out (#4406).
 *
 * A node handed in through `nodeFactory` is consumer code, and its `propose` may run a `withTimeout`
 * of its own. That timeout reaches [MultiNodeRaftSim.proposeOnLeader]'s block while the test's job is
 * still active, so an `ensureActive()` in a by-type clause let it through and the sim reported
 * "proposeOnLeader timed out" with a state dump, blaming the cluster for the node's own failure.
 */
class MultiNodeRaftSimTimeoutOwnershipTest {

    @Test
    fun aTimeoutInsideTheProposeIsTheNodesNotTheAwaits() =
        runTest(StandardTestDispatcher(), timeout = RAFT_SIM_WEDGE_BACKSTOP) {
            val ids = listOf(NodeId("v1"), NodeId("v2"), NodeId("v3"))
            val cluster = ClusterConfig(voters = ids.toSet())
            var proposals = 0
            val sim = MultiNodeRaftSim(nodeIds = ids, scope = this, nodeScope = backgroundScope) { start ->
                val real = start.scope.raftNode(
                    cluster,
                    start.transport,
                    start.storage,
                    MULTI_NODE_SIM_BASE_CONFIG.copy(random = start.random),
                )
                object : RaftNode by real {
                    override suspend fun propose(command: ByteArray): LogEntry {
                        proposals++
                        return withTimeout(10.milliseconds) { awaitCancellation() }
                    }
                }
            }
            sim.awaitLeader()
            assertFailsWith<TimeoutCancellationException> { sim.proposeOnLeader(byteArrayOf(1)) }
            assertEquals(1, proposals, "the rig: the leader's propose ran, and ran once")
        }
}
