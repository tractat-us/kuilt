@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class, ExperimentalVersionOverloading::class, us.tractat.kuilt.quilter.QuilterInternalApi::class)

package us.tractat.kuilt.warp

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.serializer
import us.tractat.kuilt.core.BoundedCbor
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.MuxSeam
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.describeTraceForLog
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.crdt.EphemeralMap
import us.tractat.kuilt.crdt.EphemeralMapTracker
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.GSet
import us.tractat.kuilt.crdt.IncarnationClock
import us.tractat.kuilt.crdt.LWWRegister
import us.tractat.kuilt.crdt.ORMap
import us.tractat.kuilt.crdt.ORSet
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.liveness.HeartbeatPartitionDetector
import us.tractat.kuilt.liveness.PartitionEvent
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.quilter.Quilter
import us.tractat.kuilt.quilter.WriteTooLarge
import us.tractat.kuilt.quilter.checkReplicationTimeUnderTestDispatcher
import us.tractat.kuilt.quilter.freshReplicaId
import us.tractat.kuilt.raft.Committed
import us.tractat.kuilt.raft.RaftNode
import us.tractat.kuilt.raft.RaftRole
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val logger = KotlinLogging.logger("us.tractat.kuilt.warp.WarpNode")

/**
 * Ties the warp foundation together over a real [Seam].
 *
 * Each peer in the session claims and executes the tasks it owns on the consistent-hash
 * ring — `ring.owner(task) == selfId`. Results land in a shared, replicated [Results]
 * board.
 *
 * **Coordinated-path execution guarantee.** The [CoordinationKind.Coordinated] path
 * achieves exactly-once execution under stable leadership, leadership failover, and the
 * tested roster-churn scenarios. The mechanisms:
 * - Coordinated tasks **bypass the intent register** entirely (#873): consensus — the Raft
 *   log plus the leader-side gates below — is the sole arbiter of who executes, so the
 *   intent path's ad-hoc lowest-PeerId election never runs for them (and can no longer
 *   leak per-task intent entries).
 * - Each ring owner *proposes* the task to [raftNode] under an auto-drawn raft serial. A
 *   retry or re-drive may therefore commit a second entry for the same task; the gates
 *   below, keyed by [TaskId], absorb it.
 * - Execution is *driven from the committed log*, not from the `propose()` return. The
 *   background [onCoordinatedCommit] listener fires on every committed entry; only the
 *   current Raft leader proceeds, and it must first pass the **quorum fence** — a
 *   [RaftNode.readIndex] round confirming it still holds a voter quorum at its current
 *   term. A deposed-but-unaware leader cannot pass the fence (any quorum it could
 *   assemble intersects the majority that elected its successor at a higher term), so
 *   the transient dual-leader window (#879 a) closes at the execution decision point.
 * - A committed entry consumed while *no* node held leadership (mid-election — every node
 *   skips it on the role check, and `committed` is replay=0) is **re-driven**: on acquiring
 *   leadership a node re-proposes every coordinated-queue task it has not executed and
 *   that has no replicated result, giving the stranded task a fresh committed entry to
 *   fire from (#879 b). It skips tasks it has itself proposed as leader in the same tenure,
 *   whose entries are in its own log. That holds only while the role collector sees every
 *   leadership acquisition. [RaftRole.Leader] carries no term, so a step-down and re-election
 *   between two collections is invisible: the new term gets no re-drive at all (a gap older
 *   than the skip), and a task tagged just before the unseen step-down is skipped even if its
 *   entry was lost. Closing both needs a term-keyed tenure (follow-up to #3008).
 * - A local [coordinatedApplied] set plus the replicated coordinated-queue membership and
 *   [Results]-board gates deduplicate when two entries for the same task both committed
 *   (ring churn double-propose, or a re-drive racing the original entry).
 *
 * The residual window is execution *duration*: a leader that passes the fence and is
 * deposed while [coordinatedExecutor] is still running cannot be distinguished from a
 * crashed one, so the next leader's re-drive may run the task again (at-least-once in
 * that narrow case). Duplicate *results* are absorbed by the [Results] LWW ORMap backstop
 * and counted in [duplicates]; a non-idempotent executor should be tolerant of a rerun
 * that follows its own mid-flight interruption.
 *
 * **Roster source.** [WarpNode] drives the consistent-hash ring from [rosterFlow] — a
 * [Flow] of the live peer set. Two pluggable sources are provided:
 *
 * - [Seam.rosterSnapshot] — derives the roster from [Seam.peers]; cheap and eventually
 *   consistent. Preserves the pre-#826 behavior.
 * - [RaftNode.rosterSnapshot] — derives the roster from Raft's replicated [ClusterConfig];
 *   strongly consistent, minimising duplicate executions under stable membership.
 *
 * The roster source is **required** — absence would silently choose a consistency model
 * without the caller knowing. Pass the appropriate adapter for your use case.
 *
 * **Liveness-driven failover.** [WarpNode] maintains two failure-detection signals:
 *
 * 1. *Roster departure* — when a peer disappears from [rosterFlow], the ring is rebuilt
 *    immediately and pending tasks re-home to their new owner.
 * 2. *Heartbeat partition* — a [HeartbeatPartitionDetector] runs per admitted peer
 *    (peers in [rosterFlow] that are not [selfId]). When a peer becomes unresponsive
 *    (heartbeat timeout) or lost (reconnect window expired), it is added to
 *    [partitionedPeers] and excluded from the effective ring. On recovery it is removed.
 *    The effective ring is `rosterPeers - partitionedPeers`; tasks whose former owner
 *    is partitioned re-home to the next peer clockwise on the effective ring.
 *
 * The [Results] backstop ensures correctness under both signals: duplicate executions
 * during a failover window are absorbed, and the board converges to one entry per task.
 *
 * **Incoming fan-out.** [WarpNode] is the **sole collector** of [seam.incoming] (satisfying
 * the kuilt single-collection contract, ADR-034). Every received [Swatch] is fanned to
 * [rawIncoming] before the mux channels consume it. The internal [MuxSeam] subscribes to
 * [rawIncoming] rather than [seam.incoming] directly. Per-peer [HeartbeatPartitionDetector]s
 * subscribe to [rawIncoming] filtered by sender via [PerPeerSeam] — no second collection
 * of [seam.incoming] is ever needed.
 *
 * **Thread-safety.** Shared mutable state (`ring`, `claimed`, `partitionedPeers`,
 * `detectorJobs`, `rosterPeers`) is guarded by an explicit
 * [kotlinx.atomicfu.locks.ReentrantLock] so this type is safe under a multi-threaded
 * dispatcher. No `limitedParallelism(1)` confinement is used — see CLAUDE.md.
 *
 * **Injection contract.** [scope], [rosterFlow], and [clock] are required parameters.
 * Pass [kotlinx.coroutines.test.TestScope.backgroundScope] in tests, and a fixed
 * [Instant]-returning lambda for the clock.
 *
 * @param selfId This peer's identifier on the [seam].
 * @param seam The multi-peer session. [WarpNode] takes sole ownership of [Seam.incoming]
 *   by collecting it once and fanning every frame to [rawIncoming].
 * @param rosterFlow A [Flow] of the current live peer set, used to rebuild the hash ring
 *   on membership change. Use [Seam.rosterSnapshot] for eventual consistency or
 *   [RaftNode.rosterSnapshot] for strong consistency backed by Raft membership.
 * @param scope Coroutine scope for background collection jobs. Required — no default.
 * @param quilterConfig [QuilterConfig] for every internal [Quilter]: four, or five with a
 *   [lazyFetch]. Defaults to the [QuilterConfig] production defaults. Pass a short-cadence
 *   config in tests that need fast anti-entropy.
 * @param clock Provides the current [Instant] for per-peer [HeartbeatPartitionDetector]s.
 *   Required — never [kotlin.time.Clock.System] by default. Production callers use
 *   `{ Clock.System.now() }`; tests inject a fixed or virtual clock so liveness timeouts
 *   are deterministic.
 * @param heartbeatConfig Timing for per-peer heartbeat ping/pong. A tuning parameter —
 *   defaults to [HeartbeatConfig] production defaults (5 s interval, 15 s timeout,
 *   60 s reconnect window). Tests typically inject a short-cadence config.
 * @param strategy How owned tasks are claimed. [ClaimStrategy.Ring] is pure consistent-hash
 *   assignment; [ClaimStrategy.RingWithIntent] adds the intent-register safety net. Defaults
 *   to [ClaimStrategy.RingWithIntent].
 * @param registry The local op registry that maps symbolic [OpId]s to their [Op]
 *   implementations. A claiming peer resolves the [TaskDescriptor.op] here and runs its own
 *   registered copy — the function never travels; only the name does. An op absent from the
 *   registry leaves the task unclaimed and pending (the "bobbin not loaded yet" state — warp
 *   slices C4/C5 will service it via lazy-fetch; see [TaskDescriptor]).
 * @param coordinatedExecutor Suspending function for [CoordinationKind.Coordinated] tasks.
 *   Invoked **from the committed-log listener** ([onCoordinatedCommit]) on the current Raft
 *   leader, not inline after `propose()` — and only after the leader passes the
 *   [RaftNode.readIndex] quorum fence, so a deposed-but-unaware leader never fires it.
 *   [coordinatedApplied] plus the replicated queue/results gates prevent re-invocation when
 *   two entries for the same task both committed (churn double-propose or a re-drive racing
 *   the original entry). The one residual window is a leader deposed while this function is
 *   *mid-flight* — the next leader's re-drive may then run the task again; see the
 *   class-level guarantee note. Defaults to an explicit error so a caller who provides a
 *   [raftNode] but forgets to supply an executor surfaces the omission immediately rather
 *   than silently doing nothing.
 * @param raftNode [RaftNode] backing the [CoordinationKind.Coordinated] execution path.
 *   When supplied, the ring owner proposes the task to this Raft cluster for total-order
 *   delivery. Execution then fires from [raftNode.committed] on the Raft leader's [WarpNode],
 *   fenced by [RaftNode.readIndex] and backstopped by leadership-acquisition re-drive of
 *   stranded queue entries — exactly-once under leadership failover and warp-roster churn
 *   (see the class-level guarantee note for the one mid-execution-deposition residual).
 *
 *   It must use `ClientIdentity.Auto`, the default. This path draws auto serials on purpose (see
 *   [executeViaRaft]), and a node under `ClientIdentity.Durable` refuses every such propose. This node
 *   catches that as it would any failed propose, so a coordinated task would stay queued and never run.
 *
 *   **Required for coordinated tasks.** If `null`, calling [enqueue] with
 *   [CoordinationKind.Coordinated] throws [IllegalStateException] immediately — fail-loud,
 *   never a silent downgrade to the ring path. Pass a [us.tractat.kuilt.raft.test.FakeRaftNode]
 *   from `:kuilt-raft-test` configured as [us.tractat.kuilt.raft.RaftRole.Leader] for unit
 *   tests, or use [MultiNodeRaftSim][us.tractat.kuilt.raft.test.MultiNodeRaftSim] with real
 *   nodes for consensus-correct cluster tests.
 * @param lazyFetch The all-or-nothing lazy-code-mobility bundle ([Creel] + [WasmRuntime] +
 *   `opToBobbin`). When `null` (a symbolic-only node), an op missing from [registry] leaves the
 *   task pending ("bobbin not loaded yet") and anti-entropy re-evaluates — today's behavior. When
 *   non-null, an unresolved op is **fetched** via a node-owned [BobbinExchange] over a reserved mux
 *   channel, **loaded** via [WasmRuntime], registered for reuse, and run. A verified-but-broken
 *   kernel (load or run failure) records a terminal-error [OpResult] rather than retrying forever.
 * @param target This peer's compilation [Target]. When non-null **and** a [lazyFetch] is present,
 *   a bobbin-backed op resolves the best compiled variant for this target per execution and tiers
 *   up when one gossips in (counted in [executionsCompiled]). When null, resolution is exactly the
 *   C5b lazy-fetch behaviour (no tiering). Required to be explicit — a platform's target is never
 *   guessed.
 * @param admissionControl Opaque gate consulted on the free ([CoordinationKind.Free]) path
 *   immediately before a resolved op runs (see [executeViaRegistry]). [AdmissionControl.admit]
 *   returning `null` **defers** the task — it is unclaimed and retried on a later cycle, never
 *   dropped; a returned [AdmissionTicket] admits it and its [AdmissionTicket.settle] fires once
 *   the task completes. Defaults to [AdmissionControl.OPEN], which admits everything with a no-op
 *   ticket, so an un-gated node behaves bit-for-bit as before. The `:kuilt-warp-heddle` satellite
 *   supplies a weighted fair-share implementation keyed on [TaskDescriptor.lane]; warp core
 *   references no such type.
 * @param capabilityTtl How long a peer's advertised [CapSet] stays live on this node after it
 *   was last received, aged out by **local** receive time (never cross-peer wall-clock). A slot
 *   that stops refreshing expires after this window so a crashed peer's stale capability stops
 *   steering placement (H8, design §14.6). Re-advertise via [advertiseCapabilities] periodically
 *   to keep a slot live. A pure TTL tuning knob; the empty default view leaves placement over the
 *   whole roster (today's behaviour) until the first advertisement.
 * @param replicationClock The monotonic time every internal [Quilter] — the queue, results, intent and
 *   coordinated-queue replicators, and the [BobbinExchange] manifest when [lazyFetch] is present —
 *   times peer eviction, the dominated-digest backstop and its stale-digest skip on. Separate from
 *   [clock], which is wall time for heartbeat liveness and the capability board: **never pass a wall
 *   clock here**. Production leaves the default, [MonotonicMillis.System]. Under a `TestDispatcher`
 *   construction throws while this is still the default, so a test
 *   must pass `MonotonicMillis { testScheduler.currentTime }`. One clock feeds all five replicators: a
 *   [MonotonicMillis] is a read, so sharing it across their separately locked sections is safe.
 *   Each replicator keeps its own seeded peer-selection [kotlin.random.Random], derived from
 *   [selfId], because a seeded `Random` is not thread-safe and the five draw under different locks.
 */
