@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.raft.internal.RaftMessage
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The leader makes a voter only of a node that has accepted the log from it, in its term, as far as the entry that names the
 * present voters (#4906).
 *
 * a, b and c start as voters unless a test says otherwise, d and e as learners.
 */
class VoterCatchesUpFirstTest {

    private val a = NodeId("a")
    private val b = NodeId("b")
    private val c = NodeId("c")
    private val d = NodeId("d")
    private val e = NodeId("e")
    private val everyone = listOf(a, b, c, d, e)

    private fun group(voters: Set<NodeId> = setOf(a, b, c), body: suspend RaftSimulation.() -> Unit) = raftRunTest {
        val sim = RaftSimulation(everyone, this, backgroundScope) { id, transport, storage, scope ->
            scope.raftNode(
                ClusterConfig(voters, everyone.toSet() - voters), transport, storage,
                RaftConfig(expectVirtualTime = true, random = Random(RAFT_TEST_SEED + id.value[0].code)),
            )
        }
        sim.awaitLeader(30.seconds)
        delay(SHORT)
        sim.body()
    }

    private suspend fun RaftSimulation.lead(id: NodeId): RaftNode {
        if (leader() !== nodes.getValue(id)) awaitLeader().transferLeadership(id)
        awaitRole(id, RaftRole.Leader, within = 5.seconds)
        delay(SHORT)
        return nodes.getValue(id)
    }

    /** As an app asks, and unlike [RaftSimulation.changeMembershipOnLeader], which adds a new voter as a learner first. */
    private suspend fun RaftSimulation.change(target: ClusterConfig) = withTimeout(5.seconds) { awaitLeader().changeMembership(target) }

    private suspend fun now(): Long = checkNotNull(currentCoroutineContext()[TestCoroutineScheduler]).currentTime

    private fun RaftSimulation.cutOff(id: NodeId) = partition(setOf(id), everyone.toSet() - id)

    /** [target] is refused for want of [missing], nothing is appended, and the leader still commits. */
    private suspend fun RaftSimulation.assertRefused(target: ClusterConfig, missing: Set<NodeId>) {
        val leader = awaitLeader()
        val id = nodes.entries.single { it.value === leader }.key
        val before = storages.getValue(id).entries().size
        val config = leader.membership.value
        val refusal = assertFailsWith<VoterNotCaughtUpException> { change(target) }
        assertAll(
            { assertEquals(missing, refusal.nodes) },
            { assertEquals(config, leader.membership.value) },
        )
        assertEquals(before, storages.getValue(id).entries().size, "the leader has appended something")
        proposeOnLeader(byteArrayOf(1), within = 1.seconds)
    }

    /**
     * c knows a alone, and is away while a hands over to b. b and c would then be a group in which c refuses b, and nobody
     * is left to vouch for b. Without the refusal it stood still for good, with every node up.
     */
    @Test
    fun aNodeThatIsAwayCannotStopTheGroup() = group(voters = setOf(a)) {
        cutOff(c)
        change(ClusterConfig(setOf(b)))
        awaitRole(b, RaftRole.Leader, within = 5.seconds)
        assertRefused(ClusterConfig(setOf(b, c)), missing = setOf(c))
        heal()
        delay(5.seconds)
        proposeOnLeader(byteArrayOf(2), within = 1.seconds)
    }

    @Test
    fun aNodeThatWasNeverALearnerIsRefused() = group {
        change(ClusterConfig(setOf(a, b, c), setOf(d)))
        delay(SHORT)
        assertRefused(ClusterConfig(setOf(a, b, c, d, e)), missing = setOf(e))
    }

    @Test
    fun aLearnerThatHasAnsweredBecomesAVoter() = group {
        val target = ClusterConfig(setOf(a, b, c), setOf(d))
        change(target)
        delay(SHORT)
        change(ClusterConfig(setOf(a, b, c, d)))
        assertEquals(setOf(a, b, c, d), awaitLeader().membership.value.voters)
    }

    /** d has answered a. That says nothing to b, which leads the next term, nor to a itself in the one after that. */
    @Test
    fun anAnswerInAnEarlierTermDoesNotCount() = group {
        val target = ClusterConfig(setOf(a, b, c, d), setOf(e))
        lead(a)
        cutOff(d)
        lead(b)
        assertRefused(target, missing = setOf(d))
        lead(a)
        assertRefused(target, missing = setOf(d))
        heal()
        delay(1.seconds)
        change(target)
    }

    /**
     * The seat of the only voter went from a to b and back while c was away. c reads that log in pieces. The first one ends where b
     * has the seat, so from there on c refuses a, and b, which has gone, can vouch for nobody. c has answered a by then.
     */
    @Test
    fun aNodeThatHasReadOnlyAnOldMembershipCannotStopTheGroup() = group(voters = setOf(a)) {
        cutOff(c)
        change(ClusterConfig(setOf(b)))
        awaitRole(b, RaftRole.Leader, within = 5.seconds)
        repeat(6) { proposeOnLeader(ByteArray(3_000)) }
        change(ClusterConfig(setOf(b), setOf(a)))
        delay(SHORT)
        change(ClusterConfig(setOf(a)))
        awaitRole(a, RaftRole.Leader, within = 5.seconds)
        network.maxPayloadBytes = 8 * 1024
        heal()
        change(ClusterConfig(setOf(a), setOf(c)))
        delay(1.seconds)
        assertEquals(setOf(b), nodes.getValue(c).membership.value.voters, "the rig: c has the first piece alone")
        assertRefused(ClusterConfig(setOf(a, c)), missing = setOf(c))
    }

    /** d knows who votes. That e has become a learner since is nothing that it has to know. */
    @Test
    fun learnersThatComeAndGoKeepNobodyFromCatchingUp() = group {
        change(ClusterConfig(setOf(a, b, c), setOf(d)))
        delay(SHORT)
        cutOff(d)
        change(ClusterConfig(setOf(a, b, c), setOf(d, e)))
        change(ClusterConfig(setOf(a, b, c, d), setOf(e)))
        assertEquals(setOf(a, b, c, d), awaitLeader().membership.value.voters)
    }

    /** The entry that names the present voters is in a snapshot by now, and d has only what came before it, from the same leader. */
    @Test
    fun aNodeThatLacksTheSnapshotWithThePresentVotersIsBehind() = group {
        val voters = setOf(a, b, e)
        val leader = lead(a)
        cutOff(d)
        change(ClusterConfig(voters, setOf(c, d)))
        compactAll(leader)
        assertRefused(ClusterConfig(voters + d, setOf(c)), missing = setOf(d))
        heal()
        delay(1.seconds)
        change(ClusterConfig(voters + d, setOf(c)))
    }

    /** d has missed three entries, so it refuses the first thing that b sends it. That comes through, and nothing else does. */
    @Test
    fun aRefusalIsNoAnswer() = group {
        lead(a)
        cutOff(d)
        repeat(3) { proposeOnLeader(byteArrayOf(1)) }
        lead(b)
        var refusals = 0
        network.loses = { (from, _, m) ->
            if (from == d && m is RaftMessage.AppendEntriesResponse && !m.success) refusals++
            from == d && m is RaftMessage.AppendEntriesResponse && m.success
        }
        heal()
        delay(SHORT)
        assertTrue(refusals > 0, "the rig: d has refused something")
        assertRefused(ClusterConfig(setOf(a, b, c, d), setOf(e)), missing = setOf(d))
    }

    /** d is up and reads everything, some rounds behind, and the app cuts a snapshot after each entry (#4906). */
    @Test
    fun aLearnerCatchesUpWithALeaderThatCompactsAsItGoes() = group {
        val leader = lead(a)
        change(ClusterConfig(setOf(a, b, c), setOf(d)))
        delay(SHORT)
        assertASlowLearnerGetsItsVote(leader)
    }

    /** The snapshot was all that a had of the present voters when it started again. */
    @Test
    fun soItDoesWithALeaderThatStartedFromASnapshot() = group {
        change(ClusterConfig(setOf(a, b, c), setOf(d)))
        compactAll(lead(a))
        crash(a)
        awaitLeader(among = setOf(b, c), within = 5.seconds)
        restart(a)
        delay(1.seconds)
        assertASlowLearnerGetsItsVote(lead(a))
    }

    /** b was away, and read the present voters in a's snapshot. */
    @Test
    fun soItDoesWithALeaderThatWasSentASnapshot() = group {
        val leader = lead(a)
        cutOff(b)
        change(ClusterConfig(setOf(a, b, c), setOf(d)))
        val through = compactAll(leader)
        heal()
        delay(1.seconds)
        assertEquals(through, nodes.getValue(b).compactionFloor.value, "the rig: b has a's snapshot")
        assertASlowLearnerGetsItsVote(lead(b))
    }

    private suspend fun RaftSimulation.compactAll(leader: RaftNode): Long {
        val through = leader.commitIndex.value
        leader.snapshots.value = Snapshot(through, byteArrayOf(1))
        awaitTrue("the leader has only the snapshot") { leader.compactionFloor.value == through }
        return through
    }

    private suspend fun RaftSimulation.assertASlowLearnerGetsItsVote(leader: RaftNode) = coroutineScope {
        val id = nodes.entries.single { it.value === leader }.key
        network.setLinkLatency(id, d, 100.milliseconds)
        network.setLinkLatency(d, id, 100.milliseconds)
        val floor = leader.compactionFloor.value
        val app = launch {
            while (true) {
                leader.snapshots.value = Snapshot(leader.propose(byteArrayOf(1)).index, byteArrayOf(1))
                delay(50.milliseconds)
            }
        }
        delay(2.seconds)
        assertTrue(leader.compactionFloor.value > floor + 20, "the rig: the leader compacts")
        leader.changeMembershipWithRetry(ClusterConfig(setOf(a, b, c, d)))
        app.cancel()
    }

    /**
     * e becomes a voter while it is up, and is away while the only voter it knows gives its seat up. With every node up again b goes
     * on with c. A change to b and e alone would take c's vote away, and e refuses b.
     */
    @Test
    fun aVoterThatKnowsNobodyAnyMoreCannotStopTheGroup() = group(voters = setOf(a)) {
        cutOff(e)
        change(ClusterConfig(setOf(b, c, e)))
        delay(1.seconds)
        heal()
        delay(3.seconds)
        assertRefused(ClusterConfig(setOf(b, e)), missing = setOf(e))
        delay(10.seconds)
        proposeOnLeader(byteArrayOf(2), within = 1.seconds)
    }

    /** d and e are down, and two of the three that stay are up. */
    @Test
    fun aDeadVoterCanBeRemovedWhileAnotherIsDownToo() = group(voters = everyone.toSet()) {
        lead(a)
        crash(d)
        crash(e)
        lead(b)
        change(ClusterConfig(setOf(a, b, d)))
        change(ClusterConfig(setOf(a, b)))
        assertEquals(setOf(a, b), awaitLeader().membership.value.voters)
    }

    /** b has only just been elected, and an answer takes 40 ms. It refuses at first, and a caller that tries again never sees it. */
    @Test
    fun aLeaderThatHasHeardFromNobodyYetIsAskedAgain() = group {
        lead(a)
        for (x in everyone) for (y in everyone) if (x != y) network.setLinkLatency(x, y, 20.milliseconds)
        val leader = nodes.getValue(b)
        val target = ClusterConfig(setOf(a, b))
        coroutineScope {
            launch { nodes.getValue(a).transferLeadership(b) }
            leader.role.first { it is RaftRole.Leader }
            val refusal = assertFailsWith<VoterNotCaughtUpException> { leader.changeMembership(target) }
            assertEquals(setOf(a), refusal.nodes)
            leader.changeMembershipWithRetry(target)
        }
        assertEquals(target, leader.membership.value)
    }

    /** d has been down since before the term, and stays a voter in both changes. */
    @Test
    fun aVoterThatStaysOneIsNotAsked() = group(voters = setOf(a, b, c, d)) {
        lead(a)
        crash(d)
        lead(b)
        change(ClusterConfig(setOf(a, b, c, d, e)))
        delay(SHORT)
        change(ClusterConfig(setOf(a, b, d, e)))
        change(ClusterConfig(setOf(a, b, e)))
        assertEquals(setOf(a, b, e), awaitLeader().membership.value.voters)
    }

    /** Nobody sends e anything, so there is nothing to wait for. */
    @Test
    fun aRetryDoesNotWaitForANodeThatIsNoLearner() = group {
        change(ClusterConfig(setOf(a, b, c)))
        val leader = awaitLeader()
        val began = now()
        val refusal = assertFailsWith<VoterNotCaughtUpException> { leader.changeMembershipWithRetry(ClusterConfig(setOf(a, b, c, e))) }
        val took = now() - began
        assertAll(
            { assertEquals(setOf(e), refusal.nodes) },
            { assertEquals(0L, took, "ms") },
        )
    }

    @Test
    fun aRetryWaitsForALearnerThatIsAwayButNotForEver() = group {
        lead(a)
        cutOff(d)
        val leader = lead(b)
        val target = ClusterConfig(setOf(a, b, c, d), setOf(e))
        assertFailsWith<VoterNotCaughtUpException> { leader.changeMembershipWithRetry(target, maxAttempts = 3) }
        heal()
        leader.changeMembershipWithRetry(target)
        assertEquals(target, leader.membership.value)
    }

    private companion object {
        val SHORT = 300.milliseconds
    }
}
