@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.raft

import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.raft.internal.LeadsAs
import us.tractat.kuilt.raft.internal.RaftMessage
import us.tractat.kuilt.raft.internal.raftCbor
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A membership change whose config entry cannot fit the transport is refused before it reaches the
 * log (#2721).
 *
 * `changeMembership` used to append whatever it was given. A config entry over the budget was then
 * sent alone by `boundedBatch`, dropped at the transport, and sent again on every heartbeat: the
 * change never committed, its caller never heard, and no later entry could be delivered either.
 */
class ConfigEntryBudgetTest {

    /** Ids long enough that a joint entry, which names these voters twice, is well over its closing one. */
    private val present = listOf("v1", "v2", "v3").map { NodeId(it.padEnd(60, '-')) }
    private val current = ClusterConfig(voters = present.toSet())

    /** Its long id is what makes the config entry large. */
    private val wide = NodeId("w".repeat(400))

    private val votersAfter = ClusterConfig(voters = present.toSet() + wide)
    private val learnersAfter = ClusterConfig(voters = present.toSet(), learners = setOf(wide))

    /** The frame carrying one entry that holds [payload], with every number in it at [number]. */
    private fun frame(payload: ConfigPayload, number: Long, round: Long = number): Int {
        val frame: RaftMessage = RaftMessage.AppendEntries(
            term = number,
            prevLogIndex = number,
            prevLogTerm = number,
            entries = listOf(LogEntry(number, number, byteArrayOf(), config = payload)),
            leaderCommit = number,
            round = round,
            ct = LeadsAs.CaretakerOfAGroupThatWaits.ct,
        )
        return raftCbor.encodeToByteArray(RaftMessage.serializer(), frame).size
    }

    /** The widest frame [payload] can ever need: every number at the engine's plausibility ceiling. */
    private fun widestFrame(payload: ConfigPayload): Int = frame(payload, 1L shl 60, round = Long.MAX_VALUE)

    /** The narrowest it can need, on a log that has barely started. A budget below this can never carry it. */
    private fun narrowestFrame(payload: ConfigPayload): Int = frame(payload, 1L)

    private fun TestScope.simWithBudget(budget: Int, nodes: List<NodeId> = present): RaftSimulation {
        val config = fastRaftConfig()
        return RaftSimulation(nodes, this, backgroundScope, budget) { _, transport, storage, nodeScope ->
            nodeScope.raftNode(current, transport, storage, config)
        }
    }

    private fun joint(target: ClusterConfig) = ConfigPayload(old = current, new = target)
    private fun simple(target: ClusterConfig) = ConfigPayload(old = null, new = target)

    /** Ask [sim]'s leader for [target], and check it was refused and changed nothing. */
    private suspend fun assertRefusedLeavingNothing(sim: RaftSimulation, target: ClusterConfig, budget: Int) {
        val leader = sim.awaitLeader()
        val leaderId = present.first { sim.nodes[it] === leader }
        leader.propose(byteArrayOf(1))
        val logBefore = sim.storages.getValue(leaderId).entries(0L)

        // Bounded in virtual time: an accepted change that cannot be delivered never returns.
        val refusal = assertFailsWith<PayloadTooLarge> { withTimeout(5.seconds) { leader.changeMembership(target) } }

        // The refusal withholds this change only: the log still commits, and a change that fits lands.
        val after = leader.propose(byteArrayOf(2))
        val smaller = ClusterConfig(voters = present.toSet(), learners = setOf(NodeId("l1")))
        val logAfter = sim.storages.getValue(leaderId).entries(0L)
        val membershipAfter = leader.membership.value
        val accepted = leader.changeMembership(smaller)

        assertAll(
            { assertEquals(budget, refusal.budgetBytes + refusal.reservedBytes, "the refusal names the transport's budget") },
            { assertTrue(refusal.payloadBytes > refusal.budgetBytes, "and a config larger than what is left of it") },
            { assertEquals(current, membershipAfter, "the refused change must not be adopted") },
            { assertEquals(logBefore + after, logAfter, "only the later proposal was appended") },
            { assertEquals(smaller, accepted, "the next change is not blocked by the refused one") },
            { assertEquals(emptyList(), sim.network.overBudget, "nothing the transport must drop was sent") },
        )
    }

    /** The closing entry fits this budget and the joint one does not, so the joint one must be what is checked. */
    @Test
    fun aVoterChangeWhoseJointEntryDoesNotFitIsRefused() = raftRunTest {
        val budget = narrowestFrame(joint(votersAfter)) - 1
        assertTrue(widestFrame(simple(votersAfter)) <= budget, "premise: the closing Simple entry alone would fit")
        val sim = simWithBudget(budget)
        assertRefusedLeavingNothing(sim, votersAfter, budget)
    }

    @Test
    fun aLearnerChangeWhoseEntryDoesNotFitIsRefused() = raftRunTest {
        val budget = narrowestFrame(simple(learnersAfter)) - 1
        val sim = simWithBudget(budget)
        assertRefusedLeavingNothing(sim, learnersAfter, budget)
    }

    /**
     * The limit is the widest frame the entry can need, exactly: one byte less is refused, and at it
     * the change commits with neither the joint nor the closing entry dropped.
     */
    @Test
    fun aVoterChangeThatJustFitsCommitsWithoutADroppedFrame() = raftRunTest {
        val budget = widestFrame(ConfigPayload(old = learnersAfter, new = votersAfter))
        val sim = simWithBudget(budget - 1, nodes = present + wide)
        val leader = sim.awaitLeader(among = present.toSet())
        leader.changeMembership(learnersAfter)
        delay(100.milliseconds) // for its answer, without which it cannot become a voter
        val refusal = assertFailsWith<PayloadTooLarge> { leader.changeMembership(votersAfter) }
        sim.network.maxPayloadBytes = budget
        val committed = leader.changeMembership(votersAfter)
        assertAll(
            { assertEquals(1, refusal.payloadBytes - refusal.budgetBytes, "one byte short of the budget is refused") },
            { assertEquals(votersAfter, committed) },
            { assertEquals(emptyList(), sim.network.overBudget, "every config frame fits") },
        )
    }

    /**
     * A config admitted here must also leave a snapshot room for data, or a follower that needs one
     * is stranded by a change this check passed.
     */
    @Test
    fun aConfigThatFitsAnEntryAlsoFitsASnapshotChunk() {
        val ceiling = 1L shl 60
        val payloads = listOf(simple(current), joint(votersAfter), simple(learnersAfter))
        val rooms = payloads.map { payload ->
            val chunk: RaftMessage = RaftMessage.InstallSnapshot(
                term = ceiling,
                lastIncludedIndex = ceiling,
                lastIncludedTerm = ceiling,
                offset = ceiling,
                data = byteArrayOf(1),
                done = false,
                config = payload,
                round = Long.MAX_VALUE,
            )
            widestFrame(payload) - raftCbor.encodeToByteArray(RaftMessage.serializer(), chunk).size
        }
        assertTrue(rooms.all { it >= 0 }, "a one-byte chunk must fit wherever the entry does, spare bytes were $rooms")
    }
}
