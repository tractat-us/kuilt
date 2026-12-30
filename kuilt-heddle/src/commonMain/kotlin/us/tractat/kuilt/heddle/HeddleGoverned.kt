@file:OptIn(ExperimentalVersionOverloading::class, us.tractat.kuilt.quilter.QuilterInternalApi::class)

package us.tractat.kuilt.heddle

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.checkReplicationTimeUnderTestDispatcher
import us.tractat.kuilt.liveness.PartitionEvent
import us.tractat.kuilt.raft.RaftNode
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * Bootstrap a **Raft-governed** [HeddleNode] over [seam] — the consensus-backed front door of
 * design §9, parallel to [heddleStatic]. The data plane is unchanged from H4 (a replicated ledger,
 * demand board, reservations, and liveness over the [seam]); what governance adds is that the
 * non-monotone acts — **mint** and **topology reconfiguration** — are serialized through the [raft]
 * log rather than applied locally:
 *
 *  - **Mint** ([GovernedHeddleNode.mint]) is a Raft proposal; a partitioned minority can never
 *    commit one, so two halves of a split can never both mint against the same supply (§9 #1). Mint
 *    identity is derived from a per-act key that is unique, retry-stable, and restart-safe, so a
 *    distinct act never silently collides and a retry never double-mints.
 *  - **Reshape** ([GovernedHeddleNode.prepare]/[activate][GovernedHeddleNode.activate]/…) serializes
 *    through the log; the accept/refuse decision is made against a **log-pure control-state
 *    projection** (a deterministic function of the log prefix — never the gossip-merged Quilter), so
 *    two overlapping reshapes of one child are ordered by commit index and the loser surfaces as a
 *    structured [ControlConflict], identically on every peer (§9 #2, §4.6, §10.11).
 *  - **Membership** ([GovernedHeddleNode.enroll]/[depart][GovernedHeddleNode.depart]) is a
 *    **log-known roster**: the set an operation that must wait for *every* participant quantifies
 *    over. The data-plane roster is seam-derived and therefore open, so it cannot serve; the
 *    enrolled set is a fold of the committed log and identical on every peer that applied that
 *    prefix (§9; `docs/heddle-ledger-relocation-design.md` §6.2). A peer should [enroll]
 *    [GovernedHeddleNode.enroll] itself before its first data-plane call.
 *  - **Fencing/reclamation** ([GovernedHeddleNode.revocation]) is *specified only* — the seam is
 *    defined, reclamation is a later feature (§9 #3; part of #1602).
 *
 * The coordination-free **spend/schedule/reserve** path never touches the log at any frequency —
 * the whole point of confining consensus to the embroidery (§10.13).
 *
 * **All supply and topology come from the log.** Unlike [heddleStatic], `heddleGoverned` takes **no**
 * pre-partitioned mint or pre-built topology: a governed node starts from the empty ledger and every
 * peer builds identical state by applying the same committed log. This is deliberate — a locally
 * applied genesis could diverge silently across peers (inflating total supply under a front door
 * meant to *prevent* split-brain supply), so genesis is not a governed-mode concept; mint the initial
 * supply and prepare the initial tree through the control-plane verbs after bootstrap.
 *
 * **Paired entry points, no nullable consensus** (§9): [heddleStatic] takes a pre-partitioned mint
 * and no [RaftNode]; `heddleGoverned` takes a required [RaftNode] and no mint. Each takes exactly the
 * dependencies its path needs — the repo's "Optional ≠ tuning" rule forbids one door with a nullable
 * `RaftNode?` knob.
 *
 * **Give the control plane a Raft node of its own, and put nothing else on it.** A log entry this
 * module cannot read stops this node for good, whether it is a heddle act from another version or bytes
 * heddle never wrote, so one proposal from another state machine on [raft] stops the whole group.
 * Writes are refused with [GateClosed.Reason.UnreadableControlEntry], and only a build that can read
 * the entry, or starting the group on a fresh log, recovers it. A build from before the control log
 * carried a header cannot read this one's acts at all, and drops them silently (#1738).
 *
 * **That stop is group-wide, and nothing overrides it.** Every peer applies the same log, so the same
 * bytes on the same build stop every peer at the same index. One peer on a newer build, writing an act
 * older peers cannot read, stops those older peers until they upgrade. That cost is accepted: there is
 * deliberately no way to skip an entry, since skipping is what lets peers disagree about who holds
 * what. So upgrade a cluster together.
 *
 * **[raft] itself can be too old for the log** ([RaftNode.needsUpdate]). It then gives this node nothing from that entry on, so writes are
 * refused with [GateClosed.Reason.NeedsUpdate]: ask for an update. Only this stop can end without one, if another leader replaces the entry.
 *
 * **A durable log from v0.7.3 does not carry over.** Its `Mint` and `Prepare` no longer decode, so a
 * peer stops at the first one. Start a fresh log. There is no migrator, and that is also an accepted
 * trade rather than a gap.
 *
 * **No compaction.** v1 does not publish snapshots to [raft] (log compaction is off), so the control
 * plane can replay the whole log via `committedFrom(1)`. A [raft] whose compaction floor passes an
 * unreplayed control entry fails this plane's apply loop, rather than letting it carry on from a wrong
 * state.
 *
 * Time is a dependency (§11): [clock] is required, never a wall-clock default.
 *
 * @receiver the scope the node's owned coroutines (replication, demand, liveness, and the control
 *   plane's committed-log apply loop) live on; cancel it to tear the node down.
 * @param seam the data-plane fabric this peer participates over.
 * @param self this peer's replica identity; matches [Seam.selfId] by string value.
 * @param raft the control plane — the required consensus log mint and reshape serialize through. It
 *   must use `ClientIdentity.Auto`, the default: this plane replays from index 1 and restarts its
 *   request serials on every boot. Under `ClientIdentity.Durable` those reused serials can reach a
 *   leader still holding the key, which refuses different bytes with `RequestIdConflictException`,
 *   and no `issuedThrough` could describe a serial space that starts over at every boot.
 * @param root the root group of the fairness tree (the handle consumers build [AttachmentRecord]s
 *   against), and the group every mint this peer proposes credits its supply at. **Every peer must
 *   pass an identical value** — one ledger describes one tree (#1751). A peer that passes a
 *   different one is not silently tolerated: its root rides the committed `Mint` bytes, so once any
 *   supply is committed the disagreeing act is refused with a [ControlConflict.Refused] naming both
 *   roots, identically on every peer. Unlike [incarnation] this is a *shared* constant, not a
 *   per-peer one — deriving it per process is the mistake to avoid.
 * @param clock the injected wall clock, used for demand TTL and liveness timing.
 * @param config the policy caps, §8.2 bound cap, TTL, and replication/liveness/RNG knobs.
 * @param incarnation a token that MUST be **fresh on every process incarnation** of this peer — a boot
 *   id, a persisted monotonic epoch, or a UUID — **for the sake of [GovernedHeddleNode.mint]**. It
 *   namespaces the per-act idempotency keys. Every act but a mint also carries a per-run nonce, so
 *   reuse cannot touch it (#3057). A mint's key carries none, because its ledger id derives from the
 *   key and must be the same in two identical runs; so a reused value regenerates mint keys. A mint
 *   that draws one is refused with a [ControlConflict.Refused] naming the key, and logged as an
 *   error, when its key is already applied, or is first applied by a different act or by an entry
 *   [raft] proves this run did not propose ([RaftNode.mayHaveProposed]). That last one catches a mint
 *   *identical* to the earlier run's, issued at the same sequence number before replay, because a
 *   new process draws a new `ClientIdentity.Auto` client id (#3731). What reuse still costs, under a
 *   `ClientIdentity.Durable` id or a [raft] that keeps the default: that identical mint is answered
 *   with the earlier run's outcome and mints once — too little supply, never too much. It is a
 *   required injected dependency precisely because the node cannot
 *   self-generate restart-uniqueness without durable storage or true entropy — never pass a value
 *   derived from a test-seedable `Random`.
 * @param epoch the **numeric** sibling of [incarnation]: same required per-boot discipline, but it must
 *   be a strictly-increasing `Long` (a persisted monotonic boot counter) because it seeds the *ordering*
 *   of the demand-board clock rather than the *uniqueness* of a dedup key. A restarted peer's demand
 *   out-clocks its dead incarnation's by this epoch, closing the TTL-timing-dependent restart window on
 *   the ephemeral demand board (#1666). Must be in `[0, 2^31)`.
 * @param replicationClock the monotonic time the replicated ledger's Quilter times peer eviction, the
 *   dominated-digest backstop and its stale-digest skip on. Separate from [clock], which is wall time
 *   for demand TTL and liveness: **never pass a wall clock here**, since a wall-clock step would move
 *   those decisions. Production leaves the default, `MonotonicMillis.System`. Under a
 *   `TestDispatcher` this call throws while this is still the default,
 *   so a test must pass `MonotonicMillis { testScheduler.currentTime }`.
 * @sample us.tractat.kuilt.heddle.sampleHeddleGoverned
 */
public fun CoroutineScope.heddleGoverned(
    seam: Seam,
    self: ReplicaId,
    raft: RaftNode,
    root: GroupId,
    clock: () -> Instant,
    config: HeddleConfig,
    incarnation: String,
    epoch: Long,
    @IntroducedAt("0.7.9") replicationClock: MonotonicMillis = MonotonicMillis.System,
): GovernedHeddleNode {
    val initialLedger = EntitlementLedger.bootstrap(root, emptyMap(), nonce = GOVERNED_GENESIS_NONCE)
    checkReplicationTimeUnderTestDispatcher(
        scope = this,
        entryPoint = "heddleGoverned",
        clockParameter = "replicationClock",
        clock = replicationClock,
        randomParameter = "HeddleConfig.random",
        random = config.random,
    )
    val node = HeddleNode(
        scope = this,
        seam = seam,
        self = self,
        initialLedger = initialLedger,
        clock = clock,
        replicationClock = replicationClock,
        config = config,
        epoch = epoch,
    )
    val control = HeddleControlPlane(
        raft = raft,
        self = self,
        scope = this,
        sink = node.asControlSink(),
        membership = node.asMembershipSink(),
        barrier = node.asBarrierSink(),
        gateMoved = node::gateMoved,
        initial = initialLedger,
        incarnation = incarnation,
    )
    return GovernedHeddleNode(node, control, root)
}

private const val GOVERNED_GENESIS_NONCE: String = "heddle-governed-genesis"

/**
 * A Raft-governed [HeddleNode]: the H4 data-plane surface (reserve/complete/schedule/advertise plus
 * the replicated [ledger] and liveness) with the H5 control-plane verbs (mint + topology) routed
 * through the consensus log. Returned by [heddleGoverned].
 *
 * The control verbs **suspend** until their act commits and return a [ControlOutcome] — [Applied]
 * [ControlOutcome.Applied] when admitted, or [Conflict][ControlOutcome.Conflict] carrying a structured
 * [ControlConflict] when the log serialized the act as a loser. A peer whose control log stops
 * while a call is in flight answers [ControlOutcome.Indeterminate]: that act may still
 * commit, so do not treat it as a refusal. The data-plane verbs are the exact H4 calls and never
 * coordinate.
 *
 * The **ungoverned** lifecycle mutators (`HeddleNode.prepare`/`activate`/…) are deliberately **not**
 * re-exposed here: routing them around the log would recreate the very [LedgerConflict.DualActiveInbound]
 * fork the control plane serializes away. Only the governed verbs and the read/spend surface are public.
 */
public class GovernedHeddleNode internal constructor(
    private val node: HeddleNode,
    private val control: HeddleControlPlane,
    private val root: GroupId,
) : FairShareExecution {

    // ── data plane (design §4/§6/§7 — coordination-free, never touches the log) ──────

    /** This peer's replica identity. */
    public val self: ReplicaId get() = node.self

    /**
     * Whether this peer may author entitlement yet — the **boot gate** of
     * `docs/heddle-ledger-relocation-design.md` §6.5 residual 3 and §13.2. It opens when this peer's
     * own [enroll]`(self)` has committed *and been applied here*, and it closes again on restart.
     * The apply loop moves it, in log order, when it applies this run's own [enroll]`(self)` or
     * [depart]. Replaying an older run's entries moves nothing, and neither does a caller's fate: an
     * [enroll] or [depart] that was cancelled or timed out still moves the gate when its entry applies,
     * so never re-issue one just to repair the gate (#2921).
     *
     * ## Two holes, one gate
     *
     * - **§6.5.3, the restored-mark hole.** A peer's quiesce marks are local, in-memory state
     *   ([HeddleNode] `quiescedEdges`), so a restart loses them. Until the control log is replayed
     *   they are gone, and a mutator run in that window could charge an edge the cluster has already
     *   fenced — the straggler the fence exists to make impossible. `enroll(self)` closes it exactly:
     *   because Raft applies in index order, a peer that has applied its own post-boot enroll has
     *   applied **every entry before it**, so every barrier committed before that point is restored,
     *   and every barrier committed after it arrives in order. No `readIndex()` is involved, so it
     *   works on a follower and cannot be wedged by an entry Raft withholds from `committedFrom`.
     * - **§13.2, the unenrolled-writer hole.** The fence quantifies over the *enrolled* set, so a peer
     *   that authors a slot without enrolling is a writer no barrier ever waits for — finding 2
     *   through a side door. Slice 2 could only document that as an obligation; requiring the
     *   enrollment to have landed before the first write is what makes it **structural**.
     *
     * While closed, [reserve] and [schedule] — the two entry points through which this node authors
     * a counter slot at once — answer [GateClosed], naming why. The four that wait for a slot, both
     * [awaitReserve]s and both [withReservation]s, are entry points too: they wait while the gate is
     * awaiting this run's enroll, and answer [GateClosed] for any other reason. [reserve] and
     * [schedule] used to answer `null` and `0`, which
     * already meant "no holdings" and "nothing to delegate", so a consumer that forgot to enroll got
     * a scheduler that silently did nothing (issue #1892). Reads, [advertise] (an ephemeral, advisory
     * board that authorizes nothing), and every control verb stay open, so a peer can mint, reshape
     * and enroll before it is writable.
     *
     * **[complete] carries no gate of its own, and "transitively gated" is exact only for the boot
     * window.** In that window the gate has never been open, so [reserve] has handed out no
     * [ReservationId] at all and there is nothing completable — the transitivity is airtight. It is
     * *not* airtight for the other way the gate closes: [depart] closes it too, and a reservation
     * taken while the gate was open stays live across the departure, so a [complete] afterwards does
     * author a slot. That case is a **documented caller obligation, not a gate** — see [depart]
     * ("call it after quiescing local work, or the peer keeps a promise it has already broken").
     * Stated precisely here because the fence's quantifier rests on the departure promise, and an
     * overstated "it is transitively gated" would invite a reader to assume enforcement that this
     * class does not perform. The same goes for a [GateClosed.Reason.LogStopped], the third
     * way it closes: a reservation taken before the halt can still be completed after it.
     *
     * [GateClosed.Reason.UnreadableControlEntry] outranks everything above: once this peer has met a
     * log entry it cannot read, no [enroll] reopens the gate. See [heddleGoverned].
     *
     * [GateClosed.Reason.NeedsUpdate] comes next: while this peer's Raft is too old for its log, the gate is closed whatever has applied. If Raft
     * can read its log again, the gate is again what this peer's own [enroll] and [depart] made it. That is safe because Raft skips nothing: this
     * peer was only behind, and gets what it has not seen in log order.
     */
    public val isWritable: Boolean get() = control.writeGateClosedBecause == null

    /** The replicated entitlement ledger as converged on this peer (the gossip-merged data-plane view). */
    public val ledger: StateFlow<EntitlementLedger> get() = node.ledger

    /**
     * Peer-liveness signals (design §8.1); the node takes no ledger action on either. An event is
     * announced only after [unreachable] reflects it, and an event from a detector that no longer
     * watches its peer is never announced (see [HeddleNode.partitionEvents]).
     */
    public val partitionEvents: Flow<PartitionEvent> get() = node.partitionEvents

    /** Peers currently flagged unresponsive or lost by the liveness detectors. */
    public val unreachable: StateFlow<Set<ReplicaId>> get() = node.unreachable

    /**
     * Earmark up to [maximumCost] against holdings at leaf [leaf] ([HeddleNode.reserve]), or
     * [GateClosed] while the [isWritable] boot gate is closed — this peer must have enrolled before
     * it may author entitlement. [ReserveOutcome.NoHoldings] keeps its ordinary meaning: the gate is
     * open and the leaf cannot cover the request.
     */
    override fun reserve(leaf: GroupId, maximumCost: Long): ReserveOutcome =
        when (val reason = control.writeGateClosedBecause) {
            null -> node.reserve(leaf, maximumCost)
            else -> GateClosed(self, reason)
        }

    /**
     * Suspend until this peer can earmark [maximumCost] at leaf [leaf], as [HeddleNode.awaitReserve]
     * does, with the write gate as one more thing to wait for. It is the timed form with no bound, and
     * never answers [TimedReserveOutcome.TimedOut].
     */
    public suspend fun awaitReserve(leaf: GroupId, maximumCost: Long): GovernedAwaitReserveOutcome =
        when (val outcome = awaitReserve(leaf, maximumCost, Duration.INFINITE)) {
            is GovernedAwaitReserveOutcome -> outcome
            TimedReserveOutcome.TimedOut -> error("an unbounded awaitReserve timed out")
        }

    /**
     * [HeddleNode.awaitReserve], waiting at most [timeout], on a node with a write gate.
     *
     * **Waiting for enrollment is waiting.** A call that arrives before this run's own [enroll]`(self)`
     * has applied queues at [leaf], as one that finds the leaf short does, and tries again when the
     * enroll applies, within [timeout]. A gate closed for any other reason, a [depart] or a control
     * log that has stopped, answers [GateClosed] at once, and every waiter queued when it
     * closes is answered it too. The gate is read on every try, under the node's lock, but it is
     * written under the control plane's, so a [depart] can apply between that read and the earmark,
     * as it can for [reserve]: a waiter granted in that window holds a slot taken after the
     * departure. Keeping that from happening is [depart]'s obligation, not this call's: call it after
     * quiescing local work.
     *
     * Everything else is the static node's: one first-come queue per leaf, [timeout] bounding only the
     * wait, and the id to [complete] or [cancel] exactly once. Prefer [withReservation].
     *
     * @throws IllegalArgumentException when [maximumCost] is not positive, before anything waits.
     */
    public suspend fun awaitReserve(leaf: GroupId, maximumCost: Long, timeout: Duration): GovernedTimedReserveOutcome =
        node.awaitReserve(leaf, maximumCost, timeout, ::readGate)

    /**
     * Run [block] with a reservation of [maximumCost] at [leaf], waiting for it as [awaitReserve]
     * does, and settle it when [block] ends: [ReservationResult.Ran] with what [block] returned, or,
     * without running it, what [awaitReserve] answers instead. It is the timed form with no bound.
     */
    public suspend fun <T> withReservation(
        leaf: GroupId,
        maximumCost: Long,
        block: suspend (ReservationId) -> T,
    ): GovernedReservationResult<T> =
        when (val result = withReservation(leaf, maximumCost, Duration.INFINITE, block)) {
            is GovernedReservationResult -> result
            TimedReserveOutcome.TimedOut -> error("an unbounded withReservation timed out")
        }

    /**
     * [HeddleNode.withReservation] on a node with a write gate: waits at most [timeout] as
     * [awaitReserve] does, then runs [block] with the id and settles it once [block] ends, as the static
     * node's does: an id [block] left unsettled, on return, throw or cancellation, is charged
     * [maximumCost]. A gate that closes while [block] runs does not cut it short: the reservation was
     * taken while the gate was open.
     *
     * @throws IllegalArgumentException when [maximumCost] is not positive, before anything waits.
     * @throws IllegalStateException from the charge that settles the id, on a node whose seam has
     *   torn.
     * @sample us.tractat.kuilt.heddle.sampleGovernedWithReservation
     */
    public suspend fun <T> withReservation(
        leaf: GroupId,
        maximumCost: Long,
        timeout: Duration,
        block: suspend (ReservationId) -> T,
    ): GovernedTimedReservationResult<T> {
        // No suspension between the wait returning and the `try`, so a cancel cannot land between them.
        val id = when (val outcome = awaitReserve(leaf, maximumCost, timeout)) {
            is ReserveOutcome.Reserved -> outcome.id
            TimedReserveOutcome.TimedOut -> return TimedReserveOutcome.TimedOut
            is AwaitReserveOutcome.Unreservable -> return outcome
            AwaitReserveOutcome.NodeClosed -> return AwaitReserveOutcome.NodeClosed
            is GateClosed -> return outcome
        }
        return node.settling(id, maximumCost, block)
    }

    /** How many callers wait in [awaitReserve] on this node: a test's witness. */
    internal val waitersForTest: Int get() = node.waitersForTest

    /** Which of the control lock, the node's and the replicator's this thread holds, as `control=… node=… replicator=…`: a test's witness. */
    internal val locksHeldForTest: String
        get() = "control=${control.isLockHeldByThisThreadForTest()} ${node.locksHeldForTest}"

    /** The write gate as a waiter's try reads it: shut for good, waiting for this run's enroll, or open. */
    private fun readGate(): GateReading = when (val reason = control.writeGateClosedBecause) {
        null -> GateReading.Open
        GateClosed.Reason.AwaitingEnrollment -> GateReading.NotYet
        GateClosed.Reason.Departed, is GateClosed.Reason.LogStopped -> GateReading.Shut(GateClosed(self, reason))
    }

    /** Complete reservation [id], charging [actualCost] ([HeddleNode.complete]). */
    override fun complete(id: ReservationId, actualCost: Long): Unit = node.complete(id, actualCost)

    /** Cancel reservation [id] ([HeddleNode.cancel]). */
    override fun cancel(id: ReservationId): Unit = node.cancel(id)

    /** This peer's outstanding earmark at leaf [leaf] ([HeddleNode.earmarked]). */
    override fun earmarked(leaf: GroupId): Long = node.earmarked(leaf)

    /** Advertise this peer's per-edge appetite ([HeddleNode.advertise]). */
    public fun advertise(edge: AttachmentId, demand: Demand): Unit = node.advertise(edge, demand)

    /**
     * Run allocation rounds at [parent], delegating holdings toward demand ([HeddleNode.schedule]).
     * Answers what [HeddleNode.schedule] answers while the gate is open, or [GateClosed] —
     * delegating nothing — while the [isWritable] boot gate is closed.
     */
    public fun schedule(parent: GroupId): ScheduleOutcome =
        when (val reason = control.writeGateClosedBecause) {
            null -> node.schedule(parent)
            else -> GateClosed(self, reason)
        }

    /** The §8.2 bound metrics at [parent] ([HeddleNode.boundMetrics]). */
    public fun boundMetrics(parent: GroupId): BoundMetrics = node.boundMetrics(parent)

    /**
     * [parent]'s current virtual time on this peer ([HeddleNode.parentVirtualTime]) — an
     * **unfenced** read of the gossip-merged view, for diagnostics. A `null` is not by itself
     * evidence that [parent] has no children, and nothing needs it to be: seating is the
     * scheduler's [Gauge] bump, not something a caller carries into a record (issue #1752).
     */
    @Deprecated("A Rational read sticks at the ceiling once nothing rebases (design §7.1); read parentVirtualTimeWide(parent), a VirtualTime, instead.", ReplaceWith("parentVirtualTimeWide(parent)"))
    @Suppress("DEPRECATION")
    public fun parentVirtualTime(parent: GroupId): Rational? = node.parentVirtualTime(parent)

    /** [parentVirtualTime] as a [VirtualTime], exact and never held (design §7.1). */
    public fun parentVirtualTimeWide(parent: GroupId): VirtualTime? = node.parentVirtualTimeWide(parent)

    // ── control plane (design §9 — serialized through the Raft log) ──────────────────

    /**
     * Mint [amount] root supply to [holder], serialized through the log (design §9 #1). Suspends
     * until the act commits; a partitioned minority never returns (it can never reach quorum), so a
     * split can never both mint. Bound with [timeout] to surface a leader crash instead of hanging —
     * but a timeout only cancels the await, not the proposal: the act may still commit, and a fresh
     * `mint` call is a *new* act (a retried mint can double-mint), so resubmit only if a read confirms
     * the first did not land. Returns [ControlOutcome.Applied].
     *
     * The supply is credited at this node's configured root, which rides the committed act. If the
     * log already carries supply at a *different* root — i.e. this peer was configured with a root
     * its cluster does not share — the act is refused rather than applied, so a misconfiguration
     * surfaces as a [ControlOutcome.Conflict] instead of a second tree in one ledger (#1751).
     */
    public suspend fun mint(holder: ReplicaId, amount: Long, timeout: Duration? = null): ControlOutcome {
        require(amount >= 0L) { "mint amount must be non-negative, was $amount" }
        return control.submit(ControlCommand.Mint(root, holder, amount), timeout)
    }

    /**
     * Introduce a new attachment generation, serialized through the log
     * ([EntitlementLedger.prepare]).
     *
     * **This is the only way to create a generation, and it proposes no seat** (issue #1752).
     * There used to be a second entry point, `prepareNeutral`, which read [parentVirtualTime] here
     * and froze `⌈V⌉` into the committed bytes — and which therefore needed a `readIndex()`
     * authority fence and an applied-prefix freshness gate, because a proposer reading a view that
     * had not yet applied its siblings would otherwise freeze an origin seat that every peer then
     * applied permanently (issue #1713). A record no longer carries a seat, so a stale proposer's
     * `Prepare` is inert: the fence, both of its documented residuals — the unfenced *partial*-view
     * case, and the false refusal right after an election, when a withheld internal entry
     * legitimately leaves the applied prefix behind the fenced index — and the method itself are
     * all gone, rather than left as a name that still says "neutral" while doing nothing of the kind.
     *
     * Where the child starts competing is decided afterwards and by everybody: [schedule]'s seat
     * bump writes the [Gauge] at the front the edge is actually joining, on every peer that still
     * sees it unseated, and the componentwise join resolves those readings by `max` instead of
     * preserving one of them.
     *
     * The log still orders two concurrent proposals for one id **first-wins**, answering the loser
     * with a [ControlConflict.Refused] naming the bound id — that is about the record's *intent*
     * (its parent, child and weight), which two honest proposers can still disagree on.
     *
     * A record whose weight, alone under its parent, would put a product a pick forms out of `Long`,
     * or is too fine for one full lease (any denominator above 30,719 is, at any lease size), is
     * refused with a [ControlConflict.WeightBudget] (#3353), so it
     * never reaches the ledger.
     */
    public suspend fun prepare(record: AttachmentRecord, timeout: Duration? = null): ControlOutcome =
        control.submit(ControlCommand.Prepare(record), timeout)

    /**
     * Open delegation across [edge], serialized through the log (design §9 #2). The **reshape
     * serialization point**: if the log-order state already gives [edge]'s child a live inbound
     * generation, this act loses and returns [ControlOutcome.Conflict] with a
     * [ControlConflict.DualInbound]. It is refused with a [ControlConflict.WeightBudget] when
     * [edge]'s weight, beside the children already active at its parent in log order, would put a
     * product a pick forms out of `Long`, or make the set too fine for one full lease (#3353).
     */
    public suspend fun activate(edge: AttachmentId, timeout: Duration? = null): ControlOutcome =
        control.submit(ControlCommand.Activate(edge), timeout)

    /** Stop new delegation across [edge], serialized through the log ([EntitlementLedger.close]). */
    public suspend fun close(edge: AttachmentId, timeout: Duration? = null): ControlOutcome =
        control.submit(ControlCommand.Close(edge), timeout)

    /**
     * Retire [edge], serialized through the log ([EntitlementLedger.retire]). **Refused locally**
     * (before proposing, returning a [ControlConflict.Refused] at index [ControlOutcome.NOT_COMMITTED])
     * when the data-plane view shows the edge is not drained ([EdgeSummary.outstanding] `!= 0`):
     * retiring a non-drained edge would strand its outstanding entitlement, because a RETIRED edge
     * drops off the live lineage the data plane drains through. Once past the local drain check, the
     * committed retire is gated purely on the **log-order** lifecycle being CLOSING — a deterministic apply.
     * A PREPARED edge is refused here even though [EntitlementLedger.retire] takes an unused one (#3198):
     * a retire already in a log over a PREPARED edge was refused when it committed, and stays refused.
     *
     * **The local drain check is advisory, and a missed race strands entitlement.** If a peer's in-flight
     * `delegate` has not yet merged into this proposer's view, the check reads `outstanding == 0`, the retire
     * is admitted, and on the converged state the edge is RETIRED with entitlement still outstanding: a
     * [LedgerConflict.ClosureViolation], and the budget is stranded on a generation no longer on the live
     * lineage (`release` refuses a retired edge). Worse, once the raced child is **legally reparented** onto a
     * fresh inbound edge, [holdings] at the child derive **persistently negative** — a permanent
     * [LedgerConflict.PersistentNegativeHoldings] / [LedgerConflict.PerEdgeSafety] with zero real overspend
     * (issue #1665). The strand does **not** self-heal. [reconcile] re-homes it onto the child's live lineage
     * through the log — net inflow *and* any service already spent *through* the stranded edge — restoring
     * conservation and clearing the conflicts. Hand-offs made on the strand move with it; [reconcile] lists
     * the strands it refuses rather than move wrongly. Until reconciled it is the same safe stranding class
     * as a crashed peer's holdings (§8.1).
     */
    public suspend fun retire(edge: AttachmentId, timeout: Duration? = null): ControlOutcome {
        // Advisory local drain gate: refuse only a *clear* drain violation (outstanding > 0 in the
        // data-plane view). An edge the Quilter hasn't merged yet (null) goes to the log, where the
        // log-pure projection gates it on CLOSING.
        val ledger = node.ledger.value
        val outstanding = ledger.edge(edge)?.outstanding
        if (outstanding != null && outstanding != 0L) {
            return ControlOutcome.Conflict(
                ControlOutcome.NOT_COMMITTED,
                ControlConflict.Refused("retire refused locally: edge ${edge.value} not drained (outstanding=$outstanding)"),
            )
        }
        // Carry the proposer's observed drain witness so the committed RETIRED patch ships the drained
        // counters (a governed projection has empty counters), sparing laggards a transient false-fire.
        return control.submit(ControlCommand.Retire(edge, ledger.drainWitnessFor(edge)), timeout)
    }

    /**
     * Open the **quiesce barrier** over [edge], serialized through the log: every peer that applies it
     * marks [edge] locally unwritable and answers with its own final slot values
     * (`docs/heddle-ledger-relocation-design.md` §6.2). Refused unless [edge] is RETIRED in log order.
     *
     * This is the first half of [reconcile], which opens the barriers it needs itself — call it
     * directly only to fence an edge ahead of time. Idempotent, and a re-applied barrier deliberately
     * re-runs on every peer, which is how a restarted peer re-acks.
     *
     * Applied ≠ fenced: the acks arrive as their own committed acts afterwards. [pendingAcks] is the
     * read that tells you whom the barrier is still waiting on.
     */
    public suspend fun quiesce(edge: AttachmentId, timeout: Duration? = null): ControlOutcome =
        control.submit(ControlCommand.Quiesce(edge), timeout)

    /**
     * The replicas [edge]'s barrier is still waiting on — the set enrolled when the barrier committed,
     * minus those that have acked. `null` if [edge] has never been quiesced; empty once the fence is
     * complete and a [reconcile] can proceed.
     *
     * **The wait is deliberately hostage to every enrolled peer** (§6.5 residual 1). An unreachable
     * peer is *exactly* the peer that may hold an unreplicated reservation crossing [edge], so it is
     * the one promise the barrier cannot do without. A crashed peer therefore leaves relocation
     * refused until it returns and acks, or formally departs — this design trades the availability of
     * a rare recovery operation for its correctness, and stands by that trade. A peer whose
     * control log has stopped ([GateClosed.Reason.LogStopped]) can do neither, because
     * its acks and its [depart] are refused, so it blocks the fence until a build that can read the
     * entry recovers it. Use this to *see* the blockage; there is deliberately no way to proceed
     * without them.
     */
    public fun pendingAcks(edge: AttachmentId): Set<ReplicaId>? = control.pendingAcks(edge)

    /**
     * Reconcile the budget **stranded** on [child]'s RETIRED inbound edge(s) by re-homing everything
     * they carry — net inflow *and* already-charged service — onto [child]'s live inbound generation,
     * serialized through the log (design §9 #3, §5.4; issue #1665). It removes the permanent
     * [LedgerConflict.PersistentNegativeHoldings] / [LedgerConflict.PerEdgeSafety] /
     * [ClosureViolation][LedgerConflict.ClosureViolation] left by a raced advisory-[retire] followed by
     * a legal reparent.
     *
     * The move is **conserving**: it relocates already-minted units through counters that only ever
     * grow (a net decrease expressed as a second, cancelling counter), so `mintedTotal` is unchanged
     * and the global conservation identity is *restored*.
     *
     * ## This peer computes no magnitudes at all
     *
     * It opens a [quiesce] barrier over each of [child]'s RETIRED inbound edges and then proposes a
     * `Reconcile` carrying **only the child**. The patch is *derived at apply time*, on every peer, from
     * the per-peer finals the fence recorded in the log. That is what retires #1669's standing caveat —
     * "not a safety fence: magnitudes are read from this possibly stale view" — rather than carrying it
     * forever: the magnitude is now a deterministic function of the log prefix, so a lagged, deposed or
     * restarted proposer cannot commit a wrong one. The **through-service** case (`spent(s) != 0`),
     * carved out and refused since #1669, is un-gated by exactly this.
     *
     * ## Applied in two acts — expect to call it twice
     *
     * The barriers commit here; the acks are separate committed acts that land afterwards. So the
     * first call typically returns [ControlConflict.Refused] naming the replicas it is waiting on, and
     * the caller retries once [pendingAcks] is empty. Refusing rather than blocking is the deliberate
     * shape: the fence's completion is as available as the slowest enrolled peer, and a caller that
     * hung on it would be waiting inside a recovery path with no bound.
     *
     * The `readIndex()` leader-authority check is kept as a **cheap pre-propose courtesy** only — with
     * the magnitude derived at apply, a stale or deposed proposer's `Reconcile` is refused or correctly
     * derived at apply regardless (§6.2 step 4 corollary), so it is no longer load-bearing.
     *
     * **Refusals — [ControlConflict.Refused], fail-closed, nothing written.** No unique live inbound
     * edge; a RETIRED inbound edge that does not share the live edge's **parent** (§5.2's telescoping
     * precondition — reparenting across parents stays legal, re-homing a strand across one does not);
     * no RETIRED inbound edge; a barrier not yet open; a barrier still missing acks; nothing left
     * stranded (already reconciled); a replica whose acked finals show it returned more than it was
     * issued on a fenced edge; fenced edges that together cannot cover what was charged through them;
     * or a hand-off an earlier move carried whose donor has not acked
     * (`EntitlementLedger.relocationPatch` states each precondition). Hand-offs are not a refusal on
     * their own: the transfer rows on a fenced edge move with the strand (#2366). A refusal leaves the
     * conflicts standing — safe and recoverable — never a silent conservation break.
     */
    public suspend fun reconcile(child: GroupId, timeout: Duration? = null): ControlOutcome {
        // §9 #3 leader-authority courtesy check — cheap, and it keeps recovery driven from a node that
        // still holds quorum. No longer load-bearing: the apply-derived magnitude fences correctness.
        val fenced = runCatchingCancellable { control.fenceReadIndex() }
        if (fenced.isFailure) {
            return ControlOutcome.Conflict(
                ControlOutcome.NOT_COMMITTED,
                ControlConflict.Refused("reconcile refused: readIndex fence failed — recovery must be proposed by the current leader (§9 #3)"),
            )
        }
        // Open a barrier over every RETIRED inbound edge that does not have one, read off the LOG-PURE
        // projection (the same set the apply gate re-derives), never the gossip-merged data plane.
        for (edge in control.projectionSnapshot().retiredInboundEdges(child)) {
            if (control.pendingAcks(edge) == null) {
                val opened = quiesce(edge, timeout)
                // Not just a refusal: an indeterminate barrier must not be masked by the definite
                // refusal the Reconcile below would then draw, which says nothing about this act.
                if (opened !is ControlOutcome.Applied) return opened
            }
        }
        return control.submit(ControlCommand.Reconcile(child), timeout)
    }


    /**
     * Add [replica] to the **log-known roster**, serialized through the log — the set a later
     * barrier quantifies its acknowledgments over (`docs/heddle-ledger-relocation-design.md` §6.2).
     * Idempotent: enrolling an already-enrolled replica is [ControlOutcome.Applied].
     *
     * Any peer may enroll any replica, because enrolling only ever *enlarges* that set: a wrong
     * enroll makes a barrier wait for a promise that never comes (a liveness cost, and the same
     * class as an unreachable enrolled peer), never lets one complete without a promise it needed.
     *
     * **A peer must enroll before it authors any entitlement, and that is now structural.** The roster
     * is what makes "every writer has promised" a well-defined question; a replica that spends,
     * delegates, or completes without being enrolled is a writer no barrier is waiting for (§13.2).
     * So enrolling **self** is what opens this node's [isWritable] boot gate — until it returns
     * [ControlOutcome.Applied] here, [reserve] and [schedule] answer [GateClosed] and author nothing.
     *
     * It doubles as the §6.5.3 **boot-ordering** fence: [ControlOutcome.Applied] comes back only once
     * this peer's apply loop has applied the entry, and Raft applies in index order, so a peer that has
     * applied its own enroll has applied every entry before it — every quiesce mark this incarnation
     * lost to a restart is restored before the first mutator can run. Do it on **every** boot,
     * including a restart where the replica is already enrolled: the fold is then idempotent, but the
     * act still commits, still
     * applies, and opens the gate unless a later departure has already closed it, or this peer's
     * control log has stopped, in which case the call is refused without proposing
     * (and it is also what re-attaches a lost peer's detector, #1652).
     *
     * The gate opens on this run's own applied enroll and nothing else: a third party enrolling this
     * replica proves nothing about what this run has applied, and neither does an enroll an earlier
     * run left in the log. A [timeout] does not stop it opening: the entry may apply after this call
     * has thrown, and the gate opens then.
     */
    public suspend fun enroll(replica: ReplicaId, timeout: Duration? = null): ControlOutcome =
        control.submit(ControlCommand.Enroll(replica), timeout)

    /**
     * Remove **this peer** from the log-known roster, serialized through the log. Idempotent.
     *
     * There is deliberately no `depart(other)`: departing *shrinks* the ack set, which asserts the
     * departing replica will never author another counter slot — a promise about the future that
     * only the promiser can make (§6.1). The apply gate enforces it too, so a hand-built act from
     * another peer is refused with a [ControlConflict.Refused], identically on every peer.
     *
     * **Departing reclaims nothing.** Holdings and earmarks stay exactly where they are, on the
     * same terms as a crashed peer's (design §8.1 — v1 ships no automatic reclamation), so this is
     * a clean, voluntary exit and not a way to recover a lost peer's entitlement. It also does not
     * cancel this peer's *local, unreplicated* reservations: call it after quiescing local work,
     * or the peer keeps a promise it has already broken. Recovering an **absent** peer's authority
     * needs the fenced [revocation] seam, which v1 does not ship.
     *
     * Departing also closes this node's [isWritable] boot gate, unless a later self-[enroll] has
     * already reopened it: the gate follows log order, not return order. The promise a departure
     * makes is "I will never author another slot", and a node that kept writing after making it
     * would break the very quantifier the fence rests on. Re-[enroll] to become writable again.
     *
     * A [timeout] or a cancellation does not undo any of this. The act may already have applied, or
     * apply later, and the gate closes when it does, whether or not this call returned.
     */
    public suspend fun depart(timeout: Duration? = null): ControlOutcome =
        control.submit(ControlCommand.Depart(self), timeout)

    /**
     * The replicas enrolled as of the control log this peer has applied — the log-order membership
     * fact, not the seam's open, moment-to-moment peer set. Two peers that have applied the same
     * log prefix return the same set.
     */
    public fun enrolledReplicas(): Set<ReplicaId> = control.rosterSnapshot().enrolled

    /**
     * The `readIndex()`-fenced revocation seam (design §9 #3) — reclaiming a **crashed peer's** stranded
     * holdings remains **specified, not shipped** in v1 (part of #1602). The advisory-retire strand is a
     * distinct, log-serialized recovery: see [reconcile].     */
    public val revocation: RevocationSeam get() = control.revocation
}

/** A governed node's write gate as [HeddleNode]'s wait reads it on every try. */
internal sealed interface GateReading {

    /** The gate is open: try as the static node does. */
    data object Open : GateReading

    /** This run's own enroll has not applied yet: wait, as a short leaf does, and retry when it does. */
    data object NotYet : GateReading

    /** Closed by a departure or a log that has stopped: answer [answer], at once and to every waiter. */
    class Shut(val answer: GateClosed) : GateReading
}
