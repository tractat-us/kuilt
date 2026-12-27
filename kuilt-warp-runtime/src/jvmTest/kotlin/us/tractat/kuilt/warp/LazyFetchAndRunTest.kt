/**
 * C5b end-to-end: lazy fetch-load-run of a kernel a node never had.
 *
 * A node whose [OpRegistry] lacks `reverse` is assigned a `reverse` task it owns on the ring.
 * It fetches the `reverse` bobbin from a peer that holds the bytes (via the node-owned
 * [BobbinExchange] over a reserved mux channel), loads it under the real [ChicoryWasmRuntime]
 * sandbox, registers it for reuse, runs it, and the reversed-bytes [OpResult] merges onto both
 * boards. This is the first point a peer executes a kernel it did not compile or hold.
 *
 * Coordination-free path (no Raft). Coroutine discipline mirrors [ChicoryRuntimeDispatchTest]:
 * [StandardTestDispatcher] (FIFO at each virtual instant) with bounded [advanceTimeBy] — never
 * [advanceUntilIdle] (anti-entropy timers re-arm forever). These tests previously ran on
 * `UnconfinedTestDispatcher`, whose eager-inline continuation ordering made the two-node
 * fetch→load→run→record→converge round-trip load-dependent and flaked under CPU load (#966):
 * `runTimeTrapKernelRecordsTerminalErrorOnBothBoards` intermittently read a null board. FIFO
 * ordering removes that non-determinism. The wasm guest still runs on real wall-clock time inside
 * the runtime, so [settleUntil] bridges the real-IO completion into virtual time; the `runTest`
 * timeout sits well above it.
 */
@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.warp

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.warp.test.WasmKernelFixtures
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

private val C5B_QUILTER_CONFIG = QuilterConfig(
    antiEntropyInterval = 100.milliseconds,
    fullStateRetryInterval = 150.milliseconds,
    expectVirtualTime = true,
)

private fun c5bClock(scheduler: TestCoroutineScheduler): () -> Instant =
    { Instant.fromEpochMilliseconds(scheduler.currentTime) }

private val C5B_CADENCE = C5B_QUILTER_CONFIG.antiEntropyInterval

class LazyFetchAndRunTest {

    private val reverseWasm: ByteArray = WasmKernelFixtures.REVERSE

    private val importsWasm: ByteArray = WasmKernelFixtures.IMPORTS

    private val trapWasm: ByteArray = WasmKernelFixtures.TRAP

    /** A task id the ring assigns to [owner] under the [peers] roster (default seed/vnodes). */
    private fun taskOwnedBy(owner: PeerId, peers: Set<PeerId>): TaskId {
        val ring = TaskRing(peers)
        return generateSequence(0) { it + 1 }
            .map { TaskId("reverse-$it") }
            .first { ring.owner(it) == owner }
    }

    @Test
    fun fetchingNodeFetchesLoadsAndRunsAKernelItNeverHad() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val loom = InMemoryLoom()
            val seamA = loom.host(Pattern("c5b-lazyfetch"))
            val seamB = loom.join(InMemoryTag("b"))

            val reverseOpId = OpId("wasm:reverse")
            val reverseHash = Creel().put(reverseWasm)
            val opToBobbin = { op: OpId -> if (op == reverseOpId) reverseHash else null }

            // Serving node B pre-populates its creel with the bobbin bytes; fetching node A starts empty.
            val servingCreel = Creel().also { it.put(reverseWasm) }
            val registryA = OpRegistry() // lacks reverse — must lazy-fetch then cache here

