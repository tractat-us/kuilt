@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import us.tractat.kuilt.raft.internal.RaftMessage
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Whom a node lets lead it that its own voter set does not name, and on whose word (#4899). [LeaderItHasNeverHeardOfTest] has
 * whole groups. Here one node, a, is alone with what the others send it. a knows the voters a, b and c. d claims to lead.
 */
class VouchedLeaderTest {

    private val a = NodeId("a")
    private val b = NodeId("b")
    private val c = NodeId("c")
    private val d = NodeId("d")
    private val e = NodeId("e")

    private inner class Alone(val sim: RaftSimulation) {
        val node get() = sim.nodes.getValue(a)
        val refused = mutableListOf<RaftTraceEvent.FrameRefused>()
        suspend fun term() = sim.storages.getValue(a).term()
        suspend fun saysItFollows(voter: NodeId, leader: NodeId?, term: Long) {
            sim.deliverPreVoteResponse(to = a, from = voter, term = term, voteGranted = false, proposedTerm = 0, round = -1, follows = leader)
            sim.settle()
        }
        suspend fun leads(leader: NodeId, term: Long, vararg entries: LogEntry) {
            sim.deliverAppendEntries(to = a, from = leader, term = term, entries = entries.toList())
            sim.settle()
        }
        suspend fun handsOver(leader: NodeId, term: Long) {
            sim.deliverTimeoutNow(to = a, from = leader, term = term)
            sim.settle()
        }
        fun asked() = sim.network.sent.count { it.from == a && it.message is RaftMessage.PreVote }
        fun answers() = sim.network.sent.mapNotNull { sent -> (sent.message as? RaftMessage.PreVoteResponse)?.takeIf { sent.from == a } }
    }

    /** With [learner], a starts no election of its own, and says nothing unless it has a reason. */
    private fun alone(learner: Boolean = false, body: suspend Alone.() -> Unit) =
        alone(if (learner) ClusterConfig(setOf(b, c), setOf(a)) else ClusterConfig(setOf(a, b, c)), body)

    private fun alone(known: ClusterConfig, body: suspend Alone.() -> Unit) = raftRunTest {
        val sim = RaftSimulation(listOf(a), this, backgroundScope) { _, transport, storage, scope ->
            scope.raftNode(known, transport, storage, RaftConfig(expectVirtualTime = true, random = Random(RAFT_TEST_SEED)))
        }
        sim.network.recording = true
        val alone = Alone(sim)
        backgroundScope.launch { alone.node.trace.collect { if (it is RaftTraceEvent.FrameRefused) alone.refused += it } }
        sim.settle()
        alone.body()
    }

    private fun config(index: Long, term: Long, voters: Set<NodeId>) =
        LogEntry(index, term, byteArrayOf(), config = ConfigPayload(old = null, new = ClusterConfig(voters)))

    @Test
    fun aKnownVoterVouchesForTheLeaderOfThatTerm() = alone {
        saysItFollows(b, d, term = 5)
        leads(d, term = 5)
        assertEquals(d, node.leader.value)
    }

    @Test
    fun nobodyElseMayLeadOnThatWordAndNotInAnotherTerm() = alone {
        saysItFollows(b, d, term = 5)
        leads(e, term = 5)
        leads(d, term = 6)
        leads(d, term = 4)
        assertAll(
            { assertEquals(null, node.leader.value) },
            { assertEquals(List(3) { RefusalGate.LeaderAuthority }, refused.map { it.gate }) },
            { assertEquals(listOf(e, d, d), refused.map { it.from }) },
        )
    }

    @Test
    fun aNodeThatIsNoVoterCannotVouch() = alone {
        saysItFollows(e, d, term = 5)
        saysItFollows(d, d, term = 5)
        leads(d, term = 5)
        assertAll(
            { assertEquals(null, node.leader.value) },
            { assertEquals(listOf(RefusalGate.LeaderAuthority), refused.map { it.gate }) },
        )
    }

    /** One of b and c lies. a cannot tell which, so it stays with the first, and reports it. */
    @Test
    fun aSecondVoterThatNamesAnotherLeaderIsAnAlarmAndNoReasonToSwitch() = alone {
        saysItFollows(b, d, term = 5)
        saysItFollows(c, e, term = 5)
        leads(e, term = 5)
        leads(d, term = 5)
        saysItFollows(c, e, term = 5)
        assertAll(
            { assertEquals(d, node.leader.value) },
            {
                assertEquals(
                    listOf(c to RefusalGate.ForgedLeaderForTerm, e to RefusalGate.LeaderAuthority, c to RefusalGate.ForgedLeaderForTerm),
                    refused.map { it.from to it.gate },
                )
            },
        )
    }

    /** a knows b as a voter, and that makes b's name no less one of two. */
    @Test
    fun aVoterThatTheNodeKnowsCountsAsTheSecondLeader() = alone {
        saysItFollows(b, d, term = 5)
        saysItFollows(c, b, term = 5)
        leads(d, term = 5)
        assertAll(
            { assertEquals(d, node.leader.value) },
            { assertEquals(listOf(c to RefusalGate.ForgedLeaderForTerm), refused.map { it.from to it.gate }) },
        )
    }

    @Test
    fun aVoterThatTheNodeKnowsCountsAsTheFirstLeader() = alone {
        saysItFollows(c, b, term = 5)
        saysItFollows(b, d, term = 5)
        leads(d, term = 5)
        assertAll(
            { assertEquals(null, node.leader.value) },
            { assertEquals(listOf(b to RefusalGate.ForgedLeaderForTerm, d to RefusalGate.LeaderAuthority), refused.map { it.from to it.gate }) },
        )
    }

    /** a follows c in term 5, and has that from c itself. So b's word for d is false, or c lied. */
    @Test
    fun aLeaderThatWasHeardIsNotReplacedByOneThatIsNamed() = alone {
        leads(c, term = 5)
        saysItFollows(b, d, term = 5)
        leads(d, term = 5)
        assertAll(
            { assertEquals(c, node.leader.value) },
            { assertEquals(listOf(b to RefusalGate.ForgedLeaderForTerm, d to RefusalGate.LeaderAuthority), refused.map { it.from to it.gate }) },
        )
    }

    @Test
    fun aLaterTermReplacesTheNameAndAnEarlierOneDoesNot() = alone {
        saysItFollows(b, d, term = 5)
        saysItFollows(c, e, term = 6)
        saysItFollows(b, d, term = 5)
        leads(e, term = 6)
        assertEquals(e, node.leader.value)
    }

    /** The rest of such an answer does not count either: c's vote would have made a a candidate. */
    @Test
    fun anAnswerThatNamesAnotherLeaderIsNoVote() = alone {
        saysItFollows(b, d, term = 5)
        delay(sim.electionTimeout * 2)
        val question = sim.network.sent.last { it.message is RaftMessage.PreVote }.message as RaftMessage.PreVote
        suspend fun grants(follows: NodeId?) {
            sim.deliverPreVoteResponse(to = a, from = c, term = 5, voteGranted = true, proposedTerm = question.term, round = question.round, follows = follows)
            sim.settle()
        }
        fun stands() = sim.network.sent.any { it.message is RaftMessage.RequestVote }
        grants(follows = e)
        val afterTheLie = stands()
        grants(follows = null)
        assertAll(
            { assertEquals(false, afterTheLie) },
            { assertTrue(stands(), "the rig: a vote of c is what a lacks") },
        )
    }

    /**
     * The term has one leader, whatever sets the node meets on its way through that leader's log. Were the word gone once a set
     * names d, the next piece of the log could shut d out again, and nobody might be left who can vouch for it.
     */
    @Test
    fun theWordHoldsForTheWholeTermAndNoLonger() = alone {
        val withD = config(1, 5, setOf(a, b, c, d))
        val withoutD = config(2, 5, setOf(a, b, c))
        saysItFollows(b, d, term = 5)
        leads(d, term = 5, withD)
        leads(d, term = 5, withD, withoutD)
        leads(d, term = 5)
        val inTheTerm = refused.map { it.gate }
        leads(d, term = 6)
        assertAll(
            { assertEquals(setOf(a, b, c), node.membership.value.voters, "the rig: d's entries came in") },
            { assertEquals(emptyList(), inTheTerm) },
            { assertEquals(listOf(d to RefusalGate.LeaderAuthority), refused.map { it.from to it.gate }) },
        )
    }

    /** The leader has to have been heard, as with any other. The word alone does not let it start an election here. */
    @Test
    fun aVouchedLeaderMayHandOver() = alone {
        saysItFollows(b, d, term = 5)
        handsOver(d, term = 5)
        val before = term()
        leads(d, term = 5)
        handsOver(d, term = 5)
        val after = term()
        assertAll(
            { assertEquals(5, before) },
            { assertEquals(listOf(RefusalGate.TimeoutNowSenderNotEstablishedLeader), refused.map { it.gate }) },
            { assertEquals(6, after, "a stands") },
        )
    }

    /** a has gone ahead alone. The leader has to hear of that term, or a stays outside for as long as it leads. */
    @Test
    fun aLeaderInAnEarlierTermIsToldOfTheLaterOne() = alone {
        sim.deliverRequestVote(to = a, from = b, term = 9, lastLogIndex = 0, lastLogTerm = 0)
        sim.settle()
        saysItFollows(b, d, term = 5)
        leads(d, term = 5)
        val told = sim.network.sent.last { it.to == d }.message as RaftMessage.AppendEntriesResponse
        assertAll(
            { assertEquals(9, told.term) },
            { assertEquals(null, node.leader.value) },
        )
    }

    // ── What a says of itself ────────────────────────────────────────────────

    private suspend fun Alone.askedByE(): NodeId? {
        sim.deliverPreVote(to = a, from = e, term = 1, lastLogIndex = 0, lastLogTerm = 0)
        sim.settle()
        return answers().last().follows
    }

    @Test
    fun aNodeVouchesOnlyForALeaderThatItHears() = alone(learner = true) {
        val before = askedByE()
        leads(b, term = 5)
        val during = askedByE()
        delay(sim.electionTimeout * 2)
        val after = askedByE()
        assertEquals(listOf(null, b, null), listOf(before, during, after))
    }

    /**
     * A leader that was removed could keep the whole group otherwise, if each node lets it in on the word of the next.
     * So a node that itself follows d on somebody's word says nothing, until its own set has d.
     */
    @Test
    fun aNodeVouchesOnlyForAVoterOfItsOwnSet() = alone(learner = true) {
        saysItFollows(b, d, term = 5)
        val told = askedByE()
        leads(d, term = 5)
        val heard = askedByE()
        leads(d, term = 5, config(1, 5, setOf(b, c, d)))
        val named = askedByE()
        assertAll(
            { assertEquals(d, node.leader.value, "the rig: a follows d") },
            { assertEquals(listOf(null, null, d), listOf(told, heard, named)) },
        )
    }

    /** It follows whoever leads it, and has nothing to go by. */
    @Test
    fun aNodeThatKnowsNoVotersVouchesForNobody() = alone(ClusterConfig(emptySet(), setOf(a))) {
        leads(d, term = 5)
        assertEquals(5, term(), "the rig: a takes d's messages")
        assertEquals(null, askedByE())
    }

    @Test
    fun aLeaderDoesNotVouchForItself() = raftRunTest {
        val sim = raftSim(this, backgroundScope)
        val leader = sim.awaitLeader()
        val id = sim.nodes.entries.first { it.value === leader }.key
        sim.network.recording = true
        sim.deliverPreVote(to = id, from = e, term = 1, lastLogIndex = 0, lastLogTerm = 0)
        sim.settle()
        val answer = sim.network.sent.first { it.from == id && it.to == e }.message as RaftMessage.PreVoteResponse
        assertEquals(null, answer.follows)
    }

    // ── When a asks ─────────────────────────────────────────────────────────

    /** a is a learner, so every question here is one that a refusal set off. */
    @Test
    fun aNodeAsksOnceInAnElectionTimeoutAndOnlyWhileItHearsNoLeader() = alone(learner = true) {
        val quiet = asked()
        repeat(100) { leads(d, term = 5) }
        val once = asked()
        delay(sim.electionTimeout)
        leads(d, term = 5)
        val again = asked()
        repeat(4) {                             // for so long that only b's messages can be what keeps a silent
            leads(b, term = 5)
            delay(sim.electionTimeout / 2)
        }
        repeat(100) { leads(d, term = 5) }
        val whileItHearsB = asked()
        assertAll(
            { assertEquals(0, quiet) },
            { assertEquals(2, once, "one question each to b and c") },
            { assertEquals(4, again) },
            { assertEquals(4, whileItHearsB) },
        )
    }

    /** The question is no candidacy: b and c would grant it a vote, and a stays what it is. */
    @Test
    fun aQuestionIsNoCandidacy() = alone {
        leads(d, term = 5)
        val question = sim.network.sent.last { it.message is RaftMessage.PreVote }.message as RaftMessage.PreVote
        for (voter in listOf(b, c)) {
            sim.deliverPreVoteResponse(to = a, from = voter, term = term(), voteGranted = true, proposedTerm = question.term, round = question.round)
        }
        sim.settle()
        assertAll(
            { assertEquals(RaftRole.Follower, node.role.value) },
            { assertTrue(sim.network.sent.none { it.message is RaftMessage.RequestVote }) },
        )
    }

    // ── What this does not make worse ───────────────────────────────────────

    /**
     * k was removed and turns hostile. v has not heard of the removal. k can write to u, which knows better, through v: a voter
     * follows a leader in its own set, and takes a config from it (#4907). With #4899 v can also vouch for k at a node whose
     * set lacks k. That is a second way to what the first one already gives, and the first one works against a live leader too.
     */
    @Test
    fun aRemovedVoterReachesTheOthersThroughAStaleOneWithoutAnyVouching() = raftRunTest {
        val (k, v, u) = listOf("k", "v", "u").map(::NodeId)
        val w = NodeId("w")
        val sim = RaftSimulation(listOf(k, v, u, w), this, backgroundScope) { id, transport, storage, scope ->
            val config = RaftConfig(expectVirtualTime = true, random = Random(5L + id.value[0].code))
            scope.raftNode(ClusterConfig(setOf(k, v, u), setOf(w)), transport, storage, config)
        }
        val first = sim.awaitLeader(30.seconds)
        delay(300)
        if (first !== sim.nodes.getValue(u)) first.transferLeadership(u)
        sim.awaitRole(u, RaftRole.Leader)
        delay(300)
        sim.partitionOff(v)
        sim.changeMembershipOnLeader(ClusterConfig(setOf(v, u, w)))
        delay(300)
        sim.crash(k)
        val forged = byteArrayOf(66)
        val term = sim.storages.getValue(v).term() + 5
        val at = sim.storages.getValue(v).entries().last()
        val alone = ConfigPayload(old = null, new = ClusterConfig(setOf(v), setOf(u, w)))
        sim.network.recording = true
        sim.deliverAppendEntries(
            to = v, from = k, term = term, prevLogIndex = at.index, prevLogTerm = at.term, leaderCommit = at.index + 2,
            entries = listOf(LogEntry(at.index + 1, term, forged), LogEntry(at.index + 2, term, byteArrayOf(), config = alone)),
        )
        delay(1.seconds)
        sim.heal()
        delay(5.seconds)
        val held = listOf(u, w).associateWith { id -> sim.storages.getValue(id).entries().any { it.command.contentEquals(forged) } }
        assertAll(
            { assertEquals(mapOf(u to true, w to true), held, "if this is no longer so, #4907 is out of date, and #4899 has to be thought through again") },
            { assertEquals(setOf(v), sim.nodes.getValue(u).membership.value.voters) },
            { assertTrue(sim.network.sent.none { (it.message as? RaftMessage.PreVoteResponse)?.follows == k }, "nobody vouched for k") },
        )
        assertNotEquals(k, sim.nodes.getValue(u).leader.value)
    }

    private val RaftSimulation.electionTimeout get() = RaftConfig(expectVirtualTime = true).electionTimeoutMin
}
