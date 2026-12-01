/**
 * Tests for the Raft-backed coordinated execution path in [WarpNode].
 *
 * Covers three behaviours introduced in B-2 (#859):
 * 1. A coordinated task proposes to the Raft log BEFORE invoking [coordinatedExecutor].
 * 2. Enqueuing a coordinated task without a [RaftNode] fails loud at enqueue time.
 * 3. Coordinated tasks execute exactly once across a three-node Raft cluster and survive
 *    a Raft leadership failover.
 *
 * The multi-node test uses [raftSimTest] and [MultiNodeRaftSim] per the repo's multi-node
 * test discipline: [StandardTestDispatcher], seeded per-node [Random] (inside the harness),
 * bounded [MultiNodeRaftSim.awaitTrue] — never [advanceUntilIdle]. The WarpNode instances
 * run in [TestScope.backgroundScope] alongside the Raft nodes.
 */
@file:OptIn(
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    kotlinx.serialization.ExperimentalSerializationApi::class,
)

package us.tractat.kuilt.warp

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.raft.test.FakeRaftNode
import us.tractat.kuilt.raft.test.raftSimTest
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.drainAntiEntropy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Short-cadence config shared by all tests in this file. */
private val RAFT_SIM_QUILTER_CONFIG = QuilterConfig(
    antiEntropyInterval = 100.milliseconds,
    fullStateRetryInterval = 150.milliseconds,
    expectVirtualTime = true,
)

private fun schedulerClock(scheduler: TestCoroutineScheduler): () -> Instant =
    { Instant.fromEpochMilliseconds(scheduler.currentTime) }

/**
 * Advances virtual time through five anti-entropy intervals then the settle window —
 * the same drain used by [WarpNodeTest] and [WarpNodeCoordinationTagTest].
 */
private fun TestScope.drainWarp() =
    drainAntiEntropy(
        RAFT_SIM_QUILTER_CONFIG.antiEntropyInterval,
        rounds = 5,
        settleWindow = ClaimStrategy.DEFAULT_SETTLE_WINDOW,
    )

class WarpNodeCoordinatedRaftSimTest {

    /**
     * A coordinated task's Raft proposal is sent BEFORE [coordinatedExecutor] is invoked,
     * and the proposal encodes the [TaskId] bytes.
     *
     * Proof: we intercept [FakeRaftNode.proposeBehavior] and record the sequence. Execution is
     * driven from the committed log ([onCoordinatedCommit]), so every `executed:<id>` is preceded
     * by a `proposed:<id>` — never the reverse. Under [StandardTestDispatcher] a single
     * always-leader [FakeRaftNode] replays `Leader` immediately, so the leadership-acquisition
     * re-drive ([redriveStrandedCoordinated]) and the claim path can each propose the same task
     * before [onCoordinatedCommit] records it in `coordinatedApplied` — a harmless redundant
     * proposal that the fence/dedup gates collapse to a single execution. The assertion pins the
     * durable invariant (proposal precedes execution; the executor runs exactly once), not the
     * exact proposal count, which the eager-inline `UnconfinedTestDispatcher` happened to fix at 1.
     */
    @Test
    fun coordinatedTaskProposesToRaftBeforeExecuting() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val loom = InMemoryLoom()
            val seam = loom.host(Pattern("raft-unit-test"))
            // Single-node ring: nodeA is the sole peer and therefore owns every task.
            // Using a fixed MutableStateFlow avoids any InMemoryLoom peer-discovery timing.
            val singlePeerRoster = MutableStateFlow<Set<PeerId>>(setOf(seam.selfId))

            val events = mutableListOf<String>()
            val lock = reentrantLock()

            val fakeRaft = FakeRaftNode(initialRole = RaftRole.Leader)
            fakeRaft.proposeBehavior = { command ->
                lock.withLock { events.add("proposed:${command.decodeToString()}") }
                fakeRaft.pushCommitted(command)
            }

            val taskId = TaskId("coord-raft-unit-task")

            val nodeA = WarpNode(
                selfId = seam.selfId,
                seam = seam,
                rosterFlow = singlePeerRoster,
                scope = backgroundScope,
                quilterConfig = RAFT_SIM_QUILTER_CONFIG,
                clock = schedulerClock(testScheduler),
                strategy = ClaimStrategy.Ring,
                registry = OpRegistry().also { it.register(OpId("free"), Op { args -> args }) },
                coordinatedExecutor = { tid ->
                    lock.withLock { events.add("executed:${tid.value}") }
                    "raft-result"
                },
                raftNode = fakeRaft,
                epoch = 0L,
                replicationClock = MonotonicMillis { testScheduler.currentTime },
            )

            nodeA.enqueue(taskId, CoordinationKind.Coordinated)
            drainWarp()