public class WarpNode(
    public val selfId: PeerId,
    private val seam: Seam,
    rosterFlow: Flow<Set<PeerId>>,
    private val scope: CoroutineScope,
    quilterConfig: QuilterConfig = QuilterConfig(),
    private val clock: () -> Instant,
    private val heartbeatConfig: HeartbeatConfig = HeartbeatConfig(),
    private val strategy: ClaimStrategy = ClaimStrategy.RingWithIntent(),
    private val registry: OpRegistry,
    private val coordinatedExecutor: suspend (TaskId) -> String = { taskId ->
        error("No coordinatedExecutor provided for task $taskId — supply one to WarpNode")
    },
    private val raftNode: RaftNode? = null,
    private val lazyFetch: WarpLazyFetch? = null,
    private val target: Target? = null,
    private val admissionControl: AdmissionControl = AdmissionControl.OPEN,
    private val capabilityTtl: Duration = 30.seconds,
    /**
     * A per-process-boot **epoch** that seeds the high bits of this peer's capability-board clock,
     * so a restarted peer's capability advertisement always out-clocks its dead incarnation's
     * regardless of TTL timing. The capability board is an [EphemeralMap] (design §14.6), and its
     * restart recovery is otherwise only TTL-bounded — a permanent pre/post-restart divergence in
     * [capabilityView] would diverge [eligiblePeers] and therefore the ring owner, breaking the
     * §14.6 placement determinism (#1666). It MUST be **fresh and strictly increasing on every
     * incarnation** of this peer — a persisted monotonic boot counter is canonical. Required, not
     * defaulted: the node cannot self-generate restart-freshness without durable storage or true
     * entropy; never derive it from a test-seedable `Random`. Must be in `[0, 2^31)`.
     */
    epoch: Long,
    @IntroducedAt("0.7.9") replicationClock: MonotonicMillis = MonotonicMillis.System,
) {
    init {
        checkReplicationTimeUnderTestDispatcher(
            scope = scope,
            entryPoint = "WarpNode",
            clockParameter = "replicationClock",
            clock = replicationClock,
        )
    }

    /** This peer's row on the capability board, which is read by peer id, and in this node's own counters. */
    private val replica = ReplicaId(selfId.value)

    /**
     * The id this node writes the queue, the results, the intents and the coordinated queue under. It is new for each node,
     * since those name each write by its writer's id and a count that starts again with an empty board. A node that starts again
     * under the id of its last run names its first writes as peers know the old ones, and the merge drops them (#4821).
     */
    private val writer = freshReplicaId(selfId)

    /**
     * Owned child scope for **all** of this node's background coroutines — the seam fan-out,
     * the roster / queue / coordination collectors, the per-peer detectors, and every
     * claim/execute launch. Its [SupervisorJob] is a structural child of the injected [scope]
     * (so one failing coroutine neither tears down its siblings nor propagates to the caller's
     * scope), and [close] cancels it so a closed node goes fully inert.
     *
     * Launching into the injected [scope] directly (the pre-fix behaviour) let these collectors
     * outlive [close]: a roster emission arriving after the node's Quilters were closed drove a
     * claim into an already-closed Quilter, whose fail-fast [Quilter.apply] threw
     * `IllegalStateException` from a scope with no exception handler. That uncaught coroutine
     * exception was buffered by the coroutines-test exception collector and surfaced as an
     * `UncaughtExceptionsBeforeTest` against whichever `runTest` ran next (issue #1334).
     */
    private val ownJob = SupervisorJob(scope.coroutineContext[Job])
    private val ownScope = CoroutineScope(scope.coroutineContext + ownJob)

    /**
     * Broadcast bus for every raw inbound [Swatch] received on [seam].
     *
     * [WarpNode] is the **single collector** of [seam.incoming] (ADR-034). The init
     * block launches one coroutine that collects [seam.incoming] and emits each [Swatch]
     * here. All downstream consumers — the internal [MuxSeam] channels and per-peer
     * [HeartbeatPartitionDetector]s — subscribe to this flow rather than to
     * [seam.incoming] directly.
     *
     * Capacity 256 absorbs burst traffic before subscribers are scheduled. Frames emitted
     * before a subscriber starts are not replayed — for heartbeat liveness this is
     * acceptable; the next heartbeat cycle catches up.
     */
    internal val rawIncoming = MutableSharedFlow<Swatch>(
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    // MuxSeam consumes a proxy seam whose incoming is rawIncoming, not seam.incoming
    // directly. This keeps seam.incoming single-collection: only the init fan-out loop
    // below ever collects it.
    private val mux = MuxSeam(RawIncomingProxy(seam, rawIncoming.asSharedFlow()), scope)
    private val queueSeam = mux.channel(CHANNEL_QUEUE)
    private val resultsSeam = mux.channel(CHANNEL_RESULTS)

    /**
     * Quilter replicating the pending task queue.
     *
     * Each entry maps a [TaskId] to a [LWWRegister] holding its [TaskDescriptor].
     * The descriptor is the unit of work that travels: it carries the op name and args
     * so claiming peers can resolve and execute the op locally.
     */
    private val queueQuilter: Quilter<ORMap<TaskId, LWWRegister<TaskDescriptor>>> = Quilter(
        replica = writer,
        seam = queueSeam,
        initial = ORMap.empty(),
        stateSerializer = ORMap.serializer(serializer<TaskId>(), LWWRegister.serializer(serializer<TaskDescriptor>())),
        scope = scope,
        config = quilterConfig,
        clock = replicationClock,
        random = kotlin.random.Random(selfId.value.hashCode().toLong()),
    )

    /** Quilter replicating the results board. */
    private val resultsQuilter: Quilter<ORMap<TaskId, LWWRegister<OpResult>>> = Quilter(
        replica = writer,
        seam = resultsSeam,
        initial = ORMap.empty(),
        stateSerializer = ORMap.serializer(serializer<TaskId>(), LWWRegister.serializer(serializer<OpResult>())),
        scope = scope,
        config = quilterConfig,
        clock = replicationClock,
        random = kotlin.random.Random(selfId.value.hashCode().toLong() xor 0x5555L),
    )

    private val intentSeam = mux.channel(CHANNEL_INTENT)

    /** Quilter replicating per-task claimant sets — the intent register. */
    private val intentQuilter: Quilter<ORMap<TaskId, GSet<PeerId>>> = Quilter(
        replica = writer,
        seam = intentSeam,
        initial = ORMap.empty(),
        stateSerializer = ORMap.serializer(serializer<TaskId>(), GSet.serializer(serializer<PeerId>())),
        scope = scope,
        config = quilterConfig,
        clock = replicationClock,
        random = kotlin.random.Random(selfId.value.hashCode().toLong() xor 0xAAAAL),
    )

    private val coordQueueSeam = mux.channel(CHANNEL_COORD_QUEUE)

    /**
     * Quilter replicating the set of pending [CoordinationKind.Coordinated] task IDs.
     *
     * Kept entirely separate from [queueQuilter] so the coordination-free queue is
     * byte-for-byte unchanged. The ring owner drains from this queue, proposes to [raftNode],
     * and [onCoordinatedCommit] drives [coordinatedExecutor] from the committed log.
     */
    private val coordQueueQuilter: Quilter<ORSet<TaskId>> = Quilter(
        replica = writer,
        seam = coordQueueSeam,
        initial = ORSet.empty(),
        stateSerializer = ORSet.serializer(serializer<TaskId>()),
        scope = scope,
        config = quilterConfig,
        clock = replicationClock,
        random = kotlin.random.Random(selfId.value.hashCode().toLong() xor 0xCCCCL),
    )

    /**
     * Node-owned lazy-bobbin exchange, present only when a [lazyFetch] capability was supplied.
     *
     * **Single-collection correct (ADR-034).** The exchange decorates the node's *own* [mux]
     * over a reserved channel ([CHANNEL_BOBBIN]) — it never collects [seam.incoming] a second
     * time. Handing [WarpNode] a ready-made [BobbinExchange] over the raw seam would create a
     * second collector; instead the node builds it here so every channel shares the node's one
     * event loop.
     */
    private val bobbinExchange: BobbinExchange? =
        lazyFetch?.let { BobbinExchange(mux.channel(CHANNEL_BOBBIN), it.creel, scope, quilterConfig, replicationClock) }

    // ── capability board: an EphemeralMap of per-peer CapSets, broadcast best-effort and aged
    //    out by local receive time — the H8 location-eligibility soft state (design §14.6). It
    //    is deliberately NOT a Quilter: anti-entropy would resurrect a crashed peer's stale
    //    capability; presence-with-TTL lets it decay. Same shape as heddle's demand board (§6).
    private val capabilitySeam = mux.channel(CHANNEL_CAPABILITY)
    private val capabilityTracker = EphemeralMapTracker<CapSet>(
        ttlMs = capabilityTtl.inWholeMilliseconds,
        clock = { clock().toEpochMilliseconds() },
    )

    // --- Shared mutable state (guarded by lock) ---
    private val lock = WarpLock()

    /**
     * Monotonic per-replica publish clock for this peer's capability slot. Guarded by [lock].
     *
     * Packs the per-boot [epoch] above a monotonic per-boot counter, so a higher [epoch] strictly
     * dominates any clock a lower one could reach — a restart is always fresh by clock, not merely
     * by TTL timing (#1666). See [IncarnationClock]. Advanced only under [lock].
     */
    private var capabilityClock = IncarnationClock.base(epoch)

    /** Current consistent-hash ring, rebuilt whenever the effective roster changes. */
    private var ring: TaskRing = TaskRing(setOf(selfId))

    /** Wall-clock instant of the last effective-ring change. Guarded by [lock]. */
    private var lastRingChangeAt: Instant = Instant.fromEpochMilliseconds(0L)

    /** Task IDs we have already started executing; prevents double-execution on this node. */
    private val claimed = mutableSetOf<TaskId>()

    /**
     * Task IDs for which an [announceAndResolve] coroutine is currently in flight.
     *
     * Guarded by [lock]. Prevents duplicate settle coroutines spawned by repeated
     * [claimOwned] calls (triggered on every queue-state emission and ring rebuild) while
     * the first coroutine is waiting out the settle window. A task is added here when the
     * coroutine is launched and removed in the terminal `finally` block so a standing-down
     * task can be re-evaluated on a later [claimOwned] call.
     */
    private val inFlight = mutableSetOf<TaskId>()

    /**
     * Task IDs for which [coordinatedExecutor] has been invoked via [onCoordinatedCommit]
     * (or the leadership-acquisition re-drive's re-proposal thereof).
     *
     * Guarded by [lock]. Prevents double-execution when the same task's command commits
     * more than once — possible under warp-roster churn when two ring owners each proposed
     * the same task, when a re-drive's re-proposal races the original entry, or when a
     * proposer retries after a failure (each propose now draws a fresh auto serial, so the
     * retry appends a second entry rather than being coalesced into the first).
     *
     * Only the quorum-fenced Raft leader calls [coordinatedExecutor] (checked in
     * [onCoordinatedCommit]), so this set is the local safety net for the same leader
     * seeing two committed entries for the same [TaskId]. Cross-node dedup rides the
     * replicated coordinated-queue removal and [Results]-board gates.
     */
    private val coordinatedApplied = mutableSetOf<TaskId>()

    /**
     * How many times the [RaftNode.role] collector has seen this node take leadership; each
     * count names one tenure. Guarded by [lock].
     */
    private var tenure = 0L

    /**
     * Coordinated tasks this node proposed while it was the Raft leader, mapped to the [tenure]
     * they were proposed under. Guarded by [lock]; cleared whenever a new tenure begins.
     *
     * Such a proposal is appended to this leader's own log, so its commit fires
     * [onCoordinatedCommit] while this node still leads, and [redriveStrandedCoordinated] skips
     * it rather than append a second entry. Under the old pinned request id the leader's dedup
     * cache coalesced that second propose; an auto serial does not (#2923).
     *
     * **Assumption: the role collector observes every leadership acquisition.** [RaftRole.Leader]
     * carries no term, and a StateFlow collector that does not run between `Leader`, `Follower`
     * and `Leader` again sees no change. Then no new tenure begins and the tags survive. A task
     * tagged after the raft actor had already stepped down, whose forwarded propose then hung or
     * never executed, is skipped by the re-drive although it is stranded. The same blind spot
     * already loses the new term's re-drive outright (#879 b class, older than this guard). Both
     * close once the tenure is keyed by raft term, which needs a kuilt-raft API change
     * (follow-up to #3008).
     */
    private val proposedAsLeader = mutableMapOf<TaskId, Long>()

    /** Peers currently known from [rosterFlow]. Guarded by [lock]. */
    private var rosterPeers: Set<PeerId> = emptySet()

    /**
     * Peers detected as unresponsive or lost by their [HeartbeatPartitionDetector].
     *
     * The effective ring = `rosterPeers - partitionedPeers`. When a peer is added here
     * (on [PartitionEvent.PeerUnresponsive] or [PartitionEvent.PeerLost]), the ring is
     * rebuilt and [claimOwned] re-evaluates ownership so the partitioned peer's tasks
     * re-home to the successor. Removed on [PartitionEvent.PeerRecovered].
     *
     * Guarded by [lock].
     */
    private val partitionedPeers = mutableSetOf<PeerId>()

    /**
     * Per-peer umbrella [Job]s, keyed by [PeerId].
     *
     * Each entry is the [Job] returned by the top-level `scope.launch { }` that owns ALL
     * three coroutines belonging to a detector:
     * - the [HeartbeatPartitionDetector]'s ping loop (started via `detector.start(this)`)
     * - the [HeartbeatPartitionDetector]'s incoming-collection loop (ditto)
     * - the events-collector coroutine (`detector.events.collect { … }`)
     *
     * Because `detector.start(this)` is passed the same [CoroutineScope] as the outer
     * `launch` body, the two detector coroutines become structured children of the umbrella
     * Job. Calling `cancel()` on the umbrella Job atomically tears down all three.
     *
     * Storing only the events-collector Job was the previous (buggy) approach — it left
     * the detector's ping and incoming loops running as siblings in [scope] forever.
     *
     * Guarded by [lock].
     */
    private val detectorJobs = mutableMapOf<PeerId, Job>()

    // Monotonic timestamp counter for LWWRegister tags.
    private var timestampCounter = 0L

    // CRDT counters — guarded by [lock], incremented at the execution sites.
    private var _executions: GCounter = GCounter.ZERO
    private var _failovers: GCounter = GCounter.ZERO
    private var _duplicates: GCounter = GCounter.ZERO
    private var _executionsInterpreted: GCounter = GCounter.ZERO
    private var _executionsCompiled: GCounter = GCounter.ZERO

    /** Loaded ops keyed by the BobbinHash actually executed — lets the chosen tier change per
     *  execution without the OpId-registry short-circuit pinning the raw bobbin. Guarded by [lock]. */
    private val bobbinToOp = mutableMapOf<BobbinHash, Op>()

    /**
     * Cumulative count of tasks this node drove to completion — including terminal
     * failures recorded via [recordTerminalError]. A terminal [OpResult.failure]
     * (broken or malicious kernel) is a completion, not a retry: the task converges
     * to an error result and is not re-attempted.
     *
     * A [GCounter] snapshot — safe to merge with a remote peer's counter via
     * [GCounter.piece]. Use [us.tractat.kuilt.warp.otel.recordWarp] to forward
     * this into a [us.tractat.kuilt.otel.WarpMetricExporter] SUM series.
     */
    public val executions: GCounter get() = lock.withLock { _executions }

    /**
     * Cumulative count of partition-driven ring-rebuild events on this node.
     *
     * Incremented in [markPartitioned] — once per peer that triggers a failover.
     * A [GCounter] snapshot suitable for merging across replicas.
     */
    public val failovers: GCounter get() = lock.withLock { _failovers }

    /**
     * Cumulative count of task executions whose result was already present on the
     * Results board when [recordResult] was called — i.e. duplicates absorbed by
     * the LWW ORMap backstop **at record time**.
     *
     * **A lower bound on duplicate executions, not a count of them — and zero is
     * uninformative.** The increment is gated on the board already holding an entry for
     * the task, so it sees the *sequential* re-run (the dual-leader window on one node, or
     * a peer recording after convergence) and is systematically blind to the *concurrent*
     * one: two peers whose state has not reconciled both record against a board holding no
     * other entry, neither increments, and the merge absorbs the collision with no
     * accounting. That is precisely the cross-partition churn regime a duplicate metric is
     * watched for, so `duplicates == 0` across a partition is the expected reading whether
     * or not a task ran twice. This KDoc used to add that "a non-zero value indicates the
     * dual-leader window was hit" — true as written, but a reader takes the converse, and
     * the converse is false; it is struck rather than qualified.
     *
     * Two smaller caveats at the same site: the coordinated path shares the recording
     * helper and never touches admission control, so its increments are not admission-path
     * duplicates; and a bobbin *load* failure reaches the terminal-error path before
     * `admitAndRun`, so some counted executions were never charged.
     *
     * Counting the concurrent case needs a merge-time observation on the Results board or
     * per-execution provenance — #2565, which shares that design question with #1756.
     *
     * A [GCounter] snapshot suitable for merging across replicas. Exported as
     * `warp.tasks.duplicate.absorbed` by [us.tractat.kuilt.warp.otel.recordWarp].
     */
    public val duplicates: GCounter get() = lock.withLock { _duplicates }

    /**
     * Cumulative count of task executions this node ran by **interpreting the raw bobbin** —
     * the un-tiered path. A [GCounter] snapshot; forward via [recordWarp] into a SUM series.
     *
     * Together with [executionsCompiled] this is a **subset** of [executions] — see that
     * property's note: a dashboard must not assume `interpreted + compiled == executed`.
     */
    public val executionsInterpreted: GCounter get() = lock.withLock { _executionsInterpreted }

    /**
     * Cumulative count of task executions this node ran on a **compiled variant** after tiering
     * up. Goes from 0 to ≥1 the first time a target-matching variant gossips in. The durable
     * tiered-compilation signal — the same counter measures real tiering once D4 lands a real
     * compiler. A [GCounter] snapshot; forward via [recordWarp] into a SUM series.
     *
     * `executionsInterpreted + executionsCompiled` is a **subset** of [executions]: it counts only
     * successful bobbin-backed executions (lazy-fetch present, `target != null`) and excludes
     * terminal-error executions and symbolic-registry / `target == null` runs — so a dashboard must
     * not assume `interpreted + compiled == executed`.
     */
    public val executionsCompiled: GCounter get() = lock.withLock { _executionsCompiled }

    // ---------------------------------------------------------------------------
    // Lifecycle — fan-out loop, roster, and queue changes
    // ---------------------------------------------------------------------------

    init {
        // Single collector of seam.incoming — fans every frame to rawIncoming.
        // All downstream consumers (MuxSeam channels, per-peer detectors)
        // subscribe to rawIncoming; nobody else collects seam.incoming.
        ownScope.launch {
            seam.incoming.collect { swatch ->
                rawIncoming.emit(swatch)
            }
        }

        // Capability board: single-collect our reserved channel, fold each frame into the local
        // TTL tracker, then re-evaluate ownership (a fresher eligible set may re-home a task).
        ownScope.launch {
            capabilitySeam.incoming.collect { swatch ->
                val update = runCatchingCancellable {
                    decodeCapabilities(swatch.toByteArray())
                }.getOrNull() ?: return@collect
                lock.withLock { capabilityTracker.received(update) }
                claimOwned(queueQuilter.current.keys, CoordinationKind.Free)
            }
        }

        // Rebuild the ring whenever the roster changes, then re-evaluate ownership.
        rosterFlow
            .onEach { peers -> onPeersChanged(peers) }
            .launchIn(ownScope)

        // Claim newly-owned free tasks whenever the pending map changes.
        queueQuilter.state
            .onEach { pendingMap -> claimOwned(pendingMap.keys, CoordinationKind.Free) }
            .launchIn(ownScope)

        // Claim newly-owned coordinated tasks whenever the coordinated pending set changes.
        coordQueueQuilter.state
            .onEach { pendingSet -> claimOwned(pendingSet.elements, CoordinationKind.Coordinated) }
            .launchIn(ownScope)

        // Drive coordinated execution from the committed Raft log. Only the quorum-fenced
        // Raft leader executes; [coordinatedApplied] and the replicated queue/results gates
        // prevent double-execution if two entries for the same task both committed.
        raftNode?.committed
            ?.onEach { committed -> onCoordinatedCommit(committed) }
            ?.launchIn(ownScope)

        // Re-drive coordinated tasks stranded by a commit that fired while no node held
        // leadership (#879 window b) whenever this node acquires leadership.
        raftNode?.role
            ?.onEach { role -> if (role is RaftRole.Leader) redriveStrandedCoordinated(beginTenure()) }
            ?.launchIn(ownScope)
    }

    // ---------------------------------------------------------------------------
    // Public API
    // ---------------------------------------------------------------------------

    /**
     * Add a task to the distributed work queue on the [CoordinationKind.Free] path.
     *
     * The [descriptor] — carrying the op name and serialised args — is the unit of work
     * that travels: claiming peers resolve [TaskDescriptor.op] in their own [OpRegistry]
     * and run their registered copy locally. The function never crosses the fabric; only
     * its name and args do.
     *
     * The enqueue is replicated immediately to all current peers via the Quilter.
     * Idempotent at the ORMap level: a concurrent enqueue of the same [taskId] on
     * another peer survives merge (add-wins on the key; LWW picks one descriptor if
     * two concurrent enqueues race on the same ID).
     *
     * @throws WriteTooLarge if the task with its arguments is more than the connection carries. It is not queued then.
     */
    public fun enqueue(taskId: TaskId, descriptor: TaskDescriptor) {
        lock.withLock {
            val ts = ++timestampCounter
            lock.mutate(queueQuilter) { queue ->
                queue.put(
                    replica = writer,
                    key = taskId,
                    value = LWWRegister.empty<TaskDescriptor>().set(writer, ts, descriptor),
                )
            }
        }
    }

    /**
     * Add a task to the work queue **pinned to this peer** — the headline pinned-execution
     * affordance.
     *
     * Pinning decouples *who-runs* from the consistent-hash ring: this node, and only this
     * node, claims and runs the task. No other peer ever executes it, and if this peer is
     * partitioned the task stays pending (it does **not** re-home to a survivor) until this
     * peer returns. This makes inherently data-local workloads expressible — e.g. federated
     * learning, where only the data owner can run its own training step on its private local
     * data — and doubles as task affinity / sticky placement.
     *
     * The task is enqueued with [TaskDescriptor.pinnedOwner] forced to [selfId]; any owner the
     * caller may have set on [descriptor] is overridden so "local" always means *this* peer.
     * **Nothing else about the envelope changes** — the fair-share [TaskDescriptor.lane], the
     * location [TaskDescriptor.affinity], the trace context and the args all ride through the pin
     * untouched, so a pinned task is admission-gated and traced exactly like a ring-assigned one.
     * It then travels and is claimed exactly like any free-path task via [enqueue] — the pin is
     * just the descriptor field the ring-owner filter consults (see [effectiveOwner]).
     *
     * @param taskId The identifier of the task to enqueue.
     * @param descriptor The unit of work; its [TaskDescriptor.pinnedOwner] is replaced with
     *   [selfId] before replication and every other field is preserved.
     */
    public fun enqueueLocal(taskId: TaskId, descriptor: TaskDescriptor) {
        enqueue(taskId, descriptor.copy(pinnedOwner = selfId))
    }

    // ---------------------------------------------------------------------------
    // Location eligibility — capability advertisement + eligible-subset view (H8, §14.6)
    // ---------------------------------------------------------------------------

    /**
     * Advertise the capabilities **this peer** serves — GPU, region, held datasets, runtime,
     * memory class — as an opaque [CapSet]. Publishes into this peer's own slot of the capability
     * board, folds it into the local TTL tracker, and broadcasts it best-effort over the
     * capability channel (H8, design §14.6).
     *
     * A task carrying an [Affinity] is then placed only on peers whose advertised [CapSet]
     * satisfies it (see [eligiblePeers] / [TaskRing.owner]). Advertisement is **soft state**, not
     * authority: it can be stale, duplicated, or lost, and the worst outcome is a task briefly
     * misplaced — absorbed by the `Results` dedup and ring re-home. It never authorizes anything;
     * eligibility introduces no conserved quantity, so it cannot touch conservation.
     *
     * Re-advertise periodically to keep the slot live — a slot that stops refreshing ages out
     * after [capabilityTtl]. Passing [CapSet.EMPTY] makes this peer eligible only for
     * [Affinity.Anywhere] work.
     */
    public fun advertiseCapabilities(caps: CapSet) {
        val update = lock.withLock {
            capabilityClock = IncarnationClock.next(capabilityClock)
            val u = EphemeralMap.empty<CapSet>().put(replica, caps, capabilityClock)
            capabilityTracker.received(u)
            u
        }
        // Re-evaluate ownership immediately: our own updated view may make us the eligible owner.
        claimOwned(queueQuilter.current.keys, CoordinationKind.Free)
        ownScope.launch {
            runCatchingCancellable {
                capabilitySeam.broadcast(Cbor.encodeToByteArray(capabilitySerializer, update))
            }
        }
    }

    /**
     * The current **live** capability view converged on this node — each peer that has a
     * non-expired advertisement mapped to its [CapSet]. A peer absent from this map has either
     * never advertised or has aged out; it is treated as [CapSet.EMPTY] for eligibility.
     *
     * Snapshot semantics; every peer computes the same map once the capability board converges,
     * which is why the eligible subset is bit-identical across peers (design §14.6).
     */
    public fun capabilityView(): Map<PeerId, CapSet> =
        lock.withLock { capabilityTracker.live() }.mapKeys { (replica, _) -> PeerId(replica.value) }

    /**
     * The **eligible subset** of the current effective roster for a task requiring [affinity]:
     * the peers whose advertised [CapSet] satisfies the predicate (a peer with no live
     * advertisement is [CapSet.EMPTY], eligible only for [Affinity.Anywhere]).
     *
     * This is the set placement consistent-hashes over ([TaskRing.owner]). Every peer derives it
     * from the same convergent capability view + the same roster + the same (envelope-carried)
     * predicate, so it is identical across peers under a converged view — the determinism the
     * eligible-set acceptance test asserts.
     */
    public fun eligiblePeers(affinity: Affinity): Set<PeerId> = lock.withLock { eligiblePeersLocked(affinity) }

    /**
     * Add [taskId] to the distributed work queue on the [CoordinationKind.Coordinated] path.
     *
     * Routes to the Raft-backed escalation path. The ring owner proposes the task to [raftNode]
     * for total-order delivery, then calls [coordinatedExecutor] exactly once per committed log
     * entry. The task is replicated in a separate queue so the free path is completely unaffected.
     *
     * Requires [raftNode] to be non-null — throws [IllegalStateException] immediately
     * if none was supplied to the constructor.
     *
     * Note: [CoordinationKind.Free] is not accepted here — use [enqueue(taskId, descriptor)]
     * for free-path tasks. A [TaskDescriptor] is required to carry the op name and args.
     *
     * Idempotent at the ORSet level: a concurrent add of the same ID on another peer
     * survives merge (add-wins).
     */
    public fun enqueue(taskId: TaskId, kind: CoordinationKind) {
        when (kind) {
            CoordinationKind.Free -> error(
                "WarpNode($selfId): use enqueue(taskId, descriptor) for free-path tasks — " +
                    "CoordinationKind.Free requires a TaskDescriptor carrying op and args"
            )
            CoordinationKind.Coordinated -> {
                checkNotNull(raftNode) {
                    "WarpNode($selfId): raftNode is required to enqueue coordinated tasks — " +
                        "no RaftNode was supplied at construction time"
                }
                // Keep the read, the dot mint and the write in ONE critical section, exactly as
                // the free-path sibling above does. The coordinated queue is an ORSet, so `add`
                // mints its dot from the context of the state it reads: two concurrent enqueues
                // off the same snapshot mint the SAME dot, and the causal join then annihilates
                // *both* tasks (each patch witnesses the shared dot but carries only its own
                // element, so each reads the other's as retired). Guarding only the write is not
                // enough — the read is where the dot is minted (#2077, which lost 919 of 1,200
                // tasks; guarding the write alone still lost 61%).
                //
                // [Quilter.mutate] is itself `lock.withLock { apply(state.value.let(transform)) }`,
                // so the transform's read and its patch land under the replicator's own lock —
                // the atomicity #2077 needs, now held by the idiom rather than by this call site.
                // The [WarpNode] lock stays as well: it is the established outer lock at every
                // mutation site in this file, and holding it changes nothing about the ordering.
                // [WarpLock.mutate] publishes the write once that lock is let go (#4165).
                lock.withLock {
                    lock.mutate(coordQueueQuilter) { queue -> queue.add(writer, taskId) }
                }
            }
        }
    }

    /**
     * Publish a compiled bobbin **variant** through this node's own [BobbinExchange] so it gossips
     * to the mesh. This is what a *compiler node* calls after building a variant (in the spike, via
     * the fake compiler). Requires a [lazyFetch] capability — throws [IllegalStateException] otherwise,
     * fail-loud rather than silently dropping the variant.
     *
     * @return the [BobbinHash] of the published variant bytes.
     */
    public suspend fun publishVariant(bytes: ByteArray, variantOf: VariantKey): BobbinHash =
        checkNotNull(bobbinExchange) {
            "WarpNode($selfId): publishVariant requires a lazyFetch capability (no BobbinExchange)"
        }.putVariant(bytes, variantOf)

    /**
     * Register this node as a **compiler node**: installs the well-known [CompileOp.ID] op in
     * [registry] so `compile(sourceHash, target, optLevel)` requests reach this node as
     * ordinary **ring-dispatched tasks** rather than requiring a direct imperative
     * [publishVariant] call.
     *
     * Any peer enqueues a compile task with [CompileOp.descriptor]; when this node claims it,
     * the registered op:
     *
     * 1. decodes the [CompileRequest] from the task args,
     * 2. resolves the source bytes — from the local [Creel] if cached, otherwise lazily
     *    fetched from the mesh (bounded by [WarpLazyFetch.fetchTimeout]; a timeout throws,
     *    which unclaims the task so it is retried on a later cycle — transient, not terminal),
     * 3. invokes [compile] to build the variant bytes, and
     * 4. publishes them via [publishVariant] so the variant gossips to the mesh exactly as an
     *    imperative publish would.
     *
     * The task's result on the [results] board is the variant's [BobbinHash] hex value as
     * UTF-8 bytes — `compile(sourceHash, target, optLevel) → variantHash`.
     *
     * Requires a [lazyFetch] capability (the compiler must be able to fetch sources and
     * publish variants) — throws [IllegalStateException] otherwise, fail-loud like
     * [publishVariant]. Call once at startup; a duplicate registration throws (see
     * [OpRegistry.register]).
     *
     * @param compile Builds the variant bytes from the source kernel bytes for the requested
     *   [Target] and [OptLevel]. Must be deterministic and pure — same input, same output,
     *   same content hash on every compiler node.
     */
    public fun registerCompiler(
        compile: suspend (source: ByteArray, target: Target, optLevel: OptLevel) -> ByteArray,
    ) {
        val exchange = checkNotNull(bobbinExchange) {
            "WarpNode($selfId): registerCompiler requires a lazyFetch capability (no BobbinExchange)"
        }
        val fetchTimeout = checkNotNull(lazyFetch).fetchTimeout
        registry.register(
            CompileOp.ID,
            Op { args ->
                val request = CompileRequest.decode(args)
                val source = withTimeoutOrNull(fetchTimeout) { exchange.fetch(request.sourceHash) }
                    ?: error(
                        "WarpNode($selfId): compile source ${request.sourceHash.value} not served " +
                            "within $fetchTimeout — transient; the task is retried on a later cycle"
                    )
                val compiled = compile(source, request.target, request.optLevel)
                val variantKey = VariantKey(request.sourceHash, request.target, request.optLevel)
                publishVariant(compiled, variantKey).value.encodeToByteArray()
            },
        )
    }

    /**
     * A snapshot of the current results board, as seen by this peer.
     *
     * Each entry maps a [TaskId] to the raw [ByteArray] returned by [Op.invoke] (free path)
     * or the UTF-8 encoding of the string returned by the coordinated executor (coordinated
     * path). The board is eventually consistent: it reflects all results this peer has
     * received from the replication layer so far. All peers converge to the same board once
     * the network is quiescent.
     */
    public val results: Results<TaskId, OpResult>
        get() = Results.from(resultsQuilter.state.value)

    /** Whether this thread is inside the node's lock: a test's witness. */
    internal fun isLockHeldByThisThreadForTest(): Boolean = lock.isHeldByThisThread()

    /**
     * The [TaskId]s currently holding an entry in the intent register, as seen by this peer.
     *
     * Test observability only: lets module tests assert that completed tasks' intent entries
     * are tombstoned and that coordinated tasks never write one (#873).
     */
    internal fun intentTaskIds(): Set<TaskId> = intentQuilter.state.value.keys

    /**
     * The [TaskId]s currently pending on the [CoordinationKind.Coordinated] queue, as seen by
     * this peer.
     *
     * Test observability only: lets module tests assert that no coordinated enqueue is lost when
     * several run concurrently (#2077).
     */
    internal fun coordinatedTaskIds(): Set<TaskId> = coordQueueQuilter.state.value.elements

    /**
     * **Test-visibility.** The umbrella job of the detector registered for [peerId], or null: the
     * identity [handlePartitionEvent] is given for each event that detector reports (#3672). No
     * production caller reads this.
     */
    internal fun detectorJobForTest(peerId: PeerId): Job? = lock.withLock { detectorJobs[peerId] }

    /** The peers that this node takes for gone just now. */
    internal fun partitionedPeersForTest(): Set<PeerId> = lock.withLock { partitionedPeers.toSet() }

    /**
     * **Test-visibility.** Handle [event] as the collector of the detector whose umbrella job is
     * [detector] would. A test passes the job of a detector that has since been replaced to stand in
     * for the one interleaving no single-threaded test can reach (#3672): a collector that took an
     * event off its detector, then lost its thread before acting on it while the peer departed and
     * reappeared, so its detector was cancelled and another started. The collector suspends nowhere
     * between the two, so a stalled thread is the only way there, and it hands over exactly this pair.
     */
    internal fun handlePartitionEventForTest(event: PartitionEvent, detector: Job) {
        handlePartitionEvent(event, detector)
    }

    /**
     * Close this node's Quilter connections and stop all detectors. Idempotent.
     */
    public fun close() {
        // Stop this node's own background coroutines FIRST, before closing the Quilters: cancelling
        // [ownJob] tears down the seam fan-out, the roster/queue/coordination collectors, the
        // per-peer detectors, and any in-flight claim/execute launches together. Ordering the
        // cancel ahead of the Quilter closes means no collector can drive a claim into a
        // Quilter that is about to be — or has just been — closed (issue #1334).
        ownJob.cancel()
        val jobs = lock.withLock {
            val snapshot = detectorJobs.values.toList()
            detectorJobs.clear()
            snapshot
        }
        jobs.forEach { it.cancel() }
        queueQuilter.close()
        resultsQuilter.close()
        intentQuilter.close()
        coordQueueQuilter.close()
    }

    // ---------------------------------------------------------------------------
    // Internal — ring management and task claiming
    // ---------------------------------------------------------------------------

    private fun onPeersChanged(newRoster: Set<PeerId>) {
        // A closed node is inert: swallow the trailing roster emission that structured
        // cancellation of [ownJob] has not yet delivered, so it cannot drive a claim into a
        // closed Quilter (issue #1334). [ownJob] cancellation stops the collector; this guard
        // closes the synchronous window between [close] and that cancellation taking effect.
        if (!ownJob.isActive) return
        val (added, removed) = lock.withLock {
            val prev = rosterPeers
            rosterPeers = newRoster
            val added = newRoster - prev - selfId
            val removed = prev - newRoster
            added to removed
        }

        // Cancel the umbrella Job for each departed peer. Cancelling the Job tears down
        // the detector's ping loop, its incoming-collection loop, and the events-collector
        // coroutine together — no coroutines leak into the parent scope.
        removed.forEach { peerId ->
            val job = lock.withLock {
                partitionedPeers.remove(peerId)
                detectorJobs.remove(peerId)
            }
            job?.cancel()
        }

        // Start detectors for newly-appeared peers.
        added.forEach { peerId -> startDetector(peerId) }

        rebuildRingAndClaim()
    }

    /**
     * Starts a [HeartbeatPartitionDetector] for [peerId] inside a dedicated umbrella coroutine.
     *
     * The detector receives a [PerPeerSeam] — a thin adapter that filters [rawIncoming]
     * to frames from [peerId] only and delegates sends to the underlying [seam]. This
     * lets the detector subscribe to per-peer ping/pong traffic without competing for
     * the single-consumer [seam.incoming] channel (which the init fan-out loop holds).
     *
     * `scope.launch { }` creates an umbrella [Job] that is a structured child of [scope].
     * `detector.start(this)` passes the umbrella coroutine's [CoroutineScope] to the
     * detector, so both the ping loop and the incoming-collection loop are launched as
     * children of the umbrella Job. The events-collector (`detector.events.collect { }`)
     * runs inside the same umbrella body. Cancelling the umbrella Job (via [detectorJobs])
     * atomically tears down all three coroutines. The umbrella Job is stored in [detectorJobs].
     *
     * The collector hands each event over with the umbrella Job, and the node acts on it only
     * while that Job is still the one registered for [peerId] (#3672). A peer that departs and
     * reappears is watched by a new detector; an event its old one took before being cancelled,
     * handed over late by a collector that lost its thread, must not land on the new watch.
     */
    private fun startDetector(peerId: PeerId) {
        val perPeerSeam = PerPeerSeam(seam, peerId, rawIncoming)
        val detector = HeartbeatPartitionDetector(
            link = perPeerSeam,
            peerId = peerId,
            config = heartbeatConfig,
            clock = clock,
        )
        // The umbrella launch body is `this` CoroutineScope.
        // `detector.start(this)` makes the ping loop and incoming-collection loop children
        // of this coroutine so they are cancelled when this Job is cancelled.
        //
        // Started LAZY and registered BEFORE it runs (#3672): an event is acted on only from the
        // detector registered for its peer. A detector can report at once, with no timeout: it
        // emits `PeerUnresponsive(TransportClosed)` as soon as the peer leaves `link.peers`. So a
        // collector that ran inline (unconfined dispatcher) or on another thread before the
        // registration would have its first event dropped as stale. No test drives that
        // interleaving, so nothing reds if this order is undone; keep it.
        val umbrellaJob = ownScope.launch(start = CoroutineStart.LAZY) {
            detector.start(this)
            val self = coroutineContext.job
            detector.events.collect { event -> handlePartitionEvent(event, self) }
        }
        lock.withLock { detectorJobs[peerId] = umbrellaJob }
        umbrellaJob.start()
    }

    private fun handlePartitionEvent(event: PartitionEvent, detector: Job) {
        when (event) {
            is PartitionEvent.PeerUnresponsive -> markPartitioned(event.peerId, detector)
            is PartitionEvent.PeerLost -> markPartitioned(event.peerId, detector)
            is PartitionEvent.PeerRecovered -> markRecovered(event.peerId, detector)
        }
    }

    /** Is [detector] the umbrella Job registered for [peerId]? Caller holds [lock]. */
    private fun isCurrentDetector(peerId: PeerId, detector: Job): Boolean = detectorJobs[peerId] === detector

    private fun markPartitioned(peerId: PeerId, detector: Job) {
        val acted = lock.withLock {
            if (!isCurrentDetector(peerId, detector)) return@withLock false
            partitionedPeers.add(peerId)
            _failovers = _failovers.piece(_failovers.inc(replica).delta)
            true
        }
        if (!acted) {
            logger.debug { "WarpNode($selfId): ignoring a partition of $peerId from a replaced detector" }
            return
        }
        logger.info { "WarpNode($selfId): peer $peerId partitioned — excluding from ring" }
        rebuildRingAndClaim()
    }

    private fun markRecovered(peerId: PeerId, detector: Job) {
        val acted = lock.withLock {
            if (!isCurrentDetector(peerId, detector)) return@withLock false
            partitionedPeers.remove(peerId)
            true
        }
        if (!acted) {
            logger.debug { "WarpNode($selfId): ignoring a recovery of $peerId from a replaced detector" }
            return
        }
        logger.info { "WarpNode($selfId): peer $peerId recovered — restoring to ring" }
        rebuildRingAndClaim()
    }

    /**
     * Recomputes the effective ring from `rosterPeers - partitionedPeers` and re-evaluates
     * task ownership. Tasks whose former owner is now absent or partitioned re-home to
     * their new ring successor.
     */
    private fun rebuildRingAndClaim() {
        // Read the effective roster and publish its ring in ONE critical section (#3680). The
        // roster collector and every detector collector call this from their own coroutines, so on
        // a multi-threaded dispatcher a rebuild split into a read section and a publish section can
        // stall between them while a later rebuild runs to the end, and then publish the older ring
        // last: a recovered peer left out of the ring while `partitionedPeers` has it back, with
        // nothing to rebuild it. The build is pure and cheap (a few thousand vnode entries). No test drives that
        // interleaving, so nothing reds if the section is split again; keep it whole.
        //
        // The claims below need no such care: they read [ring] under [lock] for every decision, so
        // a claim pass always sees the newest ring published.
        lock.withLock {
            ring = RosterSnapshot(rosterPeers - partitionedPeers).toTaskRing()
            lastRingChangeAt = clock()
        }
        claimOwned(queueQuilter.current.keys, CoordinationKind.Free)
        claimOwned(coordQueueQuilter.current.elements, CoordinationKind.Coordinated)
    }

    private fun claimOwned(taskIds: Collection<TaskId>, kind: CoordinationKind) {
        // Coordinated tasks bypass the intent register entirely (#873): "claiming" one only
        // *proposes* it to Raft, and consensus — the log plus the leader-side commit gates —
        // is the sole arbiter of who executes. Routing them through the intent path's ad-hoc
        // lowest-PeerId election was redundant with that arbitration and leaked one
        // never-tombstoned intent-map entry per coordinated task.
        if (kind is CoordinationKind.Coordinated) {
            claimOwnedRing(taskIds, kind)
            return
        }
        when (val s = strategy) {
            is ClaimStrategy.Ring -> claimOwnedRing(taskIds, kind)
            is ClaimStrategy.RingWithIntent -> claimOwnedWithIntent(taskIds, s, kind)
        }
    }

    /**
     * The owner of [taskId] honouring pinned execution.
     *
     * A free-path task whose [TaskDescriptor.pinnedOwner] is set is owned by exactly that
     * peer, decoupling who-runs from the consistent-hash ring; an absent pin (or a
     * coordinated task, which carries no descriptor) falls back to the ring assignment
     * `ring.owner(taskId)`. Because only the pinned owner passes the `== selfId` filter in
     * [claimOwnedRing] / [claimOwnedWithIntent], it is the sole claimant and the winner;
     * and if it is partitioned or absent from the effective roster, no node claims, so the
     * task stays pending and runs only when the owner returns (it never re-homes).
     *
     * Note: this consults the free-path queue map ([queueQuilter]) unconditionally, so it
     * assumes the free and coordinated [TaskId] spaces are **disjoint**. Reusing one [TaskId]
     * on both paths would let a stray free-path pin gate who *proposes* the coordinated task —
     * and an absent pinned owner would strand it. Keep the id spaces separate.
     *
     * **Location eligibility (H8, §14.6).** For a free-path task carrying an [Affinity] other
     * than [Affinity.Anywhere], the owner is resolved over only the **eligible subset** of the
     * roster — the peers whose advertised [CapSet] satisfies the predicate — via
     * [TaskRing.owner]. `Anywhere` (the default) short-circuits to the plain [TaskRing.owner],
     * so the no-affinity path is placement over the whole roster, bit-for-bit as before. A pin
     * outranks eligibility (a pinned task is data-local by construction).
     *
     * Caller holds [lock].
     */
    private fun effectiveOwner(taskId: TaskId): PeerId? {
        val descriptor = queueQuilter.current[taskId]?.value
        descriptor?.pinnedOwner?.let { return it }
        val affinity = descriptor?.affinity ?: Affinity.Anywhere
        if (affinity == Affinity.Anywhere) return ring.owner(taskId)
        return ring.owner(taskId, eligiblePeersLocked(affinity))
    }

    /**
     * The eligible subset of the effective roster (`rosterPeers - partitionedPeers`) for
     * [affinity], evaluated against each peer's live [CapSet] (absent ⇒ [CapSet.EMPTY]).
     * Caller holds [lock].
     */
    private fun eligiblePeersLocked(affinity: Affinity): Set<PeerId> {
        val caps = capabilityTracker.live()
        return (rosterPeers - partitionedPeers).filterTo(mutableSetOf()) { peer ->
            affinity.matches(caps[ReplicaId(peer.value)] ?: CapSet.EMPTY)
        }
    }

    /** Execute every owned, unclaimed task immediately on the given [kind] path. */
    private fun claimOwnedRing(taskIds: Collection<TaskId>, kind: CoordinationKind) {
        val toExecute = lock.withLock {
            taskIds
                .filter { taskId -> taskId !in claimed && effectiveOwner(taskId) == selfId }
                .also { tasks -> claimed.addAll(tasks) }
        }
        toExecute.forEach { taskId -> executeAsync(taskId, kind) }
    }

    private fun claimOwnedWithIntent(taskIds: Collection<TaskId>, strategy: ClaimStrategy.RingWithIntent, kind: CoordinationKind) {
        // Owned (or previously claimed — see [isBindingClaimant]), not-yet-claimed,
        // not-already-in-flight tasks under this peer's current ring view.
        // The inFlight check is a cheap early exit: announceAndResolve re-checks under the lock,
        // but filtering here avoids redundant lock acquisitions on every queue/ring emission.
        val owned = lock.withLock {
            taskIds.filter { taskId ->
                taskId !in claimed && taskId !in inFlight &&
                    (effectiveOwner(taskId) == selfId || isBindingClaimant(taskId))
            }
        }
        owned.forEach { taskId -> announceAndResolve(taskId, strategy, kind) }
    }

    /**
     * Whether this peer has announced an intent claim on [taskId] that it must follow
     * through on.
     *
     * Claims live in a grow-only [GSet]: once announced they cannot be retracted, and every
     * peer resolves the same [winner] — the lowest live claimant. A claim announced under a
     * transient ring view (the startup window where the seeded self-only ring says "mine"
     * before the first roster emission is processed) therefore keeps this peer in every
     * other peer's winner computation until the task's intent entry is tombstoned. If the
     * claimant simply dropped such a task once its ring converged (the pre-#931 behaviour),
     * the true ring owner would stand down to a winner that never executes — a permanent
     * standoff in which nobody runs the task. So a past claim is **binding**: the claimant
     * stays eligible in [claimOwnedWithIntent] and re-resolves on every queue/ring change,
     * executing iff it is the winner; losers still stand down deterministically.
     *
     * A task pinned to another peer is never followed through — the pin outranks both the
     * ring and the intent register (a foreign claim on a pinned task cannot arise from
     * [claimOwnedWithIntent], which honours the pin, but stays excluded defensively).
     *
     * Caller holds [lock].
     */
    private fun isBindingClaimant(taskId: TaskId): Boolean {
        val pinned = queueQuilter.current[taskId]?.value?.pinnedOwner
        if (pinned != null && pinned != selfId) return false
        return selfId in (intentQuilter.current[taskId]?.elements ?: emptySet())
    }

    /**
     * Announce this peer's claim to [taskId], then resolve the winner. Steady state executes
     * immediately; inside the disagreement window we wait [ClaimStrategy.RingWithIntent.settleWindow]
     * for competing claims, then execute only if this peer is the winner.
     *
     * At most one coroutine per task is in flight at a time — [inFlight] guards against the
     * duplicate launches that would otherwise arise from repeated [claimOwned] calls during
     * the settle window.
     *
     * The [kind] is carried through to [doExecute] so the correct executor ([executor] for
     * [CoordinationKind.Free] or [coordinatedExecutor] for [CoordinationKind.Coordinated])
     * is invoked at the leaf without any change to the claiming or settlement logic.
     */
    private fun announceAndResolve(taskId: TaskId, strategy: ClaimStrategy.RingWithIntent, kind: CoordinationKind) {
        // Skip if already settling — one coroutine per task is enough.
        val alreadyInFlight = lock.withLock { !inFlight.add(taskId) }
        if (alreadyInFlight) return

        // Announce (free): union selfId into the claimant set. ORMap.put is additive, and the
        // delta ships only this peer's own singleton — every other claimant reached the receiver
        // through that peer's own announcement, so nothing is uniquely carried by the sender's
        // merged set. See the #2086 note on [removeFromQueue] for the one race where that differs.
        val announced = lock.withLock {
            try {
                lock.mutate(intentQuilter) { intents -> intents.put(writer, taskId, GSet.of(selfId)) }
                true
            } catch (tooLarge: WriteTooLarge) {
                // Whoever queued it has a connection that carries more. This runs in the collector of the queue, which has to go on.
                logger.warn { "WarpNode($selfId): not claiming $taskId, since nobody could be told: ${tooLarge.message}" }
                inFlight.remove(taskId)
                false
            }
        }
        if (!announced) return

        val mustSettle = lock.withLock {
            val sinceChange = clock() - lastRingChangeAt
            val competing = (intentQuilter.current[taskId]?.elements ?: emptySet()).any { it != selfId }
            sinceChange < strategy.settleWindow || competing
        }

        ownScope.launch {
            var stoodDown = false
            try {
                if (mustSettle) delay(strategy.settleWindow) // suspend OUTSIDE the lock
                val execute = lock.withLock {
                    if (taskId in claimed) return@withLock false
                    if (winner(taskId) == selfId) {
                        claimed.add(taskId)
                        true
                    } else {
                        false // stand down — stay eligible to re-home later
                    }
                }
                stoodDown = !execute
                if (execute) {
                    runCatchingCancellable { doExecute(taskId, kind) }
                        .onFailure { e ->
                            logger.warn { "WarpNode($selfId): executor failed for $taskId — unclaiming\n${e.describeTraceForLog()}" }
                            lock.withLock { claimed.remove(taskId) }
                        }
                }
            } finally {
                val followThrough = lock.withLock {
                    inFlight.remove(taskId)
                    // Re-evaluation is normally driven by queue emissions and ring rebuilds,
                    // but a trigger that fired *while this coroutine was still in flight*
                    // skipped the task (the inFlight guard). If that trigger was the last one
                    // — e.g. the first roster emission landed between the stand-down decision
                    // and this cleanup — the task would deadlock. Recheck once: relaunch only
                    // when this peer stood down yet is NOW the winner, so the relaunched
                    // resolution executes (or re-decides against fresher state). Executor
                    // failures are excluded — their retry stays on the next natural trigger,
                    // never a tight relaunch loop.
                    stoodDown && taskId !in claimed &&
                        (effectiveOwner(taskId) == selfId || isBindingClaimant(taskId)) &&
                        winner(taskId) == selfId
                }
                if (followThrough) claimOwned(listOf(taskId), kind)
            }
        }
    }

    /**
     * The winner of [taskId]: the lowest-`PeerId` claimant that is still in the effective
     * roster. Every peer computes the same value from the converged claimant set, so losers
     * deterministically stand down. Returns `null` if no live claimant remains.
     */
    private fun winner(taskId: TaskId): PeerId? {
        // Caller holds [lock].
        val claimants = intentQuilter.current[taskId]?.elements ?: emptySet()
        val effectiveRoster = rosterPeers - partitionedPeers
        return claimants.intersect(effectiveRoster).minByOrNull { it.value }
    }

    private fun executeAsync(taskId: TaskId, kind: CoordinationKind) {
        ownScope.launch {
            runCatchingCancellable { doExecute(taskId, kind) }
                .onFailure { e ->
                    logger.warn { "WarpNode($selfId): executor failed for $taskId — unclaiming\n${e.describeTraceForLog()}" }
                    lock.withLock { claimed.remove(taskId) }
                }
        }
    }

    /**
     * Invoke the correct executor for [taskId] based on [kind], record the result, and
     * remove the task from its queue.
     *
     * [CoordinationKind.Free] resolves the [TaskDescriptor] from the queue map, looks up
     * [TaskDescriptor.op] in [registry], and invokes it with [TaskDescriptor.args]. A null
     * descriptor (CRDT replication race) or an unresolved op ("bobbin not loaded yet") causes
     * early return with the task unclaimed — anti-entropy retries on the next cycle.
     *
     * [CoordinationKind.Coordinated] only *proposes* to [raftNode] — it does **not**
     * invoke [coordinatedExecutor] here. Execution happens asynchronously in
     * [onCoordinatedCommit] when the committed log entry is observed by the Raft leader,
     * behind the [RaftNode.readIndex] quorum fence — so exactly one quorum-confirmed
     * leader fires [coordinatedExecutor] per committed entry.
     */
    private suspend fun doExecute(taskId: TaskId, kind: CoordinationKind) {
        when (kind) {
            CoordinationKind.Free -> {
                val result = executeViaRegistry(taskId) ?: return
                recordResult(taskId, result)
                removeFromQueue(taskId, kind)
                lock.withLock { _executions = _executions.piece(_executions.inc(replica).delta) }
            }
            CoordinationKind.Coordinated -> executeViaRaft(taskId)
            // Execution, result recording, and queue removal for Coordinated tasks
            // are handled by onCoordinatedCommit on the Raft leader.
        }
    }

    /**
     * Resolve the [TaskDescriptor] for [taskId], look up its op in [registry], invoke it,
     * and return the [ByteArray] result.
     *
     * **Null descriptor:** if the descriptor is missing from the queue state (e.g. a CRDT
     * replication race during which the map entry has not yet arrived), the task is unclaimed
     * and `null` is returned. This is a transient condition — the Quilter's anti-entropy will
     * deliver the descriptor on the next cycle and [claimOwned] will re-evaluate.
     *
     * **Unresolved op:** if [registry] has no entry for [TaskDescriptor.op] the outcome depends
     * on whether a [lazyFetch] capability is present:
     *
     * - **[lazyFetch] present:** the op is fetched via the node-owned [BobbinExchange]
     *   ([BobbinExchange.fetch] suspends until a peer serves the bytes), **bounded** by
     *   [WarpLazyFetch.fetchTimeout], loaded under [WasmRuntime.load], registered in [registry]
     *   for reuse, and invoked. A [WasmException] at either load or run time is **terminal** — it
     *   records an [OpResult.failure] that converges on every peer and removes the task from the
     *   queue; the task is never retried.
     * - **[lazyFetch] absent, [WarpLazyFetch.opToBobbin] returns null, the fetch has not yet been
     *   served, or the fetch exceeds [WarpLazyFetch.fetchTimeout]:** the task is unclaimed and
     *   `null` is returned (stand-by). A fetch timeout is **transient, not terminal** — an absent
     *   bobbin may still be in flight from a peer that has not finished joining — so it joins the
     *   "bobbin not loaded yet" state and anti-entropy re-evaluates on the next cycle, rather than
     *   hanging forever holding the claim or permanently failing the task on every peer.
     */
    private suspend fun executeViaRegistry(taskId: TaskId): ByteArray? {
        val descriptor = queueQuilter.current[taskId]?.value ?: run {
            logger.debug { "WarpNode($selfId): no descriptor for $taskId — unclaiming (CRDT replication race; anti-entropy will retry)" }
            lock.withLock { claimed.remove(taskId) }
            return null
        }
        // Symbolic op already in the registry: run it directly (non-tiered path, unchanged).
        registry.resolve(descriptor.op)?.let { op ->
            return admitAndRun(taskId, descriptor, op)
        }

        val lf = lazyFetch ?: return standBy(taskId, descriptor.op)
        val source = lf.opToBobbin(descriptor.op) ?: return standBy(taskId, descriptor.op)

        // Tiering disabled (target == null): preserve C5b behaviour — load once, register under OpId.
        if (target == null) {
            val bytes = withTimeoutOrNull(lf.fetchTimeout) { checkNotNull(bobbinExchange).fetch(source) }
                ?: return standBy(taskId, descriptor.op) // no peer served the bytes in time — transient
            val loaded = try {
                lf.runtime.load(bytes)
            } catch (e: WasmException) {
                return recordTerminalError(taskId, e) // verified bytes, but broken/malicious — terminal
            }
            val op = registerOrResolve(descriptor.op, loaded)
            return admitAndRun(taskId, descriptor, op)
        }

        // Tiering enabled: resolve best variant per execution, cache loaded ops by BobbinHash.
        val hash = bestBobbin(source)
        val cached = lock.withLock { bobbinToOp[hash] }
        val op = cached ?: run {
            // suspends, outside lock — bounded by fetchTimeout; a timeout stands by (transient).
            val bytes = withTimeoutOrNull(lf.fetchTimeout) { checkNotNull(bobbinExchange).fetch(hash) }
                ?: return standBy(taskId, descriptor.op)
            val loaded = try {
                lf.runtime.load(bytes)
            } catch (e: WasmException) {
                return recordTerminalError(taskId, e) // verified bytes, but broken/malicious — terminal
            }
            lock.withLock { bobbinToOp.getOrPut(hash) { loaded } }
        }
        val isCompiled = hash != source
        val result = admitAndRun(taskId, descriptor, op) ?: return null
        lock.withLock {
            if (isCompiled) {
                _executionsCompiled = _executionsCompiled.piece(_executionsCompiled.inc(replica).delta)
            } else {
                _executionsInterpreted = _executionsInterpreted.piece(_executionsInterpreted.inc(replica).delta)
            }
        }
        return result
    }

    /**
     * Invoke [op] with [args], returning its [ByteArray] result. A [WasmException] (trap/timeout
     * at run time) is **terminal** — it records an [OpResult.failure] via [recordTerminalError]
     * and returns `null` so the caller short-circuits. Never swallows [WasmException] silently.
     */
    private suspend fun runOpOrTerminal(taskId: TaskId, op: Op, args: ByteArray): ByteArray? =
        try {
            op.invoke(args)
        } catch (e: WasmException) {
            recordTerminalError(taskId, e) // trap/timeout at run time — terminal
        }

    /**
     * Gate the free-path run of [op] for [taskId] on [admissionControl], then execute.
     *
     * The single choke point for actually invoking a free-path op: [admissionControl] is
     * consulted here — only once a descriptor and a resolved op are in hand, so a task that
     * stands by earlier (op not loaded) never reserves. [AdmissionControl.admit] returning
     * `null` **defers** the task via [deferAdmission] (unclaimed, retried later) and no
     * [AdmissionTicket.settle] runs. An admitted task runs to completion (or terminal error)
     * and its ticket settles exactly once in the `finally`. With the default
     * [AdmissionControl.OPEN] the ticket is a no-op, so this reduces to a bare
     * [runOpOrTerminal] and the untagged path is unchanged.
     */
    private suspend fun admitAndRun(taskId: TaskId, descriptor: TaskDescriptor, op: Op): ByteArray? {
        val ticket = admissionControl.admit(descriptor) ?: return deferAdmission(taskId, descriptor.lane)
        return try {
            runOpOrTerminal(taskId, op, descriptor.args)
        } finally {
            ticket.settle()
        }
    }

    /**
     * Defer [taskId]: admission control declined it *for now* (e.g. its lane is out of
     * entitlement). Unclaim it so a later claim cycle re-evaluates once entitlement flows in —
     * a deferral, never a drop, exactly like [standBy] on an unresolved op.
     */
    private fun deferAdmission(taskId: TaskId, lane: Lane): ByteArray? {
        logger.debug { "WarpNode($selfId): task $taskId deferred by admission control (lane='${lane.tag}') — standing by (entitlement will retry)" }
        lock.withLock { claimed.remove(taskId) }
        return null
    }

    /**
     * The best bobbin to run for this node's [target]: the highest-[OptLevel] compiled variant of
     * [source] advertised on the manifest, or [source] itself when none exists.
     *
     * [source] is the op's already-resolved raw bobbin hash, passed by the caller — this never
     * re-derives it via [WarpLazyFetch.opToBobbin]. Only ever called from the tiering branch where
     * [target] is non-null; a null [target] returns [source] unchanged.
     */
    private fun bestBobbin(source: BobbinHash): BobbinHash {
        val t = target ?: return source
        val variants = bobbinExchange?.manifest?.value.orEmpty()
            .mapNotNull { meta -> meta.variantOf?.let { key -> meta to key } }
            .filter { (_, key) -> key.sourceHash == source && key.target == t }
        val best = variants.maxByOrNull { (_, key) -> key.optLevel.ordinal }
        return best?.first?.hash ?: source
    }

    /**
     * Stand by on an unresolved op — the transient "bobbin not loaded yet" state. The task is
     * unclaimed and left pending; anti-entropy re-evaluates on the next cycle. Reached when no
     * [lazyFetch] capability is configured, or [WarpLazyFetch.opToBobbin] names no bobbin for the
     * op (nothing to fetch). Distinct from a terminal error: we simply *can't run it yet*.
     */
    private fun standBy(taskId: TaskId, op: OpId): ByteArray? {
        logger.debug { "WarpNode($selfId): op '${op.value}' not resolvable for $taskId — standing by (transient; anti-entropy will retry)" }
        lock.withLock { claimed.remove(taskId) }
        return null
    }

    /**
     * Registers [loaded] under [op] so subsequent tasks resolve it locally, returning the [Op]
     * now in the registry. If a concurrent fetch-load on another coroutine won the register race
     * ([OpRegistry.register] throws [IllegalStateException] on a duplicate), the winner's [Op] is
     * resolved and used instead.
     *
     * **The [IllegalStateException] arm below is safe only because this function does not suspend.**
     * `CancellationException` extends [IllegalStateException] (#2535), so an arm like this one is a
     * cancellation swallow anywhere a suspension point sits inside the `try`. There is none here —
     * `registerOrResolve`, [OpRegistry.register] and [OpRegistry.resolve] are all non-`suspend`, so no
     * `CancellationException` can arise. Making any of the three `suspend` later silently converts this
     * into a swallow; add `currentCoroutineContext().ensureActive()` as the arm's first statement if
     * that ever happens.
     */
    private fun registerOrResolve(op: OpId, loaded: Op): Op =
        try {
            registry.register(op, loaded)
            loaded
        } catch (e: IllegalStateException) { // ALLOW-ise: nothing in the `try` can suspend — see the KDoc above
            registry.resolve(op) ?: throw e
        }

    /**
     * Proposes the task to the Raft cluster under an auto-drawn raft serial.
     *
     * The call suspends until a quorum has committed the log entry, guaranteeing durability.
     * [coordinatedExecutor] is **not** invoked here — execution is driven from the committed
     * log in [onCoordinatedCommit] on the current Raft leader. This separation prevents the
     * double-execution that occurred when two ring owners both called `coordinatedExecutor`
     * inline after their respective `propose()` calls returned under warp-roster churn.
     *
     * **Why no pinned request id (#2923).** A pinned id names one command, and the leader keeps
     * every key it applies for the rest of its tenure. This used to pin `taskId.value.hashCode()`,
     * so two task ids with the same 32-bit hash (`"Aa"` and `"BB"`) shared a key: the second
     * task's propose found the first one's committed entry and the second task never ran. A
     * retry after a failover reaches a leader whose cache started cold, so it appends again
     * regardless; and [onCoordinatedCommit] already deduplicates per [TaskId] when two entries for
     * one task commit. An auto serial is unique per proposal, so a retry or a re-drive always gets
     * a fresh entry to fire from.
     *
     * The stable id did absorb one duplicate: a re-drive re-proposing a task this same leader had
     * already proposed in the same tenure. [proposedAsLeader] now skips that re-propose instead.
     */
    private suspend fun executeViaRaft(taskId: TaskId) {
        val raft = checkNotNull(raftNode)
        lock.withLock { if (raft.role.value is RaftRole.Leader) proposedAsLeader[taskId] = tenure }
        var proposed = false
        try {
            raft.propose(taskId.value.encodeToByteArray())
            proposed = true
        } finally {
            if (!proposed) lock.withLock { proposedAsLeader.remove(taskId) }
        }
        // Execution driven from raftNode.committed in onCoordinatedCommit.
    }

    /** Starts a new leader [tenure] and returns it; proposals from earlier tenures stop counting. */
    private fun beginTenure(): Long = lock.withLock {
        proposedAsLeader.clear()
        ++tenure
    }

    /**
     * Called for each [Committed] event emitted by [raftNode]. Executes a coordinated task
     * exactly once across the cluster per committed entry.
     *
     * **The execution gates, in order:**
     * - Only a node that believes it is the current Raft leader proceeds (cheap pre-filter;
     *   a follower/candidate never executes — an entry stranded by that filter firing on
     *   every node mid-election is recovered by [redriveStrandedCoordinated]).
     * - The **quorum fence** (#879 window a): [RaftNode.readIndex] confirms this node still
     *   holds a voter quorum at its current term before anything runs. A deposed-but-unaware
     *   leader cannot pass it — any quorum it could assemble intersects the majority that
     *   elected its successor at a higher term, and that intersection rejects the stale-term
     *   round — so it fails with [us.tractat.kuilt.raft.NotLeaderException] /
     *   [us.tractat.kuilt.raft.LeadershipLostException] and stands down without executing.
     * - [coordinatedApplied] plus queue-membership and [Results]-board checks (under [lock])
     *   prevent re-execution when two entries for the same [TaskId] committed — warp-roster
     *   churn double-propose, or a re-drive re-proposal racing the original entry.
     * - [Committed.Install] (snapshot installs) and [Committed.Internal] (raft's own §5.4.2 no-op /
     *   §6 config bookkeeping) are ignored — coordinated tasks are not part of the persistent Raft
     *   state machine, and this path tracks task ids rather than an applied index, so it has no use
     *   for the index-only marker (#1718).
     */
    private fun onCoordinatedCommit(committed: Committed) {
        val entry = (committed as? Committed.Entry)?.entry ?: return
        val raft = raftNode ?: return
        if (raft.role.value !is RaftRole.Leader) return

        val taskId = runCatchingCancellable { TaskId(entry.command.decodeToString()) }.getOrNull() ?: return

        // Quick gate before paying for a quorum round: skip entries whose task has already
        // been executed here or is no longer queued. Re-checked under the lock after the fence.
        val worthFencing = lock.withLock {
            taskId in coordQueueQuilter.current.elements && taskId !in coordinatedApplied
        }
        if (!worthFencing) return

        ownScope.launch {
            val fence = runCatchingCancellable { raft.readIndex() }
            if (fence.isFailure) {
                logger.debug {
                    "WarpNode($selfId): quorum fence failed for $taskId — deposed; standing down " +
                        "(${fence.exceptionOrNull()?.message})"
                }
                return@launch
            }
            val shouldExecute = lock.withLock {
                val run = taskId in coordQueueQuilter.current.elements &&
                    resultsQuilter.current[taskId] == null &&
                    coordinatedApplied.add(taskId)
                // Applied now, so the re-drive's coordinatedApplied gate covers it from here on.
                if (run) proposedAsLeader.remove(taskId)
                run
            }
            if (!shouldExecute) return@launch
            runCatchingCancellable {
                val result = coordinatedExecutor(taskId).encodeToByteArray()
                recordResult(taskId, result)
                removeFromQueue(taskId, CoordinationKind.Coordinated)
                lock.withLock { _executions = _executions.piece(_executions.inc(replica).delta) }
            }.onFailure { e ->
                logger.warn { "WarpNode($selfId): coordinatedExecutor failed for $taskId — resetting\n${e.describeTraceForLog()}" }
                lock.withLock { coordinatedApplied.remove(taskId) }
            }
        }
    }

    /**
     * Re-drives coordinated tasks stranded by a commit that fired while no node held
     * leadership (#879 window b). Launched on every *observed* transition of [raftNode]'s role
     * into [RaftRole.Leader].
     *
     * [RaftNode.committed] is replay=0: an entry whose commit every node consumed as a
     * `Follower`/`Candidate` (mid-election) is skipped by every [onCoordinatedCommit] role
     * check and never re-fires. On acquiring leadership this node therefore **re-proposes**
     * every task still in the replicated coordinated queue that it has not executed and that
     * has no replicated result — giving the stranded task a fresh committed entry to fire
     * from. Execution stays solely in [onCoordinatedCommit]: the re-proposal flows through
     * the same fence and dedup gates, which keep the task exactly-once when the original
     * entry also committed (the gates skip whichever entry fires second).
     *
     * Fenced by [RaftNode.readIndex] like execution itself: a node that lost leadership
     * between the role emission and the scan stands down; the fence on a fresh leader also
     * waits for its current-term no-op to commit, so the scan runs against a settled view.
     * A re-propose failure (e.g. leadership lost mid-re-drive) is logged and dropped — the
     * next leader's re-drive picks the task up again.
     *
     * A task this node itself proposed during [leaderTenure] is skipped (see [proposedAsLeader]):
     * its entry is in this leader's log and fires here, so re-proposing it would only append a
     * duplicate. That covers every task claimed between the role emission and the fence, which
     * is the common case when this node already leads at construction. The skip is sound only if
     * the role collector observed every leadership acquisition; [proposedAsLeader] describes the
     * re-election it can miss, and what that costs.
     */
    private fun redriveStrandedCoordinated(leaderTenure: Long) {
        val raft = raftNode ?: return
        ownScope.launch {
            val fence = runCatchingCancellable { raft.readIndex() }
            if (fence.isFailure) return@launch
            val stranded = lock.withLock {
                coordQueueQuilter.current.elements.filter { taskId ->
                    taskId !in coordinatedApplied &&
                        resultsQuilter.current[taskId] == null &&
                        proposedAsLeader[taskId] != leaderTenure
                }
            }
            stranded.forEach { taskId ->
                logger.info { "WarpNode($selfId): re-driving stranded coordinated task $taskId" }
                runCatchingCancellable { executeViaRaft(taskId) }
                    .onFailure { e ->
                        logger.debug { "WarpNode($selfId): re-drive propose failed for $taskId: ${e.message}" }
                    }
            }
        }
    }

    private fun recordResult(taskId: TaskId, result: ByteArray) = putResult(taskId, OpResult(result))

    /**
     * Records a terminal-error [OpResult] for [taskId] and removes it from the Free queue.
     *
     * A *verified* kernel that fails to load (imports/oversize/malformed) or fails to run
     * (trap/timeout) will never succeed, so retrying it forever via anti-entropy is exactly the
     * churn the OpResult/Quilter storm guardrail warns against. The failure is therefore
     * **terminal**: an [OpResult.failure] entry converges on every peer (diagnosable, no hot
     * loop) and the task leaves the queue.
     *
     * Composes with [doExecute]'s Free branch: this records the result, removes the task, and
     * bumps [_executions] itself, then returns `null` so the caller's `?: return` short-circuits
     * without recording a second time.
     */
    private fun recordTerminalError(taskId: TaskId, e: WasmException): ByteArray? {
        putResult(taskId, OpResult.failure(e.message ?: e.toString()))
        removeFromQueue(taskId, CoordinationKind.Free)
        lock.withLock { _executions = _executions.piece(_executions.inc(replica).delta) }
        return null
    }

    private fun putResult(taskId: TaskId, opResult: OpResult) {
        // Keep the read, the dot mint and the write in ONE critical section so every concurrent
        // executor coroutine mints a *unique* dot from the latest state. Without that, two
        // concurrent `put` calls on the same base state each call `nextDot(writer)`, producing
        // duplicate dots. When those patches are joined, the causal CRDT tombstoning logic
        // silently drops one entry (the entry whose dot the other's context already witnesses).
        // Bug: concurrent result recordings were losing results non-deterministically.
        //
        // [Quilter.mutate] is that critical section — it reads its state, runs the transform
        // and applies the patch under the replicator's own lock. The [WarpNode] lock stays around
        // it because [_duplicates] and [timestampCounter] are this node's state, not the
        // Quilter's, and they must move with the write. The duplicate check reads `current`, since
        // another thread's result can be written under this lock and not yet published (#4165).
        lock.withLock {
            // A non-null existing entry means a peer (or this node in the dual-leader window)
            // already recorded a result for this task. The LWW ORMap backstop absorbs this
            // duplicate; the counter tracks how often the backstop fires.
            if (resultsQuilter.current[taskId] != null) {
                _duplicates = _duplicates.piece(_duplicates.inc(replica).delta)
            }
            try {
                writeResult(taskId, opResult)
            } catch (tooLarge: WriteTooLarge) {
                // The task ran, and would only run again to the same end. So it is over, and everybody can read why.
                logger.warn { "WarpNode($selfId): the result of $taskId reaches nobody: ${tooLarge.message}" }
                try {
                    writeResult(taskId, OpResult.failure(RESULT_TOO_LARGE))
                } catch (stillTooLarge: WriteTooLarge) {
                    // The id alone is too long. The caller takes the task out of the queue all the same.
                    logger.warn { "WarpNode($selfId): nor can anybody be told that $taskId is over: ${stillTooLarge.message}" }
                }
            }
        }
    }

    /** Under [lock]. */
    private fun writeResult(taskId: TaskId, opResult: OpResult) {
        val ts = ++timestampCounter
        lock.mutate(resultsQuilter) { board ->
            board.put(
                replica = writer,
                key = taskId,
                value = LWWRegister.empty<OpResult>().set(writer, ts, opResult),
            )
        }
    }

    private fun removeFromQueue(taskId: TaskId, kind: CoordinationKind) {
        // Each `mutate` reads and writes inside the replicator's own lock, so the retired tags a
        // remove delta names are always exactly the ones live at the instant it is applied — the
        // invariant that makes the delta a subset of the current state rather than of a snapshot
        // that has since moved. The [WarpNode] lock stays as the established outer lock.
        //
        // **#2086 lives here.** A remove delta racing a `put` delta on the same key of the same
        // ORMap is order-dependent on the *value* axis: a peer that applied the remove first no
        // longer has the old value to merge the put's value into. Of this node's three ORMaps,
        // only the intent register can actually reach that race — [results] is never removed
        // from, and a queue remove can only race an enqueue if a TaskId is reused while its own
        // task is completing. The intent-register divergence is inert: the diverged key belongs
        // to a task that has just completed and left the queue, and every read of the register
        // ([winner], [isBindingClaimant]) is over ids still *in* a queue. It heals at the next
        // anti-entropy round, when full states union the values.
        lock.withLock {
            when (kind) {
                CoordinationKind.Free -> {
                    lock.mutate(queueQuilter) { queue -> queue.remove(taskId) }
                    lock.mutate(intentQuilter) { intents -> intents.remove(taskId) }
                }
                CoordinationKind.Coordinated -> {
                    lock.mutate(coordQueueQuilter) { queue -> queue.remove(taskId) }
                    // Coordinated tasks no longer write intent entries (#873), but reclaim any
                    // stray entry a peer running a pre-#873 build may have replicated to us —
                    // the lattice identity when the key is absent.
                    lock.mutate(intentQuilter) { intents -> intents.remove(taskId) }
                }
            }
        }
    }

    private companion object {
        const val CHANNEL_QUEUE: Byte = 0x01
        const val CHANNEL_RESULTS: Byte = 0x02

        /** Mux-channel tag reserved for per-peer heartbeat ping/pong frames. */
        @Suppress("unused")
        const val CHANNEL_HEARTBEAT: Byte = 0x03

        const val CHANNEL_INTENT: Byte = 0x04

        /** Mux-channel for the [CoordinationKind.Coordinated] task queue. */
        const val CHANNEL_COORD_QUEUE: Byte = 0x05

        /** Short, since it has to fit where a result did not. */
        const val RESULT_TOO_LARGE = "the result is too large to share"

        /** Mux-channel reserved for the node-owned [BobbinExchange] (lazy fetch-and-run). */
        const val CHANNEL_BOBBIN: Byte = 0x06

        /** Mux-channel for the H8 capability board (per-peer [CapSet] advertisements). */
        const val CHANNEL_CAPABILITY: Byte = 0x07
    }
}

/**
 * A thin [Seam] adapter that replaces [incoming] with a caller-supplied [SharedFlow].
 *
 * Used by [WarpNode] to satisfy the single-collection contract (ADR-034): [WarpNode]
 * collects [delegate.incoming] exactly once and fans every [Swatch] to [rawIncoming];
 * [MuxSeam] then subscribes to [rawIncoming] via this proxy, never touching
 * [delegate.incoming] a second time.
 *
 * All other [Seam] members delegate to [delegate] unchanged.
 */
internal class RawIncomingProxy(
    private val delegate: Seam,
    override val incoming: Flow<Swatch>,
) : Seam {
    override val selfId: PeerId get() = delegate.selfId
    override val peers: StateFlow<Roster> get() = delegate.peers
    override val state: StateFlow<SeamState> get() = delegate.state
    override val capability: StateFlow<TransportCapability> get() = delegate.capability
    override val maxPayloadBytes: Int? get() = delegate.maxPayloadBytes
    override suspend fun broadcast(payload: ByteArray) = delegate.broadcast(payload)
    override suspend fun sendTo(peer: PeerId, payload: ByteArray) = delegate.sendTo(peer, payload)
    override fun arrivedFrom(peer: PeerId): Long? = delegate.arrivedFrom(peer)
    override suspend fun flush(timeout: Duration): FlushOutcome = delegate.flush(timeout)
    override suspend fun close(reason: CloseReason) = delegate.close(reason)
}

/**
 * A thin [Seam] view that presents only frames from [targetPeerId] via [rawIncoming].
 *
 * [HeartbeatPartitionDetector] subscribes to [incoming] to process pings/pongs for a
 * specific peer. Since [Seam.incoming] is a channel-backed flow (single-consumer), we
 * cannot let every detector collect it directly. Instead, [WarpNode]'s init block fans
 * each inbound swatch to [rawIncoming] (a [MutableSharedFlow]) and each [PerPeerSeam]
 * filters to its assigned [targetPeerId].
 *
 * [broadcast] and [sendTo] delegate to [delegate] unchanged — heartbeat pings/pongs are
 * sent as raw frames on the underlying seam, bypassing [MuxSeam] channel wrapping. This
 * matches how [us.tractat.kuilt.session.SeamRoom] wires its per-peer detectors.
 *
 * [close] is a no-op — the [PerPeerSeam] does not own the link lifecycle.
 */
internal class PerPeerSeam(
    private val delegate: Seam,
    private val targetPeerId: PeerId,
    private val rawIncoming: MutableSharedFlow<Swatch>,
) : Seam {
    override val selfId: PeerId get() = delegate.selfId
    override val peers: StateFlow<Roster> get() = delegate.peers
    override val state: StateFlow<SeamState> get() = delegate.state
    override val capability: StateFlow<TransportCapability> get() = delegate.capability
    override val maxPayloadBytes: Int? get() = delegate.maxPayloadBytes

    override val incoming: Flow<Swatch>
        get() = rawIncoming.filter { it.sender == targetPeerId }

    override suspend fun broadcast(payload: ByteArray): Unit = delegate.broadcast(payload)
    override suspend fun sendTo(peer: PeerId, payload: ByteArray): Unit = delegate.sendTo(peer, payload)
    override fun arrivedFrom(peer: PeerId): Long? = delegate.arrivedFrom(peer)
    override suspend fun flush(timeout: Duration): FlushOutcome = delegate.flush(timeout)

    /** No-op — lifecycle is owned by [WarpNode], not this view. */
    override suspend fun close(reason: CloseReason) = Unit
}

// ---------------------------------------------------------------------------
// Roster source adapters
// ---------------------------------------------------------------------------

/**
 * Returns a [Flow] of the current peer set derived from [Seam.peers], suitable for
 * passing to [WarpNode] as its [rosterFlow].
 *
 * This is the **eventual** roster source: the ring tracks who is currently connected
 * to the seam. Under hub-spoke / churn the seam's peer view differs between nodes,
 * introducing some ring disagreement and duplicate executions (backstopped by the
 * Results ORMap). Use [RaftNode.rosterSnapshot] for a strongly-consistent alternative.
 */
public fun Seam.rosterSnapshot(): Flow<Set<PeerId>> = peers

/**
 * Returns a [Flow] of voter [PeerId]s derived from this [RaftNode]'s current
 * [us.tractat.kuilt.raft.ClusterConfig], suitable for passing to [WarpNode] as its [rosterFlow].
 *
 * This is the **strong** roster source: the ring tracks Raft's replicated voter set.
 * Under stable membership the ring is identical on every peer, eliminating duplicate
 * executions from ring disagreement. Use [Seam.rosterSnapshot] for a cheaper,
 * eventually-consistent alternative when you don't already have a Raft cluster.
 *
 * "Stable" is load-bearing. [us.tractat.kuilt.raft.RaftNode.membership] adopts a config on
 * append, not on commit, so while a membership change is in flight a peer that has not yet
 * received the config entry still rings on the old voter set, and an uncommitted config can
 * be truncated and superseded. The rings converge once the entry has replicated everywhere;
 * duplicate executions during that window are absorbed by the [Results] backstop as usual.
 *
 * The emitted [PeerId] values are derived from [us.tractat.kuilt.raft.NodeId.value] by
 * wrapping each in a [PeerId] — callers must ensure the [WarpNode.selfId] passed to
 * [WarpNode] matches the corresponding voter's [us.tractat.kuilt.raft.NodeId.value].
 */
public fun RaftNode.rosterSnapshot(): Flow<Set<PeerId>> =
    membership.map { config -> config.voters.mapTo(mutableSetOf()) { PeerId(it.value) } }

private val capabilitySerializer = EphemeralMap.serializer(CapSet.serializer())

/** Reads a peer's capability board; throws on a malformed frame. */
internal fun decodeCapabilities(bytes: ByteArray): EphemeralMap<CapSet> =
    BoundedCbor(Cbor).decodeFromByteArray(capabilitySerializer, bytes)
