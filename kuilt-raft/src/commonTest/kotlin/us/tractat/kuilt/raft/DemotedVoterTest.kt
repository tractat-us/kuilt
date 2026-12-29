@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What a former voter that is a learner now says of itself, and when it stands for election (#3405).
 *
 * Most tests drive one node, `v3`, by hand: the others are down, and `v1` is its leader.
 */
class DemotedVoterTest {
    private val v1 = NodeId("v1")
    private val v2 = NodeId("v2")
    private val v3 = NodeId("v3")
    private val v4 = NodeId("v4")
    private val three = ClusterConfig(setOf(v1, v2, v3))
    private val without = ClusterConfig(setOf(v1, v2))
    private val demoted = ClusterConfig(setOf(v1, v2), setOf(v3))

    /**
     * `v3` had a seat, left, and comes back with an empty log. One message brings it the whole log, in which it is first a voter
     * and at the end a learner. An app that waits for its seat goes on at the first role that is not `Learner`.
     */
    @Test
    fun aFormerVoterWithAnEmptyLogIsALearnerThroughout() = raftRunTest {
        val sim = lone(ClusterConfig(emptySet(), setOf(v3)))
        val roles = everyRole(sim.nodes.getValue(v3))
        val log = listOf(simple(1, three), app(2), joint(3, three, without), simple(4, without), app(5), simple(6, demoted))

        sim.deliverAppendEntries(to = v3, from = v1, term = 1, entries = log, leaderCommit = 5)
        delay(1)

        assertAll(
            { assertEquals(5L, sim.nodes.getValue(v3).commitIndex.value, "v3 has the log") },
            { assertEquals(demoted, sim.nodes.getValue(v3).membership.value) },
            { assertEquals(listOf<RaftRole>(RaftRole.Learner), roles.toList()) },
        )
    }

    /** The same with a real leader, and the steps that a game host takes. */
    @Test
    fun aPlayerThatLeftAndComesBackIsALearnerUntilItIsAVoter() = raftRunTest {
        val a = NodeId("a")
        val b = NodeId("b")
        val x = NodeId("x")
        var storageOfX = InMemoryRaftStorage()
        val sim = RaftSimulation(listOf(a, b, x), this, backgroundScope) { id, transport, storage, scope ->
            val seed = if (id == a) ClusterConfig(setOf(a)) else ClusterConfig(emptySet(), setOf(id))
            scope.raftNode(seed, transport, if (id == x) storageOfX else storage, seeded(id))
        }
        sim.changeMembershipOnLeader(ClusterConfig(setOf(a), setOf(b)))
        sim.changeMembershipOnLeader(ClusterConfig(setOf(a, b)))
        sim.changeMembershipOnLeader(ClusterConfig(setOf(a, b), setOf(x)))
        sim.changeMembershipOnLeader(ClusterConfig(setOf(a, b, x)))
        repeat(5) { sim.proposeOnLeader(byteArrayOf(1)) }
        sim.changeMembershipOnLeader(ClusterConfig(setOf(a, b)))
        sim.crash(x)
        storageOfX = InMemoryRaftStorage()
        sim.restart(x)
        sim.awaitRole(x, RaftRole.Learner)
        val node = sim.nodes.getValue(x)
        val roles = everyRole(node)

        sim.changeMembershipOnLeader(ClusterConfig(setOf(a, b), setOf(x)))
        delay(100)
        val before = roles.toList()
        sim.changeMembershipOnLeader(ClusterConfig(setOf(a, b, x)))
        delay(100)

        assertAll(
            { assertEquals(listOf<RaftRole>(RaftRole.Learner), before, "no seat yet") },
            { assertEquals(listOf(RaftRole.Learner, RaftRole.Follower), roles.toList(), "and then it has one") },
        )
    }

    /** A new leader that never had the demotion cuts it off the log. */
    @Test
    fun aVoterWhoseDemotionIsCutOffTheLogIsAVoterAsBefore() = raftRunTest {
        val sim = lone()
        val node = sim.nodes.getValue(v3)
        val roles = everyRole(node)
        sim.deliverAppendEntries(to = v3, from = v1, term = 1, entries = listOf(app(1), joint(2, three, demoted), simple(3, demoted)), leaderCommit = 1)
        delay(1)
        assertEquals(demoted, node.membership.value, "v3 has the demotion")

        sim.deliverAppendEntries(to = v3, from = v2, term = 2, prevLogIndex = 1, prevLogTerm = 1, entries = listOf(app(2, 2)), leaderCommit = 2)
        delay(1)
        assertEquals(three, node.membership.value, "v3 has lost the demotion")
        val stood = attempts(node)
        delay(50)

        assertAll(
            { assertTrue(stood.isNotEmpty(), "it stands for election") },
            { assertTrue(RaftRole.Learner !in roles, "$roles") },
        )
    }

    @Test
    fun aLearnerWhosePromotionIsCutOffTheLogIsALearnerAgain() = raftRunTest {
        val sim = lone()
        val node = sim.nodes.getValue(v3)
        sim.deliverAppendEntries(to = v3, from = v1, term = 1, entries = listOf(joint(1, three, demoted), simple(2, demoted)), leaderCommit = 2)
        delay(1)
        val once = node.role.value
        sim.deliverAppendEntries(to = v3, from = v1, term = 1, prevLogIndex = 2, prevLogTerm = 1, entries = listOf(joint(3, demoted, three)), leaderCommit = 2)
        delay(1)
        val promoted = node.role.value

        sim.deliverAppendEntries(to = v3, from = v2, term = 2, prevLogIndex = 2, prevLogTerm = 1, entries = listOf(app(3, 2)), leaderCommit = 2)
        delay(1)
        val again = node.role.value
        val stood = attempts(node)
        delay(100)

        assertAll(
            { assertIs<RaftRole.Learner>(once, "the demotion is committed") },
            { assertIs<RaftRole.Follower>(promoted, "the promotion is in the log") },
            { assertIs<RaftRole.Learner>(again, "the promotion is gone") },
            { assertEquals(emptyList(), stood.toList(), "it stands no more") },
        )
    }

    /** Two leaders in a row have the same promotion to give. The second one's replaces the first one's in one message. */
    @Test
    fun aPromotionThatIsReplacedByTheSameOneShowsNoLearnerInBetween() = raftRunTest {
        val sim = lone()
        val node = sim.nodes.getValue(v3)
        sim.deliverAppendEntries(to = v3, from = v1, term = 1, entries = listOf(joint(1, three, demoted), simple(2, demoted)), leaderCommit = 2)
        sim.deliverAppendEntries(to = v3, from = v1, term = 1, prevLogIndex = 2, prevLogTerm = 1, entries = listOf(joint(3, demoted, three)), leaderCommit = 2)
        delay(1)
        assertIs<RaftRole.Follower>(node.role.value, "the promotion is in the log")
        val roles = everyRole(node)

        sim.deliverAppendEntries(to = v3, from = v2, term = 2, prevLogIndex = 2, prevLogTerm = 1, entries = listOf(joint(3, demoted, three, term = 2)), leaderCommit = 2)
        delay(1)
        val replaced = sim.storages.getValue(v3).entries(3L).single()

        assertAll(
            { assertEquals(2L, replaced.term, "v3 has the second one") },
            { assertEquals(listOf<RaftRole>(RaftRole.Follower), roles.toList()) },
        )
    }

    /** One commit covers the demotion and a later change that is not about `v3`. */
    @Test
    fun oneCommitOverSeveralChangesMakesItALearnerOnce() = raftRunTest {
        val sim = lone()
        val node = sim.nodes.getValue(v3)
        val roles = everyRole(node)
        val log = listOf(joint(1, three, demoted), simple(2, demoted), app(3), simple(4, demoted.copy(learners = setOf(v3, v4))))
        sim.deliverAppendEntries(to = v3, from = v1, term = 1, entries = log, leaderCommit = 0)
        sim.deliverAppendEntries(to = v3, from = v1, term = 1, prevLogIndex = 4, prevLogTerm = 1, leaderCommit = 4)
        delay(1)
        val stood = attempts(node)
        delay(200)

        assertAll(
            { assertEquals(listOf(RaftRole.Follower, RaftRole.Learner), roles.toList()) },
            { assertEquals(emptyList(), stood.toList()) },
        )
    }

    @Test
    fun aSnapshotWithTheDemotionMakesItALearnerAndSoDoesARestartFromIt() = raftRunTest {
        val sim = lone { it.hasTheDemotionInItsLog() }
        val node = sim.nodes.getValue(v3)
        val before = node.role.value
        sim.deliverInstallSnapshot(to = v3, from = v1, term = 1, lastIncludedIndex = 2, lastIncludedTerm = 1, config = ConfigPayload(null, demoted))
        delay(1)
        val installed = node.role.value
        val stood = attempts(node)
        delay(200)
        sim.crash(v3)
        sim.restart(v3)
        sim.settle()

        assertAll(
            { assertIs<RaftRole.Follower>(before, "a node that starts does not know what is committed") },
            { assertIs<RaftRole.Learner>(installed) },
            { assertEquals(emptyList(), stood.toList()) },
            { assertIs<RaftRole.Learner>(sim.nodes.getValue(v3).role.value, "what a snapshot holds is committed") },
        )
    }

    /** The snapshot ends between the two halves of the change. The second half stays in the log, and is not committed yet. */
    @Test
    fun aSnapshotWithTheFirstHalfOfTheDemotionLeavesItAFollower() = raftRunTest {
        val sim = lone { it.hasTheDemotionInItsLog() }
        val node = sim.nodes.getValue(v3)
        val roles = everyRole(node)
        sim.deliverInstallSnapshot(to = v3, from = v1, term = 1, lastIncludedIndex = 1, lastIncludedTerm = 1, config = ConfigPayload(three, demoted))
        delay(1)
        assertEquals(1L, node.commitIndex.value, "v3 has the snapshot")
        val half = roles.toList()
        sim.deliverAppendEntries(to = v3, from = v1, term = 1, prevLogIndex = 2, prevLogTerm = 1, leaderCommit = 2)
        delay(1)

        assertAll(
            { assertEquals(listOf<RaftRole>(RaftRole.Follower), half) },
            { assertEquals(listOf(RaftRole.Follower, RaftRole.Learner), roles.toList()) },
        )
    }

    /** The snapshot of a log in which `v3` was a voter once, for a `v3` that has an empty log. The role is looked at with the commit. */
    @Test
    fun aFormerVoterThatGetsASnapshotIsALearnerThroughout() = raftRunTest {
        val sim = lone(ClusterConfig(emptySet(), setOf(v3)))
        val node = sim.nodes.getValue(v3)
        val roles = everyRole(node)
        sim.deliverInstallSnapshot(to = v3, from = v1, term = 1, lastIncludedIndex = 6, lastIncludedTerm = 1, config = ConfigPayload(null, demoted))
        delay(1)

        assertAll(
            { assertEquals(6L, node.commitIndex.value, "v3 has the snapshot") },
            { assertEquals(listOf<RaftRole>(RaftRole.Learner), roles.toList()) },
        )
    }

    @Test
    fun aCandidateIsALearnerOnceItHearsOfTheCommit() = raftRunTest {
        val sim = lone { it.hasTheDemotionInItsLog() }
        val node = sim.nodes.getValue(v3)
        val stood = attempts(node)
        sim.awaitTrue("v3 asks who would vote for it") { stood.isNotEmpty() }
        for (round in 1L..3L) for (peer in listOf(v1, v2)) {
            sim.deliverPreVoteResponse(to = v3, from = peer, term = 1, voteGranted = true, proposedTerm = 2, round = round)
        }
        sim.awaitRole(v3, RaftRole.Candidate)

        sim.deliverAppendEntries(to = v3, from = v1, term = 2, prevLogIndex = 2, prevLogTerm = 1, leaderCommit = 2)
        delay(1)
        val before = stood.size
        delay(200)

        assertAll(
            { assertIs<RaftRole.Learner>(node.role.value) },
            { assertEquals(before, stood.size, "it stands no more") },
        )
    }

    /** A leader that hands over asks with `TimeoutNow`. `v3` stands for election while the demotion is open, and not after it. */
    @Test
    fun itStandsWhenItsLeaderAsksUntilTheDemotionIsCommitted() = raftRunTest {
        suspend fun termAfterTheLeaderAsked(committed: Boolean): Long {
            val sim = lone()
            val commit = if (committed) 2L else 0L
            sim.deliverAppendEntries(to = v3, from = v1, term = 1, entries = listOf(joint(1, three, demoted), simple(2, demoted)), leaderCommit = commit)
            delay(1)
            sim.deliverTimeoutNow(to = v3, from = v1, term = 1)
            sim.settle()
            val term = sim.storages.getValue(v3).term()
            sim.crash(v3)
            return term
        }
        val open = termAfterTheLeaderAsked(committed = false)
        val done = termAfterTheLeaderAsked(committed = true)

        assertAll(
            { assertEquals(2L, open) },
            { assertEquals(1L, done) },
        )
    }

    private suspend fun InMemoryRaftStorage.hasTheDemotionInItsLog() {
        saveTermAndVotedFor(1, null)
        appendEntries(listOf(joint(1, three, demoted), simple(2, demoted)))
    }

    /** Every role that [node] takes, in order. The collector runs inside the assignment, so it sees one that lasts no time too. */
    private fun TestScope.everyRole(node: RaftNode): List<RaftRole> {
        val seen = mutableListOf<RaftRole>()
        CoroutineScope(backgroundScope.coroutineContext + Dispatchers.Unconfined).launch { node.role.collect { seen += it } }
        return seen
    }

    /** Each time that [node] stands for election, from now on. */
    private fun TestScope.attempts(node: RaftNode): List<RaftTraceEvent> {
        val seen = mutableListOf<RaftTraceEvent>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            node.trace.collect { if (it is RaftTraceEvent.PreVoteStarted || it is RaftTraceEvent.Timeout) seen += it }
        }
        return seen
    }

    private suspend fun TestScope.lone(boot: ClusterConfig = three, prepare: suspend (InMemoryRaftStorage) -> Unit = {}): RaftSimulation {
        val ids = listOf(v1, v2, v3)
        val sim = RaftSimulation(ids, this, backgroundScope) { id, transport, storage, scope ->
            scope.raftNode(if (id == v3) boot else three, transport, storage, seeded(id))
        }
        ids.forEach { sim.crash(it) }
        prepare(sim.storages.getValue(v3))
        sim.restart(v3)
        sim.settle()
        return sim
    }

    private fun seeded(id: NodeId) = fastRaftConfig().copy(random = Random(id.value.hashCode().toLong()))
    private fun joint(index: Long, old: ClusterConfig, new: ClusterConfig, term: Long = 1) =
        LogEntry(index, term, byteArrayOf(), config = ConfigPayload(old, new))
    private fun simple(index: Long, new: ClusterConfig) = LogEntry(index, 1, byteArrayOf(), config = ConfigPayload(null, new))
    private fun app(index: Long, term: Long = 1) = LogEntry(index, term, byteArrayOf(9))
}
