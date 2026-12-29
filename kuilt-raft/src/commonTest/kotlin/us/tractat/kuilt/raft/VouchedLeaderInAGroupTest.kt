@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What the word of a voter does to a whole group (#4899): it must not end too early, nor go round. Each test runs with
 * several seeds, since it depends on who asks whom first. [VouchedLeaderTest] has the single rules.
 */
class VouchedLeaderInAGroupTest {

    /** Runs [play] once for each of [seeds], and expects that none of them returns what went wrong. */
    private fun forEach(seeds: LongRange, play: suspend (seed: Long, scope: CoroutineScope) -> String?) = raftRunTest {
        val bad = seeds.mapNotNull { seed ->
            val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
            play(seed, scope)?.let { "seed $seed: $it" }.also { scope.cancel() }
        }
        assertEquals(emptyList(), bad)
    }

    private fun raft(seed: Long, id: NodeId) = RaftConfig(expectVirtualTime = true, random = Random(seed * 100 + id.value[0].code))

    private suspend fun RaftSimulation.lead(id: NodeId) {
        if (leader() !== nodes.getValue(id)) awaitLeader().transferLeadership(id)
        awaitRole(id, RaftRole.Leader, within = 10.seconds)
        delay(SHORT)
    }

    /**
     * k leads p, q and r, and writes the entry that removes itself. All three take it, and k goes on. Each refuses k from
     * then on. Were they to vouch for k to each other, k could keep them all.
     */
    @Test
    fun aRemovedLeaderThatGoesOnLosesTheGroup() = forEach(1L..10L) { seed, scope ->
        val (k, p, q, r) = listOf("k", "p", "q", "r").map(::NodeId)
        val rest = listOf(p, q, r)
        val sim = RaftSimulation(listOf(k) + rest, scope, scope) { id, transport, storage, of ->
            of.raftNode(ClusterConfig(rest.toSet() + k), transport, storage, raft(seed, id))
        }
        sim.awaitLeader(30.seconds)
        delay(SHORT)
        sim.lead(k)
        val term = sim.storages.getValue(k).term()
        val at = sim.storages.getValue(k).entries().last()
        sim.crash(k) // from here on k is this script
        val removal = LogEntry(at.index + 1, term, byteArrayOf(), config = ConfigPayload(null, ClusterConfig(rest.toSet())))
        val more = LogEntry(at.index + 2, term, byteArrayOf(66))
        suspend fun beat(to: NodeId, entries: List<LogEntry>, commit: Long) = sim.deliverAppendEntries(
            to = to, from = k, term = term, prevLogIndex = at.index, prevLogTerm = at.term, entries = entries, leaderCommit = commit,
        )
        val apart = if (seed % 2 == 0L) 4 else 10 // tenths of an election timeout or so between the three
        for ((i, node) in rest.withIndex()) {
            beat(node, listOf(removal), at.index + 1)
            repeat(apart) {
                delay(10)
                for (later in rest.drop(i + 1)) beat(later, emptyList(), at.index)
            }
        }
        for (node in rest) assertEquals(rest.toSet(), sim.nodes.getValue(node).membership.value.voters, "the rig: $node has the new set")
        repeat(500) {
            for (node in rest) beat(node, listOf(removal, more), at.index + 2)
            delay(10)
        }
        "k still leads".takeIf { rest.any { sim.nodes.getValue(it).leader.value == k } }
    }

    /**
     * Nobody lies here, and nobody is down. a loses its link. Meanwhile the only voter is b, then d, then e, then d again, and in
     * each turn there is more log than fits in one message. a is back, b vouches for d, and a gets that history in pieces.
     * One piece names d, a later one names only e, and e follows nobody.
     */
    private fun aCatchesUpOnALeaderThatWasOutInBetween(itBecomesAVoter: Boolean) = forEach(1L..5L) { seed, scope ->
        val (a, b, d, e) = listOf("a", "b", "d", "e").map(::NodeId)
        val sim = RaftSimulation(listOf(a, b, d, e), scope, scope, maxPayloadBytes = 2_000) { id, transport, storage, of ->
            of.raftNode(ClusterConfig(setOf(b), setOf(a, d, e)), transport, storage, raft(seed, id))
        }
        sim.awaitLeader(30.seconds)
        delay(SHORT)
        sim.partitionOff(a)
        suspend fun onlyVoter(next: NodeId, others: Set<NodeId>) {
            val now = sim.awaitLeader().membership.value.voters
            sim.changeMembershipOnLeader(ClusterConfig(now + next, others + a - now - next))
            delay(SHORT)
            sim.lead(next)
            sim.changeMembershipOnLeader(ClusterConfig(setOf(next), others + a))
            delay(SHORT)
        }
        suspend fun writeALot() = repeat(8) { sim.proposeOnLeader(ByteArray(1_000)) }
        onlyVoter(d, setOf(b, e))
        writeALot()
        onlyVoter(e, setOf(b))
        writeALot()
        onlyVoter(d, setOf(b))
        sim.heal()
        val leader = sim.nodes.getValue(d)
        val back = sim.nodes.getValue(a)
        if (itBecomesAVoter) scope.launch {
            while (back.commitIndex.value < 3) delay(1) // a has answered d in this term
            try {
                leader.changeMembership(ClusterConfig(setOf(a, d), setOf(b)))
            } catch (x: CancellationException) {
                throw x
            } catch (_: LeadershipLostException) {
                // What it did to the group shows below.
            }
        }
        delay(10.seconds)
        val at = leader.commitIndex.value
        scope.launch {
            try {
                leader.propose(byteArrayOf(1))
            } catch (x: CancellationException) {
                throw x
            } catch (_: NotLeaderException) {
            } catch (_: LeadershipLostException) {
            }
        }
        delay(5.seconds)
        "d is at ${leader.commitIndex.value}, it was at $at, and a is at ${back.commitIndex.value}"
            .takeUnless { back.commitIndex.value > at && leader.commitIndex.value > at }
    }

    @Test
    fun aLearnerCatchesUpOnALeaderThatWasOutInBetween() = aCatchesUpOnALeaderThatWasOutInBetween(itBecomesAVoter = false)

    @Test
    fun aNewVoterCatchesUpOnALeaderThatWasOutInBetween() = aCatchesUpOnALeaderThatWasOutInBetween(itBecomesAVoter = true)

    private companion object {
        val SHORT = 300.milliseconds
    }
}
