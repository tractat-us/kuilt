package us.tractat.kuilt.heddle

import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.StringFormat
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.math.plusOrNull

/**
 * How much supply a [LocalHeddle] keeps ahead of its leases, in rounds of capacity: one round is
 * every slot ([LocalHeddle.reconcileCapacity]) leased once at [LocalPolicy.defaultReservation].
 *
 * When an [LocalHeddle.acquire] or [LocalHeddle.extend] would leave the root holding less than
 * [lowWatermarkSlots] rounds, it first mints enough that the root still holds [targetSlots] rounds
 * after it. So a top-up runs about once per `targetSlots − lowWatermarkSlots` rounds of leases,
 * and the low watermark is the headroom kept for what is never refused: an overrun charged at
 * [LocalHeddle.complete], and an [LocalHeddle.admit]. Work beyond that headroom is still charged,
 * through a mint of its own. A top-up never carries the root's minted supply past the lifetime
 * watermark ([LocalHeddle.LIFETIME_HEADROOM]): it is trimmed there first, so the float is never
 * what refuses an acquire.
 *
 * @property lowWatermarkSlots the rounds of supply below which a top-up runs. Non-negative.
 * @property targetSlots the rounds of supply a top-up leaves. At least [lowWatermarkSlots].
 */
public data class SupplyPolicy(
    public val lowWatermarkSlots: Long = 1L,
    public val targetSlots: Long = 2L,
) {
    init {
        require(lowWatermarkSlots >= 0L) { "lowWatermarkSlots must be non-negative, was $lowWatermarkSlots" }
        require(targetSlots >= lowWatermarkSlots) {
            "targetSlots must be at least lowWatermarkSlots ($lowWatermarkSlots), was $targetSlots"
        }
    }
}

/**
 * How a [LocalHeddle] sizes a lease, how much idle credit a waking group keeps, and how far ahead
 * it mints supply.
 *
 * @property defaultReservation the cost a lease reserves when the caller passes no estimate, in the
 *   caller's cost unit (time, by convention: R2). Positive, and at most [LocalHeddle.MAX_RESERVATION].
 *   Size it at or a little below a typical job, never at the longest: a lease that settles under
 *   its reservation refunds the rest, and on average a refund is what moves a sibling (see "A
 *   wrong estimate" on [LocalHeddle]).
 * @property sleeperCredit the virtual-time credit a **clamped** waker may keep (design §10.6): a
 *   group this engine saw idle but never saw stop asking, one it first saw idle say. A group it
 *   saw stop comes back moved by its parent's net-service clock, and this credit
 *   does not apply to it, since it would only add credit (#3376). `0`, the default, keeps none.
 *   Non-negative, and at most [LocalHeddle.MAX_RESERVATION]: the credit a waker may keep is
 *   bounded by one lease (§10.6). A lease still open when its group is clamped adds none: the
 *   clamp lands the waker at the front plus what its open leases reserve, so what
 *   [LocalHeddle.complete] or [LocalHeddle.cancel] later hands back is its own refund (#3238).
 * @property supply how far ahead of its leases the engine mints supply.
 * @sample us.tractat.kuilt.heddle.sampleLocalLease
 */
public data class LocalPolicy(
    public val defaultReservation: Long,
    public val sleeperCredit: Long = 0L,
    public val supply: SupplyPolicy = SupplyPolicy(),
) {
    init {
        require(defaultReservation in 1L..LocalHeddle.MAX_RESERVATION) {
            "defaultReservation must be in 1..${LocalHeddle.MAX_RESERVATION}, was $defaultReservation"
        }
        require(sleeperCredit in 0L..LocalHeddle.MAX_RESERVATION) {
            "sleeperCredit must be in 0..${LocalHeddle.MAX_RESERVATION}, was $sleeperCredit"
        }
    }
}

/**
 * A lease's name: the [epoch] the engine that issued it was started with, and its place in that
 * engine's issue order. Ordered by epoch, then by [seq].
 */
public data class LeaseId(public val epoch: Long, public val seq: Long) : Comparable<LeaseId> {
    override fun compareTo(other: LeaseId): Int =
        compareValuesBy(this, other, LeaseId::epoch, LeaseId::seq)
}

/**
 * How far a [LocalHeddle] has come: the [epoch] it was started with, and how many calls that can
 * change it have returned since, [count]. Ordered by epoch, then by count, like a [LeaseId].
 *
 * Two revisions that are equal mean the engine has not changed in between, so a caller can skip
 * work whose inputs include the engine with one comparison, before copying anything. The converse
 * does not hold: a call that changed nothing may still have moved it.
 *
 * It is not persisted. A restored engine counts from zero again, under the higher epoch
 * [LocalHeddle.restore] requires, so its revision is above every one the persisted engine had, and
 * a caller holding one across a restart still sees a change. Two engines started under the same
 * epoch can repeat each other's revisions, as they repeat each other's lease ids.
 *
 * @sample us.tractat.kuilt.heddle.sampleRevision
 */
public data class LocalHeddleRevision(public val epoch: Long, public val count: Long) : Comparable<LocalHeddleRevision> {
    override fun compareTo(other: LocalHeddleRevision): Int =
        compareValuesBy(this, other, LocalHeddleRevision::epoch, LocalHeddleRevision::count)
}

/**
 * One open lease: one slot of work running for [leaf].
 *
 * @property reserved the cost delegated to it so far: its reservation plus every extension, less
 *   every [LocalHeddle.shrink]. `0` for a lease [LocalHeddle.admit] opened past the lifetime limit,
 *   which reserved nothing, and for one shrunk by all it reserved. A lease at `0` is still open, and
 *   a removal of its lane still waits on it.
 * @property startedAt when the work started, as the caller reported it, in the cost unit. Stored
 *   and handed back, never read by a pick: two runs that differ only in start times make the same
 *   picks.
 */
public data class Lease(
    public val id: LeaseId,
    public val leaf: GroupId,
    public val reserved: Long,
    public val startedAt: Long,
)

/**
 * A [LocalHeddle]'s state, as one immutable value: once taken, safe to read or hand to another
 * thread without the caller's scheduling lock. What a restart needs is [LocalHeddleSnapshot], taken
 * by [LocalHeddle.persist]; this is the status view.
 *
 * Mints need no counter: each epoch writes one mint record, `local#<epoch>`, whose amount is the
 * epoch's running total, read back off the [ledger].
 *
 * @property leases every open lease, in [LeaseId] order.
 * @property allocatorMemory the fair-share allocator's wake memory, which a restart must keep for
 *   the next pick to be the one this engine would have made.
 */
public data class LocalHeddleState(
    public val ledger: EntitlementLedger,
    public val leases: List<Lease>,
    public val epoch: Long,
    public val allocatorMemory: AllocatorMemory,
)

/**
 * What [LocalHeddle.acquire] did.
 *
 * @sample us.tractat.kuilt.heddle.sampleRefusals
 */
public sealed interface AcquireOutcome {
    /** A lease was opened. */
    public data class Acquired(public val lease: Lease) : AcquireOutcome, AdmitOutcome

    /**
     * No leaf was eligible for this slot: the eligible set was empty, or every leaf in it a pick
     * could end at is beneath a node at its concurrency ceiling ([Topology.Node.maxConcurrent];
     * see "Ceilings" on [LocalHeddle]). [LocalHeddle.explain] names that node for each such leaf,
     * as [WaitExplanation.AtCeiling]. Nothing changed, the wake memory included.
     */
    public data object NothingEligible : AcquireOutcome

    /**
     * The root holds less than the reservation, and no capacity is reconciled to top it up
     * ([LocalHeddle.reconcileCapacity]). Nothing changed.
     */
    public data object SupplyExhausted : AcquireOutcome

    /**
     * No lineage of ACTIVE edges leads from the root to an eligible leaf, or to the admitted one. A
     * group mid-reshape, a leaf behind a closing edge, a name that is not a leaf, and a group the
     * topology does not declare leasable all land here (see "What a lease ends at" on
     * [LocalHeddle]). Nothing changed, and nothing was charged.
     *
     * From [LocalHeddle.acquire], [at] is always the root: a pick only goes down an edge that leads
     * to a group the descent can stop at, so once it leaves the root it cannot fail. From
     * [LocalHeddle.admit], [at] is the leaf that was named.
     */
    public data class NoLiveLineage(public val at: GroupId) : AcquireOutcome, AdmitOutcome

    /**
     * The reservation would carry a lifetime counter past the watermark, `Long.MAX_VALUE` less
     * [LocalHeddle.LIFETIME_HEADROOM] (see "The lifetime limit" on [LocalHeddle]): the effective
     * issuance of the edge the pick chose below [parent], or, with [parent] the root, the root's
     * minted supply, when the root cannot fund the reservation without minting past it. Nothing
     * changed but the wake memory, as for [NoLiveLineage].
     *
     * The refusal belongs to the path, not to [parent]: a sibling whose own edge has room is still
     * picked when the full lane is not eligible. While the full lane is eligible and next in line,
     * every acquire there answers this again, since a refusal moves no position. Leave the work
     * queued. [LocalHeddle.explain] names [parent] for a leaf behind it, as
     * [WaitExplanation.LifetimeExhausted].
     */
    public data class LifetimeExhausted(public val parent: GroupId) : AcquireOutcome
}

/**
 * What [LocalHeddle.admit] did: [AcquireOutcome.Acquired] or [AcquireOutcome.NoLiveLineage]. It
 * shares those two arms with [AcquireOutcome] and has no other, since an admission makes no pick
 * and is never refused for supply or for the lifetime limit: work already started is charged.
 */
public sealed interface AdmitOutcome

/**
 * What [LocalHeddle.reconcileLeases] found: the two ways the caller's running work and the
 * engine's open leases can disagree. Both lists are in [LeaseId] order.
 *
 * @property orphaned every open lease the caller did not name as live: work that is no longer
 *   running, and was never completed or cancelled.
 * @property unknown every id the caller named as live that the engine holds no open lease for,
 *   from this epoch or another.
 */
public data class LeaseReconciliation(
    public val orphaned: List<Orphan>,
    public val unknown: List<LeaseId>,
) {
    /**
     * An open lease whose work is no longer running, and how long it ran.
     *
     * @property elapsed `now − lease.startedAt` in the cost unit, or `0` when the caller's clock
     *   went back, say across a restart.
     */
    public data class Orphan(public val lease: Lease, public val elapsed: Long) {
        init {
            require(elapsed >= 0L) { "elapsed must be non-negative, was $elapsed" }
        }

        /**
         * What the engine handed this lease and it kept: its reservation plus every extension, less
         * every [LocalHeddle.shrink], [Lease.reserved]. A shrunk orphan's [defaultSettlement] is so
         * capped at its shrunk size, `0` for one shrunk whole.
         */
        public val granted: Long get() = lease.reserved

        /**
         * The documented settlement, `min(elapsed, granted)`: charge the time it ran, but no more
         * than it was granted, since a dead piece of work's overrun cannot be verified. A caller
         * with evidence of a longer run may [LocalHeddle.complete] it at more.
         */
        public val defaultSettlement: Long get() = minOf(elapsed, granted)
    }
}

/**
 * What [LocalHeddle.extend], [LocalHeddle.shrink], [LocalHeddle.complete] or [LocalHeddle.cancel] did.
 *
 * @sample us.tractat.kuilt.heddle.sampleRefusals
 */
public sealed interface LeaseOutcome {
    /**
     * The operation applied. [charged] is the cost the ledger recorded for the lease, and [overrun]
     * how much of the cost lay beyond the reservation. [unrecorded] is what the ledger recorded on
     * no edge, so `charged + unrecorded` is the cost a [LocalHeddle.complete] was given.
     *
     * [unrecorded] is `0` but in two cases. At [LocalHeddle.complete], it is an overrun with nowhere
     * to be charged: the root's own child edge on the path is draining (see "A draining path" on
     * [LocalHeddle]), or the overrun is above [LocalHeddle.MAX_RECORDED_OVERRUN], or no edge of the
     * path has room for it in whole, or the root cannot fund it in whole, within `Long` (see "The
     * lifetime limit"). At [LocalHeddle.extend], it is an extension that does not fit a lifetime
     * counter: the whole amount, with nothing changed, the lease and the wake memory included. The
     * work goes on, and [LocalHeddle.complete] charges its cost as an overrun.
     *
     * So the two do not mean the same thing. At [LocalHeddle.complete] [unrecorded] is cost that was
     * spent and is recorded nowhere; at [LocalHeddle.extend] it is a reservation that was not made,
     * and no cost at all. That work's cost arrives at its [LocalHeddle.complete], so a caller summing
     * [unrecorded] over both calls counts it twice. Sum it over completions only.
     *
     * All three are `0` for a cancel, a shrink, and an extend that landed.
     */
    public data class Done(public val charged: Long, public val overrun: Long, public val unrecorded: Long) : LeaseOutcome

    /**
     * An extend the root could not fund, with no capacity reconciled to top it up
     * ([LocalHeddle.reconcileCapacity]). The lease and the ledger are unchanged.
     */
    public data object SupplyExhausted : LeaseOutcome

    /**
     * An extend refused because the lease's path is draining: [edge], the first edge of it below the
     * root that is no longer ACTIVE, takes no new delegation (a reload is removing it). The lease and
     * the ledger are unchanged. The lease still settles: [LocalHeddle.complete] and
     * [LocalHeddle.cancel] are never refused.
     */
    public data class PathDraining(public val edge: AttachmentId) : LeaseOutcome

    /** No open lease has this id, and it is from this engine's own epoch. Nothing changed. */
    public data object Unknown : LeaseOutcome

    /** No open lease has this id, and it is from another epoch than [currentEpoch]. Nothing changed. */
    public data class Stale(public val currentEpoch: Long) : LeaseOutcome
}

