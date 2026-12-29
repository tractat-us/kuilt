@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import us.tractat.kuilt.raft.internal.RaftMessage
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val KIB = 1024

/** To whom, and when, the leader does not send entries that wait (#4833). */
class StreamEdgesTest {
    /** The answer that commits a leader's own removal also makes room for more entries. By then it leads no more. */
    @Test
    fun aLeaderThatHasJustSteppedDownSendsNothingMore() = raftRunTest {
        val sim = raftSim(this, backgroundScope, n = 3, config = patient())
        val leader = sim.awaitLeader(within = 30.seconds)
        val leaderId = sim.nodes.entries.first { it.value === leader }.key
        val others = sim.nodeIds - leaderId
        sim.awaitCommit(1, within = 5.seconds)
        others.forEach { sim.network.setLinkPace(leaderId, it, 100 * KIB) }
        val changes = mutableSetOf<Long>()
        var before = 0
        var after = 0
        sim.network.loses = { s ->
            if (s.from == leaderId && s.entries().isNotEmpty()) if (leader.role.value is RaftRole.Leader) before++ else after++
            changes += s.entries().filter { it.config != null }.map { it.index }
            // The entry that removes the leader is small, and the answer to it alone would make no room. So the one before is
            // lost, and this one speaks for both.
            (s.message as? RaftMessage.AppendEntriesResponse)?.let { it.matchIndex + 1 } in changes
        }
        val load = backgroundScope.launch {
            while (true) {
                launch { quietly { leader.propose(ByteArray(4 * KIB)) } }
                delay(10)
            }
        }

        delay(300)   // four times what the links carry, so entries wait
        leader.changeMembership(ClusterConfig(voters = others.toSet()))
        delay(4.seconds)   // what is sent now waits for the 256 KiB that the link has taken
        load.cancel()

        assertAll(
            { assertTrue(leader.role.value !is RaftRole.Leader, "rig: it removed itself") },
            { assertTrue(before > 100, "rig: $before messages with entries before") },
            { assertEquals(0, after, "messages with entries after it stepped down") },
        )
    }

    /** What a peer refused before it was removed says nothing about the stream that begins when it is added again. */
    @Test
    fun aLateAnswerFromBeforeARemovalSaysNothingAfterIt() = raftRunTest {
        val voters = (1..3).map { NodeId("v$it") }
        val learner = NodeId("learner")
        val with = ClusterConfig(voters.toSet(), setOf(learner))
        val config = patient()
        val sim = RaftSimulation(voters + learner, this, backgroundScope) { _, transport, storage, scope ->
            scope.raftNode(with, transport, storage, config)
        }
        val leader = sim.awaitLeader(within = 30.seconds)
        val leaderId = sim.nodes.entries.first { it.value === leader }.key
        sim.network.recording = true
        delay(5.seconds)
        val round = sim.network.sent.mapNotNull { it.message as? RaftMessage.AppendEntries }.maxOf { it.round }
        leader.changeMembership(ClusterConfig(voters.toSet()))
        sim.partitionOff(learner)
        sim.network.sent.clear()
        leader.changeMembership(with)
        sim.settle()
        fun begun() = sim.network.sent.count { s -> s.to == learner && s.entries().firstOrNull()?.index == 1L }
        val first = begun()

        sim.deliverAppendEntriesResponse(to = leaderId, from = learner, term = sim.storages.getValue(leaderId).term(), echoedRound = round)
        sim.settle()

        assertAll(
            { assertEquals(1, first, "rig: the new stream begins at the first entry") },
            { assertEquals(1, begun(), "and it does not begin again") },
        )
    }

    /** There is room in the window for a small entry, and the next one is far larger than that room. */
    @Test
    fun aLargeEntryWaitsUntilNothingElseIsOnItsWay() = raftRunTest {
        val sim = raftSim(this, backgroundScope, n = 3, config = patient())
        val leader = sim.awaitLeader(within = 30.seconds)
        val leaderId = sim.nodes.entries.first { it.value === leader }.key
        val far = sim.nodeIds.first { it != leaderId }
        sim.awaitCommit(1, within = 5.seconds)
        delay(1.seconds)
        sim.network.setLinkLatency(leaderId, far, 25.milliseconds)
        var answered = 0L
        var answeredBefore = -1L
        sim.network.loses = { s ->
            if (s.from == far) (s.message as? RaftMessage.AppendEntriesResponse)?.let { answered = maxOf(answered, it.matchIndex) }
            if (s.to == far && s.entries().any { it.command.size > 500 * KIB }) answeredBefore = answered
            false
        }

        repeat(3) { backgroundScope.launch { leader.propose(ByteArray(KIB)) } }
        delay(1)
        val large = leader.propose(ByteArray(512 * KIB))
        sim.awaitCommit(large.index, within = 5.seconds)

        assertEquals(large.index - 1, answeredBefore, "the last entry that the peer had said it has when the large one went")
    }

    /** Timings with room for a slow link. */
    private fun patient() = RaftConfig(5.seconds, 8.seconds, 2.seconds, expectVirtualTime = true, random = Random(RAFT_TEST_SEED))

    private fun InMemoryRaftNetwork.Sent.entries(): List<LogEntry> = (message as? RaftMessage.AppendEntries)?.entries.orEmpty()

    /** The proposals that are on their way when a leader steps down fail, which is nothing to these tests. */
    private suspend fun quietly(propose: suspend () -> Unit) {
        try {
            propose()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
    }
}