            ChicoryWasmRuntime().use { runtimeA ->
                ChicoryWasmRuntime().use { runtimeB ->
                    val nodeA = WarpNode(
                        selfId = seamA.selfId, seam = seamA, rosterFlow = seamA.rosterSnapshot(),
                        scope = backgroundScope, quilterConfig = C5B_QUILTER_CONFIG,
                        clock = c5bClock(testScheduler),
                        registry = registryA,
                        lazyFetch = WarpLazyFetch(Creel(), runtimeA, opToBobbin),
                        epoch = 0L,
                        replicationClock = MonotonicMillis { testScheduler.currentTime },
                    )
                    @Suppress("UNUSED_VARIABLE")
                    val nodeB = WarpNode(
                        selfId = seamB.selfId, seam = seamB, rosterFlow = seamB.rosterSnapshot(),
                        scope = backgroundScope, quilterConfig = C5B_QUILTER_CONFIG,
                        clock = c5bClock(testScheduler),
                        registry = OpRegistry(), // also lacks reverse; serves bytes from its creel
                        lazyFetch = WarpLazyFetch(servingCreel, runtimeB, opToBobbin),
                        epoch = 0L,
                        replicationClock = MonotonicMillis { testScheduler.currentTime },
                    )

                    val input = "Hello, warp!".encodeToByteArray()
                    val taskId = taskOwnedBy(seamA.selfId, setOf(seamA.selfId, seamB.selfId))
                    nodeA.enqueue(taskId, TaskDescriptor(reverseOpId, input))
                    settleUntil(
                        cadence = C5B_CADENCE,
                        describe = {
                            "A.result=${nodeA.results[taskId] != null} B.result=${nodeB.results[taskId] != null}"
                        },
                    ) { nodeA.results[taskId] != null && nodeB.results[taskId] != null }

                    val expected = input.reversedArray()
                    val resultA = nodeA.results[taskId]
                    val resultB = nodeB.results[taskId]
                    assertAll(
                        { assertNotNull(resultA, "A must have the reverse result") },
                        { assertNotNull(resultB, "B must have the reverse result") },
                        { assertFalse(checkNotNull(resultA).isError, "result must not be a terminal error") },
                        { assertContentEquals(expected, checkNotNull(resultA).bytes, "A: reversed bytes") },
                        { assertContentEquals(expected, checkNotNull(resultB).bytes, "B: reversed bytes") },
                        {
                            assertTrue(
                                reverseOpId in registryA.registered,
                                "A's registry must cache the fetched op for reuse",
                            )
                        },
                    )
                }
            }
        }

    /**
     * C5b terminal-error (load-time): a node fetches the imports kernel ([WasmKernelFixtures.IMPORTS]), [WasmRuntime.load] throws
     * [WasmLoadException], and [WarpNode] records a terminal [OpResult.failure] that converges
     * onto both boards.  The second [settle] must produce no churn — the board is stable and the
     * executions counter does not advance again, proving anti-entropy is not hot-looping on the
     * failed task.
     */
    @Test
    fun loadTimeBrokenKernelRecordsTerminalErrorOnBothBoards() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val loom = InMemoryLoom()
            val seamA = loom.host(Pattern("c5b-terminal-load"))
            val seamB = loom.join(InMemoryTag("b"))

            val badOpId = OpId("wasm:imports-broken")
            val badHash = Creel().put(importsWasm)
            val opToBobbin = { op: OpId -> if (op == badOpId) badHash else null }

            // B holds the broken bytes so A can fetch them; A's creel starts empty.
            val servingCreel = Creel().also { it.put(importsWasm) }

            ChicoryWasmRuntime().use { runtimeA ->
                ChicoryWasmRuntime().use { runtimeB ->
                    val nodeA = WarpNode(
                        selfId = seamA.selfId, seam = seamA, rosterFlow = seamA.rosterSnapshot(),
                        scope = backgroundScope, quilterConfig = C5B_QUILTER_CONFIG,
                        clock = c5bClock(testScheduler),
                        registry = OpRegistry(),
                        lazyFetch = WarpLazyFetch(Creel(), runtimeA, opToBobbin),
                        epoch = 0L,
                        replicationClock = MonotonicMillis { testScheduler.currentTime },
                    )
                    @Suppress("UNUSED_VARIABLE")
                    val nodeB = WarpNode(
                        selfId = seamB.selfId, seam = seamB, rosterFlow = seamB.rosterSnapshot(),
                        scope = backgroundScope, quilterConfig = C5B_QUILTER_CONFIG,
                        clock = c5bClock(testScheduler),
                        registry = OpRegistry(),
                        lazyFetch = WarpLazyFetch(servingCreel, runtimeB, opToBobbin),
                        epoch = 0L,
                        replicationClock = MonotonicMillis { testScheduler.currentTime },
                    )

                    val taskId = taskOwnedBy(seamA.selfId, setOf(seamA.selfId, seamB.selfId))
                    nodeA.enqueue(taskId, TaskDescriptor(badOpId, ByteArray(0)))
                    settleUntil(
                        cadence = C5B_CADENCE,
                        describe = {
                            "A.result=${nodeA.results[taskId] != null} B.result=${nodeB.results[taskId] != null}"
                        },
                    ) { nodeA.results[taskId] != null && nodeB.results[taskId] != null }

                    val resultA = nodeA.results[taskId]
                    val resultB = nodeB.results[taskId]
                    val executionsAfterFirstSettle = nodeA.executions.value
                    assertAll(
                        { assertNotNull(resultA, "A must record a terminal error") },
                        { assertNotNull(resultB, "terminal error must converge onto B") },
                        { assertTrue(checkNotNull(resultA).isError, "A's result must be a terminal error") },
                        { assertTrue(checkNotNull(resultB).isError, "B's converged result must be terminal error") },
                        {
                            assertTrue(
                                executionsAfterFirstSettle > 0L,
                                "executions counter advanced — implies task removed from queue",
                            )
                        },
                    )

                    // Second settle must not produce churn — no retry storm on the broken bobbin.
                    quiesce(C5B_CADENCE)
                    assertAll(
                        {
                            assertEquals(
                                resultA, nodeA.results[taskId],
                                "A's board must be stable after second settle",
                            )
                        },
                        {
                            assertEquals(
                                resultB, nodeB.results[taskId],
                                "B's board must be stable after second settle",
                            )
                        },
                        {
                            assertEquals(
                                executionsAfterFirstSettle, nodeA.executions.value,
                                "executions counter must not advance again — no retry storm",
                            )
                        },
                    )
                }
            }
        }

    /**
     * A kernel whose `(start)` fails must cost one load, not one per change to the queue (#4600).
     *
     * A task left unclaimed is tried again whenever the queue or the roster changes, so on a quiet
     * node a raw failure only looks like a missing result. The later tasks here are the changes: their
     * op resolves to nothing, so they stand by, and [CountingRuntime] counts what they cause.
     */
    @Test
    fun aKernelWhoseStartFunctionFailsIsLoadedOnce() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val loom = InMemoryLoom()
            val seamA = loom.host(Pattern("start-fails"))
            val seamB = loom.join(InMemoryTag("b"))
            val opId = OpId("wasm:start-fails")
            val servingCreel = Creel()
            val hash = servingCreel.put(WasmKernelFixtures.START_FILL_PAST_MEMORY)
            val opToBobbin = { op: OpId -> hash.takeIf { op == opId } }

            ChicoryWasmRuntime().use { chicory ->
                val runtimeA = CountingRuntime(chicory)
                fun node(seam: Seam, creel: Creel, runtime: WasmRuntime) = WarpNode(
                    selfId = seam.selfId, seam = seam, rosterFlow = seam.rosterSnapshot(),
                    scope = backgroundScope, quilterConfig = C5B_QUILTER_CONFIG,
                    clock = c5bClock(testScheduler),
                    registry = OpRegistry(),
                    lazyFetch = WarpLazyFetch(creel, runtime, opToBobbin),
                    epoch = 0L,
                    replicationClock = MonotonicMillis { testScheduler.currentTime },
                )
                val nodeA = node(seamA, Creel(), runtimeA)
                val nodeB = node(seamB, servingCreel, chicory)

                val taskId = taskOwnedBy(seamA.selfId, setOf(seamA.selfId, seamB.selfId))
                nodeA.enqueue(taskId, TaskDescriptor(opId, ByteArray(0)))
                settleUntil(C5B_CADENCE, { "the kernel was never loaded" }) { runtimeA.loads.get() > 0 }
                repeat(3) {
                    nodeA.enqueue(TaskId("later-$it"), TaskDescriptor(OpId("unresolved"), ByteArray(0)))
                    quiesce(C5B_CADENCE)
                }

                assertAll(
                    { assertEquals(true, nodeA.results[taskId]?.isError, "A records the failure") },
                    { assertEquals(true, nodeB.results[taskId]?.isError, "the failure reaches B") },
                    { assertEquals(1, runtimeA.loads.get(), "the kernel is loaded once") },
                )
            }
        }

    /** Counts [load] calls. Atomic because a load runs on whichever thread the node executes on. */
    private class CountingRuntime(private val delegate: WasmRuntime) : WasmRuntime {
        val loads = AtomicInteger()

        override fun load(bytes: ByteArray): Op {
            loads.incrementAndGet()
            return delegate.load(bytes)
        }
    }

    /**
     * C5b terminal-error (run-time): the trap kernel ([WasmKernelFixtures.TRAP]) loads cleanly but traps during [Op.invoke],
     * surfacing as [WasmExecutionException].  Same convergence + stability assertions as the
     * load-time case, exercising the second [recordTerminalError] call site in
     * [WarpNode.executeViaRegistry].
     */
    @Test
    fun runTimeTrapKernelRecordsTerminalErrorOnBothBoards() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val loom = InMemoryLoom()
            val seamA = loom.host(Pattern("c5b-terminal-run"))
            val seamB = loom.join(InMemoryTag("b"))

            val trapOpId = OpId("wasm:trap-kernel")
            val trapHash = Creel().put(trapWasm)
            val opToBobbin = { op: OpId -> if (op == trapOpId) trapHash else null }

            val servingCreel = Creel().also { it.put(trapWasm) }

            ChicoryWasmRuntime().use { runtimeA ->
                ChicoryWasmRuntime().use { runtimeB ->
                    val nodeA = WarpNode(
                        selfId = seamA.selfId, seam = seamA, rosterFlow = seamA.rosterSnapshot(),
                        scope = backgroundScope, quilterConfig = C5B_QUILTER_CONFIG,
                        clock = c5bClock(testScheduler),
                        registry = OpRegistry(),
                        lazyFetch = WarpLazyFetch(Creel(), runtimeA, opToBobbin),
                        epoch = 0L,
                        replicationClock = MonotonicMillis { testScheduler.currentTime },
                    )
                    @Suppress("UNUSED_VARIABLE")
                    val nodeB = WarpNode(
                        selfId = seamB.selfId, seam = seamB, rosterFlow = seamB.rosterSnapshot(),
                        scope = backgroundScope, quilterConfig = C5B_QUILTER_CONFIG,
                        clock = c5bClock(testScheduler),
                        registry = OpRegistry(),
                        lazyFetch = WarpLazyFetch(servingCreel, runtimeB, opToBobbin),
                        epoch = 0L,
                        replicationClock = MonotonicMillis { testScheduler.currentTime },
                    )

                    val taskId = taskOwnedBy(seamA.selfId, setOf(seamA.selfId, seamB.selfId))
                    nodeA.enqueue(taskId, TaskDescriptor(trapOpId, ByteArray(0)))
                    settleUntil(
                        cadence = C5B_CADENCE,
                        describe = {
                            "A.result=${nodeA.results[taskId] != null} B.result=${nodeB.results[taskId] != null}"
                        },
                    ) { nodeA.results[taskId] != null && nodeB.results[taskId] != null }

                    val resultA = nodeA.results[taskId]
                    val resultB = nodeB.results[taskId]
                    val executionsAfterFirstSettle = nodeA.executions.value
                    assertAll(
                        { assertNotNull(resultA, "A must record a terminal error on trap") },
                        { assertNotNull(resultB, "trap terminal error must converge onto B") },
                        { assertTrue(checkNotNull(resultA).isError, "A's result must be a terminal error") },
                        { assertTrue(checkNotNull(resultB).isError, "B's converged result must be terminal error") },
                        {
                            assertTrue(
                                executionsAfterFirstSettle > 0L,
                                "executions counter advanced — implies task removed from queue",
                            )
                        },
                    )

                    // Second settle must be stable — trap kernel must not be retried.
                    quiesce(C5B_CADENCE)
                    assertAll(
                        {
                            assertEquals(
                                resultA, nodeA.results[taskId],
                                "A's board must be stable after second settle",
                            )
                        },
                        {
                            assertEquals(
                                resultB, nodeB.results[taskId],
                                "B's board must be stable after second settle",
                            )
                        },
                        {
                            assertEquals(
                                executionsAfterFirstSettle, nodeA.executions.value,
                                "executions counter must not advance again — no retry storm",
                            )
                        },
                    )
                }
            }
        }

    /**
     * C5b regression guard: a symbolic-only node (no [WarpLazyFetch]) assigned an op its registry
     * lacks must **stand by** — the task stays pending, no result is recorded, no crash occurs.
     *
     * This is the pre-C5b behaviour that the lazy-fetch wiring must not change for null-[lazyFetch]
     * nodes.  Mirrors [SymbolicDispatchTest.ownerWithoutTheOpStandsByEvenWhenEnqueuerHasIt]; the
     * key distinction is that a fetchable bobbin mapping exists but the node cannot use it.
     */
    @Test
    fun symbolicOnlyNodeStandsByWhenLazyFetchAbsent() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val loom = InMemoryLoom()
            val seamA = loom.host(Pattern("c5b-symbolic-only"))
            val seamB = loom.join(InMemoryTag("b"))

            // An op backed by a real bobbin — but no node has lazyFetch wired.
            val fetchableOpId = OpId("wasm:fetchable-but-no-capability")

            // No lazyFetch on either node — symbolic-only configuration.
            val nodeA = WarpNode(
                selfId = seamA.selfId, seam = seamA, rosterFlow = seamA.rosterSnapshot(),
                scope = backgroundScope, quilterConfig = C5B_QUILTER_CONFIG,
                clock = c5bClock(testScheduler),
                registry = OpRegistry(),
                epoch = 0L,
                replicationClock = MonotonicMillis { testScheduler.currentTime },
            )
            @Suppress("UNUSED_VARIABLE")
            val nodeB = WarpNode(
                selfId = seamB.selfId, seam = seamB, rosterFlow = seamB.rosterSnapshot(),
                scope = backgroundScope, quilterConfig = C5B_QUILTER_CONFIG,
                clock = c5bClock(testScheduler),
                registry = OpRegistry(),
                epoch = 0L,
                replicationClock = MonotonicMillis { testScheduler.currentTime },
            )

            val taskId = taskOwnedBy(seamA.selfId, setOf(seamA.selfId, seamB.selfId))
            nodeA.enqueue(taskId, TaskDescriptor(fetchableOpId, ByteArray(0)))
            quiesce(C5B_CADENCE)

            assertAll(
                { assertNull(nodeA.results[taskId], "A lacks lazyFetch — must stand by, no result") },
                { assertNull(nodeB.results[taskId], "no result on B when owner stands by") },
            )
        }
}