/**
 * A fair-share scheduler for one process: it decides which group's work runs in each free slot,
 * so that over time each group gets the share its weight promises, and it keeps the books on what
 * each one actually used.
 *
 * Each slot is a **lease**. When a slot frees, ask [acquire] who goes next: it picks one leaf of
 * the tree and reserves an estimated cost for it. When the work finishes, [complete] charges what
 * it really cost and hands back what it did not use. Cost is time, by convention, in whatever unit
 * the caller counts in. A lease that runs long is [extend]ed, or charged its overrun at the end;
 * a charge is never refused. Work another scheduler already started is [admit]ted, with no pick.
 * A job shorter than the slot's reservation is [shrink]ed straight after the pick, as if the lease
 * had been opened at its size.
 * Every call that charges, [admit], [extend] and [complete], takes the waiting set, and the wake
 * memory observes it as a pick would have before the charge lands (#3471).
 *
 * Start one with [fromTopology], and change the tree while it runs with [apply]: a reload is one
 * unit, a reweight moves the leases open under it onto the new edge, and a removal drains (see
 * [apply]). Attached children come and go with [attach] and [detach].
 *
 * ## How a pick works
 *
 * [acquire] walks down from [root], and at each group makes one EEVDF pick among the children
 * that lead to an eligible leaf ([FairShareAllocator.pickChild]), then delegates the reservation
 * down to the child it picked. "Lead to" is strict: a child counts only when a lineage of ACTIVE
 * edges runs from it down to an eligible leaf, so a subtree whose only leaf sits behind a closing
 * edge is never picked in place of a sibling that can run. The deadline it orders by is
 * `ev + reservation / weight`, and every candidate in one pick shares this slot's reservation: it
 * is EEVDF by the slot's request length, so between two children that request alike, the one
 * further behind goes first. Two sets steer it, and they are different on purpose:
 * - **waiting** is every leaf with work queued that a descent could reach: a leaf behind ACTIVE
 *   edges, the same test the pick applies. It decides who is competing, which is what seats a new
 *   group at its parent's front and what tells a group returning from idle apart from one that
 *   never left.
 * - **eligible** is the waiting leaves this particular slot can run. Only they can be picked.
 *
 * A group that is waiting and reachable but cannot run on this slot keeps its claim: it is not
 * idle, so the next slot it can run on does not clamp it as a waker. Work no descent can reach is
 * a different case and counts as **idle**, even if the caller lists it as waiting: a leaf whose
 * only route crosses a closing edge, or a named group that has gained an ACTIVE child. A subtree
 * holding only such work is observed idle, so it banks no credit through the reshape window
 * (design §10.5): when it can be reached again, say because a new child under it activates, it
 * comes back by its parent's clock, as far ahead or behind as it was when it was cut off, rather
 * than owed the slots it could not have used (§7.2, #3376). One this engine never saw leave is
 * clamped as a waker.
 *
 * ## A wrong estimate
 *
 * An open lease counts at its reservation. A wrong estimate reorders picks and never changes a
 * charge. Reserve at or below the cost and [extend]: a refund is what can move a sibling.
 *
 * A pick delegates the reservation down the lease's path, so while the lease is open every group on
 * it carries the estimate, not the cost. [complete] then charges the leaf exactly the cost it is
 * given, extending an overrun or handing the unused remainder back up the path, so a leaf's spend
 * is the sum of the costs its completions reported, whatever was reserved. What the estimate did
 * change is the picks made while the lease was open. A lane that reserves low looks cheaper than it
 * is and can win a pick it should not, and one that reserves high loses one. Where each job waits
 * on the one before, those picks lean the lane's share: on an ensemble of 48 closed-loop rigs at one
 * level, by about 0.01 on average, towards the lane that reserves low.
 *
 * A refund is what reaches an honest sibling. The parent's net-service clock counted the open
 * reservation at the weight of everyone asking, and the refund lands at the weight of whoever is
 * still asking, so a lease that settles under its reservation while a sibling is away moves that
 * sibling (#3376). On an ensemble of 54 two-level rigs, a lane that reserves four times the cost on
 * the job that empties its queue gains about 0.045 and costs its honest sibling about 0.03 on
 * average; reserving 1 and extending as it runs, it costs the sibling about 0.003. That holds for
 * the means only. One rig's sibling can lose about as much beside a lane that reserves low: 0.0805
 * at worst beside one reserving a quarter of the cost, against 0.0844 beside the refund.
 *
 * So size [LocalPolicy.defaultReservation] at or a little below a typical job, never at the
 * longest: an estimate that runs short is corrected by [extend] or by the overrun at [complete],
 * and neither hands anything back. Pass a `reservation` per [acquire] when the lane's history gives
 * a better one, and [extend] a lease that reaches what it holds.
 *
 * ## What a lease ends at
 *
 * A lease ends only at a **leasable** group: a leaf (no ACTIVE child edge) that the topology
 * declares a lane, or an attached child whose template carries no template of its own. Being a leaf
 * is not enough. A group whose children are all inactive reads as a leaf in the ledger, and only the
 * topology can tell a lane from a group that has nothing attached right now, such as a group with a
 * template before its first child is attached, or an attached repository before its first author is.
 * That group is never leased, and work named at it is never wanted.
 * The pick's terminal, the lift of [acquire]'s two sets into demand, [admit], [explain] and
 * [entitlement] read this one predicate, so none of them can accept a group the others refuse.
 *
 * ## Ceilings
 *
 * A node of the topology may carry a ceiling, [Topology.Node.maxConcurrent]: the most leases open
 * beneath it at once. A lease counts at every group its path passes through, a draining one
 * included. Before a pick builds its demand views, every leaf beneath a group at its ceiling is
 * dropped from the eligible set, so the pick goes to a sibling, and kept in the waiting set, so the
 * capped group stays demanding at its parent (#3835). It falls behind while it is picked for
 * nothing, so once a lease beneath it closes the freed slot comes back to it, and a group whose own
 * ceiling binds holds that ceiling for as long as it has work. It is kept no further behind its
 * siblings than its work in flight and one reservation, so however the ceiling stops binding there
 * is no burst to pay out (design §10.6). A ceiling of `0` pauses everything beneath it. When every eligible leaf is capped, [acquire]
 * returns [AcquireOutcome.NothingEligible]. [previewPicks] filters the same way, counting the
 * leases already open and the ones a preview opens; [explain] tells a capped leaf
 * [WaitExplanation.AtCeiling], naming the capped group nearest the root; and [entitlement] owes a
 * capped leaf nothing, so its siblings share its slots. The count is derived from the open
 * leases on every call, so a ceiling persists nothing and a reload that changes only ceilings
 * changes no edge. [admit], [extend], [complete] and [apply] charge work that is already running,
 * so no ceiling refuses them, and lowering one preempts nothing.
 *
 * ## Asking why
 *
 * [explain] says why a leaf is not what the next [acquire] picks, or that it is, by running that
 * very pick on a throwaway copy of the engine. [entitlement] says what share of the slots the leaf
 * is owed while the waiting set holds still. Neither changes anything.
 *
 * ## Every delegation is seated first
 *
 * Delegating down an edge that has no virtual-time gauge yet would seat it at its own origin, for
 * good: a permanent lifetime credit (#1752). So every delegation this engine makes, picked or not,
 * goes through one helper that seats an unseated edge at its parent's front first. A pick seats
 * the parent's newborns itself; [admit], [extend] and an overrun at [complete] rely on the helper.
 *
 * ## All or nothing
 *
 * Every call that changes the engine runs on a working copy of its whole state (ledger, open
 * leases, wake memory, capacity) and the engine keeps that copy only when the call returns. So a
 * call that **throws** changes nothing, whatever it throws: the engine reads, and its [persist]ed
 * snapshot encodes, exactly as before, and the next call starts clean. A whole reload is one
 * operation, however many children it changes.
 *
 * The copy costs one copy of the open leases and of the wake memory per call.
 *
 * **The ordinary refusals keep one change, the allocator's wake memory.** An [acquire] refused with
 * [AcquireOutcome.NoLiveLineage] leaves the ledger as it was, but the pick it tried at the root
 * observed who was waiting, and forgetting that would treat the next observation as the first. So
 * does the `NoLiveLineage` of the [admit] overload that takes a waiting set, which observes it at
 * the root.
 *
 * ## Supply
 *
 * Supply is minted at [root], and the engine mints its own: tell it how many slots you run with
 * [reconcileCapacity], and [acquire] and [extend] top the root up inside the same operation
 * whenever it would fall below [LocalPolicy.supply]'s low watermark, so supply never runs out
 * between calls to it. The top-up is part of the operation: one that is refused leaves none
 * behind. Until a capacity is reconciled nothing is minted ahead, and [acquire] and [extend] are
 * refused with a `SupplyExhausted` outcome when the root holds less than they need. [complete]
 * and [admit] are never refused: work that already ran or already started is charged, so when
 * the root is short they mint the shortfall. The low watermark is the headroom that keeps them
 * from needing to.
 *
 * Every mint of an epoch, top-ups included, rewrites one record carrying the epoch's running
 * total, so the ledger keeps one mint record per epoch however much it serves.
 *
 * ## Reconciling leases
 *
 * [reconcileLeases] compares the open leases with the work the caller still has running and
 * reports both directions: orphans, open leases whose work is gone, each with how long it ran
 * from its `startedAt`; and live ids the engine holds no lease for. It changes nothing. Settle an
 * orphan with [complete], by default at [LeaseReconciliation.Orphan.defaultSettlement].
 *
 * ## Persisting
 *
 * [persist] takes a [LocalHeddleSnapshot], everything a restart needs, and [restore] starts an
 * engine from one under a later epoch: every open lease is valid again under its old id, the
 * topology last applied is the one it leases by, and the next pick is the one this engine would
 * have made. Encode the snapshot as JSON or CBOR;
 * [decode] reads it back and names an unsupported version or corrupt bytes rather than throwing.
 * After a [restore], settle what did not survive the restart with [reconcileLeases].
 *
 * ## A draining path
 *
 * A reload can close an edge on an open lease's path. Nothing new crosses a closing edge, so an
 * [extend] there returns [LeaseOutcome.PathDraining] and changes nothing. A [complete] still
 * settles: what was reserved is charged at the leaf as usual, and an overrun, which would need a
 * new delegation, is charged instead at the deepest group of the path still reached through ACTIVE
 * edges from the root. That group's own edge advances by the overrun, which is the fairness that
 * still matters, since a closing edge is never picked again. When the root's own child edge is the
 * closing one there is no such group below the root, and the ledger has no counter for spend at
 * the root, so the overrun is recorded on no edge, and [LeaseOutcome.Done.unrecorded] reports it
 * (#3493).
 *
 * ## The lifetime limit
 *
 * Two counters the ledger keeps in `Long` grow for as long as the engine runs, in cost units: an
 * edge's issuance, which counts every reservation, extension and overrun that crosses it, and the
 * root's minted supply, the sum of every epoch's mint record. Two weight-1 lanes at
 * [MAX_RESERVATION], charged in full, reach `Long.MAX_VALUE` after about 524,000 leases. So a pick
 * keeps [LIFETIME_HEADROOM] in hand: [acquire] answers [AcquireOutcome.LifetimeExhausted] rather
 * than carry either counter past `Long.MAX_VALUE − LIFETIME_HEADROOM`, and changes nothing but the
 * wake memory. That run then ends in the refusal after 507,903 leases.
 *
 * Work already running is never refused for it, and no call throws at it. [admit], [extend] and
 * [complete] use the headroom, up to `Long.MAX_VALUE` itself, and a charge that still does not fit
 * is recorded whole or not at all, never in part:
 * - an overrun at [complete] goes down the path as far as every edge has room for it in whole,
 *   and is charged at the deepest group it reaches, as on a draining path. An overrun above
 *   [MAX_RECORDED_OVERRUN], what the root cannot fund in whole, and what no edge has room for are
 *   reported in [LeaseOutcome.Done.unrecorded];
 * - an [admit] that does not fit reserves nothing, and changes nothing but the lease it opens,
 *   with [Lease.reserved] `0`, so the cost arrives as an overrun when it completes;
 * - an [extend] that does not fit changes nothing, the wake memory included, and answers
 *   [LeaseOutcome.Done] with the whole amount [LeaseOutcome.Done.unrecorded]. [explain] answers
 *   [WaitExplanation.LifetimeExhausted] for a leaf behind a full counter.
 *
 * A charge left unrecorded is service the lane's position does not show: credit, on the favour
 * side, but credit that cannot be spent on a pick, since the only way to spend it is an [acquire]
 * across the full counter, which is refused. The headroom holds 16,384 charges of
 * [MAX_RESERVATION] after a counter's last [acquire]; past that a charge is reported rather than
 * recorded. One absurd cost cannot end an engine: an overrun above [MAX_RECORDED_OVERRUN], half the
 * headroom, is recorded nowhere, so `complete(lease, Long.MAX_VALUE)` reports its overrun and the
 * next [acquire] leases, on a young engine as on an old one. An overrun within the cap leaves a
 * counter past the watermark only when that counter was already within the cap of it.
 *
 * ## What it does not do
 *
 * It reads no clock and draws no random number: every time is a number the caller passes in, and
 * every output is ordered by id, so a replay of the same calls gives the same picks on every
 * target. It owns no concurrency either — call [acquire] once per free slot.
 *
 * **Not thread-safe.** One engine has one writer, and the caller serializes calls to it, [snapshot]
 * included: taking one reads the engine's own maps. The value it returns is immutable, so a reader
 * that must not hold the caller's lock is handed a snapshot taken under it.
 *
 * ## Failure surface
 *
 * Nothing suspends and nothing times out. An argument out of range throws
 * [IllegalArgumentException], a reservation or extension above [MAX_RESERVATION] included.
 *
 * Arithmetic that would leave `Long` throws [ArithmeticException] rather than wrapping. An edge's
 * **position**, its service in ticks of 1/16 of a unit, is 128-bit, and every pick orders the full
 * position, so no position refuses a pick: a position only counts up from the edge's start, and
 * nothing rebases it (#3472). Positions are whole ticks, so no join can grow a denominator (#3313, #3231), and nothing narrows
 * one on its way to a comparison. What bounds an engine's lifetime instead is the `Long` counters
 * the ledger keeps, and no call throws at them (see "The lifetime limit").
 *
 * An edge's position also has a **ceiling**, `Long.MAX_VALUE` less room for one [MAX_RESERVATION]
 * lease, divided by its weight's denominator: the highest position the public virtual-time reads
 * report exactly. Past it they report the ceiling, the penalty side. Nothing brings a busy
 * parent's positions back down (#3472), so a long-running one passes its ceiling, and only those
 * reads saturate: every pick, seat and wake clamp orders the wide position exactly. A newborn is
 * seated at the front, a clamped waker at the front plus what its open leases reserve, less its
 * sleeper credit (#3238), and a returner where its parent's net-service clock puts it. The ceiling is measured net of returns, so returned
 * service never reaches it (#3360). A weight set so fine that one full lease could carry a child
 * past its ceiling is refused at [apply] (#3353).
 *
 * Nothing is narrowed on the way to a pick, a seat or a wake clamp, so each is taken against the
 * exact front, and nothing an understated front would have handed out is kept as credit (#3353).
 *
 * The diagnostics still answer in exact [Rational]s, which are `Long` over `Long`. Those can throw
 * [ArithmeticException]: [explain]'s [WaitExplanation.BehindAtLevel] fronts, whose numerator
 * carries the least common multiple of the sibling weights' denominators, and [entitlement]. Each
 * position in them is first held inside its window, so a child past its ceiling reads the ceiling
 * there.
 *
 * [apply] keeps the weight arithmetic in range the same way: a reload whose weights would put one
 * parent's products of numerators and denominators out of `Long` refuses that child with a
 * [StepRefusal.Refused], and its siblings land. So does one too fine for a full lease: keep every
 * weight's denominator at or below 30,719 (#3353). The limit holds at any lease size, because it is
 * sized for the largest lease, [MAX_RESERVATION]. It is necessary, not sufficient: several fine
 * weights whose denominators share no factor are refused below it too. Refused so, a group the
 * reload adds takes every group beneath it out with it, each a [StepRefusal.Refused] of its own, so
 * no lane activates below a group the root cannot reach (#3466); a running group whose reweight is
 * refused keeps its old edge, and what is beneath it. A reload refuses the
 * sibling whose activation tips the set over, and siblings activate in id order, so of two new
 * siblings that fit alone but not together, the one whose id sorts last is refused. A boot, which
 * has no previous tree to keep, leaves out their parent and everything beneath it instead (see
 * [fromTopology]).
 *
 * A state the engine's own invariants rule out throws [IllegalStateException]: that is a bug in
 * the engine, or a ledger conflict the engine did not create, such as two live inbound edges into
 * one group, a divergent record, or a cycle on a lease's path (#1737). [apply] never leaves one on
 * an open lease's path: before it swaps a reload in, it checks that every open lease's path is its
 * leaf's one live lineage. A boot throws neither: [fromTopology] reports a set of weights that
 * does not fit in [Boot.result], and leaves out the group that holds it.
 *
 * @sample us.tractat.kuilt.heddle.sampleLocalLease
 * @sample us.tractat.kuilt.heddle.sampleFairShareQueue
 */
