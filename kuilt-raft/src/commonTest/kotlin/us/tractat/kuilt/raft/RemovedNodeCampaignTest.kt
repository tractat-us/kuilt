@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.raft.internal.RaftMessage
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * When a node outside the membership may start an election (#3123).
 *
 * Dissertation §4.2.2, last paragraph: "a server that is not part of its own latest configuration should
 * still start new elections, as it might still be needed until the Cnew entry is committed (as in Figure
 * 4.6). It does not count its own vote in elections unless it is part of its latest configuration." So the
 * point at which a removed node must stop campaigning is the commit of a configuration that excludes it,
 * not its append: §4.2.2 calls that commit "the first point when the new configuration can definitely
 * operate without participation from the removed leader". §4.1 keeps the node answering votes and appends
 * either way, and §4.3 makes a node on either side of a joint configuration a legitimate candidate.
 *
 * Each arm counts campaign attempts, a [RaftTraceEvent.PreVoteStarted] or a [RaftTraceEvent.Timeout]
 * (a real election's start) emitted by the node under test, so an arm that asserts an absence first
 * shows that its rig reached the state, and an arm that asserts a presence fails if the node goes quiet.
 */
class RemovedNodeCampaignTest {

    private val v1 = NodeId("v1")
    private val v2 = NodeId("v2")
    private val v3 = NodeId("v3")
    private val v4 = NodeId("v4")

    /** Campaign attempts and leaderships per node, recorded from the moment [watch] is called. */
    private class CampaignLog {
        val attempts = mutableMapOf<NodeId, Int>()
        val becameLeader = mutableSetOf<NodeId>()
        fun attemptsBy(id: NodeId): Int = attempts[id] ?: 0
        fun reset() { attempts.clear(); becameLeader.clear() }
    }

    private fun TestScope.watch(sim: RaftSimulation, ids: Collection<NodeId>): CampaignLog {
        val log = CampaignLog()
        ids.forEach { id ->
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                sim.nodes.getValue(id).trace.collect { e ->
                    when (e) {
                        is RaftTraceEvent.PreVoteStarted -> log.attempts[e.node] = log.attemptsBy(e.node) + 1
                        is RaftTraceEvent.Timeout -> log.attempts[e.node] = log.attemptsBy(e.node) + 1
                        is RaftTraceEvent.BecomeLeader -> log.becameLeader += e.node
                        else -> Unit
                    }
                }
            }
        }
        return log
    }

    /**
     * Hand [to] every entry of [leaderId]'s log it lacks, with the leader's commit index, so [to] applies a
     * configuration the leader would no longer replicate to it and learns that it is committed. The leader
     * stops replicating to a removed node in the same step that appends its removal, so the honest path
     * never delivers it; a lagging in-flight batch or a restart from that log are the ways a real node gets
     * here.
     */
    private suspend fun RaftSimulation.handOverTail(to: NodeId, leaderId: NodeId) {
        val have = storages.getValue(to).entries().lastOrNull()
        val missing = storages.getValue(leaderId).entries().filter { it.index > (have?.index ?: 0L) }
        deliverAppendEntries(
            to = to,
            from = leaderId,
            term = storages.getValue(leaderId).term(),
            prevLogIndex = have?.index ?: 0L,
            prevLogTerm = have?.term ?: 0L,
            entries = missing,
            leaderCommit = nodes.getValue(leaderId).commitIndex.value,
        )
    }

    /**
     * A removed voter that knows its removal is committed never campaigns, even with the leader down and
     * stickiness lapsed, and the remaining members elect a leader among themselves.
     *
     * Before #3123 it resolved to Follower, kept its election timer, and ran PreVote against the
     * leaderless cluster, whose voters' logs were no more up to date than its own, so it could win and
     * lead a membership that excludes it.
     */
    @Test
    fun aNodeWhoseRemovalIsCommittedNeverCampaignsWhenTheLeaderIsDown() = raftRunTest {
        val sim = raftSim(this, backgroundScope, n = 4)
        val all = listOf(v1, v2, v3, v4)
        val leader = sim.awaitLeader(among = setOf(v1, v2, v3))
        val leaderId = all.first { sim.nodes[it] === leader }
        val remaining = setOf(v1, v2, v3)
        sim.changeMembershipOnLeader(ClusterConfig(voters = remaining))

        sim.handOverTail(to = v4, leaderId = leaderId)
        sim.awaitTrue("v4 has applied its removal and knows it is committed") {
            val v4Node = sim.nodes.getValue(v4)
            v4 !in v4Node.membership.value.voters && v4Node.commitIndex.value >= leader.commitIndex.value
        }

        val log = watch(sim, all)
        sim.crash(leaderId)
        val survivors = remaining - leaderId
        val newLeader = sim.awaitLeader(among = survivors)
        // Many of v4's election timeouts with no leader heartbeat and stickiness lapsed.
        delay(200)

        assertAll(
            { assertEquals(0, log.attemptsBy(v4), "v4 started no PreVote and no election") },
            { assertTrue(v4 !in log.becameLeader, "v4 never became leader") },
            { assertIs<RaftRole.Follower>(sim.nodes.getValue(v4).role.value, "v4 still rests as a follower") },
            { assertTrue(newLeader.role.value is RaftRole.Leader, "a member of C_new leads") },
            { assertTrue(survivors.any { log.attemptsBy(it) > 0 }, "the rig ran: the survivors did campaign") },
        )
    }

    /**
     * Dissertation Figure 4.6, after a crash: removing leader v1 from {v1, v2}. The joint entry reached
     * both, the trailing Simple({v2}) reached only v1, and both restarted. v2 still needs v1's vote for a
     * majority of C_old and v1 denies it, since v2's log is behind, so v1 is the only node that can make
     * progress. v1 must campaign although its latest configuration excludes it, because that
     * configuration is not committed. It wins on v2's vote alone, commits Simple({v2}) and steps down, and
     * v2 then leads {v2}. Once v1 knows its removal is committed it goes quiet.
     *
     * This pins the gate to the commit of the removal rather than its append: gating on the latest
     * configuration alone wedges this cluster permanently.
     */
    @Test
    fun aNodeWhoseRemovalIsUncommittedStillCampaignsAndUnwedgesFigure4_6() = raftRunTest {
        runFigure4_6(v1Bootstrap = ClusterConfig(voters = setOf(v1, v2)))
    }

    /**
     * Figure 4.6 again, with v1 booted as a learner seed. After a restart the commit index falls back to
     * 0, so the latest committed configuration v1 can see is its bootstrap, which names no voters. The
     * uncommitted joint entry still names v1, and that is what keeps it a candidate: a gate reading only
     * the latest committed configuration wedges here.
     */
    @Test
    fun aLearnerSeedWhoseRemovalIsUncommittedStillCampaignsAfterARestart() = raftRunTest {
        runFigure4_6(v1Bootstrap = ClusterConfig(voters = emptySet(), learners = setOf(v1)))
    }

    /**
     * Figure 4.6 with v1 made a learner instead of dropped (#3405). The group needs v1 in the same way, so v1 stands in the
     * same way. Before, it took itself for a learner from the append on, and nobody ever led again.
     */
    @Test
    fun aVoterWhoseDemotionIsUncommittedStillCampaignsAndUnwedgesFigure4_6() = raftRunTest {
        runFigure4_6(v1Bootstrap = ClusterConfig(voters = setOf(v1, v2)), v1Becomes = setOf(v1))
    }

    /** A node that joined as a learner, was a voter for a while, and is made a learner again. */
    @Test
    fun aLearnerSeedWhoseDemotionIsUncommittedStillCampaignsAfterARestart() = raftRunTest {
        runFigure4_6(v1Bootstrap = ClusterConfig(voters = emptySet(), learners = setOf(v1)), v1Becomes = setOf(v1))
    }

    /** v1 hands the group over to v2 and v3. Neither gets a vote from v1, which alone has the end of the change (#4905). */
    @Test
    fun theOnlyVoterHandsOverToTwoLearnersAndCrashes() = raftRunTest {
        handsOver(old = setOf(v1), new = setOf(v2, v3))
    }

    @Test
    fun twoVotersHandOverToTwoLearnersAndTheLeaderCrashes() = raftRunTest {
        handsOver(old = setOf(v1, v2), new = setOf(v3, v4))
    }

    /** v2 and v3 need the vote of v1 as well, and v1 refuses it, since its own log is longer. */
    @Test
    fun oneOfTwoVotersBecomesALearnerAndTheOtherGoes() = raftRunTest {
        handsOver(old = setOf(v1, v2), new = setOf(v3), learners = setOf(v1))
    }

    /** v3 follows and never goes down. Only a heartbeat tells it that the change is committed. */
    @Test
    fun aFollowerIsALearnerFromTheCommitOnAndNotBefore() = raftRunTest {
        val sim = raftSim(this, backgroundScope, n = 3)
        sim.leadBy(v1)
        var end = Long.MAX_VALUE
        sim.network.loses = { (_, to, m) ->
            if (m is RaftMessage.AppendEntries) m.entries.firstOrNull { it.config?.old == null && it.config != null }?.let { end = it.index }
            to == v3 && m is RaftMessage.AppendEntries && m.leaderCommit >= end
        }
        val v3Node = sim.nodes.getValue(v3)
        sim.changeMembershipOnLeader(ClusterConfig(voters = setOf(v1, v2), learners = setOf(v3)))
        delay(20)
        val hasTheEnd = sim.storages.getValue(v3).entries().any { it.index == end }
        val before = v3Node.role.value
        sim.network.loses = { false }
        sim.awaitTrue("v3 knows that it is committed") { v3Node.commitIndex.value >= end }
        sim.settle()
        assertAll(
            { assertTrue(hasTheEnd, "the rig: v3 had the end of the change") },
            { assertTrue(before !is RaftRole.Learner, "the group may still need v3, which was $before") },
            { assertIs<RaftRole.Learner>(v3Node.role.value) },
        )
    }

    /** v1 leads [old], and the entry that ends the change to [new] reaches nobody else before v1 crashes. */
    private suspend fun TestScope.handsOver(old: Set<NodeId>, new: Set<NodeId>, learners: Set<NodeId> = old) {
        val ids = (old + new).toList()
        val sim = RaftSimulation(ids, this, backgroundScope) { id, transport, storage, scope ->
            val random = Random(RAFT_TEST_SEED + ids.indexOf(id))          // with one seed for all, two voters split every vote
            scope.raftNode(ClusterConfig(old, new), transport, storage, fastRaftConfig().copy(random = random))
        }
        sim.leadBy(v1)
        var kept = 0
        sim.network.loses = { (from, _, m) ->
            val ends = m is RaftMessage.AppendEntries && m.entries.any { it.config?.old == null && it.config != null }
            (from == v1 && (kept > 0 || ends)).also { if (it) kept++ }
        }
        backgroundScope.launch { runCatchingCancellable { sim.nodes.getValue(v1).changeMembership(ClusterConfig(new, learners)) } }
        sim.awaitTrue("the end of the change is lost") { kept > 0 }
        sim.crash(v1)
        sim.network.loses = { false }
        sim.restart(v1)

        val leader = sim.awaitLeader(among = new)
        sim.awaitTrue("everybody has the new set") { (new + learners).all { sim.nodes.getValue(it).membership.value.voters == new } }
        sim.awaitTrue("v1 is a learner") { sim.nodes.getValue(v1).role.value is RaftRole.Learner }
        val log = watch(sim, ids)
        val entry = leader.propose(byteArrayOf(1))
        sim.awaitCommit(entry.index, on = new + learners)
        delay(200)
        assertEquals(0, log.attemptsBy(v1), "a learner does not stand")
    }

    private suspend fun RaftSimulation.leadBy(id: NodeId) {
        val first = awaitLeader()
        if (first !== nodes.getValue(id)) {
            first.transferLeadership(id)
            awaitRole(id, RaftRole.Leader)
        }
        delay(50)
    }

    private suspend fun TestScope.runFigure4_6(v1Bootstrap: ClusterConfig, v1Becomes: Set<NodeId> = emptySet()) {
        val config = fastRaftConfig()
        val sim = RaftSimulation(
            nodeIds = listOf(v1, v2),
            scope = this,
            nodeScope = backgroundScope,
            nodeFactory = { id, transport, storage, nodeScope ->
                val bootstrap = if (id == v1) v1Bootstrap else ClusterConfig(voters = setOf(v1, v2))
                nodeScope.raftNode(bootstrap, transport, storage, config)
            },
        )
        // Both nodes stop before running anything, and restart from the crafted durable state.
        sim.crash(v1)
        sim.crash(v2)
        val joint = LogEntry(1, 1, byteArrayOf(), config = ConfigPayload(ClusterConfig(setOf(v1, v2)), ClusterConfig(setOf(v2), v1Becomes)))
        val simple = LogEntry(2, 1, byteArrayOf(), config = ConfigPayload(null, ClusterConfig(setOf(v2), v1Becomes)))
        sim.storages.getValue(v1).apply { saveTermAndVotedFor(1, v1); appendEntries(listOf(joint, simple)) }
        sim.storages.getValue(v2).apply { saveTermAndVotedFor(1, v1); appendEntries(listOf(joint)) }
        sim.restart(v1)
        sim.restart(v2)
        val log = watch(sim, listOf(v1, v2))

        sim.awaitTrue("v1 led once, committed its removal and stood down") {
            v1 in log.becameLeader && sim.nodes.getValue(v1).role.value !is RaftRole.Leader &&
                sim.nodes.getValue(v1).commitIndex.value >= simple.index
        }
        val v2Leader = sim.awaitLeader(among = setOf(v2))
        log.reset()
        // v1 now knows its removal is committed: many election timeouts with v2 leading.
        delay(200)

        assertAll(
            { assertEquals(setOf(v2), v2Leader.membership.value.voters, "v2 leads C_new = {v2}") },
            { assertEquals(0, log.attemptsBy(v1), "once its removal committed, v1 stopped campaigning") },
            { assertTrue(v1 !in log.becameLeader, "and never led again") },
            { assertEquals(v1 in v1Becomes, sim.nodes.getValue(v1).role.value is RaftRole.Learner, "a learner if the set says so") },
        )
    }

    /**
     * The honest path, with nothing handed over: a leader removes itself, commits C_new and steps down
     * (§4.2.2). It then holds its own committed removal. Before #3123 it re-armed its timer on the step
     * down and kept campaigning; with the C_new leader also gone, nothing but its log stood between it and
     * leading a cluster it is not in.
     */
    @Test
    fun aLeaderThatRemovedItselfStopsCampaigningOnceItStepsDown() = raftRunTest {
        val sim = raftSim(this, backgroundScope, n = 4)
        val all = listOf(v1, v2, v3, v4)
        val leader = sim.awaitLeader()
        val removedId = all.first { sim.nodes[it] === leader }
        val remaining = all.toSet() - removedId
        val log = watch(sim, all)
        leader.changeMembership(ClusterConfig(voters = remaining))
        sim.awaitTrue("the removed leader stood down") { leader.role.value !is RaftRole.Leader }
        val successor = sim.awaitLeader(among = remaining)
        val successorId = all.first { sim.nodes[it] === successor }
        log.reset()

        sim.crash(successorId)
        sim.awaitLeader(among = remaining - successorId)
        delay(200)

        assertAll(
            { assertEquals(0, log.attemptsBy(removedId), "the removed ex-leader started no PreVote and no election") },
            { assertTrue(removedId !in log.becameLeader, "and never led again") },
        )
    }

    /**
     * §3.10's TimeoutNow starts an election without PreVote, so the gate must sit on the election itself
     * and not only on the election timeout. The frame comes from the leader v4 holds for the term, so every
     * earlier TimeoutNow guard passes.
     */
    @Test
    fun aNodeWhoseRemovalIsCommittedIgnoresTimeoutNow() = raftRunTest {
        val sim = raftSim(this, backgroundScope, n = 4)
        val all = listOf(v1, v2, v3, v4)
        val leader = sim.awaitLeader(among = setOf(v1, v2, v3))
        val leaderId = all.first { sim.nodes[it] === leader }
        sim.changeMembershipOnLeader(ClusterConfig(voters = setOf(v1, v2, v3)))
        sim.handOverTail(to = v4, leaderId = leaderId)
        sim.awaitTrue("v4 knows its removal is committed") {
            val v4Node = sim.nodes.getValue(v4)
            v4 !in v4Node.membership.value.voters && v4Node.commitIndex.value >= leader.commitIndex.value
        }
        val termBefore = sim.storages.getValue(v4).term()
        val log = watch(sim, all)

        sim.deliverTimeoutNow(to = v4, from = leaderId, term = termBefore)
        sim.settle()
        delay(1)
        val termAfter = sim.storages.getValue(v4).term()

        assertAll(
            { assertEquals(termBefore, termAfter, "v4 did not move its term") },
            { assertEquals(0, log.attemptsBy(v4), "v4 started no election") },
            { assertIs<RaftRole.Leader>(leader.role.value, "the leader was not disturbed") },
        )
    }

    /**
     * A node on the old side only of a committed joint configuration is still a member (§4.3: either side
     * may be elected), so it keeps campaigning.
     *
     * v3 is being removed: Joint(old = {v1, v2, v3}, new = {v1, v2}) commits, the leader appends
     * Simple({v1, v2}) and stops replicating to v3 in the same step. v3 is then told the joint entry is
     * committed and nothing more. With no heartbeat it times out; the live leader's stickiness denies it.
     * A gate that read only C_new, or that treated the committed joint as excluding v3, would silence it.
     */
    @Test
    fun aNodeOnTheOldSideOfACommittedJointStillCampaigns() = raftRunTest {
        val sim = raftSim(this, backgroundScope, n = 3)
        val all = listOf(v1, v2, v3)
        val leader = sim.awaitLeader(among = setOf(v1, v2))
        val leaderId = all.first { sim.nodes[it] === leader }
        sim.changeMembershipOnLeader(ClusterConfig(voters = setOf(v1, v2)))

        val jointIndex = sim.storages.getValue(leaderId).entries().last { it.config?.old != null }.index
        val jointEntries = sim.storages.getValue(leaderId).entries().filter { it.index <= jointIndex }
        val have = sim.storages.getValue(v3).entries().lastOrNull()
        sim.deliverAppendEntries(
            to = v3,
            from = leaderId,
            term = sim.storages.getValue(leaderId).term(),
            prevLogIndex = have?.index ?: 0L,
            prevLogTerm = have?.term ?: 0L,
            entries = jointEntries.filter { it.index > (have?.index ?: 0L) },
            leaderCommit = jointIndex,
        )
        sim.awaitTrue("v3 holds the committed joint entry as its latest configuration") {
            val v3Node = sim.nodes.getValue(v3)
            v3Node.commitIndex.value >= jointIndex && v3 !in v3Node.membership.value.voters
        }
        val log = watch(sim, all)
        val deniedToV3 = mutableListOf<RaftTraceEvent.PreVoteDenied>()
        (all - v3).forEach { id ->
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                sim.nodes.getValue(id).trace.collect { e -> if (e is RaftTraceEvent.PreVoteDenied && e.to == v3) deniedToV3 += e }
            }
        }
        val termsBefore = all.associateWith { sim.storages.getValue(it).term() }
        delay(200)
        val termsAfter = all.associateWith { sim.storages.getValue(it).term() }

        assertAll(
            { assertTrue(log.attemptsBy(v3) > 0, "v3 kept campaigning: ${log.attempts}") },
            { assertIs<RaftRole.Leader>(leader.role.value, "stickiness kept the live leader") },
            { assertTrue(deniedToV3.isNotEmpty(), "rig: the voters answered v3's pre-votes") },
            {
                assertTrue(
                    deniedToV3.all { DenyReason.LeaderAlive in it.reasons },
                    "every denial cites stickiness: ${deniedToV3.map { it.reasons }}",
                )
            },
            { assertEquals(termsBefore, termsAfter, "no term moved: a denied pre-vote is hypothesis-only") },
        )
    }

    /**
     * A node whose removal committed and which is then added back campaigns again. The gate is read
     * from live state at each election timeout, so there is no disarmed timer to re-arm.
     *
     * The node also proves the check reads the latest configuration and not only the committed one: its
     * re-admission is first appended, then committed, and it is a candidate from the append on.
     */
    @Test
    fun aNodeRemovedThenReAddedCampaignsAgain() = raftRunTest {
        val sim = raftSim(this, backgroundScope, n = 4)
        val all = listOf(v1, v2, v3, v4)
        val leader = sim.awaitLeader(among = setOf(v1, v2, v3))
        val leaderId = all.first { sim.nodes[it] === leader }
        sim.changeMembershipOnLeader(ClusterConfig(voters = setOf(v1, v2, v3)))
        sim.handOverTail(to = v4, leaderId = leaderId)
        sim.awaitTrue("v4 knows its removal is committed") {
            val v4Node = sim.nodes.getValue(v4)
            v4 !in v4Node.membership.value.voters && v4Node.commitIndex.value >= leader.commitIndex.value
        }
        val log = watch(sim, all)
        delay(100)
        val whileRemoved = log.attemptsBy(v4)

        sim.changeMembershipOnLeader(ClusterConfig(voters = setOf(v1, v2, v3, v4)))
        sim.awaitTrue("v4 is a voter again") { v4 in sim.nodes.getValue(v4).membership.value.voters }
        log.reset()
        // Cut v4 off so it hears no heartbeat: its election timer is then the only thing that can move it.
        sim.partitionOff(v4)
        delay(200)

        assertAll(
            { assertEquals(0, whileRemoved, "while removed, v4 was silent") },
            { assertTrue(log.attemptsBy(v4) > 0, "re-admitted, v4 campaigns again: ${log.attempts}") },
        )
    }
}
