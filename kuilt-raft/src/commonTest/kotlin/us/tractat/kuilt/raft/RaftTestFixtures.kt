/**
 * # Deterministic virtual-time contract for raft tests (issue #383)
 *
 * Every raft test that constructs a real [RaftNode] (via [raftSim] or by calling
 * `nodeScope.raftNode(...)` directly) runs under **[kotlinx.coroutines.test.StandardTestDispatcher]
 * bound to the enclosing `runTest`'s `TestCoroutineScheduler`** — see [raftRunTest]. This makes the
 * suite deterministic regardless of host load.
 *
 * ## `delay()` is already virtual — the engine needs no production change
 *
 * A common misconception (which the previous version of this banner asserted, and which was
 * empirically wrong) is that the engine's election/heartbeat `delay()` calls "elapse on the wall
 * clock" under `runTest`. They do **not**: any `TestDispatcher` constructed with no explicit
 * scheduler binds to the enclosing `runTest`'s `TestCoroutineScheduler`, so every engine `delay()`
 * is virtual — a 5 s delay advances virtual time 5 s and consumes ~0 ms wall. No production timer
 * change is required to test under virtual time.
 *
 * ## The real defect was *ordering*, and `StandardTestDispatcher` fixes it
 *
 * The suite previously ran on `UnconfinedTestDispatcher`, which runs continuations **eagerly
 * inline**. At a single virtual instant the interleaving of an engine timer firing against an
 * in-flight message round-trip then depended on how many continuation steps the CPU happened to
 * take — load-dependent ordering, the exact flake issue #383 reproduced.
 *
 * [StandardTestDispatcher] is **FIFO at each virtual instant** (no eager inline execution), so the
 * ordering of timers vs message round-trips is fixed and reproducible on any machine. That — not a
 * wall-clock change — is the whole fix.
 *
 * ## How to write a deterministic raft test
 *
 * - Wrap the body in [raftRunTest] and build the cluster with [raftSim] (or [singleVoterNode]).
 * - Pass the test `TestScope` as `scope` and `backgroundScope` as `nodeScope`, so the engine's
 *   never-ending election/heartbeat loops are cancelled at teardown without an
 *   [kotlinx.coroutines.test.UncompletedCoroutinesError].
 * - Wait on cluster state **only** through the bounded [RaftSimulation] `await*` helpers (or
 *   [settle]). Each suspends on virtual `delay`, which `runTest` auto-advances — they drive time
 *   for you. Plain `delay(n)` in a body is fine too; it advances virtual time.
 * - **Never call `advanceUntilIdle()`.** The engine never quiesces (heartbeat/election timers
 *   perpetually re-arm), so it would spin forever. The `await*` helpers advance time in bounded
 *   steps and fail fast with a state dump on non-convergence instead.
 * - If you launch a collector into `backgroundScope` and then expect it to observe a *subsequent*
 *   emission, call [RaftSimulation.settle] after the `launch` so the collector actually subscribes
 *   before you produce the event (under FIFO scheduling a launched coroutine does not run until time
 *   advances — this was the lone conversion fix in `CommittedReplayTest`).
 *
 * [fastRaftConfig] sets `expectVirtualTime = true` to suppress the [RaftNode] TestDispatcher
 * guard across the whole suite. If you introduce a new fixture, mirror this config — and mint its
 * seeded RNG per simulation, never as a shared top-level `val` (see [RAFT_TEST_SEED], #1952).
 */
@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Run a `:kuilt-raft` consensus test under [StandardTestDispatcher] (virtual, deterministic time),
 * backstopped at [TEST_WEDGE_BACKSTOP].
 *
 * [StandardTestDispatcher] gives FIFO ordering at each virtual instant — see the banner above for
 * why that, not a wall-clock change, is what makes the suite deterministic. The dispatcher binds to
 * this `runTest`'s `TestCoroutineScheduler`, so the engine's `delay()`-based timers are virtual and
 * the [RaftSimulation] `await*` helpers (which suspend on virtual `delay`) drive time forward as
 * `runTest` auto-advances.
 *
 * ## [timeout] is a wedge backstop, never an assertion (#1739)
 *
 * The engine never quiesces (heartbeat/election timers perpetually re-arm), so `runTest` never
 * auto-idles and a non-converging body would otherwise hang. **The bounded await helpers are what
 * prevent that** — [RaftSimulation]'s `await*`/[RaftSimulation.settle] expire in *virtual* time and
 * throw an `AssertionError` carrying a full cluster [RaftSimulation.dumpState]. That is fast (~1 s
 * of wall clock) *and* diagnosable *and* indifferent to host load, because a virtual bound cannot
 * be stretched by contention.
 *
 * [timeout] is only the outer ceiling behind them, for the residual wedge that happens *outside* an
 * `await*` bound. It is **wall-clock over a virtual-time trajectory**, so it measures the host and
 * not the code: a busy box inflates the wall time while the trajectory is bit-for-bit unchanged.
 * Tightening it therefore asserts nothing about raft, and it pre-empts the legible detectors above
 * with a bare `UncompletedCoroutinesError`. #1891 red-lit `apple-nightly` on `main` exactly this
 * way — a 5 s ceiling with 1.8× headroom against a measured 2.65× contention degradation, i.e.
 * *deterministically* under load rather than flakily.
 *
 * So do not lower [TEST_WEDGE_BACKSTOP] and do not reintroduce a per-call-site override below it.
 * The property to hold is that **no real-time ceiling is load-bearing for a virtual-time test** —
 * a rule naming a specific number is trivially evaded by picking the next one down, which is why
 * `forbidTightRunTestTimeout` (root `build.gradle.kts`) rejects bare duration literals rather than
 * any particular value. Never use `advanceUntilIdle()`.
 */
