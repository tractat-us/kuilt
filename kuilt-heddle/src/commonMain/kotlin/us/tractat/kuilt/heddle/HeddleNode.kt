package us.tractat.kuilt.heddle

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.core.NamedMux
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PumpVerdict
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.pumpIn
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.crdt.EphemeralMap
import us.tractat.kuilt.crdt.EphemeralMapTracker
import us.tractat.kuilt.crdt.IncarnationClock
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.liveness.HeartbeatPartitionDetector
import us.tractat.kuilt.liveness.PartitionEvent
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.Quilter
import kotlin.jvm.JvmInline
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Instant

private val logger = KotlinLogging.logger("us.tractat.kuilt.heddle.HeddleNode")

/** Identity of one local reservation — a leaf earmark awaiting completion (design §4.4). */
@JvmInline
public value class ReservationId internal constructor(public val value: String)

/**
 * One peer's live view of a weighted fair-share session over a [Seam] — the **join
 * point** of the fair-share layer (design §15 Phase 4). It bonds four coordination-free
 * pieces onto one fabric:
 *
 *  - **The replicated ledger** ([ledger]) — an [EntitlementLedger] driven over the seam
 *    by a [Quilter]: delta-exchange while connected, anti-entropy reconciliation on
 *    heal. Every peer converges to one agreed tally by the lattice laws, no referee.
 *  - **The demand board** — each peer advertises, into its own slot of an
 *    [EphemeralMap], how much service each child edge could usefully take
 *    ([advertise]); a peer's demand ages out by **local receive time** if it stops
 *    refreshing, so a crashed peer's stale appetite cannot keep steering entitlement
 *    (design §6). Demand is advisory; it can never authorize a spend.
 *  - **The reservation table** — leaf work reserves against holdings ([reserve]), runs,
 *    then completes ([complete]) charging the ledger exactly once; a second [complete]
 *    for the same [ReservationId] is a no-op, so delivering a completion N times raises
 *    history once (design §4.4).
 *  - **Liveness** — one [HeartbeatPartitionDetector] per peer distinguishes a *partition*
 *    (recoverable) from a *crash*; [partitionEvents] surfaces the signal. v1 ships **no
 *    automatic reclamation**: a crashed peer's holdings and earmarks stay *stranded*,
 *    because a wrong reclaim is an overspend — the one unforgivable failure (design §8.1).
 *
 * Scheduling is an explicit, pure, bounded call ([schedule]) — a consumer drives its own
 * cadence — so the node owns no re-arming allocation loop; the only owned loops are the
 * replicator's anti-entropy, the demand collector, and the liveness detectors.
 *
 * ## Thread-safety
 *
 * The node is correct under a genuinely multi-threaded dispatcher. Its local mutable
 * state — the reservation table, per-leaf earmarks, the self demand slot, and the demand
 * clock — is guarded by one [reentrantLock][kotlinx.atomicfu.locks.reentrantLock] (no
 * suspend call is made while it is held; the [Quilter] mutators it calls under the lock
 * are synchronous). The replicated ledger and the demand tracker each carry their own
 * synchronization. There is **no** `limitedParallelism(1)` confinement.
 *
 * Construct via [heddleStatic] (design §9); the constructor is internal.
 *
 * @sample us.tractat.kuilt.heddle.sampleHeddleNode
 */
