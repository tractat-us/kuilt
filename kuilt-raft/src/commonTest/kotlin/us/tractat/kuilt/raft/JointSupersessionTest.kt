@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * §6: on an ordinary voter change, a joint entry is superseded once, by the leader. A follower that
 * learns the `Joint` committed adds nothing of its own.
 *
 * Every follower passes through that moment on the happy path, because its commit window is bounded by
 * `leaderCommit` and not by its own log:
 *
 *  1. The leader commits `Joint@J`. Inside that very `advanceCommit(J)` call, after
 *     `currentCommitIndex = J` is stored, it appends `Simple(C_new)@S` and ships it.
 *  2. So the AppendEntries carrying `S` carries `leaderCommit == J`.
 *  3. The follower appends the batch first, which makes `membershipState` `Simple(C_new)`, and only then
 *     calls `advanceCommit(J)`. That window holds the `Joint` alone, so `onConfigCommitted` is handed it.
 *
 * **A follower does not always hold the `Simple` by then.** This KDoc used to say it did, and that was
 * true while a batch was the leader's whole tail. Since #2150 a batch is cut to the transport's budget,
 * so it can end at the `Joint`. `membershipState` is then still `Joint`, and a check on it alone lets the
 * follower write a `Simple(C_new)` where the leader has a client's command (#4654). `onConfigCommitted`
 * therefore asks first whether this node leads. [FollowerJointCommitTest] pins that case, and
 * [JointTransitionExplorationTest] searches for others.
 *
 * ## What reddens this test
 *
 * On this trajectory either check in `onConfigCommitted` is enough: the role check, or
 * `membershipState is Joint`. This test fails only with both gone. The role check has its own tests, named
 * above. The `membershipState` check has none: with the role check in place no reachable leader is known to
 * tell it apart from `true`, and the module's suite stays green without it.
 *
 * The assertion is on the rogue entry itself, not on what follows from it. With no check at all the
 * follower also sends AppendEntries, which demotes the real leader, and many tests then fail with
 * `LeadershipLostException` without naming the cause (#2049). [LeaderInheritsCommittedJointTest] is not
 * one that claims this contract: it covers the sibling path, `finalizeInheritedCommittedJoint`.
 */
class JointSupersessionTest {
    private val v1 = NodeId("v1")
    private val v2 = NodeId("v2")
    private val v3 = NodeId("v3")
    private val promoted = NodeId("L1")

    private val voterSet = setOf(v1, v2, v3)
    private val fourVoters = voterSet + promoted

    /** 3 voters plus one node bootstrapped as their learner — the established promotion shape. */
    private fun TestScope.simWithBootstrappedLearner(): RaftSimulation {
        val voterConfig = ClusterConfig(voters = voterSet)
        val learnerConfig = ClusterConfig(voters = voterSet, learners = setOf(promoted))
        val raftCfg = fastRaftConfig()
        return RaftSimulation(
            nodeIds = voterSet.toList() + promoted,
            scope = this,
            nodeScope = backgroundScope,
            nodeFactory = { id, transport, storage, nodeScope ->
                nodeScope.raftNode(if (id == promoted) learnerConfig else voterConfig, transport, storage, raftCfg)
            },
        )
    }

    /** Every `Simple(C_new)` entry in [id]'s durable log that names the promotion's target voter set. */
    private suspend fun RaftSimulation.supersedingEntries(id: NodeId): List<LogEntry> =
        storages.getValue(id).entries(1L).filter { entry ->
            val config = entry.config
            config != null && config.old == null && config.new.voters == fourVoters
        }

    @Test
    fun aFollowerNeverAppendsItsOwnCNew_whenTheJointCommitsBeneathATrailingSimple() = raftRunTest {
        val sim = simWithBootstrappedLearner()
        val leader = sim.awaitLeader()

        // Wire the learner in first (learner-set-only change → one Simple entry, no joint phase) and
        // let it catch up, so the promotion below is a clean single voter-set change.
        sim.changeMembershipOnLeader(ClusterConfig(voters = voterSet, learners = setOf(promoted)))
        sim.awaitCommit(leader.commitIndex.value, on = fourVoters)

        // Count each node's config adoptions. recomputeMembership() emits one ConfigChange per config
        // entry a node takes on, on the unified leader+follower path — so a node that mints a config
        // entry of its own emits one MORE than the leader shipped it.
        val adoptions: Map<NodeId, MutableList<RaftTraceEvent.ConfigChange>> =
            sim.nodeIds.associateWith { mutableListOf() }
        sim.nodeIds.forEach { id ->
            backgroundScope.launch {
                sim.nodes.getValue(id).trace
                    .filterIsInstance<RaftTraceEvent.ConfigChange>()
                    .collect { adoptions.getValue(id) += it }
            }
        }
        delay(1) // let every collector register before the promotion

        // Promote the learner to a voter — a voter-set change, so Joint(C_old, C_new) then
        // Simple(C_new). Fire-and-forget: without the guard the cluster loses leadership, and awaiting
        // the change would fail this test by that collateral instead of by the assertion below.
        backgroundScope.launch {
            runCatchingCancellable { leader.changeMembership(ClusterConfig(voters = fourVoters)) }
        }

        // Bounded wait for the state the guard governs, reached identically in both worlds: every node
        // has the Joint AND its trailing Simple(C_new) in its log, which is exactly when the follower
        // commit window described above closes over the Joint alone.
        sim.awaitTrue("every node adopted the Joint and its trailing Simple(C_new)") {
            adoptions.values.all { it.size >= 2 }
        }
        sim.settle()

        val superseding: Map<NodeId, List<LogEntry>> = sim.nodeIds.associateWith { sim.supersedingEntries(it) }
        assertAll(
            *superseding.map { (id, entries) ->
                {
                    assertEquals(
                        1,
                        entries.size,
                        "$id must hold exactly ONE Simple(C_new) — the leader's. Holding ${entries.size} " +
                            "means the Joint was superseded twice: this node appended a Simple(C_new) in " +
                            "onConfigCommitted while one already followed the Joint in its log. Entries at (index, term): " +
                            "${entries.map { it.index to it.term }}.",
                    )
                }
            }.toTypedArray(),
        )
    }
}