internal fun raftRunTest(
    timeout: Duration = TEST_WEDGE_BACKSTOP,
    body: suspend TestScope.() -> Unit,
): TestResult = runTest(StandardTestDispatcher(), timeout = timeout, testBody = body)

/** Bundles a single-voter [RaftNode] with its injectable [storage] for compaction tests. */
internal class SingleVoterHarness(val node: RaftNode, val storage: InMemoryRaftStorage)

/**
 * Bounded await for a single-voter harness: suspend until [node]'s commit index reaches [index],
 * failing fast (via [withTimeout]) rather than hanging if the node never commits. The sibling of
 * [RaftSimulation.awaitCommit] for the single-node path — kept in this sanctioned fixture file so the
 * raw `commitIndex.first` lives behind the bound (issue #192 harness discipline), not in test bodies.
 */
internal suspend fun SingleVoterHarness.awaitCommit(index: Long, within: Duration = 2.seconds) {
    withTimeout(within) { node.commitIndex.first { it >= index } }
}

/**
 * Builds a single-voter [RaftNode] backed by [InMemoryRaftNetwork] — the same transport
 * already used by all multi-node tests — and returns a [SingleVoterHarness] that exposes
 * both the node and its [storage].
 *
 * [storage] is injectable so Task 5's recovery test can pre-load a persisted snapshot + log.
 */
internal fun singleVoterNode(
    scope: CoroutineScope,
    storage: InMemoryRaftStorage = InMemoryRaftStorage(),
    identity: ClientIdentity = ClientIdentity.Auto,
    config: RaftConfig = fastRaftConfig(),
): SingleVoterHarness {
    val self = NodeId("solo")
    val cluster = ClusterConfig(voters = setOf(self))
    val network = InMemoryRaftNetwork()
    val transport = network.transport(self)
    val node = scope.raftNode(cluster, transport, storage, config, identity)
    return SingleVoterHarness(node, storage)
}

/**
 * Fast timings for deterministic tests — elections fire in single-digit ms.
 *
 * The election timeout is drawn from a **seeded** [kotlin.random.Random]. Under
 * [StandardTestDispatcher] scheduling is deterministic, but the *duration* each node waits is still
 * an RNG draw — an unseeded `Random.Default` reintroduces non-determinism in the timeouts (the
 * residual flake of issue #383: a partitioned leader's election timeout occasionally drew below a
 * test's `delay`, stepping it down before the test acted). Seeding pins every draw so the whole
 * engine is reproducible. NEVER seed in production — see [RaftConfig.random].
 *
 * **A function, not a `val`, and that is load-bearing** (#1952). Each call mints a *fresh*
 * `Random(RAFT_TEST_SEED)`, so every simulation starts at the same position in the stream. A shared
 * top-level instance pins only the stream — see [RAFT_TEST_SEED] for why that is not enough.
 *
 * **Call it once per simulation and share the result across that simulation's nodes.** The nodes
 * break election-timeout symmetry by drawing *successive* values from one stream; give each node its
 * own `fastRaftConfig()` and they all draw the same first value, so no node's timer fires first and
 * the cluster can fail to elect. Hoist it to a local `val` and close over *that* from the node
 * factory (the classic shape being `RaftSimulation(nodeFactory = { … raftNode(…, cfg) })`, whose
 * lambda runs once per node).
 */
internal fun fastRaftConfig(): RaftConfig = RaftConfig(
    electionTimeoutMin = 5.milliseconds,
    electionTimeoutMax = 10.milliseconds,
    heartbeatInterval = 2.milliseconds,
    expectVirtualTime = true,  // see banner above — raft tests run on StandardTestDispatcher under virtual time
    random = Random(RAFT_TEST_SEED),
)

