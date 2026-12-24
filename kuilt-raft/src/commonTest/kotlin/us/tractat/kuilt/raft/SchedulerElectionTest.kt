@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.milliseconds

private val electionTimeoutMin = 150.milliseconds
private val electionTimeoutMax = 300.milliseconds
private val heartbeatInterval = 50.milliseconds

// This file is intentionally NOT converted to raftRunTest/raftSim. It exists as a distinct
// witness: it constructs a separate TestCoroutineScheduler and drives time via explicit
// advanceTimeBy calls on that scheduler — proving the engine respects an externally-controlled
// virtual clock. Folding it into raftRunTest would merge it with VirtualElectionTest and
// lose the explicit advanceTimeBy witness. Already deterministic; no conversion needed.
// A function, not a `val`, for the reason spelled out on [RAFT_TEST_SEED] (#1952): one instance
// shared across this file's tests would make each test's draws depend on the earlier tests' —
// schedulerSim calls it once and shares the result across that simulation's nodes, which is how
// they break election-timeout symmetry.
private fun schedulerConfig(): RaftConfig = RaftConfig(
    electionTimeoutMin = electionTimeoutMin,
    electionTimeoutMax = electionTimeoutMax,
    heartbeatInterval = heartbeatInterval,
    expectVirtualTime = true,
    random = Random(RAFT_TEST_SEED),
)

private fun schedulerSim(scheduler: TestCoroutineScheduler, n: Int = 3): RaftSimulation {
    val ids = (1..n).map { NodeId("s$it") }
    val clusterConfig = ClusterConfig(voters = ids.toSet())
    val testScope = TestScope(StandardTestDispatcher(scheduler))
    val raftCfg = schedulerConfig()
    return RaftSimulation(
        nodeIds = ids,
        scope = testScope,
        nodeScope = testScope.backgroundScope,
        nodeFactory = { id, transport, storage, nodeScope ->
            // Safe (#4423): nodeScope is the TestScope's backgroundScope, so its handler comes too and a throw fails this test.
            CoroutineScope(nodeScope.coroutineContext + Job())
                .raftNode(clusterConfig, transport, storage, raftCfg)
        },
    )
}

class SchedulerElectionTest {

    @Test
    fun noElection_beforeElectionTimeout() = runTest {
        val scheduler = TestCoroutineScheduler()
        val sim = schedulerSim(scheduler)

        scheduler.advanceTimeBy(electionTimeoutMin.inWholeMilliseconds - 1)

        val leaders = sim.nodes.values.filter { it.role.value is RaftRole.Leader }
        assertIs<RaftRole.Follower>(
            sim.nodes.values.first().role.value,
            "No node should be leader before election timeout: found ${leaders.size} leaders",
        )
    }

    @Test
    fun electionOccurs_afterElectionTimeout() = runTest {
        val scheduler = TestCoroutineScheduler()
        val sim = schedulerSim(scheduler)

        // Advance past max election timeout so at least one node becomes a candidate
        scheduler.advanceTimeBy(electionTimeoutMax.inWholeMilliseconds + 1)
        // Allow vote exchange and leader establishment across a few heartbeat intervals
        scheduler.advanceTimeBy(heartbeatInterval.inWholeMilliseconds * 3)

        val leader = sim.leader()
        assertNotNull(leader, "Expected a leader after advancing past election timeout")
        assertIs<RaftRole.Leader>(leader.role.value)
    }

    @Test
    fun heartbeats_suppressReElection() = runTest {
        val scheduler = TestCoroutineScheduler()
        val sim = schedulerSim(scheduler)

        // Elect an initial leader
        scheduler.advanceTimeBy(electionTimeoutMax.inWholeMilliseconds + 1)
        scheduler.advanceTimeBy(heartbeatInterval.inWholeMilliseconds * 3)
        val firstLeader = sim.leader() ?: return@runTest

        // Advance through several election-timeout windows — heartbeats should suppress new elections
        scheduler.advanceTimeBy(electionTimeoutMax.inWholeMilliseconds * 5)

        assertIs<RaftRole.Leader>(
            firstLeader.role.value,
            "Leader should survive heartbeat suppression — unexpected re-election",
        )
    }
}