            val captured = lock.withLock { events.toList() }
            val proposed = "proposed:${taskId.value}"
            val executed = "executed:${taskId.value}"
            val firstExecuted = captured.indexOf(executed)
            assertAll(
                {
                    assertEquals(
                        proposed,
                        captured.firstOrNull(),
                        "the first event is a Raft proposal, never an execution: $captured",
                    )
                },
                {
                    assertTrue(
                        firstExecuted > 0 && captured.take(firstExecuted).all { it == proposed },
                        "coordinatedExecutor runs only after a Raft commit — every prior event is a proposal: $captured",
                    )
                },
                {
                    assertEquals(
                        1,
                        captured.count { it == executed },
                        "the fence/dedup gates collapse redundant proposals to exactly one execution: $captured",
                    )
                },
                { assertNotNull(nodeA.results[taskId], "result present after execution") },
            )

            nodeA.close()
        }

    /**
     * [WarpNode.enqueue] with [CoordinationKind.Coordinated] throws [IllegalStateException]
     * immediately when no [raftNode] was supplied — fail-loud, not silent ring downgrade.
     */
    @Test
    fun coordinatedTaskWithoutRaftNodeFailsLoud() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val loom = InMemoryLoom()
            val seam = loom.host(Pattern("raft-required-test"))

            val node = WarpNode(
                selfId = seam.selfId,
                seam = seam,
                rosterFlow = seam.rosterSnapshot(),
                scope = backgroundScope,
                quilterConfig = RAFT_SIM_QUILTER_CONFIG,
                clock = schedulerClock(testScheduler),
                registry = OpRegistry().also { it.register(OpId("free"), Op { args -> args }) },
                // raftNode intentionally omitted — must fail loud at enqueue
                epoch = 0L,
                replicationClock = MonotonicMillis { testScheduler.currentTime },
            )

            assertFailsWith<IllegalStateException>("enqueue(Coordinated) without raftNode must throw") {
                node.enqueue(TaskId("no-raft-task"), CoordinationKind.Coordinated)
            }

            node.close()
        }

    /**
     * Coordinated tasks execute exactly once in a three-node Raft cluster, including
     * after a Raft leadership failover.
     *
     * Phase 1: elect leader, enqueue 3 coordinated tasks (one per warp node), verify
     * all 3 execute exactly once.
     *
     * Phase 2: partition the Raft leader, elect a replacement, heal, wait for the
     * old leader to step down, then enqueue 3 more tasks. Verify the 6-total execution
     * count — no task executes twice.
     *
     * Multi-node Raft discipline:
     * - [raftSimTest] provides [StandardTestDispatcher] + the wall-clock wedge backstop.
     * - [MultiNodeRaftSim] handles per-node seeded [Random], backgroundScope child scopes,
     *   and the bounded [MultiNodeRaftSim.awaitLeader] / [MultiNodeRaftSim.awaitTrue] helpers.
     * - [ClaimStrategy.Ring] on each [WarpNode] eliminates the settle-window delay so the
     *   test runs entirely in bounded virtual-time ticks.
     * - [MultiNodeRaftSim.checkInvariants] asserts election safety and state-machine safety
     *   after each phase.
     */
    @Test
    fun coordinatedTaskExecutesExactlyOnceAcrossLeaderFailover() = raftSimTest(n = 3) { sim ->
        val loom = InMemoryLoom()
        val seams = listOf(
            loom.host(Pattern("warp-raft-failover")),
            loom.join(InMemoryTag("wrf-b")),
            loom.join(InMemoryTag("wrf-c")),
        )

        var executionCount = 0
        val executionLock = reentrantLock()

        val warpNodes = sim.nodeIds.mapIndexed { i, nodeId ->
            WarpNode(
                selfId = seams[i].selfId,
                seam = seams[i],
                rosterFlow = seams[i].rosterSnapshot(),
                scope = backgroundScope,
                quilterConfig = RAFT_SIM_QUILTER_CONFIG,
                clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) },
                strategy = ClaimStrategy.Ring,
                registry = OpRegistry().also { it.register(OpId("free"), Op { args -> args }) },
                coordinatedExecutor = { _ ->
                    executionLock.withLock { executionCount++ }
                    "raft-coordinated"
                },
                raftNode = sim.nodes[nodeId]!!,
                epoch = 0L,
                replicationClock = MonotonicMillis { testScheduler.currentTime },
            )
        }

        // Let initial WarpNode roster flows settle before proceeding.
        sim.settle()

        // ── Phase 1: normal operation ────────────────────────────────────────────
        sim.awaitLeader()
        val initialLeaderId = sim.nodeIds.first { sim.nodes[it]!!.role.value is RaftRole.Leader }

        val phase1Tasks = (1..3).map { TaskId("p1-$it") }
        phase1Tasks.forEachIndexed { i, task ->
            warpNodes[i].enqueue(task, CoordinationKind.Coordinated)
        }

        sim.awaitTrue("phase-1 executions complete (3)", within = 4.seconds) {
            executionLock.withLock { executionCount } == 3
        }
        sim.checkInvariants()

        // ── Phase 2: Raft leader failover ────────────────────────────────────────
        val survivors = sim.nodeIds.filter { it != initialLeaderId }.toSet()
        sim.partitionOff(initialLeaderId)
        sim.awaitLeader(among = survivors)
        sim.heal()
        // Wait for the old leader to step down before proposing again, so every
        // propose() call forwards to the new leader rather than hanging on the stale one.
        sim.awaitRole(initialLeaderId, RaftRole.Follower)

        val phase2Tasks = (1..3).map { TaskId("p2-$it") }
        phase2Tasks.forEachIndexed { i, task ->
            warpNodes[i].enqueue(task, CoordinationKind.Coordinated)
        }

        sim.awaitTrue("phase-2 executions complete (6 total)", within = 4.seconds) {
            executionLock.withLock { executionCount } == 6
        }
        sim.checkInvariants()

        warpNodes.forEach { it.close() }
    }

    /**
     * #879 window (b) at cluster level: a coordinated task stranded by an incapacitated
     * leader is re-driven to completion by the next leader.
     *
     * Interleaving: the leader picks the committed entry off its log and starts executing,
     * but never finishes (its executor hangs — the crash-mid-execution shape). The commit
     * has been *consumed* on every node ([RaftNode.committed] is replay-0): the followers
     * skipped it on the role check and the leader will never record a result or remove the
     * task from the coordinated queue. Pre-fix there is no re-drive path, so once the leader
     * is deposed the task strands forever and the second await below times out.
     *
     * With the fix, the new leader's leadership-acquisition re-drive re-proposes the stranded
     * queue entry; the fresh committed entry fires the (fenced) execution path on the new
     * leader and the task completes exactly once.
     */
    @Test
    fun strandedCoordinatedTaskIsRedrivenByTheNextLeader() = raftSimTest(n = 3) { sim ->
        val loom = InMemoryLoom()
        val seams = listOf(
            loom.host(Pattern("warp-raft-redrive")),
            loom.join(InMemoryTag("wrr-b")),
            loom.join(InMemoryTag("wrr-c")),
        )

        val lock = reentrantLock()
        val started = mutableListOf<NodeId>()
        val completed = mutableListOf<NodeId>()
        val hangOn = atomic<NodeId?>(null)

        val warpNodes = sim.nodeIds.mapIndexed { i, nodeId ->
            WarpNode(
                selfId = seams[i].selfId,
                seam = seams[i],
                rosterFlow = seams[i].rosterSnapshot(),
                scope = backgroundScope,
                quilterConfig = RAFT_SIM_QUILTER_CONFIG,
                clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) },
                strategy = ClaimStrategy.Ring,
                registry = OpRegistry().also { it.register(OpId("free"), Op { args -> args }) },
                coordinatedExecutor = { _ ->
                    lock.withLock { started.add(nodeId) }
                    // The initial leader is incapacitated mid-execution: it consumed the
                    // committed entry but never completes, records, or removes the task.
                    if (nodeId == hangOn.value) awaitCancellation()
                    lock.withLock { completed.add(nodeId) }
                    "redriven"
                },
                raftNode = sim.nodes[nodeId]!!,
                epoch = 0L,
                replicationClock = MonotonicMillis { testScheduler.currentTime },
            )
        }

        sim.settle()
        sim.awaitLeader()
        val initialLeaderId = sim.nodeIds.first { sim.nodes[it]!!.role.value is RaftRole.Leader }
        hangOn.value = initialLeaderId

        warpNodes[0].enqueue(TaskId("stranded-task"), CoordinationKind.Coordinated)

        sim.awaitTrue("initial leader started executing (and hung)") {
            lock.withLock { initialLeaderId in started }
        }
        // Every node must consume the entry's commit *as a follower* before the leader is
        // deposed — otherwise the next leader's current-term no-op would advance commitIndex
        // and emit the entry fresh while it already holds leadership, which is not the
        // stranded interleaving this test pins.
        val committedThrough = sim.nodes[initialLeaderId]!!.commitIndex.value
        sim.awaitCommit(committedThrough)

        // Depose the incapacitated leader. The task is now stranded: every survivor observed
        // the commit as a follower and skipped it, and committed is replay-0.
        sim.partitionOff(initialLeaderId)
        val survivors = sim.nodeIds.filter { it != initialLeaderId }.toSet()
        sim.awaitLeader(among = survivors)

        // Without the leadership-acquisition re-drive this await times out.
        sim.awaitTrue("new leader re-drives the stranded task", within = 4.seconds) {
            lock.withLock { completed.size } == 1
        }
        sim.heal()
        // Drain the transient dual-leader overlap before checking election safety.
        sim.awaitRole(initialLeaderId, RaftRole.Follower)

        val executedBy = lock.withLock { completed.single() }
        val executedByWarp = warpNodes[sim.nodeIds.indexOf(executedBy)]
        assertAll(
            { assertTrue(executedBy in survivors, "re-driven execution ran on a surviving voter") },
            { assertNotNull(executedByWarp.results[TaskId("stranded-task")], "result recorded after re-drive") },
        )
        sim.checkInvariants()

        warpNodes.forEach { it.close() }
    }
}