/**
 * Fixed seed for the raft suite's election-timeout RNG.
 *
 * What a seed buys is the *stream*: a [kotlin.random.Random] built from it yields the same values in
 * the same order on every run and every host. What it does **not** buy is any given test's *position
 * in* that stream. A single `Random` instance shared across the module hands out draws in one long
 * sequence, so where a test lands in it is a function of how many draws every preceding test in the
 * same process consumed — i.e. of the suite's composition and execution order, not of the code under
 * test. Adding or deleting one unrelated `@Test` then re-rolls every test after it, and a green suite
 * says only "this position happened to satisfy the assertions" (#1952).
 *
 * So the guarantee this seed underwrites, stated exactly: **each simulation that mints its own
 * `Random(RAFT_TEST_SEED)` starts from the same position on every run, whatever ran before it.**
 * Any fixture building its own [RaftConfig] must therefore both seed `random` with this constant and
 * mint that [kotlin.random.Random] per simulation — never hoist one to a top-level `val`.
 * [fastRaftConfig] is the canonical example; a `private val` *inside* a test class is fine too, since
 * the test framework instantiates the class per test method.
 */
internal const val RAFT_TEST_SEED = 383L

/**
 * Build a [RaftSimulation] of [n] voters wired with [config].
 *
 * [scope] is the simulation's outer scope (pass the test's `TestScope`);
 * [nodeScope] hosts the node coroutines (pass `backgroundScope` so the infinite
 * election/heartbeat loops are cancelled when the test body finishes without
 * causing [kotlinx.coroutines.test.UncompletedCoroutinesError]).
 */
internal fun raftSim(
    scope: CoroutineScope,
    nodeScope: CoroutineScope,
    n: Int = 3,
    config: RaftConfig = fastRaftConfig(),
    maxPayloadBytes: Int? = null,
): RaftSimulation {
    val ids = (1..n).map { NodeId("v$it") }
    val cluster = ClusterConfig(voters = ids.toSet())
    return RaftSimulation(
        nodeIds = ids,
        scope = scope,
        nodeScope = nodeScope,
        maxPayloadBytes = maxPayloadBytes,
        nodeFactory = { _, transport, storage, childScope ->
            childScope.raftNode(cluster, transport, storage, config)
        },
    )
}

/**
 * Suspend until some node in [sim] is leader; fail fast with a full state dump otherwise.
 *
 * Thin delegator to [RaftSimulation.awaitLeader] — the single bounded, dump-on-timeout
 * implementation. Kept as a free function so existing `awaitLeader(sim)` call sites need
 * no change.
 */
internal suspend fun awaitLeader(sim: RaftSimulation): RaftNode = sim.awaitLeader()

/**
 * Starts a node over [storage] — a single voter unless [start] says otherwise — in a scope whose failures
 * are **captured** rather than propagated, and returns the throwable the `RaftEngine` init-restore
 * surfaced — or `null` if the node started cleanly.
 *
 * The restore runs in a coroutine (`storage.term()` suspends, so it cannot happen in the `raftNode` call
 * itself), which is why the failure is observed through a [CoroutineExceptionHandler] on a [SupervisorJob]
 * rather than as a thrown constructor exception. `backgroundScope` is deliberately **not** used: it reports
 * uncaught exceptions as test failures, which would make the expected failure unassertable.
 *
 * Bounded by [withTimeoutOrNull] on virtual time, so a node that *does* start returns `null` promptly
 * instead of hanging on its perpetually re-arming election timer.
 *
 * Lives here rather than in a test class because several suites assert on the restore refusals — the term
 * bound (#1855), the log/snapshot-metadata bounds (#1887) and the restored-config bounds (#2676) — and this
 * is the sanctioned home for a bounded await (issue #192 harness discipline).
 *
 * [start] builds the node over [storage] in the capturing scope it is handed. The default is the
 * single-voter node; pass another to restore under a different `bootstrapConfig`, which a refusal
 * keyed on the bootstrap needs (#2676).
 */
internal suspend fun TestScope.awaitRestoreFailure(
    storage: InMemoryRaftStorage,
    within: Duration = 2.seconds,
    start: (CoroutineScope) -> Unit = { singleVoterNode(it, storage) },
): Throwable? {
    val caught = CompletableDeferred<Throwable>()
    val nodeScope = CoroutineScope(
        StandardTestDispatcher(testScheduler) +
            SupervisorJob() +
            CoroutineExceptionHandler { _, e -> caught.complete(e) },
    )
    try {
        start(nodeScope)
        return withTimeoutOrNull(within) { caught.await() }
    } finally {
        nodeScope.cancel()
    }
}
