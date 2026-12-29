@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

private const val KIB = 1024

/**
 * A node that is far behind catches up over a slow link, and the group keeps its leader meanwhile (#4833).
 *
 * The leader used to put everything the node lacks into one message, up to what the link takes in one. While that
 * message was on its way no answer came back, so CheckQuorum took the leader down, and the next leader began again.
 */
class SlowLinkCatchUpTest {
    private val v1 = NodeId("v1")
    private val v2 = NodeId("v2")

    @Test
    fun aVoterFarBehindCatchesUpUnderOneLeader() = raftRunTest {
        val sim = slowGroup(config = patient(), maxPayloadBytes = 16 * 1024 * KIB)
        sim.network.setLinkPace(v1, v2, 256 * KIB)
        sim.network.setLinkPace(v2, v1, 256 * KIB)
        fill(sim, entries = 1024, bytes = 4 * KIB, on = listOf(v1))
        val leaders = leadersOf(sim)

        sim.awaitCommit(1025, within = 60.seconds)

        assertEquals(listOf(v1), leaders, "one leader, which stays")
        assertContentEquals(sim.appliedState(v1), sim.appliedState(v2))
        sim.checkInvariants()
    }

    /** Timings for a slow link: two heartbeats and more within the shortest election timeout. */
    private fun patient() = RaftConfig(
        electionTimeoutMin = 5.seconds,
        electionTimeoutMax = 8.seconds,
        heartbeatInterval = 2.seconds,
        expectVirtualTime = true,
        random = Random(RAFT_TEST_SEED),
    )

    private fun TestScope.slowGroup(config: RaftConfig, maxPayloadBytes: Int? = null) =
        raftSim(this, backgroundScope, n = 2, config = config, maxPayloadBytes = maxPayloadBytes)

    /** Gives the nodes [on] a log of term 1. Call it before anything suspends: the nodes read their storage when they first run. */
    private suspend fun fill(sim: RaftSimulation, entries: Int, bytes: Int, on: List<NodeId>) {
        val log = (1L..entries).map { LogEntry(it, term = 1L, command = ByteArray(bytes) { _ -> it.toByte() }) }
        sim.nodeIds.forEach { sim.storages.getValue(it).saveTerm(1L) }
        on.forEach { sim.storages.getValue(it).appendEntries(log) }
    }

    /** Every node that became the leader, in order. */
    private fun TestScope.leadersOf(sim: RaftSimulation): List<NodeId> {
        val leaders = mutableListOf<NodeId>()
        sim.nodes.forEach { (id, node) ->
            backgroundScope.launch { node.role.collect { if (it is RaftRole.Leader) leaders += id } }
        }
        return leaders
    }
}
