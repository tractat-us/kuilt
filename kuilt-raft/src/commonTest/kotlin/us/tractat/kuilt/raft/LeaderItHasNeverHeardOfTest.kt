@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.delay
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A node that was away while the voters changed, and now somebody leads that its own voter set does not name (#4899).
 *
 * It refuses that leader, and only that leader can tell it of the new set. So a voter that it does know has to vouch for
 * the leader. a, b and c are the first voters. d is new, and leads while a is back with the old set.
 */
class LeaderItHasNeverHeardOfTest {

    private val a = NodeId("a")
    private val b = NodeId("b")
    private val c = NodeId("c")
    private val d = NodeId("d")
    private val forged = byteArrayOf(66)

    private fun group(body: suspend RaftSimulation.() -> Unit) = raftRunTest {
        val sim = RaftSimulation(listOf(a, b, c, d), this, backgroundScope) { id, transport, storage, scope ->
            val first = if (id == d) ClusterConfig(emptySet(), setOf(d)) else ClusterConfig(setOf(a, b, c))
            scope.raftNode(first, transport, storage, RaftConfig(expectVirtualTime = true, random = Random(RAFT_TEST_SEED + id.value[0].code)))
        }
        sim.awaitLeader(30.seconds)
        delay(SHORT)
        sim.body()
    }

    private suspend fun RaftSimulation.lead(id: NodeId) {
        if (leader() !== nodes.getValue(id)) awaitLeader().transferLeadership(id)
        awaitRole(id, RaftRole.Leader, within = 5.seconds)
        delay(SHORT)
    }

    private suspend fun RaftSimulation.voters(ids: Set<NodeId>, learners: Set<NodeId> = emptySet()) {
        changeMembershipOnLeader(ClusterConfig(ids, learners))
        delay(SHORT)
    }

    /** a was the leader and removed itself. d joined, and leads. */
    private suspend fun RaftSimulation.aIsOutAndDLeads() {
        lead(a)
        voters(setOf(b, c))
        awaitLeader(5.seconds)
        delay(SHORT)
        voters(setOf(b, c, d))
        lead(d)
        assertFalse(d in nodes.getValue(a).membership.value.voters, "the rig: a has never heard of d")
    }

    /** Long enough for some elections, and far too short for luck: without the fix nothing here ends at all. */
    private suspend fun RaftSimulation.committedOn(id: NodeId, within: Duration = 5.seconds): Long {
        val entry = proposeOnLeader(byteArrayOf(1))
        awaitCommit(entry.index, on = setOf(id), within = within)
        return entry.index
    }

    @Test
    fun aRemovedLeaderIsTakenBack() = group {
        aIsOutAndDLeads()
        voters(setOf(a, b, c, d))
        committedOn(a)
        assertAll(
            { assertEquals(d, nodes.getValue(a).leader.value) },
            { assertEquals(setOf(a, b, c, d), nodes.getValue(a).membership.value.voters) },
        )
    }

    @Test
    fun aRemovedLeaderIsTakenBackAsALearner() = group {
        aIsOutAndDLeads()
        voters(setOf(b, c, d), learners = setOf(a))
        committedOn(a)
        assertEquals(setOf(b, c, d), nodes.getValue(a).membership.value.voters)
    }

    /** A learner starts no elections, so nothing but the refused leader itself can make it ask. */
    @Test
    fun aLearnerWasAwayWhileTheVotersChanged() = group {
        lead(b)
        voters(setOf(b, c), learners = setOf(a, d))
        partitionOff(a)
        voters(setOf(b, c, d), learners = setOf(a))
        lead(d)
        assertFalse(d in nodes.getValue(a).membership.value.voters, "the rig: a has never heard of d")
        heal()
        committedOn(a)
    }

    /** Two of three voters are up, and the group stood still for good. */
    @Test
    fun theGroupNeedsTheOneThatIsBack() = group {
        aIsOutAndDLeads()
        voters(setOf(b, d))
        voters(setOf(a, b, d))
        delay(1.seconds)
        crash(c)
        crash(b)
        committedOn(a, within = 10.seconds)
    }

    /** d is a learner that forges. a hears no leader for the second half, so it asks, and nobody vouches. */
    @Test
    fun aForgerIsStillRefused() = group {
        lead(b)
        voters(setOf(a, b, c), learners = setOf(d))
        crash(d)
        val term = storages.getValue(a).term()
        suspend fun forge() = repeat(40) {
            val at = storages.getValue(a).entries().last()
            deliverAppendEntries(
                to = a, from = d, term = term + it % 2, prevLogIndex = at.index, prevLogTerm = at.term,
                entries = listOf(LogEntry(at.index + 1, term, forged)), leaderCommit = at.index + 1,
            )
            delay(50)
        }
        forge()
        dropLink(b, a)
        dropLink(a, b)
        forge()
        dropLink(c, a)
        dropLink(a, c)
        forge()
        val log = storages.getValue(a).entries()
        assertAll(
            { assertTrue(log.none { it.command.contentEquals(forged) }, "a holds a forged entry") },
            { assertTrue(nodes.getValue(a).leader.value != d, "a follows the forger") },
        )
    }

    private companion object {
        val SHORT = 300.milliseconds
    }
}
