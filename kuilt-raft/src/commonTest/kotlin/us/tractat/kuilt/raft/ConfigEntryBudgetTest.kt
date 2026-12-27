@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.raft

import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.raft.internal.RaftMessage
import us.tractat.kuilt.raft.internal.raftCbor
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A membership change whose config entry cannot fit the transport is refused before it reaches the
 * log (#2721).
 *
 * `changeMembership` used to append whatever it was given. A config entry over the budget was then
 * sent alone by `boundedBatch`, dropped at the transport, and sent again on every heartbeat: the
 * change never committed, its caller never heard, and no later entry could be delivered either.
 */
class ConfigEntryBudgetTest {

    private val v1 = NodeId("v1")
    private val v2 = NodeId("v2")
    private val v3 = NodeId("v3")
    private val present = listOf(v1, v2, v3)
    private val current = ClusterConfig(voters = present.toSet())

    /** A voter that never runs. Its long id is what makes the config entry large. */
    private val wide = NodeId("w".repeat(400))

    private val votersAfter = ClusterConfig(voters = present.toSet() + wide)
    private val learnersAfter = ClusterConfig(voters = present.toSet(), learners = setOf(wide))

    /**
     * The widest frame that can carry one entry holding [payload]: every number in it at the
     * engine's plausibility ceiling. Built here rather than read from the engine.
     */
    private fun widestFrame(payload: ConfigPayload): Int {
        val ceiling = 1L shl 60
        val entry = LogEntry(ceiling, ceiling, byteArrayOf(), config = payload)
        val frame: RaftMessage = RaftMessage.AppendEntries(
            term = ceiling,
            prevLogIndex = ceiling,
            prevLogTerm = ceiling,
            entries = listOf(entry),
            leaderCommit = ceiling,
            round = Long.MAX_VALUE,
        )
        return raftCbor.encodeToByteArray(RaftMessage.serializer(), frame).size
    }

    private fun joint(target: ClusterConfig) = ConfigPayload(old = current, new = target)
    private fun simple(target: ClusterConfig) = ConfigPayload(old = null, new = target)

    /** Ask [sim]'s leader for [target], and check it was refused and changed nothing. */
    private suspend fun assertRefusedLeavingNothing(sim: RaftSimulation, target: ClusterConfig, budget: Int) {
        val leader = sim.awaitLeader()
        val leaderId = present.first { sim.nodes[it] === leader }
        leader.propose(byteArrayOf(1))
        val logBefore = sim.storages.getValue(leaderId).entries(0L)

        val refusal = assertFailsWith<PayloadTooLarge> { leader.changeMembership(target) }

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
        val budget = widestFrame(joint(votersAfter)) - 1
        assertTrue(widestFrame(simple(votersAfter)) <= budget, "premise: the closing Simple entry alone would fit")
        val sim = raftSim(this, backgroundScope, n = 3, maxPayloadBytes = budget)
        assertRefusedLeavingNothing(sim, votersAfter, budget)
    }

    @Test
    fun aLearnerChangeWhoseEntryDoesNotFitIsRefused() = raftRunTest {
        val budget = widestFrame(simple(learnersAfter)) - 1
        val sim = raftSim(this, backgroundScope, n = 3, maxPayloadBytes = budget)
        assertRefusedLeavingNothing(sim, learnersAfter, budget)
    }

    /** At exactly the budget the change commits, and neither the joint nor the closing entry is dropped. */
    @Test
    fun aVoterChangeThatJustFitsCommitsWithoutADroppedFrame() = raftRunTest {
        val budget = widestFrame(joint(votersAfter))
        val sim = raftSim(this, backgroundScope, n = 3, maxPayloadBytes = budget)
        val committed = sim.awaitLeader().changeMembership(votersAfter)
        assertAll(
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