@OptIn(ExperimentalSerializationApi::class)
public class HeddleNode internal constructor(
    scope: CoroutineScope,
    seam: Seam,
    /** This peer's replica identity (design §9); matches its [Seam.selfId] by string value. */
    public val self: ReplicaId,
    initialLedger: EntitlementLedger,
    private val clock: () -> Instant,
    /**
     * The monotonic time the ledger's [Quilter] times peer eviction, the dominated-digest backstop and
     * its stale-digest skip on. Kept apart from [clock], the wall clock the demand board and the
     * liveness detectors read: a wall clock can step, and a step would move those Quilter decisions
     * with it (#3623). Required here so every internal caller chooses; the public front doors default
     * it to [MonotonicMillis.System].
     */
    replicationClock: MonotonicMillis,
    private val config: HeddleConfig,
    /**
     * A per-process-boot **epoch** that seeds the high bits of this peer's demand-board clock,
     * so a restarted replica's demand always out-clocks its dead incarnation's regardless of TTL
     * timing (design §6; the ephemeral demand board rides an [EphemeralMap], whose restart
     * recovery is otherwise only TTL-bounded — see #1666). It MUST be **fresh and strictly
     * increasing on every incarnation** of this peer — a persisted monotonic boot counter is the
     * canonical source. It is a required injected dependency for the same reason H5's
     * `incarnation` is: the node cannot self-generate restart-freshness without durable storage or
     * true entropy, and a test-seedable value derived from a `Random` would defeat it. Must be in
     * `[0, 2^31)` (a boot counter is effectively unbounded here).
     */
    epoch: Long,
    /**
     * Each capped group's permits, split per peer at bootstrap and fixed for the node's life: the
     * ceiling across peers of design §11.2 (#3813). Empty, the node keeps no ceiling. Checked by
     * [heddleStatic] before it gets here.
     */
    permits: Map<GroupId, Map<ReplicaId, Long>> = emptyMap(),
) : FairShareExecution {
    init {
        // First, so nothing has been launched on the scope when it throws. A replicated ledger never
        // holds a fold (design §5.5); every ledger a peer sends is refused with one, by
        // [ReplicatedLedgerSerializer], and this is the same rule for the one this node starts from.
        require(!initialLedger.hasForgotten()) { "a replicated ledger never carries forgotten edges: forgetting is one writer's act" }
    }

    // ── channels over the one physical seam (byte-frugal String namespace) ──────────
    private val peersFlow: StateFlow<Set<PeerId>> = seam.peers
    private val mux = NamedMux(seam, scope)
    private val ledgerSeam: Seam = mux.channel(LEDGER_CHANNEL)
    private val demandSeam: Seam = mux.channel(DEMAND_CHANNEL)
    private val livenessSeam: Seam = mux.channel(LIVENESS_CHANNEL)
    private val permitSeam: Seam = mux.channel(PERMIT_CHANNEL)

    private val ledgerReplicator = LedgerReplicator(
        Quilter(
            seam = ledgerSeam,
            initial = initialLedger,
            valueSerializer = ReplicatedLedgerSerializer,
            scope = scope,
            replica = self,
            config = config.quilter,
            clock = replicationClock,
            // The only reader of [HeddleConfig.random] in a node, so its one seeded generator is never
            // drawn from under two different locks.
            random = config.random,
        ),
    )

    /**
     * The replicated entitlement ledger as it has converged on this peer. Read
     * [holdings][EntitlementLedger.holdings] / [activeChildren][EntitlementLedger.activeChildren]
     * / [validate][EntitlementLedger.validate] off the latest value; collect the flow to
     * observe convergence.
     */
    public val ledger: StateFlow<EntitlementLedger> get() = ledgerReplicator.state

    /** The serializer of the permit channel, which refuses a split that disagrees with [permits]. */
    private val permitSerializer = StaticPermitsSerializer(permits)

    /**
     * The permits of every ceiling across peers, replicated on a channel of their own (design §11.2,
     * #3813). On a static node the grants never change after the bootstrap, and with no lending yet
     * nothing else writes a row, so this only ever merges equal values; it exists now so that lends
     * have a channel to ride. Its anti-entropy draws from a generator seeded by this peer's id rather
     * than from [HeddleConfig.random], which stays the ledger replicator's alone.
     */
    private val permitQuilter: Quilter<CeilingPermits> = Quilter(
        seam = permitSeam,
        initial = CeilingPermits.bootstrap(permits),
        valueSerializer = permitSerializer,
        scope = scope,
        replica = self,
        config = config.quilter,
        clock = replicationClock,
        random = Random(self.value.hashCode()),
    )

    /** How many permit frames this node refused because their split disagreed with its own: a test's witness. */
    internal val permitFramesRefusedForTest: Int get() = permitSerializer.refused

    /** The permits as they have converged on this peer: a test's view. */
    internal val permitsForTest: StateFlow<CeilingPermits> get() = permitQuilter.state

    // ── demand board: an EphemeralMap broadcast best-effort, aged out by local time ──
    private val demandSerializer = EphemeralMap.serializer(DemandBoard.serializer())
    private val demandTracker =
        EphemeralMapTracker<DemandBoard>(
            ttlMs = config.demandTtl.inWholeMilliseconds,
            clock = { clock().toEpochMilliseconds() },
        )

    // ── liveness ─────────────────────────────────────────────────────────────────
    private val rawLiveness = MutableSharedFlow<Swatch>(extraBufferCapacity = 64)
    private val _partitionEvents = MutableSharedFlow<PartitionEvent>(extraBufferCapacity = 64)

    /**
     * Peer-liveness signals as the node applies them (design §8.1). An event is announced only
     * after [unreachable] reflects it, and an event from a detector that no longer watches its
     * peer is never announced (#3672). A
     * [PartitionEvent.PeerUnresponsive] is a recoverable partition; a
     * [PartitionEvent.PeerLost] is a crash. **The node takes no ledger action on either**
     * — stranding a crashed peer's holdings is the safe choice (a wrong reclaim is an
     * overspend); recovery is an explicit later feature (design §9).
     */
    public val partitionEvents: Flow<PartitionEvent> get() = _partitionEvents.asSharedFlow()

    private val _unreachable = MutableStateFlow<Set<ReplicaId>>(emptySet())

    /** Peers currently flagged unresponsive or lost by the liveness detectors. */
    public val unreachable: StateFlow<Set<ReplicaId>> get() = _unreachable.asStateFlow()

    // ── local mutable state (single-lock guarded) ───────────────────────────────────
    private val lock = reentrantLock()
    private val reservations = HashMap<ReservationId, Reservation>()
    private val earmarks = HashMap<GroupId, Long>()
    private val selfDemand = HashMap<AttachmentId, Demand>()

    // The demand-board clock packs the per-boot [epoch] above a monotonic per-boot counter, so
    // a restart is always fresh by clock rather than merely by TTL timing (#1666). See
    // [IncarnationClock]. Advanced only under [lock].
    private var demandClock = IncarnationClock.base(epoch)
    private var reservationSeq = 0L
    private val detectors = HashMap<PeerId, HeartbeatPartitionDetector>()

    /**
     * The scheduler: the policy loop, the seat bump and the §10.6 wake clamps, with the clamp state
     * it keeps between rounds (design §7.2; issues #1695, #1752). Not thread-safe by itself, so it
     * is called only under [lock].
     */
    private val allocator = FairShareAllocator(self, config.policy)

    /** The allocator's view of [ledgerReplicator]: it reads the converged ledger and writes through it. */
    private val ledgerCell = object : LedgerCell {
        override val current: EntitlementLedger get() = ledgerReplicator.state.value
        override fun mutateOrSkip(transform: (EntitlementLedger) -> Patch<EntitlementLedger>?): Boolean =
            ledgerReplicator.mutateOrSkip(transform)
    }

    /**
     * Peers whose detector reached the terminal [PartitionEvent.PeerLost] state — the only ones a
     * committed enrollment re-monitors ([remonitorOnEnrollment]). Lock-guarded because it is written
     * from the detector-event collectors and read from the control plane's apply loop.
     */
    private val lostPeers = HashSet<ReplicaId>()

    /**
     * Edges this peer must never author a slot on again. On a governed node the committed control
     * log says so — the §6.2 step-2 barrier mark ([quiesceLocally]). On a static node this peer
     * marks them itself, once [reconcileOwn] has drained its own rows there. **Local, in-memory, and
     * deliberately not replicated:** it is a promise this incarnation made. A governed restart
     * replays the log to restore it before the boot gate lets any mutator run
     * (`GovernedHeddleNode.isWritable`, relocation design §6.5 residual 3). A static restart loses it,
     * together with every reservation that could have needed it.
     *
     * Written and read only under [lock], which is what makes the mark atomic with respect to
     * [complete] — the whole defeat of the barrier-vs-completion race.
     */
    private val quiescedEdges = HashSet<AttachmentId>()

    /**
     * Completions whose captured path crosses a quiesced edge that had **no live inbound generation**
     * to re-home onto at charge time — the window between a `Close` and the next `Activate`. They are
     * held here and retried on every subsequent control-plane publish and completion
     * ([flushBufferedCharges]): never dropped, and never charged to the dead edge (§6.2 step 2.1).
     *
     * Local state on the same terms as a reservation (`heddle-design.md` §4.4): a crash strands them
     * exactly as it strands an uncompleted reservation, which is the pre-existing, accepted class.
     */
    private val bufferedCharges = ArrayList<BufferedCharge>()

    /**
     * The callers suspended in [awaitReserve], one first-in-first-out queue per leaf; a leaf with no
     * waiter has no entry. A waiter stays queued until its own call ends, so the head of a queue is
     * always the caller whose turn it is. Under [lock].
     */
    private val waiters = HashMap<GroupId, ArrayDeque<Waiter>>()

    /** How many callers have arrived in [awaitReserve]: each takes the next number. Under [lock]. */
    private var arrivals = 0L

    /** The node's scope's job, or `null` for a scope that has none and so can never be cancelled. */
    private val scopeJob: Job? = scope.coroutineContext[Job]

    private val selfPeer = PeerId(self.value)
    private val scopeRef = scope

    // ─────────────────────────────────────────────────────────────────────────────
    // Topology — the strict-drain lifecycle transitions, applied through the Quilter so
    // they replicate. Each returns whether it took effect (false = the ledger refused;
    // see the matching EntitlementLedger mutator's contract).
    // ─────────────────────────────────────────────────────────────────────────────

    /**
     * Introduce a new generation ([EntitlementLedger.prepare]); returns whether it applied.
     *
     * **Two peers preparing one id starve the child — on this ungoverned path only.** There is no
     * serializer here: both peers pass their own local `isKnown` check, the Quilter merges the
     * results, and the per-id join is a **set union** (§5.2 deliberately refuses last-writer-wins on
     * a parent pointer), so the id ends up bound to a divergent *set*. [EntitlementLedger.record]
     * then resolves to `null`, the policy drops the edge as inconsistent input, and the child never
     * competes again — permanently, on every peer, with no way to re-prepare the id. One proposer
     * per generation is a hard requirement in static mode, not a habit.
     *
     * The governed path does not have this failure mode:
     * [GovernedHeddleNode.prepare][GovernedHeddleNode.prepare] routes through the consensus log,
     * which orders concurrent proposals **first-wins** and answers the loser with a structured
     * `Conflict(Refused)` naming the bound id. That is why this mutator is not re-exposed on
     * [GovernedHeddleNode].
     *
     * **The record carries no seat** (issue #1752), so nothing about *when* it is prepared decides
     * where the child starts competing: [schedule]'s seat bump writes the [Gauge] at the front the
     * edge is actually joining, on every peer that grants at the parent while it still sees it
     * unseated.
     *
     * **A weight a pick cannot do arithmetic on is refused** (#3353): `false` when [record]'s weight,
     * alone under its parent, would put a product a pick forms out of `Long`, or is too fine for one
     * full lease (any denominator above 30,719 is, at any lease size), as
     * [GovernedHeddleNode.prepare][GovernedHeddleNode.prepare] answers a
     * [ControlConflict.WeightBudget].
     */
    public fun prepare(record: AttachmentRecord): Boolean =
        applyIfPresent { if (weightFitsTheBudget(record.weight)) it.prepare(record) else null }

    /**
     * Open delegation across [edge] ([EntitlementLedger.activate]); returns whether it applied.
     *
     * `false` as well when [edge]'s weight, beside the children already active at its parent on
     * this peer's view, would put a product a pick forms out of `Long`, or make the set too fine for
     * one full lease (#3353). The view is local:
     * a sibling another peer activated concurrently is not in it, which is why only the governed
     * path's log order makes this check the same on every peer.
     */
    public fun activate(edge: AttachmentId): Boolean =
        applyIfPresent { if (it.activationFitsTheBudget(edge)) it.activate(edge) else null }

    /** Stop new delegation across [edge] ([EntitlementLedger.close]); returns whether it applied. */
    public fun close(edge: AttachmentId): Boolean = applyIfPresent { it.close(edge) }

    /**
     * Retire a drained [edge] ([EntitlementLedger.retire]); returns whether it applied. A CLOSING
     * edge with nothing outstanding retires, and so does a PREPARED one that carries no history
     * (#3198), without a close first, so its child never has a second live inbound edge.
     *
     * **One proposer per edge, as for [prepare].** The check reads this peer's view only. If
     * another peer [activate]s the edge concurrently and delegates down it before this retire
     * reaches it, the lifecycle register's join is RETIRED with units outstanding on the edge: a
     * [LedgerConflict.ClosureViolation], and the units stranded off the live lineage. A
     * `close` here followed by this `retire` has the same race today, against a delegation
     * another peer made before the close reached it. Nothing on this ungoverned path serializes
     * the two, so one peer decides an edge's lifecycle. The governed path does serialize them,
     * and [GovernedHeddleNode.retire][GovernedHeddleNode.retire] stays CLOSING-only in log order.
     */
    public fun retire(edge: AttachmentId): Boolean = applyIfPresent { it.retire(edge) }

    /**
     * Re-home **this peer's own** share of what [child]'s retired inbound edges carried onto its live
     * inbound edge, so a reweight of an internal group does not leave [child]'s holdings negative
     * (#3649). Each peer calls it for itself, as it calls [schedule]. Once every peer that spent
     * through the old edge has, the ledger validates clean.
     *
     * **Why every peer can call it on its own: one writer per row.** Every counter slot of the
     * ledger is keyed by the replica that writes it, and on a static node that replica is its only
     * writer: there is no control plane to write the relocation families. The move reads only
     * `self`'s base slots on the retired edges and writes only `self`-keyed slots: it drains `self`'s
     * slots on the old edges and credits `self`'s relocation slots on the live one. Two peers' moves
     * touch disjoint slots and join without conflict, in any order and across a partition, and no
     * peer derives another's row from a gossip view of it. `HeddleNodeReconcileOwnPropertyTest`
     * pins that on three peers.
     *
     * **Read, publish, then mark, in one locked section.** Once the move is published, or found
     * already made, the retired edges are marked locally unwritable, the mark the governed barrier
     * uses. A reservation captured across one and completed afterwards then charges the live edge
     * instead of the drained one. No completion can run between the read and the mark, because both
     * hold the node lock. A refused move marks nothing.
     *
     * **A restart forgets the marks, and every reservation with them,** so nothing left after it can
     * charge a retired edge. What a restart can break is the read. A static node boots from its mint
     * and recovers its own earlier writes by anti-entropy, so a restarted peer that calls this before
     * they have come back reads stale finals and moves too little. The writes that arrive later sit
     * on the drained edge and the ledger stays in conflict. This is the cross-incarnation gap of the
     * relocation design, §6.5 residual 2, on the static path; `HeddleNodeReconcileOwnTest` pins what
     * it leaves.
     *
     * Every retired edge into [child] must hang off the live edge's parent, because a move conserves
     * only within one parent; otherwise nothing moves and the answer is
     * [ReconcileOwnOutcome.CrossParent]. Calling it again is harmless and answers
     * [ReconcileOwnOutcome.NothingToRepair].
     *
     * [GovernedHeddleNode] does not expose this: there every relocation goes through the control
     * log, with [GovernedHeddleNode.reconcile].
     *
     * @sample us.tractat.kuilt.heddle.sampleReconcileOwn
     */
    public fun reconcileOwn(child: GroupId): ReconcileOwnOutcome = lock.withLock {
        // Flush first: a buffered charge waiting for a live edge may still cross an edge of this
        // strand that is not yet marked, and the finals read below must include it.
        flushBufferedCharges()
        var decision: OwnRelocation? = null
        ledgerReplicator.mutateOrSkip { s -> ownRelocation(s, child).also { decision = it }.patch }
        val made = checkNotNull(decision) { "mutateOrSkip ran no transform" }
        // Under the lock still, so no completion runs between the read above and this mark.
        if (made.outcome is ReconcileOwnOutcome.Repaired || made.outcome == ReconcileOwnOutcome.NothingToRepair) {
            quiescedEdges += made.strand
        }
        made.outcome
    }

    /** What [ownRelocation] decided: the answer, the patch to publish if any, and the strand it read. */
    private class OwnRelocation(
        val outcome: ReconcileOwnOutcome,
        val patch: Patch<EntitlementLedger>? = null,
        val strand: List<AttachmentId> = emptyList(),
    )

    /** [reconcileOwn]'s decision on [s], a pure read: it marks nothing and writes nothing. */
    private fun ownRelocation(s: EntitlementLedger, child: GroupId): OwnRelocation {
        val retired = s.retiredInboundEdges(child).sorted()
        if (retired.isEmpty()) return OwnRelocation(ReconcileOwnOutcome.NoRetiredEdge)
        val liveEdges = s.liveInboundEdges(child)
        val live = when (liveEdges.size) {
            0 -> return OwnRelocation(ReconcileOwnOutcome.NoLiveEdge)
            1 -> liveEdges.single()
            else -> return OwnRelocation(ReconcileOwnOutcome.TwoLiveEdges(liveEdges))
        }
        // `liveInboundEdges` keeps only an edge whose record names the child, so the record is there.
        val liveParent = checkNotNull(s.record(live)) { "live edge $live has no record" }.parent
        // So does `retiredInboundEdges`. Any retired edge from another parent refuses the whole move,
        // as the governed reconcile does, so `NothingToRepair` never hides a strand left standing.
        val foreign = retired
            .associateWith { e -> checkNotNull(s.record(e)) { "retired edge $e has no record" }.parent }
            .filterValues { it != liveParent }
        if (foreign.isNotEmpty()) return OwnRelocation(ReconcileOwnOutcome.CrossParent(liveParent, foreign))
        val finals = retired.associateWith { edge -> mapOf(self to s.baseFinalsOn(edge, self)) }
        return when (val move = s.relocationPatch(live, finals)) {
            is Relocation.Moved -> {
                val moved = move.patch
                fun delta(family: CounterFamily): Long = moved.storedSlot(family, live, self) - s.storedSlot(family, live, self)
                val repaired = ReconcileOwnOutcome.Repaired(
                    onto = live,
                    from = retired,
                    credit = delta(CounterFamily.ISSUED_RELOC_IN),
                    spent = delta(CounterFamily.LEAF_RELOC_IN) + delta(CounterFamily.ROLLUP_RELOC_IN),
                )
                OwnRelocation(repaired, Patch(moved), retired)
            }
            Relocation.Nothing -> OwnRelocation(ReconcileOwnOutcome.NothingToRepair, strand = retired)
            is Relocation.Refused -> OwnRelocation(ReconcileOwnOutcome.Refused(move.reason))
        }
    }

    /**
     * The sink the H5 [HeddleControlPlane] uses to **publish an already-approved** control patch
     * into this node's replicated ledger, so data-plane consumers converge over the seam. The
     * accept/refuse *decision* is made upstream against the control plane's log-pure projection —
     * this only replicates a patch the log already ordered and admitted, so a rejected act never
     * reaches the Quilter. Applied under the node lock, keeping lock ordering uniform with
     * [schedule]/[applyIfPresent]. `internal` — only [heddleGoverned] wires it.
     */
    internal fun asControlSink(): ControlLedgerSink = ControlLedgerSink { patch ->
        lock.withLock {
            ledgerReplicator.mutate(patch)
            // An Activate published here may be exactly the live inbound generation a buffered
            // charge was waiting for (§6.2 step 2.1), so retry them while the lock is already held.
            flushBufferedCharges()
        }
    }

    /**
     * The seam the H5 [HeddleControlPlane] runs the **§6.2 step-2 barrier** on: mark [edge] locally
     * unwritable and read back this peer's own final base slots there ([ControlBarrierSink]).
     *
     * **Both halves happen under the one mutator [lock], and that is the load-bearing part.** The
     * relocation drains [edge] to zero headroom, so a charge that lands after the read but before the
     * mark would be invisible to the move and would leave a *permanently unclearable*
     * [LedgerConflict.PerEdgeSafety] on a retired edge — the adversarial review's finding 2. Holding
     * the lock across mark-then-read makes that interleaving not exist: a [complete] either finishes
     * first (and its charge is inside the finals this returns) or runs after (and re-homes off the
     * quiesced edge entirely). There is no third case.
     *
     * Idempotent — a replayed `Quiesce` re-marks and re-reads, which is precisely what a restarted
     * peer needs in order to re-ack (relocation design §6.5 residual 2).
     *
     * `internal` — only [heddleGoverned] wires it.
     */
    internal fun asBarrierSink(): ControlBarrierSink = ControlBarrierSink { edge -> quiesceLocally(edge) }

    /** [asBarrierSink]'s body: mark, then read, atomically with respect to every local mutator. */
    private fun quiesceLocally(edge: AttachmentId): SlotFinals = lock.withLock {
        quiescedEdges += edge
        // Any charge already buffered may now re-home differently; retry before declaring finals so
        // the declaration covers everything this peer has actually written.
        flushBufferedCharges()
        ledger.value.baseFinalsOn(edge, self)
    }

    /**
     * The seam the H5 [HeddleControlPlane] uses to report a **committed enrollment** into this
     * node's local liveness state ([remonitorOnEnrollment]) — the rejoin half of membership (#1652).
     * Nothing here is replicated and nothing feeds back into a control-plane gate. `internal` —
     * only [heddleGoverned] wires it.
     */
    internal fun asMembershipSink(): ControlMembershipSink =
        ControlMembershipSink { replica -> remonitorOnEnrollment(replica) }

    // ─────────────────────────────────────────────────────────────────────────────
    // Scheduling — one or more EEVDF allocation rounds at [parent], delegating this
    // peer's holdings down toward demanding children. Pure and bounded: each grant
    // reduces this peer's holdings at [parent], so the loop terminates. Answers a
    // ScheduleOutcome: what was delegated, or why nothing could be.
    // ─────────────────────────────────────────────────────────────────────────────

    /**
     * The parents whose last [schedule] answered [ScheduleOutcome.WeightBudget], so the warning
     * fires once per transition into that state rather than on every call. Under [lock].
     */
    private val overBudgetParents = HashSet<GroupId>()

    /** How many times [schedule] has warned of a parent entering the weight-budget state: a test's witness. */
    internal var weightBudgetWarningsForTest: Int = 0
        private set

    /**
     * Run allocation rounds at [parent] until nothing more can be delegated: build the
     * policy input from the active children, their [EdgeSummary]s, and the folded **live**
     * demand, then apply each [HeddlePolicy.pick] grant to the ledger before the next
     * round (design §7.3). A bad local decision only misplaces entitlement — it can never
     * create any, so partitioned peers may schedule divergently and still converge on heal.
     *
     * The rounds are [FairShareAllocator.schedule]'s; this node supplies the replicated ledger,
     * the live demand board, and this peer's **earmark at [parent]**. Units reserved at [parent]
     * (as a leaf) via [reserve] must not be delegated down [parent]'s children, or a later
     * [complete] — which charges the captured path *ungated*, relying on the earmark to have kept
     * the units — would overspend and drive holdings negative (the "one unforgivable failure",
     * design §10.1/§10.7). This is the only holdings-reducing path the node exposes (there is no
     * public `delegate`/`transfer`), so that subtraction closes the leak entirely. The earmark is
     * read once, under [lock], which [reserve] and [complete] also hold, so it cannot move during
     * the rounds.
     *
     * **Nothing rebases a busy parent** (#3472). Each child's position is stored wide and only ever
     * counts up from the edge's start, and a pick orders it wide. The position ceiling is where the
     * ledger's virtual-time reads stop being exact, and only those: a long-running parent passes
     * it, and its picks are unaffected. [boundMetrics] reports the peak effective position as a
     * fraction of its ceiling. A weight set so fine that one full lease could carry a child past
     * its ceiling is refused before it is active ([prepare], [activate]), and no grant is larger
     * than [LocalHeddle.MAX_RESERVATION], the lease that limit is sized for (#3353).
     *
     * A long-idle child that comes back demanding to a node that never saw it idle, after a restart,
     * is clamped as a waker, the restart rule (design §7.2): to the front, past it by what its edge
     * still has outstanding, so the grants it holds unspent stay counted as its service (#3721). No
     * position refuses a pick: a pick orders the full 128-bit position, however many schedulers
     * granted it at once. A refused call writes nothing and leaves the wake clamps as they were, and
     * a call with nothing to grant writes nothing either ([FairShareAllocator.schedule]).
     *
     * @return [ScheduleOutcome.Delegated] with the count of grants applied this call,
     *   [ScheduleOutcome.NothingToDelegate] when none was,
     *   [ScheduleOutcome.WeightBudget] when [parent]'s children cannot be ordered, or
     *   [ScheduleOutcome.LifetimeExhausted] when the first grant would carry its edge's effective
     *   issuance past the lifetime watermark on this peer's view (#3475): nothing is published, and
     *   a refusal met after grants answers `Delegated` and keeps them, so the next call answers it.
     *   Never [GateClosed]: a static node has no write gate. `complete` charges at most what was
     *   reserved, so only a grant moves the lifetime counters, and this node checks each grant on
     *   its own view. Partitioned peers that grant one edge before their writes merge can carry
     *   the merged issuance past the watermark: their unmerged grants are absorbed while those on
     *   one edge total at most [LocalHeddle.LIFETIME_HEADROOM], and past `Long` the merged sum
     *   throws when read, never wraps. A grant here is bounded by the quantum and the holdings it
     *   is drawn from, not by [LocalHeddle.MAX_RESERVATION], so the headroom is a total, not a
     *   count of grants.
     *
     * A parent that starts answering [ScheduleOutcome.WeightBudget] is also logged, once, at
     * `warn`, naming its active edges and their weights, so a caller that discards the outcome
     * still sees it. It logs again only after some call there answers anything else.
     */
    public fun schedule(parent: GroupId): ScheduleOutcome = lock.withLock {
        val outcome = allocator.schedule(parent, ledgerCell, earmarked = earmarks[parent] ?: 0L, demand = ::liveDemand)
            .toScheduleOutcome()
        if (outcome !is ScheduleOutcome.WeightBudget) {
            overBudgetParents.remove(parent)
        } else if (overBudgetParents.add(parent)) {
            weightBudgetWarningsForTest++
            val s = ledger.value
            val edges = s.activeChildren(parent).joinToString { c -> "${c.attachment.value} (${s.record(c.attachment)?.weight})" }
            logger.warn {
                "heddle: no pick at ${parent.value} can be computed, its active children's weights put a " +
                    "pick's sums out of Long or are too fine for one full lease; nothing is delegated there " +
                    "until one closes. Active: $edges"
            }
        }
        outcome
    }

    /**
     * [parent]'s **current virtual time** `V` on this peer (design §7.2; issue #1688) — a
     * **diagnostic** read of this view's front. `null` when [parent] has no active children in
     * *this peer's view* and there is therefore no front to take, and `null` too when their
     * weights fail the weight budget, where [schedule] answers
     * [ScheduleOutcome.WeightBudget].
     *
     * **Nothing has to be done with this value any more, and that is the point** (issue #1752).
     * It used to be the number a caller rounded into a newborn's record, which made a local
     * reading of a possibly-partial view into every peer's permanent fact — a `null` was then
     * genuinely dangerous, because "no children" and "this peer has not merged the children yet"
     * wear one face and only the first licenses seating at the origin (#1713). Seating is now
     * [schedule]'s seat bump into the replicated [Gauge], written by every peer that grants while it
     * still sees an edge unseated and resolved by `max`, so a low reading is absorbed rather than
     * frozen and there is nothing here to get irrecoverably wrong.
     *
     * `V` still depends on demand that ages out by *local* receive time and on non-replicated wake
     * clamps, so two peers legitimately read different values at the same instant. Treat it as
     * telemetry, not as a value to carry.
     *
     * @see prepare for the divergence hazard of two peers preparing one id on the ungoverned path.
     */
    @Deprecated("A Rational read sticks at the ceiling once nothing rebases (design §7.1); read parentVirtualTimeWide(parent), a VirtualTime, instead.", ReplaceWith("parentVirtualTimeWide(parent)"))
    public fun parentVirtualTime(parent: GroupId): Rational? =
        lock.withLock { @Suppress("DEPRECATION") allocator.virtualTime(ledger.value, parent, demand = ::liveDemand) }

    /** [parentVirtualTime] as a [VirtualTime], exact and never held (design §7.1). */
    public fun parentVirtualTimeWide(parent: GroupId): VirtualTime? =
        lock.withLock { allocator.virtualTimeWide(ledger.value, parent, demand = ::liveDemand) }

    /**
     * The current §8.2 bound metrics at [parent], from the merged ledger, the roster (live
     * peers plus currently-[unreachable] ones, since a partitioned peer is exactly the
     * divergence source the bound must count), and the set of children with live demand.
     */
    public fun boundMetrics(parent: GroupId): BoundMetrics {
        val s = ledger.value
        var peak = 0.0
        val demanding = lock.withLock {
            val live = demandTracker.live()
            // Under the lock: the peak reads the allocator's wake clamps, which only the lock guards.
            peak = allocator.peakPositionFraction(s, parent)
            s.activeChildren(parent)
                .mapNotNullTo(HashSet()) { c -> c.attachment.takeIf { foldDemand(live, it).targetOutstanding > 0L } }
        }
        return BoundMetrics.at(s, parent, roster(), demanding, config, peakPositionFraction = peak)
    }

    /**
     * This node's scheduler-local wake memory, a copy: a test's witness that two peers saw different
     * idle-and-return sightings while their ledgers converged (#3376).
     */
    internal val allocatorMemoryForTest: AllocatorMemory get() = lock.withLock { allocator.memory }

    // ─────────────────────────────────────────────────────────────────────────────
    // Reservations — leaf earmark → completion, with local single-writer idempotence.
    // ─────────────────────────────────────────────────────────────────────────────

    /**
     * Earmark up to [maximumCost] service units against this peer's holdings at leaf
     * [leaf], returning [ReserveOutcome.Reserved] with a [ReservationId] to complete against,
     * or [ReserveOutcome.NoHoldings] if the peer's *available* holdings (holdings minus
     * outstanding earmarks) at [leaf] cannot cover it — or [leaf] is not a reservable leaf: it has an
     * ACTIVE child edge ([EntitlementLedger.isLeaf]), or its lineage is quarantined.
     * A static node has no write gate, so it never answers [GateClosed]. The earmark is **local state, not replicated** (design §4.4): the reserved
     * units simply stay `outstanding` on the leaf edge until spent, which the accounting
     * already charges. A crashed peer strands its earmarks (design §8.1).
     *
     * **It never jumps a queue.** While an [awaitReserve] waits at [leaf], this answers
     * [ReserveOutcome.NoHoldings] whatever is available, so a stream of small reserves cannot starve
     * the larger request at the head of the line: a reserve is a waiter that will not wait.
     */
    override fun reserve(leaf: GroupId, maximumCost: Long): ReserveOutcome {
        require(maximumCost > 0L) { "maximumCost must be positive, was $maximumCost" }
        return lock.withLock {
            val head = waiters[leaf]?.firstOrNull()
            if (head != null) return@withLock head.heldAt?.let(::atCeiling) ?: ReserveOutcome.NoHoldings
            when (val attempt = attempt(leaf, maximumCost, waiter = null)) {
                is Attempt.Taken -> ReserveOutcome.Reserved(attempt.id)
                is Attempt.AtCeiling -> atCeiling(attempt.group)
                Attempt.Short, is Attempt.Refused -> ReserveOutcome.NoHoldings
            }
        }
    }

    /**
     * Take an earmark of [maximumCost] at [leaf] on the current ledger, or say why not: the group
     * cannot be reserved against at all, a ceiling across peers on its path holds it back, or its
     * available holdings fall short, checked in that order. The one place a reservation is made:
     * [reserve] calls it when nobody waits at [leaf], with no [waiter], and an [awaitReserve] caller
     * calls it on its own coroutine when it is the head of [leaf]'s queue. Always under [lock], so
     * the use it counts for each ceiling ([ceilingHolding]) is the reservation table's as it stands
     * when the reservation is made.
     */
    private fun attempt(leaf: GroupId, maximumCost: Long, waiter: Waiter?): Attempt {
        val s = ledger.value
        // Reject a group with an ACTIVE child up front: its holdings are the allocator's to
        // hand down (`schedule`), and work reserved there would bypass the split. This is the
        // predicate `spend` gates on, and it is false exactly when `activeChildren` (the
        // allocator's descent) is non-empty, so the two cannot disagree (#3191). Then
        // capture the entitlement path NOW, while the topology is valid (design §4.4):
        // the completion charges these exact captured edges, never a later recompute.
        if (!s.isLeaf(leaf)) return Attempt.Refused(AwaitReserveOutcome.Reason.HasActiveChildren)
        // quarantined lineage → refuse
        val captured = s.lineageOf(leaf) ?: return Attempt.Refused(AwaitReserveOutcome.Reason.NoLiveLineage)
        // no inbound edge to charge: the root, or a group this peer has not heard of
        if (captured.isEmpty()) return Attempt.Refused(AwaitReserveOutcome.Reason.NoInboundEdge)
        val groups = groupsOnPath(s, leaf, captured)
        ceilingHolding(groups, waiter)?.let { return Attempt.AtCeiling(it) }
        val available = s.holdings(leaf, self) - (earmarks[leaf] ?: 0L)
        if (available < maximumCost) return Attempt.Short
        val id = ReservationId("$self#${reservationSeq++}")
        reservations[id] = Reservation(leaf, maximumCost, captured, groups.toSet())
        earmarks[leaf] = (earmarks[leaf] ?: 0L) + maximumCost
        return Attempt.Taken(id)
    }

    /** What [attempt] found. */
    private sealed interface Attempt {
        class Taken(val id: ReservationId) : Attempt
        class AtCeiling(val group: GroupId) : Attempt
        object Short : Attempt
        class Refused(val reason: AwaitReserveOutcome.Reason) : Attempt
    }

    /** Every group a reservation at [leaf] along [captured] lies beneath, root first, [leaf] last. */
    private fun groupsOnPath(s: EntitlementLedger, leaf: GroupId, captured: List<AttachmentId>): List<GroupId> =
        captured.map { edge -> checkNotNull(s.record(edge)) { "lineage edge $edge of $leaf has no record" }.parent } + leaf

    /**
     * The capped group nearest the root among [groups] that holds a reservation back, or `null` when
     * none does (design §11.2). A ceiling holds it back when this peer has no free permit there: its
     * open reservations beneath the group, counted from the reservation table, already use every
     * permit it holds. It holds it back too while another waiter that arrived before [waiter] waits
     * on that group, so a freed permit goes to the oldest waiter beneath it; with no [waiter], a
     * plain [reserve], every such waiter is ahead. Under [lock].
     */
    private fun ceilingHolding(groups: List<GroupId>, waiter: Waiter?): GroupId? {
        val pools = permitQuilter.state.value.pools
        if (pools.isEmpty()) return null
        return groups.firstOrNull { group ->
            val pool = pools[group] ?: return@firstOrNull false
            val inUse = reservations.values.count { group in it.groups }.toLong()
            val queuedAhead = heads().any { head ->
                head !== waiter && head.heldAt == group && (waiter == null || head.arrival < waiter.arrival)
            }
            queuedAhead || !pool.hasFree(self, inUse)
        }
    }

    /**
     * [ReserveOutcome.AtCeiling] at [group] as this peer sees it now. The allowance is read only once
     * it is known to be positive, so it is never printed below zero, and then it is at most this
     * peer's reservations in use, so it fits a `Long`. Under [lock].
     */
    private fun atCeiling(group: GroupId): ReserveOutcome.AtCeiling {
        val pool = permitQuilter.state.value.pools[group] ?: PermitPool.EMPTY
        val held = if (pool.hasFree(self, inUse = 0L)) pool.allowance(self) else 0L
        return ReserveOutcome.AtCeiling(group, limit = pool.inForce.coerceAtLeast(0L), held = held)
    }

    /** The head of every leaf's queue: the only waiters that try, and so the only ones a ceiling holds. Under [lock]. */
    private fun heads(): List<Waiter> = waiters.values.mapNotNull { it.firstOrNull() }

    /**
     * Wait for holdings at [leaf], earmark [maximumCost] there, run [block] with the reservation's
     * id, and settle it once [block] ends. Answers [ReservationResult.Ran] with what [block] returned,
     * or, without running it, what [awaitReserve] answers instead of a reservation. **Prefer it to
     * [awaitReserve]:** the node holds the id for the block's whole life, so no cancel and no timeout
     * anywhere around the call can drop a reservation it made.
     *
     * [block] completes the reservation with what the work cost ([complete]), or cancels it
     * ([cancel]) when the work never ran. One still open when [block] ends, by returning, throwing or
     * being cancelled, is completed here at the whole [maximumCost], and the throwable or the
     * cancellation goes on to the caller: a block cannot run work and then dodge its charge by
     * failing, as `FairSharePool.withSlot` in `:kuilt-heddle-coroutines` charges a block that fails. Settling twice is a no-op, so one that [block] settled, at any cost or by a
     * cancel, is charged only what [block] said. That last charge never suspends, so it runs from a
     * cancelled caller too. It can throw: on a node whose seam has torn the replicator refuses the
     * charge with [IllegalStateException], which then replaces the block's own throwable.
     *
     * It is the timed form with no bound, and never answers [TimedReserveOutcome.TimedOut].
     *
     * @throws IllegalArgumentException when [maximumCost] is not positive, before anything waits.
     * @sample us.tractat.kuilt.heddle.sampleWithReservation
     */
    public suspend fun <T> withReservation(leaf: GroupId, maximumCost: Long, block: suspend (ReservationId) -> T): ReservationResult<T> =
        when (val result = withReservation(leaf, maximumCost, Duration.INFINITE, block)) {
            is ReservationResult -> result
            TimedReserveOutcome.TimedOut -> error("an unbounded withReservation timed out")
        }

    /**
     * [withReservation] that waits at most [timeout] for the reservation: [TimedReserveOutcome.TimedOut]
     * when it passes with nothing taken, and [block] never runs. The timeout bounds the wait only, as
     * the timed [awaitReserve]'s does; [block] runs for as long as it takes.
     *
     * @throws IllegalArgumentException when [maximumCost] is not positive, before anything waits.
     * @sample us.tractat.kuilt.heddle.sampleWithReservationFor
     */
    public suspend fun <T> withReservation(
        leaf: GroupId,
        maximumCost: Long,
        timeout: Duration,
        block: suspend (ReservationId) -> T,
    ): TimedReservationResult<T> {
        // No suspension between the wait returning and the `try`, so a cancel cannot land between them.
        val id = when (val outcome = awaitReserve(leaf, maximumCost, timeout)) {
            is ReserveOutcome.Reserved -> outcome.id
            TimedReserveOutcome.TimedOut -> return TimedReserveOutcome.TimedOut
            is AwaitReserveOutcome.Unreservable -> return outcome
            AwaitReserveOutcome.NodeClosed -> return AwaitReserveOutcome.NodeClosed
        }
        return settling(id, maximumCost, block)
    }

    /** Run [block] with reservation [id] and settle it at [maximumCost] if [block] did not: both nodes' [withReservation]. */
    internal suspend fun <T> settling(id: ReservationId, maximumCost: Long, block: suspend (ReservationId) -> T): ReservationResult.Ran<T> {
        // No catch and no NonCancellable: complete never suspends, so it runs even once cancelled.
        try {
            return ReservationResult.Ran(block(id))
        } finally {
            complete(id, maximumCost)
        }
    }

    /**
     * Suspend until this peer can earmark [maximumCost] at leaf [leaf], and answer
     * [ReserveOutcome.Reserved] with the id to [complete] or [cancel], as [reserve] does. Where
     * [reserve] answers `NoHoldings` and leaves the caller to poll, this waits. It is the timed
     * form with no bound, so everything said there holds here, and it never answers
     * [TimedReserveOutcome.TimedOut].
     *
     * The caller owns the id it is handed, and a cancel can drop it on the way back to the caller
     * (see the timed form). [withReservation] owns it instead, and is the safe default.
     *
     * @throws IllegalArgumentException when [maximumCost] is not positive, before anything waits.
     * @sample us.tractat.kuilt.heddle.sampleAwaitReserve
     */
    public suspend fun awaitReserve(leaf: GroupId, maximumCost: Long): AwaitReserveOutcome =
        when (val outcome = awaitReserve(leaf, maximumCost, Duration.INFINITE)) {
            is AwaitReserveOutcome -> outcome
            TimedReserveOutcome.TimedOut -> error("an unbounded awaitReserve timed out")
        }

    /**
     * Wait at most [timeout] until this peer can earmark [maximumCost] at leaf [leaf], and answer
     * [ReserveOutcome.Reserved] with the id to [complete] or [cancel], or
     * [TimedReserveOutcome.TimedOut] once [timeout] has passed with nothing taken. A [timeout] of
     * zero or less never waits: it tries once when nobody waits at [leaf], and answers `TimedOut`
     * untried when someone does, since trying would jump their queue.
     *
     * **It waits, then reserves.** The caller queues, suspends until something may have freed
     * holdings, and then makes the reservation itself, on its own coroutine, the same way [reserve]
     * does; if the holdings still fall short it waits again. Nothing reserves on a waiter's behalf,
     * so a reservation can only ever be handed to the caller that made it, and the timeout bounds
     * only the waiting: it is never in force while the reservation is made.
     *
     * **What wakes it.** The [ledger] changing: this peer's own [schedule] delegating down to
     * [leaf], or a merge bringing in a delegation this peer had not seen, as when a restarted peer's
     * earlier writes come back by anti-entropy. Another peer's [schedule] never raises this peer's
     * holdings, since each peer delegates only its own. And a local [complete] or [cancel] releasing
     * an earmark at [leaf], which the ledger never shows.
     *
     * **First come, first served at one leaf.** The waiters at [leaf] form one queue, and only its
     * head tries to reserve: while the head's request cannot be covered, nobody behind it is, however
     * small, and [reserve] answers `NoHoldings` there too. A waiter leaves the queue only when its call
     * ends, so the head keeps its turn from the moment it is woken until it has tried; a head that
     * leaves, by reserving, timing out, failing or being cancelled, wakes the waiter behind it.
     * Waiters at different leaves do not wait on one another.
     *
     * **When it does not wait.** It answers [AwaitReserveOutcome.Unreservable] when [leaf] cannot be
     * reserved against as this peer sees the tree: it has an active child, no live lineage
     * (quarantined, or its edge not active yet), or no inbound edge at all (the root, or a group
     * this peer has not heard of yet). A queued waiter is answered the same once it is the head and
     * the tree has changed under it. It answers [AwaitReserveOutcome.NodeClosed] once the node's
     * scope is cancelled or the seam under it tears. A request larger than this leaf will ever hold
     * is not refused: it waits, and holds up the queue behind it, so size requests to what the tree
     * hands down.
     *
     * **A reservation can be dropped after this returns.** The call itself drops nothing: a cancelled
     * waiter leaves the queue before it has reserved anything, and a reservation is returned with no
     * suspension after it is made. But the caller's code between this return and the line that keeps
     * the id may suspend, and a cancel landing there drops the id, which then stays earmarked for
     * good. Every scope boundary that resumes the caller is such a point: `withContext` onto another
     * dispatcher, `async { … }.await()`, and `withTimeoutOrNull` or `withTimeout` around the call,
     * whose own timeout can also fire there. A `try`/`finally` in the caller that cancels the id it
     * got does not help, since the id never reached it. [withReservation] has none of these points,
     * so use it unless the id must outlive a block; otherwise keep the id from inside the boundary,
     * as `sampleAwaitReserveWithin` does.
     *
     * **No reservation is made on a writer's stack.** The wakes are sent once the write that caused
     * them has let go of the node's lock and the replicator's, and a woken waiter yields before it
     * reserves, so on a dispatcher that dispatches, or an immediate one such as
     * `Dispatchers.Main.immediate`, it never runs inside another call. `Dispatchers.Unconfined` and
     * `UnconfinedTestDispatcher` are not supported: a `yield` there stays on the writer's stack. A
     * waiter that finds itself trying inside one of this node's writes, or inside a merge from
     * another peer that the replicator is applying on this thread, throws [IllegalStateException]
     * instead of reserving. On an immediate dispatcher the merge is off-stack by design, since the
     * ledger wake and the waiter each yield first; `HeddleNodeAwaitReserveMergeWakeTest` pins that,
     * and that on `UnconfinedTestDispatcher` the merge's waiter throws. One inline resume is not
     * detected: one after a write has let go of the node's lock, where nothing is held. The timer
     * runs on the node's scope, so [timeout] is measured by that scope's dispatcher, and it is
     * cancelled when the call ends.
     *
     * No cross-peer limit: two peers' waiters at one leaf each wait on their own holdings, and a
     * concurrency ceiling across peers is not something this node keeps.
     *
     * @throws IllegalArgumentException when [maximumCost] is not positive, before anything waits.
     * @throws IllegalStateException when the caller's dispatcher resumed it inside one of this node's
     *   writes or a merge into its ledger, as `Dispatchers.Unconfined` can.
     * @sample us.tractat.kuilt.heddle.sampleAwaitReserveFor
     * @sample us.tractat.kuilt.heddle.sampleAwaitReserveWithin
     */
    public suspend fun awaitReserve(leaf: GroupId, maximumCost: Long, timeout: Duration): TimedReserveOutcome =
        when (val outcome = awaitReserve(leaf, maximumCost, timeout) { GateReading.Open }) {
            is TimedReserveOutcome -> outcome
            is GateClosed -> error("a static HeddleNode has no write gate, yet awaitReserve answered $outcome")
        }

    /**
     * The one wait behind both nodes' [awaitReserve]: the static node's with a [gate] that is always
     * open, a governed node's with its write gate. [gate] is read under [lock] on every try, after the
     * node-closed check: [GateReading.NotYet] waits as a short leaf does, and [GateReading.Shut]
     * answers any woken waiter, head or not, so with [gateMoved] it drains the whole queue.
     */
    internal suspend fun awaitReserve(
        leaf: GroupId,
        maximumCost: Long,
        timeout: Duration,
        gate: () -> GateReading,
    ): GovernedTimedReserveOutcome {
        require(maximumCost > 0L) { "maximumCost must be positive, was $maximumCost" }
        val waiter = Waiter(leaf, maximumCost)
        when (val arrival = lock.withLock { arrive(waiter, gate(), expired = !timeout.isPositive()) }) {
            is Turn.Over -> return arrival.outcome
            Turn.Wait -> Unit
        }
        val timer = if (timeout.isInfinite()) null else expireAfter(waiter, timeout)
        try {
            while (true) {
                waiter.receive()
                // Off the waker's stack before reserving. A wake sent from a write's caller resumes
                // this inline on an immediate dispatcher; `yield` dispatches there, so the reservation,
                // and whatever the caller does with it, runs after that write has returned.
                yield()
                when (val turn = takeTurn(waiter, gate)) {
                    is Turn.Over -> {
                        if (turn.outcome is ReserveOutcome.Reserved) afterReservedForTest?.invoke()
                        return turn.outcome
                    }
                    Turn.Wait -> Unit
                }
            }
        } finally {
            // Every way out leaves the queue here, so the head's turn passes to the next waiter
            // whether this call reserved, timed out, threw or was cancelled.
            timer?.cancel()
            val left = lock.withLock { leave(waiter) }
            if (left.wasHead) reservableMayHaveChanged(waiter.leaf)
            left.heldAt?.let { wakeHeldAt(setOf(it)) }
        }
    }

    /**
     * Called in [awaitReserve] after a waiter's try has reserved and before the call returns: a test
     * opens the window between the two there, with no lock held.
     */
    internal var afterReservedForTest: (() -> Unit)? = null

    /** How many callers wait in [awaitReserve] on this node: a test's witness. */
    internal val waitersForTest: Int get() = lock.withLock { waiters.values.sumOf { it.size } }

    /**
     * Whether nothing will serve a wait any more: the node's scope is cancelled, or the seam the ledger
     * rides has torn, after which the replicator closes itself and no write reaches the ledger. Each
     * signal wakes every waiter once it holds ([wakeEveryWaiter]), and is true before that wake, so a
     * waiter queued before it is woken and one arriving after it is answered. Under [lock].
     */
    private fun nodeClosed(): Boolean = scopeJob?.isActive == false || ledgerSeam.state.value is SeamState.Torn

    /**
     * A new caller: answered at once when the node is closed, when nobody waits at its leaf and the
     * leaf can answer now, or when its timeout has already passed; queued otherwise. Under [lock].
     */
    private fun arrive(waiter: Waiter, gate: GateReading, expired: Boolean): Turn {
        if (nodeClosed()) return Turn.Over(AwaitReserveOutcome.NodeClosed)
        if (gate is GateReading.Shut) return Turn.Over(gate.answer)
        waiter.arrival = arrivals++
        var heldAt: GroupId? = null
        if (gate == GateReading.Open && waiter.leaf !in waiters) {
            when (val attempt = attempt(waiter.leaf, waiter.maximumCost, waiter)) {
                is Attempt.Taken -> return Turn.Over(ReserveOutcome.Reserved(attempt.id))
                is Attempt.Refused -> return Turn.Over(AwaitReserveOutcome.Unreservable(waiter.leaf, attempt.reason))
                is Attempt.AtCeiling -> heldAt = attempt.group
                Attempt.Short -> Unit
            }
        }
        if (expired) return Turn.Over(TimedReserveOutcome.TimedOut)
        waiters.getOrPut(waiter.leaf) { ArrayDeque() }.addLast(waiter)
        waiter.heldAt = heldAt
        return Turn.Wait
    }

    /**
     * A woken waiter's try ([take]), refused when it runs inside a write to the ledger: one of the
     * node's own, or a merge from a peer that the replicator applies on its own collector
     * ([LedgerReplicator.isWritingOnThisThread]). Only the writing thread can see that, and only when
     * its dispatcher resumed this waiter on the writer's stack and its `yield` stayed there.
     *
     * **Asked before [lock], never under it.** The answer is read under the replicator's lock, which
     * another thread holds through a full-state encode or the decode and merge of a frame. Asked
     * under [lock], the waiter would hold the node's lock through that wait, and every node call
     * would queue behind it. Asked first, nothing is held while it waits. It is the same answer at
     * both points: it depends only on this thread's stack, and between the two this thread only
     * takes [lock], which enters no write. Every wake is sent with no lock held, so the only stack
     * that reaches here holding [lock] is an inline one under a write, whose replicator lock this
     * thread already holds and the check refuses.
     */
    private fun takeTurn(waiter: Waiter, gate: () -> GateReading): Turn {
        check(!ledgerReplicator.isWritingOnThisThread() && !permitQuilter.isLockHeldByThisThread()) {
            "awaitReserve resumed inside a write to this HeddleNode's ledger (one of its own, or a merge " +
                "from a peer), on the writer's own stack: its dispatcher does not dispatch a yield. " +
                "Dispatchers.Unconfined and UnconfinedTestDispatcher are not supported; use one that " +
                "dispatches, or an immediate one such as Dispatchers.Main.immediate"
        }
        var released: GroupId? = null
        val turn = lock.withLock {
            val before = waiter.heldAt
            take(waiter, gate()).also { if (before != null && before != waiter.heldAt) released = before }
        }
        // A waiter no longer held at a ceiling may have been the one ahead of the others held there.
        released?.let { wakeHeldAt(setOf(it)) }
        return turn
    }

    /**
     * A woken waiter's try: at the head of its queue it reserves, as [reserve] would; behind the head
     * it only notices that it has timed out. It does not leave the queue, which its call's `finally`
     * does. Under [lock], reached only through [takeTurn].
     */
    private fun take(waiter: Waiter, gate: GateReading): Turn {
        if (nodeClosed()) return Turn.Over(AwaitReserveOutcome.NodeClosed)
        if (gate is GateReading.Shut) return Turn.Over(gate.answer)
        if (gate == GateReading.Open && waiters[waiter.leaf]?.firstOrNull() === waiter) {
            when (val attempt = attempt(waiter.leaf, waiter.maximumCost, waiter)) {
                is Attempt.Taken -> return Turn.Over(ReserveOutcome.Reserved(attempt.id))
                is Attempt.Refused -> return Turn.Over(AwaitReserveOutcome.Unreservable(waiter.leaf, attempt.reason))
                is Attempt.AtCeiling -> waiter.heldAt = attempt.group
                Attempt.Short -> waiter.heldAt = null
            }
        }
        return if (waiter.expired) Turn.Over(TimedReserveOutcome.TimedOut) else Turn.Wait
    }

    /**
     * [waiter] leaves its queue, answering whether it was the head, so the turn has passed on, and the
     * ceiling it was held at, whose other waiters may now be first in line. Under [lock].
     */
    private fun leave(waiter: Waiter): Left {
        val heldAt = waiter.heldAt
        waiter.heldAt = null
        val queue = waiters[waiter.leaf] ?: return Left(wasHead = false, heldAt = null)
        val wasHead = queue.firstOrNull() === waiter
        queue.remove(waiter)
        if (queue.isEmpty()) waiters.remove(waiter.leaf)
        return Left(wasHead, heldAt)
    }

    /** What [leave] found. */
    private class Left(val wasHead: Boolean, val heldAt: GroupId?)

    /**
     * A permit may have freed at a capped group in [groups]: wake every head held at one of them, at
     * whatever leaf beneath it, to try again. Each tries in its own turn, and [ceilingHolding] gives the
     * permit to the one that arrived first; the rest wait again. With no lock held.
     */
    private fun wakeHeldAt(groups: Set<GroupId>) {
        if (groups.isEmpty()) return
        lock.withLock { heads().filter { it.heldAt in groups } }.forEach { it.wake() }
    }

    /**
     * Something changed that might let a reservation at [leaf] succeed now: wake the head of its queue
     * to try again. **The one place a retry is raised.** Its callers today are a ledger change (for
     * every leaf with a waiter), a local [complete] or [cancel] at [leaf], and a head leaving its
     * queue, which hands the next waiter its turn. It carries no reason, because the woken head only
     * retries [attempt] and waits again if that still falls short; so a further limit enforced inside
     * [attempt], such as a ceiling across peers, plugs in by calling this when its own condition eases,
     * with no change to the queue or the timeout. Called with no lock held, so the wake never runs
     * inside a write.
     */
    private fun reservableMayHaveChanged(leaf: GroupId) {
        lock.withLock { waiters[leaf]?.firstOrNull() }?.wake()
    }

    /**
     * A governed node's write gate moved: raise [reservableMayHaveChanged] at every leaf with a waiter.
     * A head answered by a shut gate leaves and wakes the next, so the whole queue is answered. With no
     * lock held.
     */
    internal fun gateMoved() {
        lock.withLock { waiters.keys.toList() }.forEach(::reservableMayHaveChanged)
    }

    /** Mark [waiter] timed out after [timeout] on the node's scope, and wake it to notice. */
    private fun expireAfter(waiter: Waiter, timeout: Duration): Job =
        scopeRef.launch(CoroutineName("heddle.awaitReserve.timeout")) {
            delay(timeout)
            lock.withLock { waiter.expired = true }
            waiter.wake()
        }

    /** The node has closed ([nodeClosed]): wake every waiter, each of which then answers `NodeClosed`. With no lock held. */
    private fun wakeEveryWaiter() {
        lock.withLock { waiters.values.flatten() }.forEach { it.wake() }
    }

    /**
     * One caller in [awaitReserve]. Compared by identity, so a waiter that leaves removes only itself.
     * [wake] is conflated, so a wake sent while the waiter is busy trying is kept for its next wait
     * rather than lost.
     */
    private class Waiter(val leaf: GroupId, val maximumCost: Long) {
        private val wakes = Channel<Unit>(Channel.CONFLATED)

        /** Whether the waiter's timeout has passed. Under [lock]. */
        var expired = false

        /** The node's count of arrivals when this waiter arrived: the order a freed permit is offered in. Under [lock]. */
        var arrival = 0L

        /**
         * The capped group that held this waiter back at its last try, or `null` when nothing did: only a
         * head tries, so only a head is ever held. Under [lock].
         */
        var heldAt: GroupId? = null

        /** Wake the waiter to look again. Never suspends; sent only with no lock held. */
        fun wake() {
            wakes.trySend(Unit)
        }

        suspend fun receive() = wakes.receive()
    }

    /** How a turn in [awaitReserve] ended: with an answer, or with more waiting. */
    private sealed interface Turn {
        class Over(val outcome: GovernedTimedReserveOutcome) : Turn
        object Wait : Turn
    }

    /**
     * Complete reservation [id], charging [actualCost] service (`0 ≤ actualCost ≤` the
     * reserved maximum) against the **path captured at [reserve]** and releasing the
     * earmark. **Idempotent by local single-writer discipline** (design §4.4): the first
     * call charges once and removes the reservation; any later call for the same [id] finds
     * nothing and is a no-op, so delivering a completion N times raises history exactly
     * once. An unknown [id] is silently ignored.
     *
     * Ordering is deliberate (design §4.4 — a validation failure must not corrupt state):
     * the [actualCost] bound is checked **before** the reservation is removed or the earmark
     * decremented, and the earmark/reservation are cleared only **after** the charge lands.
     * The charge uses the captured path, so it succeeds even if the leaf was concurrently
     * reparented, quarantined, or gained a child; a swallowed positive charge would silently
     * lose service, so a null result **fails loud** rather than being dropped.
     *
     * **The one exception to "charge the captured path": a quiesced edge** (issue #1693;
     * `heddle-design.md` §10 invariant 4 as weakened by §4.4). If the captured path names an edge
     * this peer has quiesced — by applying a `Quiesce`, or by draining its own rows there with
     * [reconcileOwn] — the charge re-homes to that edge's child's **live** inbound generation. That is not a rewrite of history — a quiesced edge is drained by
     * construction, so re-homing the completion is the same conserving move the recovery performs,
     * taken at charge time. Charging the dead edge instead is exactly the straggler that would leave
     * a permanently unclearable per-edge-safety violation on it. If no live inbound exists yet, the
     * charge is **buffered** and flushed when one activates ([bufferedCharges]).
     *
     * @throws IllegalArgumentException if [actualCost] is out of range (state untouched).
     */
    override fun complete(id: ReservationId, actualCost: Long) {
        var released: GroupId? = null
        var freedPermits: Set<GroupId> = emptySet()
        try {
            lock.withLock {
                val reservation = reservations[id] ?: return
                require(actualCost in 0L..reservation.maximumCost) {
                    "actualCost $actualCost must be in 0..${reservation.maximumCost}"
                }
                if (actualCost > 0L) charge(reservation.capturedPath, actualCost)
                reservations.remove(id)
                earmarks[reservation.leaf] = (earmarks[reservation.leaf] ?: 0L) - reservation.maximumCost
                released = reservation.leaf
                freedPermits = reservation.groups
                flushBufferedCharges()
            }
        } finally {
            // The released earmark is the one change the ledger never shows (#3559), raised once the
            // lock is let go, so a waiter never runs inside this call; and raised even when a buffered
            // charge's retry throws after the release, or the waiter would sleep on a freed earmark.
            released?.let(::reservableMayHaveChanged)
            // So is the permit it held at each capped group above it, which any leaf beneath that
            // group may be waiting for, not only this one (design §11.2).
            wakeHeldAt(freedPermits)
        }
    }

    /**
     * Charge [amount] against [capturedPath], re-homed off any quiesced edge — or buffered when the
     * re-home has nowhere to land yet. Always called under [lock].
     */
    private fun charge(capturedPath: List<AttachmentId>, amount: Long) {
        val path = rehomedPath(ledger.value, capturedPath)
        if (path == null) {
            bufferedCharges += BufferedCharge(capturedPath, amount)
            return
        }
        // A refusal here is an invariant violation, not an outcome — but it must still not
        // publish anything on its way to the throw (#2090).
        val charged = ledgerReplicator.mutateOrSkip { s -> s.spendCaptured(self, path, amount) }
        check(charged) { "spendCaptured returned null for captured path $path — charge lost" }
    }

    /**
     * [capturedPath] with every **quiesced** edge replaced by its child's single live inbound
     * generation, or `null` when some quiesced edge has no unique live inbound to re-home onto — the
     * `Close`-to-`Activate` window, and the quarantined-lineage case. A path with no quiesced edge is
     * returned unchanged, so the ordinary completion path is untouched.
     */
    private fun rehomedPath(s: EntitlementLedger, capturedPath: List<AttachmentId>): List<AttachmentId>? {
        if (capturedPath.none { it in quiescedEdges }) return capturedPath
        val out = ArrayList<AttachmentId>(capturedPath.size)
        for (e in capturedPath) {
            if (e !in quiescedEdges) {
                out += e
                continue
            }
            val child = s.record(e)?.child ?: return null
            out += s.liveInboundEdges(child).singleOrNull() ?: return null
        }
        return out
    }

    /**
     * Retry every buffered charge, keeping the ones that still have nowhere to re-home to. Always
     * called under [lock], from [complete], [quiesceLocally], [reconcileOwn] and the control sink's
     * publish: the moments at which a live inbound generation can newly exist for a buffered charge,
     * or a strand's finals are about to be read.
     */
    private fun flushBufferedCharges() {
        beforeFlushForTest?.invoke()
        if (bufferedCharges.isEmpty()) return
        val retry = bufferedCharges.toList()
        bufferedCharges.clear()
        for (pending in retry) charge(pending.capturedPath, pending.amount)
    }

    /** Called under [lock] at the start of every [flushBufferedCharges]; a throw rigs a buffered charge's retry failing. */
    internal var beforeFlushForTest: (() -> Unit)? = null

    /**
     * Cancel reservation [id] — a completion charging zero service (design §4.4). It is for work
     * that never ran. Work that held its earmark settles with [complete] at what it cost, however it
     * ended: a cancel of work that ran is charged nothing, so the service it used is a free ride its
     * siblings pay for.
     */
    override fun cancel(id: ReservationId): Unit = complete(id, 0L)

    /**
     * This peer's total outstanding earmark at leaf [leaf] — reserved-but-not-yet-completed
     * service. Local state (design §4.4): it is *not* replicated and does not appear in any
     * other peer's ledger; the reserved units simply stay `outstanding` on the leaf edge. The
     * spendable-now amount is `holdings(leaf, self) − earmarked(leaf)`.
     */
    override fun earmarked(leaf: GroupId): Long = lock.withLock { earmarks[leaf] ?: 0L }

    // ─────────────────────────────────────────────────────────────────────────────
    // Demand board — advertise this peer's per-edge appetite (design §6).
    // ─────────────────────────────────────────────────────────────────────────────

    /**
     * Advertise that this peer could usefully take [demand] more service down child edge
     * [edge]. Updates this peer's own demand slot, folds it into the local tracker, and
     * broadcasts it best-effort over the demand channel. Advisory only — it can never
     * authorize a spend (design §6). Re-advertise periodically to keep the slot live;
     * a slot that stops refreshing ages out after [HeddleConfig.demandTtl].
     */
    public fun advertise(edge: AttachmentId, demand: Demand) {
        val update = lock.withLock {
            if (demand == Demand.NONE) selfDemand.remove(edge) else selfDemand[edge] = demand
            val board = DemandBoard(selfDemand.toMap())
            demandClock = IncarnationClock.next(demandClock)
            val u = EphemeralMap.empty<DemandBoard>().put(self, board, demandClock)
            demandTracker.received(u)
            u
        }
        scopeRef.launch {
            runCatchingCancellable {
                demandSeam.broadcast(Cbor.encodeToByteArray(demandSerializer, update))
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // internals
    // ─────────────────────────────────────────────────────────────────────────────

    /**
     * One edge's folded **live** demand, for the allocator. Reads [demandTracker] afresh on every
     * call, so a slot that has aged out is never served. Always called under [lock].
     */
    private fun liveDemand(edge: AttachmentId): Demand = foldDemand(demandTracker.live(), edge)

    /** Fold the live slots' demand for [edge] by taking the most optimistic appetite (design §6). */
    private fun foldDemand(live: Map<ReplicaId, DemandBoard>, edge: AttachmentId): Demand {
        var target = 0L
        var maxGrant = 0L
        var any = false
        for (board in live.values) {
            val d = board.perEdge[edge] ?: continue
            any = true
            target = maxOf(target, d.targetOutstanding)
            maxGrant = maxOf(maxGrant, d.maximumUsefulGrant)
        }
        return if (any) Demand(target, maxGrant) else Demand.NONE
    }

    /**
     * The one path the topology mutators take: read the ledger, run [op] against it, publish
     * whatever patch it returns — or nothing at all, if it refuses. Returns whether it applied.
     *
     * [Quilter.mutateOrSkip] is what makes that one step (#2090). The shape it replaced ran [op]
     * **twice**: a fast-refuse against [ledger].value ahead of the Quilter's lock, purely so a
     * refusal would not enter it and broadcast an empty delta, and then the real one inside
     * `mutate`. That pre-lock read could also refuse against a ledger a concurrent inbound delta
     * had already moved past — answering `false` for an op that would have applied on the state
     * its patch was about to land on. Deciding inside the lock costs nothing now, so it decides
     * there, once.
     */
    private fun applyIfPresent(op: (EntitlementLedger) -> Patch<EntitlementLedger>?): Boolean =
        lock.withLock { ledgerReplicator.mutateOrSkip(op) }

    /**
     * The node's only handle on its [Quilter]. The replicator is private to this class, so no code in
     * the node can write the ledger except through [mutate] and [mutateOrSkip], and each runs under
     * [lock] and then the replicator's lock: a ledger write resumes the ledger's collectors, and on a
     * dispatcher that does not dispatch they can run on this stack, so a waiter's try asks
     * [isWritingOnThisThread] to refuse to reserve there ([takeTurn]). A new writer cannot write
     * outside the replicator's lock, since it has no other way in.
     */
    private inner class LedgerReplicator(private val quilter: Quilter<EntitlementLedger>) {
        val state: StateFlow<EntitlementLedger> get() = quilter.state

        /**
         * Whether this thread is inside the replicator's lock: a write of the node's own, which
         * holds it throughout ([mutate], [mutateOrSkip]), or a merge of a peer's delta or state,
         * which holds it and not the node's lock (#3820). A merge's waiter can run outside the
         * merge's own write and still inside that lock, when the resume that ran it was queued
         * behind an earlier section of the replicator's on the same stack, so the lock is the
         * question, not the write. Asked with no lock of the node's held ([takeTurn]): the answer
         * waits out another thread's section, which must not hold up [lock].
         */
        fun isWritingOnThisThread(): Boolean = quilter.isLockHeldByThisThread()

        fun mutate(patch: Patch<EntitlementLedger>): Unit = lock.withLock { quilter.mutate { patch } }

        fun mutateOrSkip(transform: (EntitlementLedger) -> Patch<EntitlementLedger>?): Boolean =
            lock.withLock { quilter.mutateOrSkip(transform) }
    }

    /**
     * The replica roster for the §8.2 bound: every peer visible on the seam, plus self, plus
     * any currently-[unreachable] peer. Including the unreachable peers is deliberate — a
     * partitioned peer may have dropped out of [Seam.peers], yet it still holds entitlement
     * that can diverge, so the bound must keep counting it (otherwise `n·E` would *shrink*
     * exactly when the divergence risk appears).
     */
    private fun roster(): Set<ReplicaId> {
        val rs = peersFlow.value.mapTo(HashSet()) { ReplicaId(it.value) }
        rs += self
        rs += _unreachable.value
        return rs
    }

    /**
     * Seam-driven monitoring is **add-only**: a peer newly visible on the seam gets a detector, and
     * one it already has is left alone. It deliberately does *not* re-monitor a peer whose detector
     * reached the terminal Lost state — mere reappearance on the seam is not evidence the peer is a
     * participant again, and churning a live detector on every roster wobble would lose the
     * in-flight unresponsive/recovered transition. Rejoin is **membership**, so it is driven by a
     * committed `Enroll` instead ([remonitorOnEnrollment]).
     */
    private fun reconcileDetectors(peers: Set<PeerId>) {
        for (peer in peers) attachDetector(peer)
    }

    /**
     * Re-monitor [replica] after a committed `ControlCommand.Enroll` — the local, node-side effect
     * of the log-known roster gaining (or reasserting) a participant (#1652).
     *
     * A [PartitionEvent.PeerLost] detector is **terminal**: it closes its event channel and its
     * heartbeat loop returns, so the peer would stay in [unreachable] forever and never be watched
     * again, even after it came back. Reappearing on the seam is not enough to justify a fresh
     * detector — enrolling is, because it is the peer declaring itself a participant again, agreed
     * through the log. Only a **Lost** peer is re-attached: a healthy or merely unresponsive peer
     * has a live detector that is still tracking the truth, and replacing it would throw away the
     * recovery transition it is about to report.
     *
     * Idempotent, and safe to call for an enrollment that races the seam: if the peer is not
     * visible yet, clearing the terminal entry is enough — [reconcileDetectors] attaches when it
     * appears. It reclaims **nothing**: whatever the peer held while gone stays exactly where it is
     * (design §8.1; recovering an absent peer's entitlement is the unshipped `RevocationSeam`'s job).
     */
    internal fun remonitorOnEnrollment(replica: ReplicaId) {
        val peer = PeerId(replica.value)
        if (peer == selfPeer) return
        val terminal = lock.withLock {
            if (replica !in lostPeers) return
            detectors.remove(peer)
        }
        // The Lost detector already closed its channel, but its inbound-frame collector is still
        // running — reap it. `stop()` suspends, so it cannot run under the lock.
        terminal?.let { stopped -> scopeRef.launch { stopped.stop() } }
        if (peer in peersFlow.value) attachDetector(peer)
    }

    /**
     * Attach a detector for [peer] unless one is already live — the single place a detector is
     * created, shared by the seam-driven [reconcileDetectors] and the enrollment-driven
     * [remonitorOnEnrollment], so the two can race without ever producing two detectors for one peer.
     *
     * A fresh detector starts from a clean slate and reports only *transitions*, so it would never
     * emit the [PartitionEvent.PeerRecovered] that clears [unreachable]; attaching is therefore
     * itself the recovery signal for that peer. (On a first-ever attach the peer cannot be in
     * [unreachable] — only its own detector could have put it there — so this clears nothing.)
     */
    private fun attachDetector(peer: PeerId) {
        val replica = ReplicaId(peer.value)
        val detector = lock.withLock {
            if (peer == selfPeer || peer in detectors) return
            val fresh = HeartbeatPartitionDetector(
                link = PerPeerLivenessSeam(livenessSeam, peer, rawLiveness),
                peerId = peer,
                config = config.heartbeat,
                clock = clock,
            )
            detectors[peer] = fresh
            lostPeers -= replica
            // In the same section as the registration, so a detector's event is judged against
            // a state that already includes this clear (#3672).
            _unreachable.update { it - replica }
            fresh
        }
        detector.start(scopeRef)
        scopeRef.launch {
            detector.events.collect { event -> onDetectorEvent(event, detector) }
        }
    }

    /**
     * What the collector of [detector] does with each [event] it takes: apply it, and announce it
     * on [partitionEvents] only if it was applied. A refused event came from a detector that no
     * longer watches its peer, so it is not news about the peer.
     */
    private suspend fun onDetectorEvent(event: PartitionEvent, detector: HeartbeatPartitionDetector) {
        if (applyLivenessEvent(event, detector)) _partitionEvents.emit(event)
    }

    /** The detector now watching [peer], or `null` if none is. */
    internal fun detectorForTest(peer: PeerId): HeartbeatPartitionDetector? = lock.withLock { detectors[peer] }

    /**
     * Hand [event] to the node as if [detector]'s collector had taken it: the pair a collector that
     * lost its thread between taking an event and acting on it would hand over late (#3672).
     */
    internal suspend fun handleDetectorEventForTest(event: PartitionEvent, detector: HeartbeatPartitionDetector) =
        onDetectorEvent(event, detector)

    /**
     * Runs after the node's locked section about a liveness event and before anything after it:
     * the point where a collector on a multi-threaded dispatcher can lose its thread (#3672).
     */
    internal var afterLivenessDecisionForTest: ((PartitionEvent) -> Unit)? = null

    /**
     * Apply [event], taken by [detector]'s collector, and say whether it was applied (#3672).
     *
     * **One locked section decides all of it**, because each half is a decision about the same
     * peer. It checks that [detector] still watches the peer, and only then records a Lost peer
     * and moves [unreachable]. Split, the gap between them let an enrollment land: it saw the
     * Lost peer, attached a fresh detector and cleared the peer, and the late write then marked it
     * unreachable behind a healthy detector that, reporting only transitions, would never clear it.
     *
     * The check refuses an event from a detector [remonitorOnEnrollment] has replaced. It guards
     * an ordering the detector's contract allows: a [HeartbeatPartitionDetector] can report
     * `PeerUnresponsive(TransportClosed)` after its own `PeerLost`, because the two come from
     * separate jobs, and that event would reach a peer already watched by a new detector. It is
     * unreachable today only because a [PerPeerLivenessSeam]'s `incoming` never completes, so
     * the transport-closed report never fires here. [detectors] is written only under [lock],
     * and [attachDetector] registers a detector before starting it.
     */
    private fun applyLivenessEvent(event: PartitionEvent, detector: HeartbeatPartitionDetector): Boolean {
        val r = ReplicaId(event.peerId.value)
        val applied = lock.withLock {
            if (detectors[event.peerId] !== detector) return@withLock false
            // Remember the terminal transition: only a Lost peer is eligible for enrollment-driven
            // re-monitoring, and its detector can never report anything again.
            if (event is PartitionEvent.PeerLost) lostPeers += r
            _unreachable.update { current ->
                when (event) {
                    is PartitionEvent.PeerRecovered -> current - r
                    is PartitionEvent.PeerUnresponsive, is PartitionEvent.PeerLost -> current + r
                }
            }
            true
        }
        afterLivenessDecisionForTest?.invoke(event)
        return applied
    }

    /**
     * A local earmark awaiting completion. [capturedPath] is the entitlement path (root→leaf
     * edge list) captured at [reserve] time, charged verbatim at [complete] so history follows
     * the generation the work was admitted under, never the topology visible at completion.
     */
    private data class Reservation(
        val leaf: GroupId,
        val maximumCost: Long,
        val capturedPath: List<AttachmentId>,
        /** Every group the reservation lies beneath, [leaf] included: the ceilings whose permit it uses. */
        val groups: Set<GroupId>,
    )

    /**
     * A completed charge held back because its captured path crosses a quiesced edge whose child has
     * no live inbound generation yet (§6.2 step 2.1). Retried by [flushBufferedCharges]; the original
     * [capturedPath] is kept, not the failed rewrite, so each retry re-resolves against fresh topology.
     */
    private data class BufferedCharge(val capturedPath: List<AttachmentId>, val amount: Long)

    public companion object {
        /** NamedMux channel carrying [Quilter] ledger-replication traffic. */
        internal const val LEDGER_CHANNEL: String = "heddle.ledger"

        /** NamedMux channel carrying best-effort demand-board frames (design §6). */
        internal const val DEMAND_CHANNEL: String = "heddle.demand"

        /** NamedMux channel carrying liveness heartbeats (design §8.1). */
        internal const val LIVENESS_CHANNEL: String = "heddle.liveness"

        /** NamedMux channel carrying the permits of every ceiling across peers (design §11.2). */
        internal const val PERMIT_CHANNEL: String = "heddle.permits"
    }

    /** Called in the ledger wake, after its `yield` and before it wakes anyone: a test reads the locks held there. */
    internal var beforeLedgerWakeForTest: (() -> Unit)? = null

    // Last in the class body, so every field the collectors read is filled before any of them
    // runs (#2482).
    init {
        // Demand board: single-collect our channel, fold each frame into the local TTL tracker.
        scope.launch {
            demandSeam.incoming.collect { swatch ->
                val update = runCatchingCancellable {
                    Cbor.decodeFromByteArray(demandSerializer, swatch.toByteArray())
                }.getOrNull() ?: return@collect
                lock.withLock { demandTracker.received(update) }
            }
        }
        // Liveness: single-collect the liveness channel; fan out to per-peer detectors.
        scope.launch { livenessSeam.incoming.collect { rawLiveness.emit(it) } }
        scope.launch {
            peersFlow.collect { peers -> reconcileDetectors(peers) }
        }
        // awaitReserve's ledger wake: a merged delegation, or this peer's own schedule, can cover a
        // waiting head at any leaf (#3559). Nothing in the body throws; a failure here is the flow's.
        ledger.pumpIn(
            scope,
            onFailure = { half, failure ->
                logger.error(failure) { "heddle: the awaitReserve ledger wake failed ($half): $failure" }
                PumpVerdict.CONTINUE
            },
            name = "heddle.awaitReserve",
        ) {
            // Off the writer's stack first. On an immediate dispatcher (`Dispatchers.Main.immediate`)
            // a write made on the scope's own thread resumes this collector inline, inside the write's
            // node lock and the replicator's lock. `yield` dispatches there, so the wakes go out once
            // the write is over, with no lock held. Without it, a merge resumed this way would take the
            // node lock while holding the replicator's, the reverse of a `schedule`'s order.
            yield()
            beforeLedgerWakeForTest?.invoke()
            lock.withLock { waiters.keys.toList() }.forEach(::reservableMayHaveChanged)
        }
        // A permit merged in from another peer can free one here for any waiter held at a ceiling. With
        // no lending yet the rows never change after the bootstrap, so today this runs only on start.
        permitQuilter.state.pumpIn(
            scope,
            onFailure = { half, failure ->
                logger.error(failure) { "heddle: the awaitReserve permit wake failed ($half): $failure" }
                PumpVerdict.CONTINUE
            },
            name = "heddle.awaitReserve.permits",
        ) {
            yield()
            wakeHeldAt(lock.withLock { heads().mapNotNullTo(HashSet()) { it.heldAt } })
        }
        // A torn ledger seam closes the replicator, so nothing will move the ledger again (#3559).
        scope.launch(CoroutineName("heddle.awaitReserve.torn")) {
            ledgerSeam.state.first { it is SeamState.Torn }
            wakeEveryWaiter()
        }
        // Last: on a scope already complete the handler runs here, at once.
        scopeJob?.invokeOnCompletion { wakeEveryWaiter() }
    }
}