public class LocalHeddle private constructor(
    /** The tree's root: the group supply is minted at and every pick starts from. */
    public val root: GroupId,
    private val policy: LocalPolicy,
    /** The boot counter this engine issues lease ids under. */
    public val epoch: Long,
    ledger: EntitlementLedger,
    allocator: FairShareAllocator,
    leasable: Leasable,
    /**
     * Leases open beneath each capped group that this engine does not hold: the real engine's, when
     * this is the throwaway engine a [LocalHeddleView] plays its questions forward on. Empty for
     * every real engine. Never changes, so it lives outside [Core].
     */
    private val openElsewhere: Map<GroupId, Int> = emptyMap(),
    /**
     * Called after each level's pick, once the wake memory has moved and before the delegation: the
     * seam a test throws from to fail an [acquire] part-way, since no input reaches the invariant
     * checks there. `null` in every engine but the one [withAfterPickForTest] builds. Nullable
     * rather than a no-op lambda so the published classes carry no test hook: a lambda over a
     * value class compiles to a class of its own. Never changes, so it lives outside [Core].
     */
    private val afterPick: ((GroupId) -> Unit)? = null,
    /**
     * Whether [run]'s swap forgets ([forgetQuiesced]). `true` in every engine but the one
     * [keepingEverythingForTest] builds, which a test compares an engine that forgets against.
     * Never changes, so it lives outside [Core].
     */
    private val forgets: Boolean = true,
) {
    init {
        require(epoch >= 0L) { "epoch must be non-negative, was $epoch" }
    }

    /** The reservation an [acquire] makes when the caller names none: [LocalPolicy.defaultReservation]. */
    public val defaultReservation: Long get() = policy.defaultReservation

    /**
     * Everything a call can change, in one object, so that a call keeps all of it or none of it: see
     * [atomically]. A field of the engine that changes and is not in here would survive a throw.
     */
    private class Core(
        var ledger: EntitlementLedger,
        /** The wake memory lives in the allocator, so the allocator is state, not a collaborator. */
        val allocator: FairShareAllocator,
        /** What the topology lets a lease end at; see "What a lease ends at". Replaced by each [apply]. */
        var leasable: Leasable,
        /** Open leases by id. Looked up, never iterated without sorting. */
        val open: HashMap<LeaseId, OpenLease>,
        var nextSeq: Long,
        /** The capacity last reconciled, and the supply levels it sizes. */
        var capacity: Capacity,
        /** Mints [complete] and [admit] wrote to cover a shortfall at the root. */
        var forcedMints: Int,
        /**
         * Which state this is: see [LocalHeddle.revision]. Set when the Core is built; [atomically]
         * builds each next one.
         */
        val revision: LocalHeddleRevision,
    ) {
        /**
         * A working copy at [revision]: the ledger and leasable are immutable values; the two mutable
         * maps are copied.
         */
        fun fork(revision: LocalHeddleRevision): Core =
            Core(ledger, allocator.fork(), leasable, HashMap(open), nextSeq, capacity, forcedMints, revision)
    }

    private var core = Core(
        ledger, allocator, leasable, HashMap(), nextSeq = 0L, capacity = Capacity.NONE, forcedMints = 0,
        revision = LocalHeddleRevision(epoch, count = 0L),
    )

    /**
     * Run [block] on a working copy of [core], and keep the copy only if [block] returns. On a
     * throw, the committed state is put back with one assignment. The body reads and writes the
     * engine's fields as it would without this, because they all resolve through [core]. One swap of
     * one reference, rather than a restore per field, is what makes a forgotten field impossible:
     * there is nowhere else for one to live.
     *
     * The working copy carries the next [revision], so every call through here moves it however the
     * call returns, a non-local `return` included, and a throw puts it back with everything else.
     * Every call on a published engine that writes it runs through here, which is what makes this
     * the one place to move it; [restore] and [scratch] write only before the engine is handed out.
     * [Core.fork] takes the revision as an argument, so no other fork can move it by accident.
     */
    private inline fun <T> atomically(block: () -> T): T {
        val committed = core
        core = committed.fork(LocalHeddleRevision(epoch, committed.revision.count + 1))
        return try {
            block()
        } catch (failure: Throwable) {
            core = committed
            throw failure
        }
    }

    private var ledger: EntitlementLedger
        get() = core.ledger
        set(value) {
            core.ledger = value
        }
    internal val allocator: FairShareAllocator get() = core.allocator
    private var leasable: Leasable
        get() = core.leasable
        set(value) {
            core.leasable = value
        }
    private val open: HashMap<LeaseId, OpenLease> get() = core.open
    private var nextSeq: Long
        get() = core.nextSeq
        set(value) {
            core.nextSeq = value
        }
    private var capacity: Capacity
        get() = core.capacity
        set(value) {
            core.capacity = value
        }

    /** Mints [complete] and [admit] wrote to cover a shortfall at the root. */
    internal var forcedMints: Int
        get() = core.forcedMints
        private set(value) {
            core.forcedMints = value
        }

    /**
     * How far this engine has come: moved by every call that can change it, [acquire], [admit],
     * [extend], [shrink], [complete], [cancel], [reconcileCapacity], [apply], [attach] and [detach], whatever
     * the call returns, since a refused [acquire] may still move the wake memory. Never moved by a
     * read ([topology], [snapshot], [persist], [persistSince], [previewPicks], [previewApply], [explain],
     * [entitlement], [reconcileLeases]), nor by a call that throws, which changes nothing, nor by a
     * checked [apply] refused as [ApplyOutcome.TreeChanged], which reads [topology] and stops. Costs one
     * field read: compare it with the revision the last pass saw before copying anything.
     *
     * Read it as you read the rest of the engine, under the caller's scheduling lock. It is not
     * persisted: see [LocalHeddleRevision] for why a revision held across a restart still compares
     * correctly.
     *
     * @sample us.tractat.kuilt.heddle.sampleRevision
     */
    public val revision: LocalHeddleRevision get() = core.revision

    /**
     * The tree this engine runs: the one [fromTopology] booted, or the one [apply] was last given,
     * or after a [restore], the one the persisted engine ran. It is always equal to the
     * [LocalHeddleSnapshot.lastApplied] that [persist] writes. [attach] and [detach] leave it as it
     * is: an attached child is the ledger's, and the tree holds only its group's template.
     *
     * It is the tree last asked for, not a picture of the ledger. A group a boot or a reload left out
     * is in it as written, and a lane a reload removed is not, though its leases may still drain:
     * [ApplyResult] says what landed, and [Topology.diff] what is left between this tree and the
     * ledger.
     *
     * An admin page editing the tree reads it when the edit starts, and writes it out with
     * [Topology.toDocument] for the editor. Before applying, `startedFrom.changesTo(candidate)`
     * ([Topology.changesTo]) lists what the edit changes, and the checked [apply], given
     * `startedFrom`, applies only if nobody else applied a tree in between: it compares `startedFrom`
     * with this property. [revision] cannot tell that: every [acquire] moves it.
     *
     * Never absent, since every engine a caller can build has a tree. Reading it changes nothing and
     * does not move [revision]. Read it under the caller's scheduling lock, like the rest of the
     * engine. A [Topology] is immutable, so the value can be used off the lock.
     *
     * @sample us.tractat.kuilt.heddle.sampleRunningTopology
     */
    public val topology: Topology
        get() = checkNotNull((leasable as? Leasable.ByTopology)?.topology) {
            "an engine over a hand-built ledger has no topology: only a test builds one"
        }

    /** The engine's whole state, as an immutable value. Costs a sort of the open leases and of the wake memory. */
    public fun snapshot(): LocalHeddleState =
        LocalHeddleState(ledger, open.values.map { it.lease }.sortedBy { it.id }, epoch, allocator.memory)

    /**
     * Open one lease for the next slot: pick a leaf among [eligible] and reserve [reservation] for
     * it. [waiting] is every leaf with work queued, and must contain [eligible].
     *
     * A pick never reads [startedAt]; it is stored on the lease for the caller's own reconciling.
     *
     * Returns [AcquireOutcome.NothingEligible] when [eligible] is empty, or every leaf in it is
     * beneath a group at its ceiling (see "Ceilings"; a name no pick can end at is still
     * [AcquireOutcome.NoLiveLineage]), [AcquireOutcome.SupplyExhausted] when the root holds less than [reservation] and no capacity
     * is reconciled, [AcquireOutcome.NoLiveLineage] when no eligible leaf can be reached, and
     * [AcquireOutcome.LifetimeExhausted] when the reservation would carry a lifetime counter past
     * the watermark (see "The lifetime limit"). In each of those cases the ledger is unchanged,
     * with no top-up either; only the allocator's wake memory may have moved (see the class KDoc).
     *
     * @throws IllegalArgumentException when [reservation] is not in `1..`[MAX_RESERVATION], or
     *   [eligible] is not a subset of [waiting].
     * @sample us.tractat.kuilt.heddle.sampleLocalLease
     */
    public fun acquire(
        waiting: Set<GroupId>,
        eligible: Set<GroupId>,
        startedAt: Long,
        reservation: Long = policy.defaultReservation,
    ): AcquireOutcome = atomically {
        requireReservation("reservation", reservation)
        require(waiting.containsAll(eligible)) { "eligible must be a subset of waiting" }
        if (eligible.isEmpty()) return@atomically AcquireOutcome.NothingEligible
        val eligibleNow = belowCeilings(eligible)
        if (eligibleNow.isEmpty()) return@atomically AcquireOutcome.NothingEligible
        // Topped up on the working value only: a descent that then fails discards the mint with it.
        val base = when (val supply = fundedBase(reservation)) {
            is Supply.Funded -> supply.ledger
            Supply.Short -> return@atomically AcquireOutcome.SupplyExhausted
            Supply.Exhausted -> return@atomically AcquireOutcome.LifetimeExhausted(root)
        }
        when (val descent = descend(base, demands(base, waiting, eligibleNow, reservation), eligibleNow, reservation)) {
            is Descent.Refused -> AcquireOutcome.NoLiveLineage(descent.at)
            is Descent.Exhausted -> AcquireOutcome.LifetimeExhausted(descent.parent)
            is Descent.Reached -> {
                ledger = descent.ledger
                AcquireOutcome.Acquired(open(descent.leaf, descent.levels.map { it.edge }, reservation, startedAt))
            }
        }
    }

    /**
     * The pick [acquire] makes, on [base] and this engine's allocator: from [root], one
     * [FairShareAllocator.pickChild] per level and a delegation of [reservation] down the edge it
     * picked, until it reaches an eligible leaf. Every step lands on a local value; [base] is not
     * changed. Only the allocator's wake memory moves, which is why a [LocalHeddleView] runs it on a
     * throwaway engine.
     */
    internal fun descend(base: EntitlementLedger, demands: Demands, eligible: Set<GroupId>, reservation: Long): Descent {
        var local = base
        val levels = ArrayList<Level>()
        var group = root
        while (group !in eligible || !local.isLeasable(group)) {
            val pick = when (val step = allocator.pickChildStep(group, local, demands.waiting, demands.pick, demands.held)) {
                is FairShareAllocator.ChildStep.Picked -> step.pick
                FairShareAllocator.ChildStep.NoPick -> return Descent.Refused(group)
                // The seat and wake step there would pass the position limit (design §7.1).
                FairShareAllocator.ChildStep.PastLimit -> return Descent.Exhausted(group)
            }
            afterPick?.invoke(group)
            val grant = pick.grant
            val edge = grant.attachment
            // After the pick, so a full lane that is next in line stalls its parent rather than
            // being skipped for a sibling (#3475): a refusal moves nothing, so it is picked again.
            // Before the reservation check: within one reservation of `Long.MAX_VALUE` an edge's
            // saturated target trims its grant (#3707), and such an edge is always past the
            // watermark, so it answers `LifetimeExhausted` rather than throw.
            if (!pickFits(pick.ledger.effectiveIssuance(edge), reservation)) return Descent.Exhausted(group)
            check(grant.amount == reservation) {
                "picked ${edge.value} for ${grant.amount}, not the reservation $reservation"
            }
            levels += Level(group, pick.ledger, edge)
            local = checkNotNull(seatThenDelegate(pick.ledger, listOf(edge), reservation, demands.waiting)) {
                "the delegation of $reservation down ${edge.value}, just picked, was refused"
            }
            group = checkNotNull(local.record(edge)) { "picked edge ${edge.value} has no record" }.child
        }
        return Descent.Reached(local, group, levels)
    }

    /**
     * The ledger a pick of [reservation] runs on, or why the root cannot fund it. The one supply
     * check [acquire] and [explain] share, so the two cannot disagree about it. It reads the engine
     * and writes nothing: whatever it returns is only committed by the caller. It is topped up below
     * the low watermark ([supplied]), so an [explain] sees the supply the [acquire] would. A pick
     * mints no further than the lifetime watermark.
     */
    internal fun fundedBase(reservation: Long): Supply = supplied(ledger, reservation, pick = true)

    /**
     * How many leases are open beneath each capped group: this engine's own, by the child of every
     * edge on their paths, draining ones included, plus [openElsewhere]. Derived on each call, so a
     * ceiling keeps nothing of its own. Empty when the topology sets no ceiling.
     */
    internal fun openBeneath(): Map<GroupId, Int> =
        openElsewhere.plusCounts(ledger.openBeneath(open.values.asSequence().map { it.path }, leasable))

    /**
     * [eligible] without every leaf beneath a group at its ceiling, counted over this engine's open
     * leases ([openBeneath]): what a pick may end at. A name no pick can end at stays, so it is
     * still reported as it is with no ceiling. [eligible] itself when the topology sets no ceiling.
     * The one filter [acquire] and a [LocalHeddleView]'s questions share.
     *
     * Only the eligible set is filtered, never the waiting set (#3835). A group at its ceiling is
     * picked for nothing until a lease beneath it closes, but it still wants its slots, so it stays
     * demanding at its parent, as a leaf that is waiting but not eligible does. Counted idle there
     * instead, it was seen leaving while its own leases ran and came back by its parent's clock,
     * which had run at its siblings' rate while its own work was already charged: a reservation
     * ahead, so the slot its own lease freed went to a sibling, and a lane owed 1.5 slots of 2
     * under a ceiling of 1 got 0.46 of the service rather than 0.5. What it lags by while it holds
     * its ceiling is bounded at every step ([Demands.held], design §10.6).
     */
    internal fun belowCeilings(eligible: Set<GroupId>): Set<GroupId> =
        if (!leasable.hasCeilings) eligible else ledger.belowCeilings(eligible, openBeneath(), root, leasable)

    /**
     * This engine's state as a [LocalHeddleView], for the length of one call: the read-only
     * questions are answered there, so the engine and a view of its snapshot cannot disagree. It
     * hands over the live allocator, which the view only ever forks.
     */
    private fun view(): LocalHeddleView = viewOver(allocator)

    /**
     * This engine's state as a [LocalHeddleView] over [wakeMemory]: a fork, for a view that outlives
     * the call, such as the one a [WaitLine] keeps. Everything else it reads is a value.
     */
    private fun viewOver(wakeMemory: FairShareAllocator): LocalHeddleView =
        LocalHeddleView(root, policy, epoch, ledger, wakeMemory, capacity, leasable, openBeneath = openBeneath())

    /**
     * Charge work another scheduler already started at [leaf]: open a lease for it with no pick,
     * delegating [reservation] down the leaf's lineage, and leave the wake memory as
     * `acquire(waiting, eligible = {leaf})` would have (#3320). Never refused for supply, since the
     * work is already running; a shortfall at the root is minted.
     *
     * [waiting] is required, as it is on [extend] and [complete]: a charge is observed against who is
     * waiting now, never against who was last seen waiting (#3471). At each group down [leaf]'s
     * lineage it seats the newborns and clamps the wakers against [waiting], as that pick does, then
     * delegates [reservation] down the lineage without picking. The equivalence holds wherever that
     * acquire would lease; where it would be refused, this still charges.
     *
     * Nor is it refused at a concurrency ceiling (see "Ceilings"), so with ceilings set the
     * equivalence covers only a [leaf] with no group at its ceiling on its lineage. It observes
     * [waiting] as that acquire does, every leaf beneath a group at its ceiling still waiting, so
     * beside a capped sibling the two still agree. For a capped [leaf] they part: the acquire picks
     * nothing and returns [AcquireOutcome.NothingEligible], while this charges the work and observes
     * [leaf] as waiting, since it is running.
     *
     * Returns [AcquireOutcome.NoLiveLineage] when [leaf] is not leasable (the root, a group with an
     * active child, or a group the topology declares no lane: see "What a lease ends at"), or has no
     * lineage of active edges to the root. The ledger is then unchanged, but the wake memory has
     * observed [waiting] at the root, as the refused acquire's pick would have when the engine can
     * fund the reservation; where it cannot, that acquire returns [AcquireOutcome.SupplyExhausted]
     * and observes nothing.
     *
     * Never refused at the lifetime limit either (see "The lifetime limit"). A reservation that an
     * edge of the lineage has no room for within `Long`, or that the root cannot fund in whole, is
     * reserved nowhere: the lease opens with [Lease.reserved] `0`, nothing else changes, the wake
     * memory included, and its cost arrives at [complete] as an overrun.
     *
     * @throws IllegalArgumentException when [reservation] is not in `1..`[MAX_RESERVATION], or
     *   [leaf] is not in [waiting].
     * @sample us.tractat.kuilt.heddle.sampleAdmitExternal
     */
    public fun admit(
        leaf: GroupId,
        waiting: Set<GroupId>,
        startedAt: Long,
        reservation: Long = policy.defaultReservation,
    ): AdmitOutcome = atomically {
        requireReservation("reservation", reservation)
        require(leaf in waiting) { "leaf must be in waiting" }
        val base = ledger
        val seen = observedWaiting(base, waiting, running = leaf, reservation)
        if (!base.canEndAt(leaf)) {
            // The refused acquire's pick observes at the root before it finds nothing to pick.
            allocator.settle(root, base, seen.waiting, seen.held)
            return@atomically AcquireOutcome.NoLiveLineage(leaf)
        }
        val path = checkNotNull(base.lineageOf(leaf)) { "${leaf.value} can be reached but has no lineage" }

        // Whole or not at all (#3475): a reservation some counter has no room for reserves nothing,
        // and the cost arrives as an overrun at complete.
        val (funded, minted) = (if (base.roomFor(path, reservation)) fund(base, reservation) else null)
            ?: return@atomically AcquireOutcome.Acquired(open(leaf, path, reservation = 0L, startedAt))
        val delegated = observeAndDelegate(funded, path, reservation, seen)
        // An edge whose seat would pass the position limit has no room: the lease opens at zero (design §7.1).
        if (delegated.through < path.size) return@atomically AcquireOutcome.Acquired(open(leaf, path, reservation = 0L, startedAt))
        ledger = delegated.ledger
        forcedMints += minted
        AcquireOutcome.Acquired(open(leaf, path, reservation, startedAt))
    }

    /**
     * Reserve [amount] more for [lease], down the path it was opened on. Not a new pick.
     *
     * [waiting] is every leaf with work queued, as for [acquire]; the lease's own leaf counts as
     * waiting whatever [waiting] says, since its work is running and asking for more. It is observed
     * at every group down the path before the extension lands, so a sibling that has gone idle is
     * seen leaving before the extension moves its parent's clock, and comes back moved by it rather
     * than owed it (#3471).
     *
     * Returns [LeaseOutcome.PathDraining] when an edge of that path is no longer ACTIVE,
     * and [LeaseOutcome.SupplyExhausted] when the root holds less than [amount] and no capacity is
     * reconciled. Neither changes anything, the wake memory included.
     *
     * Never refused at the lifetime limit (see "The lifetime limit"): the work is running, so the
     * extension uses the headroom a pick keeps. One that an edge of the path has no room for within
     * `Long`, or that the root cannot fund in whole, answers [LeaseOutcome.Done] with
     * [LeaseOutcome.Done.unrecorded] the whole [amount], and changes nothing, the wake memory
     * included. Carry on: [complete] charges the cost as an overrun.
     *
     * @throws IllegalArgumentException when [amount] is not in `1..`[MAX_RESERVATION].
     * @sample us.tractat.kuilt.heddle.sampleBuildFarm
     */
    public fun extend(lease: LeaseId, amount: Long, waiting: Set<GroupId>): LeaseOutcome = atomically {
        requireReservation("extend amount", amount)
        val current = open[lease] ?: return@atomically missing(lease)
        val base = ledger
        base.firstNotActive(current.path)?.let { return@atomically LeaseOutcome.PathDraining(it) }
        val doesNotFit = LeaseOutcome.Done(charged = 0L, overrun = 0L, unrecorded = amount)
        val funded = when (val supply = supplied(base, amount, pick = false)) {
            is Supply.Funded -> supply.ledger
            Supply.Short -> return@atomically LeaseOutcome.SupplyExhausted
            Supply.Exhausted -> return@atomically doesNotFit
        }
        if (!base.roomFor(current.path, amount)) return@atomically doesNotFit
        // An edge no seat could be made for, which only a lease admitted at zero crosses (design §7.1).
        if (current.path.any { base.gauge(it) == null }) return@atomically doesNotFit
        val seen = observedWaiting(base, waiting, running = current.lease.leaf, amount)
        ledger = observeAndDelegate(funded, current.path, amount, seen).also {
            check(it.through == current.path.size) { "the extension of $lease down a seated path stopped at edge ${it.through}" }
        }.ledger
        open[lease] = current.copy(lease = current.lease.copy(reserved = checkedAdd(current.lease.reserved, amount)))
        LeaseOutcome.Done(charged = 0L, overrun = 0L, unrecorded = 0L)
    }

    /**
     * Close [lease] and charge its leaf [actualCost]. Beyond the reservation, the shortfall is
     * extended inline first (minted at the root if the root is short) and reported as the overrun;
     * below it, the unused remainder is handed back up the path. Never refused.
     *
     * **Work that held its slot settles here**, whether it finished, failed or was abandoned
     * part-way: [actualCost] is what it cost, by convention the time it held the slot, and the charge
     * is always the cost the caller reported. [cancel] is only for work that never ran.
     *
     * [waiting] is every leaf with work queued once this lease's work is done, as for [acquire]. An
     * overrun is a charge, so where there is one [waiting] is observed at every group the overrun
     * crosses before it lands, as [extend] observes it (#3471). The overrun is the running work's own
     * charge, so the lease's leaf counts as waiting for it whatever [waiting] says, as in [extend],
     * even when this was its last job. A completion within the reservation charges nothing new, so it
     * observes nothing.
     *
     * When an edge of the lease's path is no longer ACTIVE, an overrun cannot be delegated across
     * it. The reservation is still charged at the leaf, and the overrun is charged at the deepest
     * group of the path that ACTIVE edges still reach from the root (see "A draining path" in the
     * class KDoc). An edge with no room for the whole overrun within `Long` stops it the same way
     * (see "The lifetime limit"). Where no group below the root is reached, the overrun is above
     * [MAX_RECORDED_OVERRUN], or the root cannot fund it in whole, it is recorded nowhere and
     * reported in [LeaseOutcome.Done.unrecorded], with [LeaseOutcome.Done.charged] the cost less
     * that. The reservation is charged at the leaf either way, and nothing else changes.
     *
     * @throws IllegalArgumentException when [actualCost] is negative.
     * @sample us.tractat.kuilt.heddle.sampleLocalLease
     */
    public fun complete(lease: LeaseId, actualCost: Long, waiting: Set<GroupId>): LeaseOutcome = atomically {
        require(actualCost >= 0L) { "actualCost must be non-negative, was $actualCost" }
        val current = open[lease] ?: return@atomically missing(lease)
        val path = current.path
        val reserved = current.lease.reserved
        val overrun = maxOf(0L, actualCost - reserved)
        // Read while the lease still counts against its ceilings.
        val held = heldOn(current, lastWaiting = waiting + current.lease.leaf)
        // Where an overrun is delegated: the whole path while every edge is ACTIVE and has room for
        // it in whole, else the part above the first edge that is not or has not (#3475). Empty when
        // the root's own child edge is that edge.
        val reach = if (overrun == 0L) path else path.subList(0, ledger.firstClosedToIndex(path, overrun) ?: path.size)
        // An overrun above the cap is not funded, so it is recorded nowhere (#3475).
        val funding = if (overrun in 1L..MAX_RECORDED_OVERRUN && reach.isNotEmpty()) fund(ledger, overrun) else null
        // What the overrun is recorded down: [reach], unless it is above the cap or the root cannot
        // fund it in whole, when it is recorded nowhere. The lease still closes either way.
        var recorded = if (overrun > 0L && funding == null) emptyList() else reach
        var local = ledger
        var minted = 0
        if (funding != null) {
            val seen = observedWaiting(local, waiting, running = current.lease.leaf, overrun)
            val delegated = observeAndDelegate(funding.first, recorded, overrun, seen)
            // An edge no seat could be made for stops the overrun above it (design §7.1).
            recorded = recorded.subList(0, delegated.through)
            if (recorded.isNotEmpty()) {
                minted = funding.second
                local = delegated.ledger
            }
        }
        val unrecorded = if (overrun > 0L && recorded.isEmpty()) overrun else 0L
        val toLeaf = recorded.size == path.size
        // What the leaf holds for this lease, and what of it is charged there; the rest goes back up.
        val atLeafHeld = if (toLeaf) checkedAdd(reserved, overrun) else reserved
        val atLeafCharged = if (toLeaf) actualCost else reserved
        local = spendOrFail(local, path, atLeafCharged)
        if (!toLeaf && recorded.isNotEmpty()) local = spendOrFail(local, recorded, overrun)
        val refund = checkedSub(atLeafHeld, atLeafCharged)
        local = releaseUp(local, path, refund)
        ledger = local
        forcedMints += minted
        open.remove(lease)
        if (refund > 0L) boundAfterRefund(held, reserved)
        LeaseOutcome.Done(charged = actualCost - unrecorded, overrun = overrun, unrecorded = unrecorded)
    }

    /**
     * [waiting] as the demand a charging call observes in [base], as the acquire's pick counts it,
     * every leaf beneath a group at its concurrency ceiling included (#3835), and [running], the leaf
     * whose running work the call charges, counted waiting whatever [waiting] says. Every charge is
     * some running work's own, an overrunning [complete]'s included: counted idle, a leaf charged for
     * its last job would be seen leaving before its own charge landed, and the sibling that idled
     * through it would bank the charge.
     */
    private fun observedWaiting(base: EntitlementLedger, waiting: Set<GroupId>, running: GroupId, amount: Long): Demands {
        val observed = waiting + running
        // The running leaf is never held: this charge is its work, and it lands as the step ends.
        return demands(base, observed, setOf(running), uncapped = belowCeilings(observed) + running, amount)
    }

    /**
     * The edges of [lease]'s path held at their parents while it is still open, as a pick with
     * [lastWaiting] waiting would hold them ([Demands.held]): what [complete] and [cancel] bound
     * again once its refund lands. Empty when the topology sets no ceiling.
     */
    private fun heldOn(lease: OpenLease, lastWaiting: Set<GroupId>): List<AttachmentId> {
        if (!leasable.hasCeilings) return emptyList()
        val groups = ledger.reachable(lastWaiting) - ledger.reachable(belowCeilings(lastWaiting))
        return lease.path.filter { edge -> ledger.record(edge)?.child in groups }
    }

    /**
     * Bound [held] again once a closing lease's refund has landed (#3835): [FairShareAllocator.boundAfterRefund],
     * with the lease's [reservation] as the one grant.
     */
    private fun boundAfterRefund(held: List<AttachmentId>, reservation: Long) {
        if (held.isNotEmpty()) allocator.boundAfterRefund(ledger, held, reservation)
    }

    /**
     * [amount] delegated down [path] from [start], observing [seen] at each group first: the seat
     * and wake step the acquire's pick runs there ([FairShareAllocator.settle]), then the
     * delegation, which seats an unseated edge against [seen] too.
     *
     * It stops, and never throws, at the first edge no seat can be made for, since that seat would
     * pass the position limit (design §7.1): [Delegated.through] is how many edges it crossed, and
     * [Delegated.ledger] holds those. Any other refusal is a bug: [path] is a live lineage the
     * caller checked.
     */
    private fun observeAndDelegate(
        start: EntitlementLedger,
        path: List<AttachmentId>,
        amount: Long,
        seen: Demands,
    ): Delegated {
        var local = start
        for ((index, edge) in path.withIndex()) {
            val parent = checkNotNull(local.record(edge)) { "charged path edge ${edge.value} has no record" }.parent
            local = allocator.settle(parent, local, seen.waiting, seen.held)
            if (local.gauge(edge) == null) {
                val seated = allocator.seatUnseated(parent, local, seen.waiting)
                if (seated.gauge(edge) == null) return Delegated(local, index)
                local = seated
            }
            local = checkNotNull(seatThenDelegate(local, listOf(edge), amount, seen.waiting)) {
                "the delegation of $amount down ${edge.value}, a live lineage, was refused"
            }
        }
        return Delegated(local, path.size)
    }

    /** [observeAndDelegate]'s answer: the ledger, delegated down the first [through] edges of the path. */
    private class Delegated(val ledger: EntitlementLedger, val through: Int)

    /**
     * Close [lease] without charging it: everything reserved goes back up the path.
     *
     * **`cancel` is for work that never ran:** a job withdrawn before it started, or a slot handed
     * back unused. Work that held its slot settles with [complete] at what it cost, by convention
     * the time it held the slot, however it ended. A cancel of work that ran charges nothing, so the
     * slot time it held is a free ride the lease's siblings pay for. A lane that never idles and
     * cancels one job in four, beside a sibling of equal weight, holds 4/7 of the slots where a half
     * is its share. How much the lease reserved does not change the ride, since all of it goes back
     * (design §7.4).
     *
     * @sample us.tractat.kuilt.heddle.sampleBuildFarm
     */
    public fun cancel(lease: LeaseId): LeaseOutcome = atomically {
        val current = open[lease] ?: return@atomically missing(lease)
        val held = heldOn(current, lastWaiting = setOf(current.lease.leaf))
        ledger = releaseUp(ledger, current.path, current.lease.reserved)
        open.remove(lease)
        if (current.lease.reserved > 0L) boundAfterRefund(held, current.lease.reserved)
        LeaseOutcome.Done(charged = 0L, overrun = 0L, unrecorded = 0L)
    }

    /**
     * Hand back [amount] of what [lease] reserves, up the path it was opened on, as [complete] hands
     * back an unused remainder. The lease stays open, reserving [amount] less. It charges nothing and
     * observes nothing, so it takes no waiting set, and it is never refused, as [complete] is not:
     * a draining path takes the refund as it takes [cancel]'s.
     *
     * Its use is straight after a pick, when the work the slot went to is shorter than the
     * reservation the slot was acquired at. There, before any other call, it leaves every position
     * and the wake memory as if the lease had been opened at the smaller size: the grant and the
     * refund fall in the same step of the parent's clock. Later, it is a refund like any other, and
     * moves the lane's position back as [complete]'s remainder would.
     *
     * Returns [LeaseOutcome.Done] with nothing charged, or [LeaseOutcome.Unknown] or
     * [LeaseOutcome.Stale] when no lease is open under that id.
     *
     * Shrunk by all it reserves, the lease stays open at `0`, and a reload removing its lane waits
     * on it as on any open lease, as [StepRefusal.Draining] with nothing [outstanding][StepRefusal.Draining.outstanding]
     * when it is the only one there, until it is completed or cancelled.
     *
     * @throws IllegalArgumentException when [amount] is not in `1..`[Lease.reserved]: a lease cannot
     *   hand back more than it reserves, and a lease reserving nothing, one admitted past the lifetime
     *   limit or shrunk whole already, has nothing to hand back.
     * @sample us.tractat.kuilt.heddle.sampleShrinkAfterPick
     */
    public fun shrink(lease: LeaseId, amount: Long): LeaseOutcome = atomically {
        require(amount >= 1L) { "shrink amount must be positive, was $amount" }
        val current = open[lease] ?: return@atomically missing(lease)
        shrinkOpen(current, amount, current.path)
    }

    /**
     * The test seam for [shrink]'s positive control: a shrink that hands [amount] back across the
     * leaf's own edge only, leaving every edge above it as it was. Never correct; a test checks that
     * the shrink oracle tells it apart from [shrink].
     */
    internal fun shrinkAtTheLeafOnlyForTest(lease: LeaseId, amount: Long): LeaseOutcome = atomically {
        val current = checkNotNull(open[lease]) { "no open lease $lease" }
        shrinkOpen(current, amount, listOf(current.path.last()))
    }

    /** [shrink] of [current], handing [amount] back up [refundedOn], which is its path in every caller but the test seam's. */
    private fun shrinkOpen(current: OpenLease, amount: Long, refundedOn: List<AttachmentId>): LeaseOutcome {
        val reserved = current.lease.reserved
        require(amount <= reserved) { "shrink amount must be at most what the lease reserves, $reserved, was $amount" }
        ledger = releaseUp(ledger, refundedOn, amount)
        open[current.lease.id] = current.copy(lease = current.lease.copy(reserved = reserved - amount))
        return LeaseOutcome.Done(charged = 0L, overrun = 0L, unrecorded = 0L)
    }

    /**
     * Who would go next: the leaves `reservations.size` calls to [acquire] would pick, in order,
     * if nothing else happened in between. Changes nothing, not even the wake memory. Answered by a
     * view of this engine's state: see [LocalHeddleView.previewPicks].
     *
     * @throws IllegalArgumentException when a count is negative or a reservation is not in `1..`[MAX_RESERVATION].
     * @sample us.tractat.kuilt.heddle.sampleBuildFarm
     */
    public fun previewPicks(waiting: Map<GroupId, Int>, eligible: Set<GroupId>, reservations: List<Long>): List<GroupId> =
        view().previewPicks(waiting, eligible, reservations)

    /**
     * Who would go next, with each leaf's own next job: the leaves a caller's loop over [queues]
     * would pick, in order, acquiring at [reservation] and then shrinking or extending the lease to
     * the winner's head, if nothing else happened in between. Changes nothing, not even the wake memory. Answered by a
     * view of this engine's state: see [LocalHeddleView.previewPicks].
     *
     * @throws IllegalArgumentException when [reservation] or any queued reservation, not only a
     *   head, is not in `1..`[MAX_RESERVATION].
     * @sample us.tractat.kuilt.heddle.samplePreviewQueues
     */
    public fun previewPicks(
        queues: Map<GroupId, List<Long>>,
        eligible: Set<GroupId>,
        reservation: Long = policy.defaultReservation,
    ): List<GroupId> = view().previewPicks(queues, eligible, reservation)

    /**
     * Why [leaf] is not, or is, what the next [acquire] on these same arguments picks. Changes
     * nothing, not even the wake memory. Answered by a view of this engine's state: see
     * [LocalHeddleView.explain].
     *
     * @throws IllegalArgumentException as [acquire] does: [reservation] out of range, or [eligible]
     *   not a subset of [waiting].
     * @throws ArithmeticException when a [WaitExplanation.BehindAtLevel] front does not fit an exact
     *   [Rational], whose numerator carries the least common multiple of the sibling weights'
     *   denominators (see "Failure surface").
     * @sample us.tractat.kuilt.heddle.sampleExplainWait
     */
    public fun explain(
        leaf: GroupId,
        waiting: Set<GroupId>,
        eligible: Set<GroupId>,
        reservation: Long = policy.defaultReservation,
    ): WaitExplanation = view().explain(leaf, waiting, eligible, reservation)

    /**
     * Why each leaf is waiting, for these sets and [reservation], read once from this engine's
     * state and answered leaf by leaf, each answer exactly [explain]'s: see
     * [LocalHeddleView.waitLine]. The line keeps what it read, so it does not follow the engine.
     *
     * @throws IllegalArgumentException as [explain] does.
     * @sample us.tractat.kuilt.heddle.sampleWaitLine
     */
    public fun waitLine(
        waiting: Set<GroupId>,
        eligible: Set<GroupId>,
        reservation: Long = policy.defaultReservation,
    ): WaitLine =
        // The line plays its pick when a row first needs it, which may be after this engine has
        // moved on: so it reads a fork of the wake memory taken now, never the live one.
        viewOver(allocator.fork()).waitLine(waiting, eligible, reservation)

    /**
     * [leaf]'s fair share of [totalSlots] slots right now, as an exact rational, while [waiting]
     * stays as it is. Answered by a view of this engine's state: see [LocalHeddleView.entitlement].
     *
     * @throws IllegalArgumentException when [totalSlots] is negative.
     * @throws ArithmeticException when the exact share does not fit in `Long` numerators.
     * @sample us.tractat.kuilt.heddle.sampleExplainWait
     */
    public fun entitlement(leaf: GroupId, waiting: Set<GroupId>, totalSlots: Long): Rational =
        view().entitlement(leaf, waiting, totalSlots)

    /**
     * What every group is owed of the whole pool while [waiting] holds still, read once from this
     * engine's state and answered group by group. Answered by a view of this engine's state: see
     * [LocalHeddleView.shareLine]. The line keeps what it read, so it does not follow the engine.
     *
     * @sample us.tractat.kuilt.heddle.sampleShareLine
     */
    public fun shareLine(waiting: Set<GroupId>): ShareLine = view().shareLine(waiting)

    /**
     * Tell the engine how many slots the caller runs at once, [totalSlots]. It sizes the supply
     * watermarks of [LocalPolicy.supply] and nothing else: it mints nothing and changes no lease,
     * and calling it again with the same value changes nothing. Until it is called with a positive
     * value no supply is minted ahead, and an [acquire] or [extend] the root cannot fund is refused.
     *
     * @throws IllegalArgumentException when [totalSlots] is negative, or the target it sizes,
     *   `totalSlots × defaultReservation × targetSlots`, is above `Long.MAX_VALUE / 4`.
     * @sample us.tractat.kuilt.heddle.sampleLocalLease
     */
    public fun reconcileCapacity(totalSlots: Long): Unit = atomically {
        capacity = Capacity.sized(totalSlots, policy)
    }

    /**
     * Compare the engine's open leases with [live], the leases whose work the caller still has
     * running, as of [now] in the cost unit. Reports both directions and changes nothing.
     *
     * Each orphan carries how long it ran, `max(0, now − startedAt)`. Which orphans to settle, and
     * at what cost, is the caller's policy; [LeaseReconciliation.Orphan.defaultSettlement] is the
     * documented default. Work that will resume belongs in [live], so it never becomes an orphan.
     *
     * @throws ArithmeticException when `now − startedAt` is positive and does not fit in a `Long`.
     * @sample us.tractat.kuilt.heddle.sampleReconcileLeases
     */
    public fun reconcileLeases(live: Set<LeaseId>, now: Long): LeaseReconciliation {
        val orphaned = open.values.asSequence()
            .map { it.lease }
            .filter { it.id !in live }
            .sortedBy { it.id }
            .map { LeaseReconciliation.Orphan(it, elapsed = if (now <= it.startedAt) 0L else checkedSub(now, it.startedAt)) }
            .toList()
        val unknown = live.filter { it !in open }.sorted()
        return LeaseReconciliation(orphaned, unknown)
    }

    /**
     * Move the tree to [new]: add what it adds, remove what it removes, and give every reweighted
     * group a new edge at its new weight, as [Topology.Companion.diff] lists the steps. Open leases
     * survive it, and each is still charged once, at [complete].
     *
     * **One unit, swapped in once.** The diff is taken here, on the ledger it is applied to, and the
     * whole list runs on a working copy that replaces the ledger at the end, so nothing is ever
     * leased against a state part-way through a reload. A child whose change cannot land yet is
     * reported in [ApplyResult.refusals], and every other child's change still lands in the same
     * swap. Apply the same topology again later, and only what is left is listed. Nothing activates
     * that the root cannot reach: a new group left out takes every group beneath it out too, each
     * reported, as [StepRefusal.Draining] on the same leases when the group waits on a drain and as
     * [StepRefusal.Refused] otherwise. A running group whose change is refused keeps its old edge,
     * so what is beneath it still lands. The same holds for [attach] and for a boot.
     *
     * **A reweight moves its open leases with it.** A changed weight is a new edge, and an open
     * lease whose path crosses the old one moves onto the new one in the same unit: its reservation
     * is handed back up the old path, the old edge retires with nothing outstanding, the new one
     * activates (taking over the old edge's spend with a [TopologyStep.Reconcile] when the group is
     * internal), and the reservation is delegated down the new path, which the lease charges from
     * then on. A lease under a group and its child, both reweighted, crosses two old edges and
     * moves once. It keeps its id, leaf and reservation, so the caller sees nothing change. The move
     * counts the reservation again on every edge the old and new paths share, so where one of them
     * has no room for it within `Long` the lease is not moved and the child's change is refused,
     * as [StepRefusal.Refused], until the lease settles (see "The lifetime limit").
     * **The reweighted group's fairness history resets:** its new edge is seated at its parent's
     * front, like a newcomer's, so it is neither owed for its past nor charged for it. A child added
     * back before its removal drained is a new edge for the same group, and its draining leases
     * move onto it the same way.
     *
     * **A removal drains.** A removed child is closed at once, so nothing new is leased there, and
     * retires once its open leases complete, whatever they reserve; until then it is
     * [StepRefusal.Draining], naming the leases it waits for. A removal under a reweighted group wins: that group's reweight waits
     * too, as [StepRefusal.Draining], and changes nothing until every lease beneath it can move. A
     * lease whose work is gone is found by [reconcileLeases] and settled with [complete], so an
     * orphan holds a reload up no longer than that.
     *
     * A rename or a move is a delete plus an add: the new group starts with no history, and the old
     * one drains under its old id. While a top-level group drains, an overrun charged by one of its
     * leases is reported in [LeaseOutcome.Done] but recorded on no edge (see "A draining path").
     *
     * @param generation a counter, `>= 0`, for the edges this reload adds; raised past every
     *   generation the ledger holds, so a reused counter never reuses an id.
     * @throws IllegalArgumentException if [new]'s root is not [root], or [generation] is negative.
     * @sample us.tractat.kuilt.heddle.sampleLocalReload
     */
    public fun apply(new: Topology, generation: Long): ApplyResult = atomically {
        requireRoot(new)
        val steps = Topology.diff(new, ledger, generation)
        // Before the run, so the swap forgets what [new] does not want, not what the old topology did not.
        leasable = Leasable.ByTopology(new)
        run(steps, Attribution.CHILD)
    }

    /**
     * [apply] [new] at [generation], but only if [topology] is still [startedFrom], the tree the
     * edit was made from: the save of an admin page that two people may edit at once. When someone
     * applied another tree in between, it applies nothing and returns [ApplyOutcome.TreeChanged]
     * naming the running tree; otherwise it returns [ApplyOutcome.Applied] with exactly what
     * [apply] returns.
     *
     * **It compares trees, not revisions.** [revision] moves on every [acquire], so a save checked
     * against it would be refused on any engine that granted a lease while the admin was editing.
     * Leases, charges, capacity and [attach] or [detach] leave [topology] as it is, so none of them
     * refuses a save; only an [apply] of a tree unequal to [startedFrom] does. Trees are compared
     * whole and in the order written, the same equality [Topology] has.
     *
     * A refused save is a read: it changes nothing, [revision] included, and [persist] returns the
     * same snapshot after it as before.
     *
     * @param startedFrom the [topology] the edit was read from, before anyone changed it.
     * @throws IllegalArgumentException as [apply] does, whether or not the tree has changed: [new]'s
     *   root is not [root], or [generation] is negative.
     * @sample us.tractat.kuilt.heddle.sampleCheckedApply
     */
    public fun apply(new: Topology, generation: Long, startedFrom: Topology): ApplyOutcome {
        requireReload(new, generation)
        return treeChangedSince(startedFrom) ?: ApplyOutcome.Applied(apply(new, generation))
    }

    /**
     * What the checked [apply] of [new] at [generation] from [startedFrom] would do now:
     * [ApplyOutcome.TreeChanged] exactly when it would refuse, and otherwise
     * [PreviewOutcome.Previewed] with what the unchecked [previewApply] returns. A read, like that
     * one, whichever it returns.
     *
     * Both answer for the engine as it is when called. A tree applied between this preview and the
     * save still refuses the save, so a page that previewed need not compare trees itself.
     *
     * @throws IllegalArgumentException as [apply] does, whether or not the tree has changed.
     * @sample us.tractat.kuilt.heddle.sampleCheckedApply
     */
    public fun previewApply(new: Topology, generation: Long, startedFrom: Topology): PreviewOutcome {
        requireReload(new, generation)
        return treeChangedSince(startedFrom) ?: PreviewOutcome.Previewed(previewApply(new, generation))
    }

    /** The refusal a checked [apply] or [previewApply] makes when [topology] is no longer [startedFrom], or `null` to go ahead. */
    private fun treeChangedSince(startedFrom: Topology): ApplyOutcome.TreeChanged? =
        topology.takeIf { it != startedFrom }?.let { ApplyOutcome.TreeChanged(it) }

    /** What [apply] refuses by throwing, checked before a checked call compares trees, so that a stale tree never hides a caller's mistake. */
    private fun requireReload(new: Topology, generation: Long) {
        requireRoot(new)
        require(generation >= 0L) { "a generation is >= 0, was $generation" }
    }

    private fun requireRoot(new: Topology) {
        require(new.groupId() == root) {
            "the topology's root ${new.groupId().value} is not this engine's ${root.value}: a change of root is not a reload"
        }
    }

    /**
     * What [apply] of [new] at [generation] would do, worked out on a copy of this engine: the
     * [ApplyResult] it would return, and the engine straight after it as a [LocalHeddleView]. A read:
     * it changes nothing here, the wake memory and [revision] included, and [persist] returns the
     * same snapshot after it as before.
     *
     * **Pass the generation you will apply with.** The edges a reload adds are named by it, so a
     * preview at one generation and an apply at another name different edges in
     * [ApplyResult.applied]. Whether anything else can differ between the two is not established, so
     * do not rely on it.
     *
     * The preview holds for the engine at [TopologyPreview.basis]. Compare that with [revision]
     * before acting on it: a lease, a charge or a reload since then can change the answer. A revision
     * moves on every [acquire], refused ones included, so on a busy engine it will have moved by the
     * time a person confirms; preview again then rather than refuse the apply. [apply] takes its diff
     * on the ledger it applies to, so applying after the engine moved on is still correct, just not
     * necessarily what was previewed. Whether someone else applied a tree since the edit started is
     * a different question, which [revision] cannot answer: pass `startedFrom` to the checked
     * [previewApply] and [apply] for that.
     *
     * Shares over a candidate tree with no engine behind it need no preview: boot one with
     * [fromTopology] and ask it [entitlement].
     *
     * @param generation as [apply]'s, and the same one.
     * @throws IllegalArgumentException as [apply] does: [new]'s root is not [root], or [generation]
     *   is negative.
     * @sample us.tractat.kuilt.heddle.samplePreviewApply
     * @sample us.tractat.kuilt.heddle.sampleSharesOverACandidate
     */
    public fun previewApply(new: Topology, generation: Long): TopologyPreview =
        copyOf(afterPick, forgets).previewedApply(new, generation, basis = revision)

    /**
     * [apply] [new] to this engine and answer for it straight after: the one fork both
     * [previewApply]s run on, so the engine's preview and a snapshot's cannot drift apart. Call it
     * only on a throwaway copy, since it applies for real.
     */
    private fun previewedApply(new: Topology, generation: Long, basis: LocalHeddleRevision?): TopologyPreview =
        TopologyPreview(apply(new, generation), view(), basis)

    /**
     * Attach the child [name] to the group at [group], read from the root down, with the weight and
     * ceiling that group's template in the topology gives ([Topology.attach]). Applied as
     * one unit, like [apply]. Attaching a child that is already attached does nothing; attaching a
     * leaf whose detach is still draining gives it a new edge and moves its draining leases onto it.
     * A group waits instead, as [attach] of a path says. The same as [attach] of
     * `GroupPath.Attached(group, name)`.
     *
     * @throws IllegalArgumentException if [group] does not name a group the topology gives a
     *   template, [name] is empty, or [generation] is negative.
     * @sample us.tractat.kuilt.heddle.sampleBuildFarm
     */
    public fun attach(group: List<String>, name: String, generation: Long): ApplyResult = attach(GroupPath.Attached(group, name), generation)

    /**
     * Detach the attached child [name] from the group at [group] ([Topology.detach]):
     * closed at once, and retired once its open leases complete, until when it is
     * [StepRefusal.Draining]. The same as [detach] of `GroupPath.Attached(group, name)`, so a child
     * whose template carries a template takes everything attached beneath it along.
     *
     * @throws IllegalArgumentException if [group] does not name a group the topology gives a
     *   template, or [name] is empty.
     * @sample us.tractat.kuilt.heddle.sampleBuildFarm
     */
    public fun detach(group: List<String>, name: String): ApplyResult = detach(GroupPath.Attached(group, name))

    /**
     * Attach the child at [path], with the weight and ceiling the template it is attached under
     * gives, and every attached group above it that is not attached yet, as one unit
     * ([Topology.attach]). A [GroupPath.Nested] names a child beneath an attached one: an author
     * beneath a repository, say, where the declared group's template carries the authors' template.
     * The repository is a group and is never leased; work is charged to an author.
     *
     * Attaching what is already attached does nothing. Attaching a leaf whose detach is still
     * draining gives it a new edge and moves its draining leases onto it. An attached group whose
     * detach is still draining is different: the leases beneath it run on children the detach
     * closed, so it is [StepRefusal.Draining] until they complete, and attaching it then brings none
     * of those children back. What the detach closed beneath it retires in the same unit, so no
     * child's edge outlives the group edge it hung from.
     *
     * @throws IllegalArgumentException if [path] is a [GroupPath.Declared], no template reaches it
     *   ([Topology.findGroupId] is `null`), or [generation] is negative.
     * @sample us.tractat.kuilt.heddle.sampleNestedAttach
     */
    public fun attach(path: GroupPath, generation: Long): ApplyResult =
        atomically { run(topology.attach(path, ledger, generation), Attribution.CHILD) }

    /**
     * Detach the attached child at [path] and everything attached beneath it ([Topology.detach]):
     * closed at once, top-down, so nothing new is leased beneath it, and retired bottom-up once the
     * leases beneath each complete, until when each waiting group is [StepRefusal.Draining]. Detach
     * again once they have drained.
     *
     * @throws IllegalArgumentException if [path] is a [GroupPath.Declared], or no template reaches it.
     * @sample us.tractat.kuilt.heddle.sampleNestedAttach
     */
    public fun detach(path: GroupPath): ApplyResult =
        atomically { run(topology.detach(path, ledger), Attribution.CHILD) }

    /**
     * Apply [steps] as one unit. Each [attempt] starts from the committed ledger. One that finds a
     * child whose change cannot land names it, and the unit is attempted again without any of that
     * child's steps, so the child is left exactly as it was. Each round leaves out at least one more
     * child, so this ends, and the one swap is the attempt in which every child left in landed.
     * That swap also forgets what it can ([forgetQuiesced]).
     *
     * [attribution] says what a child the weight budget refuses takes out with it.
     */
    private fun run(steps: List<TopologyStep>, attribution: Attribution): ApplyResult {
        val left = LinkedHashMap<GroupId, StepRefusal>()
        while (true) {
            when (val trial = attempt(steps, left)) {
                is Trial.LeaveOut -> {
                    val fresh = trial.refusals.filter { it.child !in left }
                    check(fresh.isNotEmpty()) { "an attempt left out only children already left out: ${trial.refusals}" }
                    // The outermost unit first, so a group inside two that do not fit is reported for the outer one.
                    for (parent in trial.unfit.sortedWith(compareBy({ it.value.count { c -> c == '/' } }, { it.value }))) {
                        // A reload leaves out a sibling set made only of new children whole, as a boot
                        // does, since which one tips it over turns on how their ids sort (#3465). Beside a
                        // running sibling it refuses the new child alone, and the running tree stays.
                        if (attribution == Attribution.SIBLING_SET || ledger.activeChildren(parent).isEmpty()) {
                            for (refusal in unitOf(parent, steps, attribution)) left.getOrPut(refusal.child) { refusal }
                        }
                    }
                    for (refusal in fresh) left.getOrPut(refusal.child) { refusal }
                }
                is Trial.Landed -> {
                    ledger = trial.ledger
                    for ((id, path) in trial.moved) open[id] = open.getValue(id).copy(path = path)
                    forgetQuiesced()
                    return ApplyResult(trial.applied, (trial.refusals + left.values).sortedBy { it.child })
                }
            }
        }
    }

    /**
     * One [StepRefusal.Refused] for [parent], unless it is the [root], and for every group beneath
     * it that [steps] names, each at its first step: the unit a boot leaves out when [parent]'s
     * children's weights do not fit the budget together. Every one carries the same reason, so the
     * answer does not depend on which child's activation tipped the set over.
     */
    private fun unitOf(parent: GroupId, steps: List<TopologyStep>, attribution: Attribution): List<StepRefusal> {
        val who = if (attribution == Attribution.SIBLING_SET) "the boot" else "the reload"
        val reason = "the weights of ${parent.value}'s children do not fit together: they would put the weight " +
            "arithmetic out of Long, or let one full lease carry a child past its ceiling, so $who leaves out " +
            "${parent.value} and every group beneath it"
        val beneath = parent.value + "/"
        return steps.asSequence()
            .filter { it.child == parent || it.child.value.startsWith(beneath) }
            .distinctBy { it.child }
            .map { StepRefusal.Refused(it.child, it, reason) }
            .toList()
    }

    /** What [run] leaves out when the weight budget refuses a child's activation. */
    private enum class Attribution {
        /**
         * That child alone, as any other refused child is: a reload whose new child does not fit
         * beside its running siblings leaves the tree that was running as it was. A set made only of
         * new children is left out whole, as [SIBLING_SET] leaves it (#3465): none of it was running.
         */
        CHILD,

        /**
         * The child's parent and everything beneath it. A boot has no previous tree to keep, and
         * the budget is a property of the whole sibling set: which sibling's activation tips it over
         * depends on how their ids sort, so leaving out that one would run an arbitrary part of a
         * set that does not fit together. Its parent is the smallest unit the user wrote that is
         * misconfigured, whatever the names; when it is the [root], nothing boots.
         */
        SIBLING_SET,
    }

    /**
     * Forget every edge the ledger can, in the swap [run] lands (design §5.5), so an engine whose
     * children come and go stays the size of what it holds now rather than of everything it ever
     * held. Two kinds of edge go:
     * - every RETIRED edge [EntitlementLedger.forgetRefusal] passes: a leaf's, with its books
     *   closed, or a dead group's, once every edge beneath it is gone and its books close as a
     *   group, together with its other inbound edges. Every one, not only the ones this swap
     *   retired, so a ledger restored from a snapshot written before the engine forgot compacts in
     *   its first swap;
     * - every PREPARED edge the topology in force does not want ([Topology.unwantedPrepared]),
     *   which carries nothing, so only the generation floor moves.
     *
     * No edge on an open lease's path is forgotten, and nothing here filters for it, because two
     * guards already hold it: [attempt] has just checked that every open lease's path is its leaf's
     * live lineage, which crosses no RETIRED or PREPARED edge, and the ledger refuses to forget an
     * edge a lease still charges ([ForgetRefusal.OUTSTANDING]). The allocator's memory of each
     * forgotten edge goes in the same swap, since its own pruning needs the edge's record.
     *
     * It runs in rounds, until a round forgets nothing: a group's edges pass only once its
     * children's are gone, so a detached subtree goes deepest first, one level a round, all in this
     * swap. A swap takes one round more than the depth of the deepest subtree it retires. Each round
     * reads every edge's lifecycle once, and makes two passes for the replicas the counters name,
     * one to choose the candidates ([EntitlementLedger.forgettable]) and one to forget them.
     * What forgetting changes and what it does not is on [EntitlementLedger.forget].
     */
    private fun forgetQuiesced() {
        if (!forgets) return
        // Again until nothing more goes: a group's edges become forgettable only once its children's
        // are gone (EntitlementLedger.forget), so a detached subtree goes level by level, deepest
        // first, in this one swap. Each round forgets at least one edge, so this ends.
        while (true) {
            val quiesced = ledger.quiescedEdges()
            if (quiesced.isEmpty()) return
            val (prepared, retired) = quiesced.partition { ledger.lifecycle(it) == Lifecycle.PREPARED }
            val unwanted = (leasable as? Leasable.ByTopology)?.topology?.unwantedPrepared(prepared, ledger).orEmpty()
            val doomed = ledger.forgettable(retired + unwanted)
            if (doomed.isEmpty()) return
            ledger = checkNotNull(ledger.forget(doomed)) { "the ledger refused to forget ${doomed.map { it.value }}, each of which it passed" }
            allocator.forget(doomed.toHashSet())
        }
    }

    /**
     * One attempt at [steps] on a working copy of the ledger, without the steps of the children
     * [left] already holds, each with its answer. It lands when every child left in either lands or is a removal waiting on a drain;
     * otherwise it names the children to leave out.
     *
     * A **replacement** is a child whose list retires an edge and activates another. The open leases
     * across its old edges are released up their paths first, which is every unit this engine holds
     * there, so the old edges retire with nothing outstanding. Once every step has run, reconciles
     * included, each moved lease is delegated down its leaf's new lineage through [seatThenDelegate].
     * A replacement is all or nothing: if any part fails it is left out, as [StepRefusal.Refused]
     * unless a lease that cannot move is what holds it ([StepRefusal.Draining]). A retire refused
     * after those releases is refused for units that are not this engine's, which waiting will not
     * cure. A child any of whose steps the ledger refuses outright is left out too, and so is every
     * child this unit activates that the root would not reach once it lands ([cutOff]): the mirror
     * of a retire waiting on a group below it, checked on the end state so that neither the step
     * order nor the entry point can get round it. Only a removal
     * waiting on a drain keeps its steps up to the refused retire, since its close is what stops new
     * work going there.
     */
    private fun attempt(steps: List<TopologyStep>, left: Map<GroupId, StepRefusal>): Trial {
        val base = ledger
        val leftOut = left.keys
        val replaced = replacedEdges(steps, leftOut)
        // Edges this list closes or retires for a child that gets no new edge: a lease across one
        // drains where it is, and cannot be moved.
        val removed = steps.filter { (it is TopologyStep.Close || it is TopologyStep.Retire) && it.child !in leftOut && it.child !in replaced.values }
            .mapTo(HashSet()) { it.edgeOf() }

        val moving = ArrayList<OpenLease>()
        val stuck = LinkedHashMap<GroupId, MutableList<Lease>>()
        for (lease in open.values.sortedBy { it.lease.id }) {
            val crossed = lease.path.mapNotNull { replaced[it] }.distinct()
            if (crossed.isEmpty()) continue
            val drainsInPlace = lease.path.any { it !in replaced && (it in removed || base.lifecycle(it) != Lifecycle.ACTIVE) }
            if (drainsInPlace) crossed.forEach { stuck.getOrPut(it) { ArrayList() } += lease.lease } else moving += lease
        }
        if (stuck.isNotEmpty()) {
            return Trial.LeaveOut(
                unfit = emptySet(),
                refusals = stuck.map { (child, leases) ->
                    val edge = replaced.entries.first { (e, c) -> c == child && leases.any { e in open.getValue(it.id).path } }.key
                    StepRefusal.Draining(child, edge, base.outstanding(edge), leases)
                },
            )
        }

        var local = base
        for (lease in moving) local = releaseUp(local, lease.path, lease.lease.reserved)

        val movingIds = moving.mapTo(HashSet()) { it.lease.id }
        // The open leases that stay across [edge]: a retire there waits on each, whatever it
        // reserves. One that reserves nothing, shrunk whole or admitted past the lifetime limit,
        // leaves no units outstanding, and the ledger would retire the edge beneath it (#3648).
        fun staying(edge: AttachmentId): List<Lease> =
            open.values.filter { it.lease.id !in movingIds && edge in it.path }.map { it.lease }.sortedBy { it.id }
        fun refusal(step: TopologyStep, reason: String): StepRefusal {
            if (step !is TopologyStep.Retire) return StepRefusal.Refused(step.child, step, reason)
            val outstanding = local.outstanding(step.edge)
            val blocking = staying(step.edge)
            if (outstanding == 0L && blocking.isEmpty()) return StepRefusal.Refused(step.child, step, reason)
            return StepRefusal.Draining(step.child, step.edge, outstanding, blocking)
        }
        val applied = ArrayList<TopologyStep>()
        val draining = ArrayList<StepRefusal>()
        val stopped = HashSet<GroupId>()
        val leaveOut = ArrayList<StepRefusal>()
        val unfit = HashSet<GroupId>()
        for (step in steps) {
            val child = step.child
            if (child in leftOut || child in stopped) continue
            // Retires run bottom-up, so a group's retire waits on every group below it whose change did
            // not land: one stopped in this attempt, or one left out of it.
            val below = (stopped.asSequence() + leftOut.asSequence()).filter { it.value.startsWith(child.value + "/") }.minOrNull()
            val held = step is TopologyStep.Retire && staying(step.edge).isNotEmpty()
            val stepped = if (step is TopologyStep.Retire && (below != null || held)) null else local.applyStep(step)
            // An activation whose weight would put its parent's weight products out of Long, or make
            // the set too fine for one full lease: the ledger would take it, and every pick at that
            // parent would then throw, or one under-charged lease could carry a child past its ceiling (#3313, #3353).
            val overBudget = stepped != null && step is TopologyStep.Activate && !stepped.activationFitsTheBudget(step.edge)
            // The position limit, asked early: a joiner whose seat beside the furthest-ahead sibling would
            // not fit is refused alone, and its siblings go on being leased (design §7.1).
            val pastLimit = !overBudget && stepped != null && step is TopologyStep.Activate &&
                !allocator.seatFitsBesideFurthest(stepped, step.edge)
            val next = if (overBudget || pastLimit) null else stepped
            if (overBudget) unfit += checkNotNull(stepped.record(step.edge)) { "an activation the budget refused has no record" }.parent
            if (next != null) {
                local = next
                applied += step
                continue
            }
            val reason = when {
                below != null -> "${below.value}, below it, did not retire"
                held -> "an open lease crosses it"
                overBudget -> "its weight would put its siblings' weight arithmetic out of Long, or let one full lease carry a child past its ceiling"
                pastLimit -> "seated level with the furthest-ahead of its siblings, it would carry its parent past the position limit"
                else -> "the ledger refused it"
            }
            if (child in replaced.values) {
                // Every unit this engine held across the old edge was released above, so what is
                // still outstanding there is another writer's, or an engine bug: not a drain.
                val outstanding = (step as? TopologyStep.Retire)?.let { local.outstanding(it.edge) } ?: 0L
                leaveOut += StepRefusal.Refused(child, step, if (outstanding > 0L) "outstanding units this engine does not hold: $outstanding" else reason)
            } else {
                val why = refusal(step, reason)
                if (why is StepRefusal.Refused) leaveOut += why else draining += why
            }
            // The child's first refusal is its answer: its later steps do not run.
            stopped += child
        }
        if (leaveOut.isNotEmpty()) return Trial.LeaveOut(leaveOut, unfit)

        // Every group this unit activates must be reachable from the root once it lands, whatever
        // the entry point and the step order: a lane under a new group left out of this reload, or
        // under one an earlier call left out, would otherwise activate below a group with no inbound
        // edge (#3466). A running group whose own change did not land keeps its old edge, so what is
        // beneath it still reaches the root and lands.
        val unreachable = applied.asSequence().filterIsInstance<TopologyStep.Activate>().map { it.child }.distinct()
            .filter { !local.reachesFromRoot(it) }.toList()
        if (unreachable.isNotEmpty()) {
            val waits = (left.values.asSequence() + draining.asSequence()).filterIsInstance<StepRefusal.Draining>().associateBy { it.child }
            return Trial.LeaveOut(unreachable.map { cutOff(it, local, steps, waits) }, unfit = emptySet())
        }

        val moved = LinkedHashMap<LeaseId, List<AttachmentId>>()
        for (lease in moving) {
            val path = local.lineageOf(lease.lease.leaf)?.takeIf { p -> p.isNotEmpty() && p.all { local.lifecycle(it) == Lifecycle.ACTIVE } }
            val reserved = lease.lease.reserved
            // A lease reserving nothing, admitted past the lifetime limit or shrunk whole, has nothing
            // to move; one whose reservation the new path has no room for within `Long` is not moved (#3475).
            val delegated = path?.let {
                when {
                    reserved == 0L -> local
                    !local.roomFor(it, reserved) -> null
                    else -> seatThenDelegate(local, it, reserved, observedDemand(local, reserved))
                }
            }
            if (path == null || delegated == null) {
                return Trial.LeaveOut(
                    unfit = emptySet(),
                    refusals = lease.path.mapNotNull { replaced[it] }.distinct().map { child ->
                        val activate = steps.first { it is TopologyStep.Activate && it.child == child }
                        StepRefusal.Refused(child, activate, "lease ${lease.lease.id} cannot be delegated down ${lease.lease.leaf.value}'s new path")
                    },
                )
            }
            local = delegated
            moved[lease.lease.id] = path
        }

        // Every open lease's path is its leaf's one live lineage, from the root: no lease crosses a retired edge, and
        // the reload left no leaf with two live inbound edges, a divergent record or a cycle, which
        // `observeAndDelegate` and `releaseUp` throw on. An engine bug if not; the ledger is not swapped.
        for (lease in open.values) {
            val path = moved[lease.lease.id] ?: lease.path
            check(local.lineageOf(lease.lease.leaf) == path && path.firstOrNull()?.let(local::record)?.parent == root) {
                "a reload left lease ${lease.lease.id} on ${path.map { it.value }}, not ${lease.lease.leaf.value}'s lineage " +
                    "${local.lineageOf(lease.lease.leaf)?.map { it.value }} from the root ${root.value}"
            }
        }
        return Trial.Landed(local, applied, draining, moved)
    }

    /**
     * Why [child], activated by this unit, is left out of it: no delegation from the [root] reaches
     * it in [local]. The outermost group above it that the root does not reach is the cause. When
     * that group waits on a drain, so does [child], on the same leases, since the cause clears once
     * they settle; otherwise [child] is [StepRefusal.Refused] at its first step. A wait this call
     * found is in [waits]; one an earlier call left, such as a removal still draining when an
     * [attach] lands beneath the group put back over it, is read off [local]: the cause's inbound
     * edge CLOSING with units still outstanding on it, or an open lease across it (#3508, #3648).
     */
    private fun cutOff(child: GroupId, local: EntitlementLedger, steps: List<TopologyStep>, waits: Map<GroupId, StepRefusal.Draining>): StepRefusal {
        val names = child.value.split('/')
        val cause = (1 until names.size).asSequence()
            .map { GroupId(names.subList(0, it).joinToString("/")) }
            .firstOrNull { it != root && !local.reachesFromRoot(it) }
        val wait = cause?.let { waits[it] ?: local.drainingInto(it) }
        if (wait != null) return StepRefusal.Draining(child, wait.edge, wait.outstanding, wait.blockingLeases)
        val reason = if (cause != null) {
            "${cause.value}, above it, is not reachable from the root, so no delegation could reach ${child.value}"
        } else {
            "no delegation from the root would reach it"
        }
        return StepRefusal.Refused(child, steps.first { it.child == child }, reason)
    }

    /**
     * [group]'s wait, when its inbound edge here is CLOSING with units still outstanding on it, or
     * with one of this engine's open leases across it, which may reserve nothing (#3648): that edge,
     * those units, and those leases, in id order. `null` for any other edge, or none.
     */
    private fun EntitlementLedger.drainingInto(group: GroupId): StepRefusal.Draining? {
        val edge = lineageOf(group)?.lastOrNull() ?: return null
        if (lifecycle(edge) != Lifecycle.CLOSING) return null
        val outstanding = outstanding(edge)
        val blocking = open.values.filter { edge in it.path }.map { it.lease }.sortedBy { it.id }
        if (outstanding == 0L && blocking.isEmpty()) return null
        return StepRefusal.Draining(group, edge, outstanding, blocking)
    }

    /**
     * Whether a delegation from the [root] reaches [group] here: it has a lineage, every edge of it
     * ACTIVE, and the lineage starts at the [root]. The root itself does not, having no inbound edge.
     */
    private fun EntitlementLedger.reachesFromRoot(group: GroupId): Boolean {
        val lineage = lineageOf(group) ?: return false
        return lineage.isNotEmpty() && lineage.all { lifecycle(it) == Lifecycle.ACTIVE } && record(lineage.first())?.parent == root
    }

    /**
     * Every edge [steps] retires for a replacement, mapped to its child: a child, not in [leftOut],
     * whose list both retires an edge and activates another.
     */
    private fun replacedEdges(steps: List<TopologyStep>, leftOut: Set<GroupId>): Map<AttachmentId, GroupId> {
        val activated = steps.filterIsInstance<TopologyStep.Activate>().mapTo(HashSet()) { it.child }
        return steps.filterIsInstance<TopologyStep.Retire>()
            .filter { it.child in activated && it.child !in leftOut }
            .associate { it.edge to it.child }
    }

    /**
     * [steps] applied as [apply] applies a diff, for tests: the seam for a list no diff writes, such
     * as one with a step the ledger refuses outright.
     */
    internal fun applyStepsForTest(steps: List<TopologyStep>): ApplyResult = atomically { run(steps, Attribution.CHILD) }

    /**
     * A copy of this engine, its whole [Core] included, that calls [hook] after each level's pick:
     * see [afterPick]. The copy shares nothing mutable with this engine.
     */
    internal fun withAfterPickForTest(hook: (GroupId) -> Unit): LocalHeddle = copyOf(hook, forgets)

    /**
     * A copy of this engine, its whole [Core] included, whose swaps forget nothing: see [forgets].
     * What this engine has already forgotten stays forgotten, so a copy taken straight after a boot
     * keeps every edge the boot's own swap left. The copy shares nothing mutable with this engine.
     */
    internal fun keepingEverythingForTest(): LocalHeddle = copyOf(afterPick, forgets = false)

    /**
     * A copy of this engine, its whole [Core] included at the same [revision], that shares nothing
     * mutable with it: the leases and the wake memory are copied, the ledger and the topology are
     * immutable values. Unlike [scratch], it holds the leases themselves, so an [apply] on it moves
     * them as this engine's would.
     */
    private fun copyOf(afterPick: ((GroupId) -> Unit)?, forgets: Boolean): LocalHeddle =
        LocalHeddle(root, policy, epoch, ledger, allocator, leasable, openElsewhere, afterPick, forgets)
            .also { it.core = core.fork(core.revision) }

    /** The path [lease] charges, for tests: what it was opened on, or what a reweight moved it onto. */
    internal fun capturedPath(lease: LeaseId): List<AttachmentId>? = open[lease]?.path

    /**
     * Everything a restart needs, as one value to encode and store: see [LocalHeddleSnapshot]. Like
     * [snapshot], it is taken under the caller's scheduling lock, since it reads the engine's own
     * maps; the value it returns is immutable, so encoding and writing it can happen off the lock.
     *
     * Costs a sort of the open leases and of the wake memory, and a walk of the whole ledger:
     * O(edges + groups × writers + the edges of every open lease's path). The walk is the check
     * [LocalHeddle.decode] runs, that the books balance (see [LocalHeddleSnapshot]), so what this returns
     * always decodes.
     *
     * @throws IllegalStateException when this engine's own books break a bound the check holds them
     *   to. Every call keeps them, so that is a bug in the engine, never in what the caller passed.
     * @sample us.tractat.kuilt.heddle.sampleLocalPersistence
     */
    public fun persist(): LocalHeddleSnapshot =
        try {
            LocalHeddleSnapshot(
                epoch = epoch,
                ledger = ledger,
                allocatorMemory = allocator.memory,
                totalSlots = capacity.slots,
                open = open.values.sortedBy { it.lease.id }.map { PersistedLease(it.lease, it.path) },
                lastApplied = topology,
            )
        } catch (broken: IllegalArgumentException) {
            // The check is decode's, and decode reports a broken bound as corrupt bytes. Here the
            // bytes are this engine's own, so a broken bound is its bug.
            throw IllegalStateException("the engine's own books do not persist: ${broken.message}", broken)
        }

    /**
     * What has changed in this engine since [full], as one value to encode and store beside [full]:
     * see [LocalHeddleDelta]. `persistSince(full).applyTo(full)` is equal to what [persist] returns
     * now, every part of it, the wake memory, the open leases and the topology last applied
     * included, so [restore] accepts it and the engine it starts makes the picks this one would.
     *
     * Take each delta against the latest full copy, a [persist] you stored, never against another
     * delta's result: a replay then applies one delta to one full copy. [full] may be any snapshot,
     * from this engine or not; the equality holds whichever, and the delta is as large as the
     * difference.
     *
     * Taken under the caller's scheduling lock, like [persist], which it calls, and at the same cost
     * plus a comparison of each part of [full] with the engine's. Reading it changes nothing and does
     * not move [revision].
     *
     * @throws IllegalStateException as [persist] does.
     * @sample us.tractat.kuilt.heddle.sampleLocalDeltas
     */
    public fun persistSince(full: LocalHeddleSnapshot): LocalHeddleDelta = LocalHeddleDelta.between(full, persist())

    /**
     * Replace the ledger with [transform] of it: the test seam for a topology change while leases
     * are open that [apply] cannot express, such as an edge left closing by hand.
     */
    internal fun reshapeForTest(transform: (EntitlementLedger) -> EntitlementLedger): Unit = atomically {
        ledger = transform(ledger)
    }

    /** Mint [amount] at the root, as one act: the test seam for supply laid down ahead of any top-up. */
    internal fun mintSupply(amount: Long): Unit = atomically {
        ledger = mintAt(ledger, amount)
    }

    private fun open(leaf: GroupId, path: List<AttachmentId>, reservation: Long, startedAt: Long): Lease {
        val lease = Lease(LeaseId(epoch, nextSeq++), leaf, reservation, startedAt)
        open[lease.id] = OpenLease(lease, path.toList())
        return lease
    }

    private fun missing(lease: LeaseId): LeaseOutcome =
        if (lease.epoch == epoch) LeaseOutcome.Unknown else LeaseOutcome.Stale(epoch)

    /**
     * Seat, then delegate: the one place this engine calls [EntitlementLedger.delegate]. Each edge
     * of [path] that carries no gauge is seated first, with its unseated siblings, at its parent's
     * front over the seated ones as [seatDemand] sees them, so no delegation writes an edge's first
     * gauge at its own origin (#1752). `null` when an edge cannot be seated or cannot take the
     * delegation; [start] is not changed either way.
     */
    private fun seatThenDelegate(
        start: EntitlementLedger,
        path: List<AttachmentId>,
        amount: Long,
        seatDemand: (AttachmentId) -> Demand,
    ): EntitlementLedger? {
        var local = start
        for (edge in path) {
            if (local.gauge(edge) == null) {
                val parent = local.record(edge)?.parent ?: return null
                local = allocator.seatUnseated(parent, local, seatDemand)
                if (local.gauge(edge) == null) return null
            }
            val patch = local.delegate(SELF, edge, amount) ?: return null
            local = allocator.piece(local, patch.delta)
        }
        return local
    }

    /** Charge [amount] at the end of [path], a prefix of a path this engine captured; a refusal is a bug. */
    private fun spendOrFail(start: EntitlementLedger, path: List<AttachmentId>, amount: Long): EntitlementLedger {
        if (amount == 0L) return start
        val spend = checkNotNull(start.spendCaptured(SELF, path, amount)) {
            "the spend of $amount on the captured path ${path.map { it.value }} was refused"
        }
        return allocator.piece(start, spend.delta)
    }

    /** Hand [amount] back up [path], leaf first. */
    private fun releaseUp(start: EntitlementLedger, path: List<AttachmentId>, amount: Long): EntitlementLedger {
        if (amount == 0L) return start
        var local = start
        for (edge in path.asReversed()) {
            val patch = checkNotNull(local.release(SELF, edge, amount)) { "the release of $amount up ${edge.value} was refused" }
            local = allocator.piece(local, patch.delta)
        }
        return local
    }

    /**
     * [start] with the root able to fund [need] for an [acquire] or [extend], topped up when needed,
     * or why it cannot. When the operation would leave the root below the low watermark, this mints
     * enough that the target is left after it, so the operation is funded whatever its size. With no
     * capacity reconciled both levels are zero and nothing is minted ahead: the root funds [need]
     * from what it holds, or the operation is [Supply.Short].
     *
     * The float a top-up keeps beyond [need] is trimmed to the lifetime watermark, so it is never
     * what refuses. The shortfall itself may carry the minted supply to the watermark when [pick],
     * and to `Long.MAX_VALUE` when not (an [extend]); past that it is [Supply.Exhausted] (#3475).
     */
    private fun supplied(start: EntitlementLedger, need: Long, pick: Boolean): Supply {
        val held = start.holdings(root, SELF)
        if (capacity.slots <= 0L || held - need >= capacity.low) return if (held >= need) Supply.Funded(start) else Supply.Short
        val minted = start.mintedSupply(root, SELF)
        val shortfall = need - held
        // The float is what the target asks beyond the need, kept at or below the watermark.
        val amount = maxOf(shortfall, minOf(checkedSub(checkedAdd(capacity.target, need), held), LIFETIME_WATERMARK - minted))
        if (amount <= 0L) return Supply.Funded(start)
        val fits = if (pick) pickFits(minted, amount) else chargeFits(minted, amount)
        return if (fits) Supply.Funded(mintAt(start, amount)) else Supply.Exhausted
    }

    /**
     * [start] with the root holding at least [amount], minting the shortfall, and how many mints
     * that took; or `null` when the shortfall would carry the minted supply past `Long.MAX_VALUE`,
     * so the charge cannot be funded in whole (#3475). The one funding a charge reads.
     */
    private fun fund(start: EntitlementLedger, amount: Long): Pair<EntitlementLedger, Int>? {
        val shortfall = amount - start.holdings(root, SELF)
        if (shortfall <= 0L) return start to 0
        if (!chargeFits(start.mintedSupply(root, SELF), shortfall)) return null
        return mintAt(start, shortfall) to 1
    }

    /** Whether every edge of [path] has room for [amount] more within `Long`, the test a charge applies at each level (#3475). */
    private fun EntitlementLedger.roomFor(path: List<AttachmentId>, amount: Long): Boolean =
        path.all { chargeFits(effectiveIssuance(it), amount) }

    /**
     * A demand view for the one delegation that is not a call with a waiting set: a reload moving an
     * open lease onto its new path ([apply]). Each edge as the allocator last observed it; only
     * seating reads it, to find the front a newborn joins, and it observes nothing. Every charging
     * call observes its own waiting set instead (#3471).
     *
     * [ledger] is the working ledger as it stands for this lease, the leases moved before it
     * included, so a wanted edge's target is lifted from what it holds there ([wanted], #3707).
     */
    private fun observedDemand(ledger: EntitlementLedger, amount: Long): (AttachmentId) -> Demand =
        { edge -> if (allocator.lastObservedDemanding(edge) == true) wanted(ledger.outstanding(edge), amount) else Demand.NONE }

    /** This epoch's one mint id, `local#<epoch>`. */
    private val epochMintId: MintId get() = MintId("local#$epoch")

    /**
     * [start] with [amount] more minted at the root. The epoch keeps **one** mint record, whose
     * amount is everything the epoch has minted: mint records join by max, so the record carrying
     * the larger total supersedes the older one, and the count of records stays one per epoch. A
     * record per mint act would grow without bound, and [EntitlementLedger.holdings] at the root and
     * every root delegation's witness fold over all of them.
     *
     * The running total is read off [start], never kept beside it. An operation that mints on a
     * working ledger and is then refused discards that ledger, mint and all; a counter kept on the
     * engine would have advanced anyway, and the next mint would credit the root with supply that
     * was never minted. An engine started over a ledger that already holds its epoch's record
     * carries on from it for the same reason.
     */
    private fun mintAt(start: EntitlementLedger, amount: Long): EntitlementLedger {
        val total = checkedAdd(start.mintRecord(epochMintId)?.amount ?: 0L, amount)
        return allocator.piece(start, start.mint(epochMintId, root, SELF, total).delta)
    }

    /** An open lease and the path it was delegated down, which every later charge follows. */
    private data class OpenLease(val lease: Lease, val path: List<AttachmentId>)

    /**
     * The demand views one pick reads, [waiting] and [eligible], and the child edges it [held]:
     * waiting, with every waiting leaf beneath them beneath a group at its concurrency ceiling, so
     * the allocator bounds how far they trail their siblings (#3835). [pick] is what the pick reads:
     * the waiting view itself when [eligible] lifts to the same groups, which lets it read the
     * allocator's index (#3199), and [eligible] child by child otherwise.
     */
    internal class Demands(
        val waiting: (AttachmentId) -> Demand,
        val eligible: (AttachmentId) -> Demand,
        val held: (AttachmentId) -> Boolean,
        val pick: FairShareAllocator.PickView,
    )

    /**
     * The demand views a pick of [reservation] reads on [base], each lifted by the very predicate
     * the descent stops on ([reachable]). A subtree with no leasable leaf reached through ACTIVE
     * edges is never wanted, so no pick can lead into it.
     */
    internal fun demands(base: EntitlementLedger, waiting: Set<GroupId>, eligible: Set<GroupId>, reservation: Long): Demands =
        demands(base, waiting, eligible, uncapped = belowCeilings(waiting), reservation)

    /**
     * [demands], with the leaves of [waiting] that are below every ceiling given as [uncapped]. A
     * group is held when a leaf of [waiting] lies beneath it and no leaf of [uncapped] does.
     */
    private fun demands(base: EntitlementLedger, waiting: Set<GroupId>, eligible: Set<GroupId>, uncapped: Set<GroupId>, reservation: Long): Demands {
        val waitingGroups = base.reachable(waiting)
        // eligible ⊆ waiting, so equal sizes mean equal sets, and the lift is shared.
        val eligibleGroups = if (eligible.size == waiting.size) waitingGroups else base.reachable(eligible)
        val held = if (!leasable.hasCeilings) NOT_HELD else heldOver(base, waitingGroups - base.reachable(uncapped))
        val eligibleDemand = demandOver(base, eligibleGroups, reservation)
        // Both views are [wanted] over one lift at one grant, so the pick may read the waiting one ([FairShareAllocator.PickView.Waiting]).
        val pick = if (eligibleGroups === waitingGroups && reservation > 0L) {
            FairShareAllocator.PickView.Waiting(reservation)
        } else {
            FairShareAllocator.PickView.Each(eligibleDemand)
        }
        return Demands(demandOver(base, waitingGroups, reservation), eligibleDemand, held, pick)
    }

    /**
     * Whether a lease may end at [group]: the **one leasable predicate**. It is a leaf, it is not
     * the root, and the topology declares it a lane or an attached child whose template carries no
     * template ([leasable]). The descent stops only here, and every name a pick or an admission accepts is
     * tested by it, through [reachable]. A [LocalHeddleView] reads the same top-level predicate.
     */
    private fun EntitlementLedger.isLeasable(group: GroupId): Boolean = isLeasable(group, root, leasable)

    /**
     * Every group of [groups] a lease can end at and a delegation from the root can reach — leasable,
     * with every edge of its lineage ACTIVE — together with every group on those lineages: the lift
     * a demand view, an admission and an explanation all read.
     */
    private fun EntitlementLedger.reachable(groups: Collection<GroupId>): Set<GroupId> = reachable(groups, root, leasable)

    /** Whether a lease can end at [group] and a delegation reach it: [isLeasable], through ACTIVE edges only. */
    private fun EntitlementLedger.canEndAt(group: GroupId): Boolean = canEndAt(group, root, leasable)

    /** What one [attempt] at a reload came to. */
    private sealed interface Trial {
        /**
         * Leave these children out and attempt again; the working copy is discarded. [unfit] holds
         * every parent at which the weight budget refused an activation.
         */
        class LeaveOut(val refusals: List<StepRefusal>, val unfit: Set<GroupId>) : Trial

        /** Every child left in landed or is draining: swap [ledger] in and move each lease in [moved] onto its new path. */
        class Landed(
            val ledger: EntitlementLedger,
            val applied: List<TopologyStep>,
            val refusals: List<StepRefusal>,
            val moved: Map<LeaseId, List<AttachmentId>>,
        ) : Trial
    }

    /** What [descend] did. */
    internal sealed interface Descent {
        /** It ended at [leaf], with [ledger] the delegated result and [levels] each pick on the way. */
        class Reached(val ledger: EntitlementLedger, val leaf: GroupId, val levels: List<Level>) : Descent

        /** No pick could be made at [at]. */
        class Refused(val at: GroupId) : Descent

        /** The pick at [parent] chose an edge the reservation would carry past the lifetime watermark (#3475). */
        class Exhausted(val parent: GroupId) : Descent
    }

    /** Whether the root can fund a delegation: [supplied]'s answer. */
    internal sealed interface Supply {
        /** It can, on [ledger], topped up if it needed to be. */
        class Funded(val ledger: EntitlementLedger) : Supply

        /** It holds too little, and no capacity is reconciled to top it up. */
        data object Short : Supply

        /** A mint that would fund it would carry the minted supply past its limit (#3475). */
        data object Exhausted : Supply
    }

    /** One level of a [Descent]: the pick at [parent] chose [edge], on [seated], the ledger with [parent]'s children seated. */
    internal class Level(val parent: GroupId, val seated: EntitlementLedger, val edge: AttachmentId)

    /**
     * What [fromTopology] booted: the engine, and what booting it did, in the shape a reload
     * reports. [ApplyResult.refusals] is empty when the whole tree booted; otherwise it names every
     * group left out, and [heddle] runs the rest.
     *
     * @property heddle the engine, running every group [result] does not refuse.
     * @property result the steps the boot applied, and one refusal per group it left out.
     * @sample us.tractat.kuilt.heddle.sampleLocalBootRefusal
     */
    public data class Boot(public val heddle: LocalHeddle, public val result: ApplyResult)

    public companion object {
        /** The one writer. Internal: a consumer never needs to name it. */
        internal val SELF: ReplicaId = ReplicaId("local")

        /**
         * The largest single reservation or extension: 2^44, about 1.8 × 10^13 cost units. A lease
         * that runs longer is [extend]ed, or charged its overrun at [complete], which this does not
         * bound. It does not bound the service a parent hands down over its lifetime either; the
         * ledger's `Long` counters do (see "The lifetime limit" in the class KDoc).
         *
         * A pick grants a wanted edge the whole reservation however much is open beneath it: the
         * edge asks for [UNBOUNDED_TARGET] more than it holds (#3707), far above this. Only within
         * one reservation of `Long.MAX_VALUE` is the grant trimmed, and an edge there is long past
         * the lifetime watermark, so the pick answers `LifetimeExhausted` instead.
         */
        public const val MAX_RESERVATION: Long = 1L shl 44

        /**
         * The room a pick keeps below `Long.MAX_VALUE` on each lifetime counter: 2^58 cost units,
         * 16,384 charges of [MAX_RESERVATION] (see "The lifetime limit" in the class KDoc). An
         * [acquire], and a [FairShareAllocator.schedule] round, refuses rather than carry an
         * edge's effective issuance or the root's minted supply past `Long.MAX_VALUE` less this.
         * [admit], [extend] and [complete] use the room, so work already running is never refused
         * for the limit. It costs a caller one lease in 32 at [MAX_RESERVATION].
         */
        public const val LIFETIME_HEADROOM: Long = 1L shl 58

        /**
         * The largest overrun [complete] records: 2^57 cost units, half of [LIFETIME_HEADROOM]. An
         * overrun above it is recorded on no edge and minted nowhere. It is reported whole in
         * [LeaseOutcome.Done.unrecorded], the reservation is charged at the leaf as for a
         * completion at it, and nothing else changes, the wake memory included (see "The lifetime
         * limit" in the class KDoc).
         *
         * It exists so that one absurd cost cannot end an engine. Recorded, an overrun moves an
         * edge's issuance and the root's minted supply by its whole size, and a counter left past
         * the watermark refuses every later [acquire] for good. An overrun within the cap leaves a
         * counter past the watermark only when that counter was already within the cap of it, and
         * the headroom holds two of them. [admit] and [extend] amounts are bounded by
         * [MAX_RESERVATION], far below it, so the cap bites only at [complete].
         */
        public const val MAX_RECORDED_OVERRUN: Long = LIFETIME_HEADROOM / 2

        /**
         * How far above what it already holds a wanted edge's target sits: `Long.MAX_VALUE / 4`,
         * just under 2^61. A wanted edge advertises `outstanding + UNBOUNDED_TARGET`, saturating at
         * `Long.MAX_VALUE` ([wanted], #3707), so its need, `target − outstanding`, is this constant
         * until the sum saturates, far above any reservation however much is open beneath it.
         * [HeddlePolicy]'s subtraction is not overflow-checked, and the target is at most
         * `Long.MAX_VALUE`, and a negative outstanding's target is exactly this constant (the
         * `maxOf(outstanding, 0)` lift in [wanted]), so the subtraction cannot wrap for any
         * outstanding of `−3 × 2^61` or more; a target of `Long.MAX_VALUE` against an outstanding
         * of −1 would wrap. A healthy ledger's outstanding is never negative.
         */
        internal const val UNBOUNDED_TARGET: Long = Long.MAX_VALUE / 4

        internal fun requireReservation(name: String, amount: Long) =
            require(amount in 1L..MAX_RESERVATION) { "$name must be in 1..$MAX_RESERVATION, was $amount" }

        /** The index of the first edge of [path] that is not ACTIVE, or `null` when every edge is. */
        private fun EntitlementLedger.firstNotActiveIndex(path: List<AttachmentId>): Int? =
            path.indexOfFirst { lifecycle(it) != Lifecycle.ACTIVE }.takeIf { it >= 0 }

        /**
         * The index of the first edge of [path] an overrun of [amount] cannot cross: one that is not
         * ACTIVE, or whose effective issuance has no room for the whole [amount] within `Long`
         * (#3475). `null` when it can cross them all.
         */
        private fun EntitlementLedger.firstClosedToIndex(path: List<AttachmentId>, amount: Long): Int? =
            path.indexOfFirst { lifecycle(it) != Lifecycle.ACTIVE || !chargeFits(effectiveIssuance(it), amount) }.takeIf { it >= 0 }

        /** What [edge] still carries: issued, less returned and spent. `0` for an edge this ledger does not know. */
        private fun EntitlementLedger.outstanding(edge: AttachmentId): Long = edge(edge)?.outstanding ?: 0L

        /** The edge a step names; the [TopologyStep.Reconcile] of a group names none, and is never asked. */
        private fun TopologyStep.edgeOf(): AttachmentId = when (this) {
            is TopologyStep.Prepare -> record.id
            is TopologyStep.Activate -> edge
            is TopologyStep.Close -> edge
            is TopologyStep.Retire -> edge
            is TopologyStep.Reconcile -> error("a reconcile names no edge")
        }

        /** This ledger with [step] applied, or `null` when the ledger refuses it. A reconcile with nothing to move applies. */
        private fun EntitlementLedger.applyStep(step: TopologyStep): EntitlementLedger? = when (step) {
            is TopologyStep.Prepare -> prepare(step.record)?.let { piece(it.delta) }
            is TopologyStep.Activate -> activate(step.edge)?.let { piece(it.delta) }
            is TopologyStep.Close -> close(step.edge)?.let { piece(it.delta) }
            is TopologyStep.Retire -> retire(step.edge)?.let { piece(it.delta) }
            is TopologyStep.Reconcile -> when (val move = reconcileLocally(step.child)) {
                is Relocation.Moved -> piece(move.patch)
                Relocation.Nothing -> this
                is Relocation.Refused -> null
            }
        }

        /** The first edge of [path] that is not ACTIVE, or `null` when every edge is. */
        private fun EntitlementLedger.firstNotActive(path: List<AttachmentId>): AttachmentId? =
            firstNotActiveIndex(path)?.let(path::get)

        /**
         * An engine running [topology], issuing lease ids under [epoch], with no supply yet: it mints
         * its own once [reconcileCapacity] is called. Its [root] is the topology's root. It comes
         * back with what booting it did, as a [Boot].
         *
         * It boots the way every later reload arrives: the steps [apply] would run for [topology]
         * on an empty ledger, at generation 0, under the same weight budget. So the ids it starts
         * with are exactly [Topology.lower]'s, and there is no second, unfloored way to build a tree.
         *
         * **A boot leaves out what does not fit, and says so.** Where the weights of one group's
         * children do not fit the budget together (see "Failure surface"), that group and every
         * group beneath it are left out, each reported in [Boot.result] as a
         * [StepRefusal.Refused], and the rest of the tree boots. When the group is the [root],
         * nothing boots, and every group is reported. Unlike a reload's, the answer does not
         * depend on which sibling's activation tipped the set over, so it is the same whatever the
         * children are named and whatever order they are written in. [apply] a tree that fits to
         * bring the groups left out back.
         *
         * @sample us.tractat.kuilt.heddle.sampleLocalLease
         * @sample us.tractat.kuilt.heddle.sampleFairShareQueue
         * @sample us.tractat.kuilt.heddle.sampleLocalBootRefusal
         */
        public fun fromTopology(topology: Topology, policy: LocalPolicy, epoch: Long): Boot {
            val engine = LocalHeddle(
                topology.groupId(), policy, epoch, EntitlementLedger.ZERO, FairShareAllocator(SELF, policyConfig(policy)),
                Leasable.ByTopology(topology),
            )
            val booted = engine.atomically { engine.run(Topology.diff(topology, engine.ledger, generation = 0L), Attribution.SIBLING_SET) }
            return Boot(engine, booted)
        }

        /**
         * A throwaway engine over [ledger] that picks, and tops up, as one with [allocator]'s wake
         * memory and [capacity] would next, with [openElsewhere] counted against every ceiling beside
         * the leases it opens itself. [allocator] becomes its own, so pass a fork. What a
         * [LocalHeddleView] plays its questions forward on.
         */
        internal fun scratch(
            root: GroupId,
            policy: LocalPolicy,
            epoch: Long,
            ledger: EntitlementLedger,
            allocator: FairShareAllocator,
            leasable: Leasable,
            capacity: Capacity,
            openElsewhere: Map<GroupId, Int>,
        ): LocalHeddle =
            LocalHeddle(root, policy, epoch, ledger, allocator, leasable, openElsewhere).also { it.capacity = capacity }

        /**
         * An engine over [ledger] as it stands, with a fresh allocator, leasing what [leasable]
         * declares. For tests over a hand-built ledger; [fromTopology] is the public way to boot.
         */
        internal fun over(ledger: EntitlementLedger, root: GroupId, policy: LocalPolicy, epoch: Long, leasable: Leasable): LocalHeddle =
            LocalHeddle(root, policy, epoch, ledger, FairShareAllocator(SELF, policyConfig(policy)), leasable)

        /**
         * An engine that carries on from [snapshot], issuing new lease ids under [epoch].
         *
         * Every lease open in [snapshot] is open again under its own id, from whatever epoch issued
         * it, and charges down the path it was delegated on. The wake memory and the capacity come
         * back too, so the next picks and top-ups are the ones the persisted engine would have made,
         * and so does the topology it last applied, so it leases exactly the groups that one did.
         * [policy] is taken afresh: pass the one the persisted engine ran with for that to hold.
         *
         * [epoch] must be above [snapshot]'s. Treat it as a boot counter you persist and only ever
         * raise: lease ids are numbered from zero in each epoch, so restoring under an epoch an
         * earlier run already used could hand out an id that run handed out too. An older lease id
         * that is no longer open is then answered [LeaseOutcome.Stale], never [LeaseOutcome.Unknown].
         *
         * @throws IllegalArgumentException when [epoch] is not above [LocalHeddleSnapshot.epoch], or
         *   when [policy] cannot size [LocalHeddleSnapshot.totalSlots] (see [reconcileCapacity]).
         * @sample us.tractat.kuilt.heddle.sampleLocalPersistence
         */
        public fun restore(snapshot: LocalHeddleSnapshot, policy: LocalPolicy, epoch: Long): LocalHeddle {
            require(epoch > snapshot.epoch) {
                "a restore must run under an epoch above the snapshot's ${snapshot.epoch}, was $epoch"
            }
            return seeded(snapshot, policy, epoch)
        }

        /**
         * [LocalHeddleSnapshot.previewApply]: the engine [snapshot] was taken from, rebuilt under
         * its own epoch, since it issues no lease, and asked as [previewApply] asks a copy.
         */
        internal fun previewOf(snapshot: LocalHeddleSnapshot, policy: LocalPolicy, new: Topology, generation: Long): TopologyPreview =
            seeded(snapshot, policy, snapshot.epoch).previewedApply(new, generation, basis = null)

        /** An engine over [snapshot]'s state under [epoch], with no check that [epoch] is a fresh one: see [restore]. */
        private fun seeded(snapshot: LocalHeddleSnapshot, policy: LocalPolicy, epoch: Long): LocalHeddle {
            val allocator = FairShareAllocator(SELF, policyConfig(policy), snapshot.allocatorMemory)
            val leasable = Leasable.ByTopology(snapshot.lastApplied)
            return LocalHeddle(snapshot.root, policy, epoch, snapshot.ledger, allocator, leasable).also { engine ->
                for (persisted in snapshot.open) engine.open[persisted.lease.id] = OpenLease(persisted.lease, persisted.path)
                engine.reconcileCapacity(snapshot.totalSlots)
            }
        }

        /**
         * Read a snapshot from [bytes], encoded in [format] from [LocalHeddleSnapshot]'s serializer.
         * Never throws for what the bytes hold: see [RestoreResult].
         *
         * @sample us.tractat.kuilt.heddle.sampleLocalPersistence
         */
        public fun decode(bytes: ByteArray, format: BinaryFormat): RestoreResult =
            decoding { format.decodeFromByteArray(LocalHeddleSnapshot.serializer(), bytes) }

        /**
         * Read a snapshot from [text], encoded in [format] from [LocalHeddleSnapshot]'s serializer.
         * Never throws for what the text holds: see [RestoreResult].
         *
         * @sample us.tractat.kuilt.heddle.sampleLocalPersistence
         */
        public fun decode(text: String, format: StringFormat): RestoreResult =
            decoding { format.decodeFromString(LocalHeddleSnapshot.serializer(), text) }

        /**
         * The snapshot [bytes] rebuild from [full]: [bytes] hold a [LocalHeddleDelta] encoded in
         * [format] from its serializer, and the delta is applied to [full], the snapshot it was taken
         * against ([LocalHeddleDelta.applyTo]). Never throws for what the bytes hold: a delta of a
         * format this release does not read is [RestoreResult.UnsupportedVersion], and one that does
         * not decode, or cannot have been taken against [full], is [RestoreResult.Corrupt].
         *
         * @sample us.tractat.kuilt.heddle.sampleLocalDeltas
         */
        public fun decodeDelta(full: LocalHeddleSnapshot, bytes: ByteArray, format: BinaryFormat): RestoreResult =
            decoding { format.decodeFromByteArray(LocalHeddleDelta.serializer(), bytes).applyTo(full) }

        /**
         * The snapshot [text] rebuilds from [full]: as [decodeDelta] of bytes, for a [LocalHeddleDelta]
         * encoded in [format] as text.
         *
         * @sample us.tractat.kuilt.heddle.sampleLocalDeltas
         */
        public fun decodeDelta(full: LocalHeddleSnapshot, text: String, format: StringFormat): RestoreResult =
            decoding { format.decodeFromString(LocalHeddleDelta.serializer(), text).applyTo(full) }

        /**
         * [read] as a [RestoreResult]. A version this release does not read, a snapshot's or a
         * delta's, is [RestoreResult.UnsupportedVersion] with that value's own supported list. A format's decode errors are [kotlinx.serialization.SerializationException]s,
         * and a snapshot's own consistency check throws [IllegalArgumentException], which the former
         * extends, so one arm covers malformed bytes and a well-formed but inconsistent snapshot alike.
         * Nothing here suspends, so no cancellation passes through it.
         */
        private inline fun decoding(read: () -> LocalHeddleSnapshot): RestoreResult =
            try {
                RestoreResult.Restored(read())
            } catch (e: UnsupportedFormat) {
                RestoreResult.UnsupportedVersion(e.found, e.supported)
            } catch (e: IllegalArgumentException) {
                RestoreResult.Corrupt(e.message ?: e.toString())
            }

        /**
         * The allocator's policy: an unbounded quantum, because each pick's reservation rides in its
         * demand's `maximumUsefulGrant`, and no outstanding cap, because the caller owns concurrency.
         */
        internal fun policyConfig(policy: LocalPolicy): PolicyConfig =
            PolicyConfig(quantum = Long.MAX_VALUE, perChildOutstandingCap = Long.MAX_VALUE, sleeperCredit = policy.sleeperCredit)

        /**
         * The waiting view a pick's seat and wake step reads ([Demands.waiting]), over [competing],
         * a set already lifted by the descent's own predicate ([reachable]). For a read that takes
         * that step at every parent at once ([ShareLine]). The step reads no grant size, so the
         * largest reservation only fills the demand in.
         */
        internal fun waitingOver(ledger: EntitlementLedger, competing: Set<GroupId>): (AttachmentId) -> Demand =
            demandOver(ledger, competing, MAX_RESERVATION)

        /**
         * [wanted] for an edge whose child is in [groups], lifted from what it holds in [ledger],
         * and [Demand.NONE] for every other.
         *
         * The step at a parent reads its children on a ledger that can differ from [ledger] only on
         * edges above that parent: a descent, a charge and a reload each delegate down one edge per
         * parent, after that parent's step. So each child's outstanding here is the one the step
         * reads beside it.
         */
        private fun demandOver(ledger: EntitlementLedger, groups: Set<GroupId>, grant: Long): (AttachmentId) -> Demand =
            { edge -> if (ledger.record(edge)?.child in groups) wanted(ledger.outstanding(edge), grant) else Demand.NONE }

        /** Whether an edge leads to one of [groups], the groups a pick keeps within a bound of their siblings. */
        private fun heldOver(ledger: EntitlementLedger, groups: Set<GroupId>): (AttachmentId) -> Boolean =
            if (groups.isEmpty()) NOT_HELD else { edge -> ledger.record(edge)?.child in groups }

        /**
         * The demand a wanted edge advertises: at most [grant] in one go, toward a target
         * [UNBOUNDED_TARGET] above the [outstanding] it already holds, saturating at
         * `Long.MAX_VALUE` (#3707). So an edge that competes reads as demanding,
         * `target − outstanding > 0`, for every outstanding below `Long.MAX_VALUE`. At exactly
         * `Long.MAX_VALUE` it competes and does not demand: the one value where the two predicates
         * part. Such an edge is far past the lifetime watermark, so no pick could serve it anyway.
         *
         * A negative outstanding, which only a damaged ledger holds, lifts from zero, since [Demand]
         * refuses a negative target, and the edge still reads as demanding.
         */
        internal fun wanted(outstanding: Long, grant: Long): Demand =
            Demand(targetOutstanding = maxOf(outstanding, 0L).plusOrNull(UNBOUNDED_TARGET) ?: Long.MAX_VALUE, maximumUsefulGrant = grant)
    }
}

