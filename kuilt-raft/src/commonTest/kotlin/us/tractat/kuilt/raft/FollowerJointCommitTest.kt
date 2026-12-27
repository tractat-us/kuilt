@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * §4.3: only a leader may finish a joint transition, and whoever leads next must finish it (#4654).
 *
 * A follower can learn that a `Joint` entry is committed before it holds the `Simple(C_new)` that
 * ends it. A batch is cut to the transport's payload budget, so it can end at the `Joint` while its
 * `leaderCommit` already covers that index. The leader may hold a client's command in the next slot.
 * A follower that wrote its own `Simple(C_new)` there would hold a different entry at the same index
 * and term, which log matching cannot see, and would go on to commit it.
 *
 * The other tests are the price of making that leader-only: a cluster whose leader dies mid-transition
 * must still leave the joint configuration, whichever way the next leader learns the `Joint` committed.
 */
class FollowerJointCommitTest {

    private val f = NodeId("f")
    private val a = NodeId("a")
    private val b = NodeId("b")

    private val old = ClusterConfig(voters = setOf(f, a, b))

    /** `a` led term 1 and was removing itself, so `f` and `b` are a majority of both sides without it. */
    private val new = ClusterConfig(voters = setOf(f, b))

    /** Here `a` stays, so `f` goes on accepting its frames whatever configuration `f` is in. */
    private val leaderStays = ClusterConfig(voters = setOf(f, a))

    private val noOp = LogEntry(1L, term = 1L, command = byteArrayOf(), isNoOp = true)
    private val joint = jointTo(new)
    private val command = LogEntry(JOINT + 1L, term = 1L, command = byteArrayOf(7))

    @Test
    fun aFollowerThatCommitsTheJointFirstKeepsTheLeadersNextEntry() = raftRunTest {
        val joint = jointTo(leaderStays)
        val sim = RaftSimulation(listOf(f), this, backgroundScope) { _, transport, storage, nodeScope ->
            nodeScope.raftNode(old, transport, storage, fastRaftConfig().copy(electionTimeoutMin = 1.seconds, electionTimeoutMax = 2.seconds))
        }

        sim.deliverAppendEntries(to = f, from = a, term = 1L, entries = listOf(noOp, joint), leaderCommit = JOINT)
        sim.settle()
        val committedFirst = sim.nodes.getValue(f).commitIndex.value
        val afterJoint = sim.storages.getValue(f).entries(1L)

        sim.deliverAppendEntries(
            to = f, from = a, term = 1L, prevLogIndex = JOINT, prevLogTerm = 1L,
            entries = listOf(command), leaderCommit = command.index,
        )
        sim.awaitCommit(command.index)
        val afterCommand = sim.storages.getValue(f).entries(1L)

        assertAll(
            { assertEquals(JOINT, committedFirst, "rig: the follower committed the Joint with nothing above it") },
            { assertEquals(listOf(noOp, joint), afterJoint, "a follower's log holds only what its leader sent") },
            { assertEquals(listOf(noOp, joint, command), afterCommand, "and what it commits next is the leader's command") },
        )
    }

    @Test
    fun aLeaderThatLearnedOfTheCommitAsAFollowerFinishesTheTransition() = raftRunTest {
        finishesTheTransition(leaderCommit = JOINT, entries = listOf(noOp, joint))
    }

    @Test
    fun aLeaderHoldingACommandAboveTheCommittedJointFinishesTheTransition() = raftRunTest {
        finishesTheTransition(leaderCommit = JOINT, entries = listOf(noOp, joint, command))
    }

    @Test
    fun aLeaderThatLearnsOfTheCommitOnlyAfterWinningFinishesTheTransition() = raftRunTest {
        finishesTheTransition(leaderCommit = noOp.index, entries = listOf(noOp, joint))
    }

    @Test
    fun aLeaderThatForgotTheCommitInARestartFinishesTheTransition() = raftRunTest {
        finishesTheTransition(leaderCommit = JOINT, entries = listOf(noOp, joint), restart = true)
    }

    /**
     * `a` sends `f` and `b` the same [entries] and is never heard from again. `f` campaigns first, wins,
     * and must append the one `Simple(C_new)` that ends the transition.
     */
    private suspend fun TestScope.finishesTheTransition(
        leaderCommit: Long,
        entries: List<LogEntry>,
        restart: Boolean = false,
    ) {
        val quick = fastRaftConfig()
        val patient = quick.copy(electionTimeoutMin = 100.milliseconds, electionTimeoutMax = 200.milliseconds)
        val sim = RaftSimulation(listOf(f, b), this, backgroundScope) { id, transport, storage, nodeScope ->
            nodeScope.raftNode(old, transport, storage, if (id == f) quick else patient)
        }
        for (id in listOf(f, b)) sim.deliverAppendEntries(to = id, from = a, term = 1L, entries = entries, leaderCommit = leaderCommit)
        sim.settle()
        val committedByA = sim.nodes.getValue(f).commitIndex.value
        val heldAtFirst = sim.storages.getValue(f).entries(1L)
        if (restart) {
            sim.crash(f)
            sim.restart(f)
            sim.settle()
        }
        val committedAtElection = sim.nodes.getValue(f).commitIndex.value

        sim.awaitRole(f, RaftRole.Leader)
        // The no-op, then the Simple.
        val last = entries.last().index + 2L
        sim.awaitCommit(last)
        val onF = sim.storages.getValue(f).entries(1L)
        val onB = sim.storages.getValue(b).entries(1L)
        // A joint configuration refuses every further change, so this commits only once it has ended.
        val further = sim.changeMembershipOnLeader(ClusterConfig(new.voters, learners = setOf(a)))

        assertAll(
            { assertEquals(leaderCommit, committedByA, "rig: what the dead leader told it") },
            { assertEquals(entries, heldAtFirst, "and it appended nothing of its own as a follower") },
            { assertEquals(if (restart) 0L else leaderCommit, committedAtElection, "rig: what it knew when it campaigned") },
            { assertEquals(listOf(last), onF.filter { it.config == ConfigPayload(null, new) }.map { it.index }, "one Simple(C_new), above the no-op") },
            { assertTrue(onF.last().term > 1L, "written by the new leader, in its own term") },
            { assertEquals(onF, onB, "the logs agree") },
            { assertEquals(setOf(a), further.learners, "and the next change is accepted") },
        )
    }

    private fun jointTo(target: ClusterConfig) =
        LogEntry(JOINT, term = 1L, command = byteArrayOf(), config = ConfigPayload(old, target))

    private companion object {
        /** The index of the joint entry. */
        const val JOINT = 2L
    }
}
