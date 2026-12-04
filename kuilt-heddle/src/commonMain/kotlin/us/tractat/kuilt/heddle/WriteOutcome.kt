package us.tractat.kuilt.heddle

import us.tractat.kuilt.crdt.ReplicaId

/**
 * What [FairShareExecution.reserve] did — a reservation, an honest "nothing to spend here", a
 * ceiling across peers holding it back, or a refusal because this peer may not author entitlement
 * at all yet.
 *
 * They are separate types because the old `ReservationId?` return let a node that had never
 * enrolled answer `null`, which a caller cannot tell apart from an idle lane (issue #1892). Branch on
 * all four; a `when` over this type is exhaustive without an `else`.
 */
public sealed interface ReserveOutcome {

    /**
     * The earmark was taken; complete or cancel [id] exactly once. [HeddleNode.awaitReserve] answers
     * the same type when its wait ends in a reservation, so both calls hand back one kind of id.
     */
    public data class Reserved(public val id: ReservationId) : ReserveOutcome, AwaitReserveOutcome

    /**
     * Nothing to earmark, for one of three reasons. This peer's spendable holdings at the leaf cannot
     * cover the request. The group cannot be reserved against at all — a non-leaf, a root with no
     * inbound edge to charge, or a quarantined lineage. Or, on a [HeddleNode], a caller already waits
     * in [HeddleNode.awaitReserve] at the leaf, and a reserve never jumps that queue. Only the first
     * is the ordinary "lane exhausted" answer that clears once entitlement flows in. The third clears
     * when the waiters ahead are served or leave, which never happens while the head of the queue
     * waits for more than the leaf will ever hold.
     */
    public data object NoHoldings : ReserveOutcome

    /**
     * A ceiling across peers holds the reservation back: [group], a capped group on the leaf's path,
     * has no permit free on this peer, so nothing was earmarked. "The ceiling is 8, this peer holds 2
     * and both are busy" is `AtCeiling(group, limit = 8, held = 2)` (design §11.2, #3813).
     *
     * It is answered after every reason the leaf cannot be reserved against, and before
     * [NoHoldings]: a capped leaf with no holdings and no free permit says the ceiling. [group] is
     * the capped group nearest the root that holds the reservation back. It holds it back too while
     * a caller in [HeddleNode.awaitReserve] beneath [group] waits on [group], so a freed permit goes
     * to the oldest waiter beneath it and a reserve never jumps that queue.
     *
     * It clears when a reservation beneath [group] on this peer completes or is cancelled. A permit
     * freed on another peer raises nothing here: permits do not move between peers yet.
     * [HeddleNode.awaitReserve] waits on it, so [AwaitReserveOutcome] has no such arm.
     *
     * @property group the capped group that holds the reservation back.
     * @property limit the ceiling in force at [group]: every permit granted there, held by whichever peer.
     * @property held the permits this peer holds at [group], free or in use. Never negative: a peer
     *   whose view is partial can compute fewer than none, and that reads as none.
     */
    public data class AtCeiling(public val group: GroupId, public val limit: Long, public val held: Long) : ReserveOutcome
}

/**
 * What the timed [HeddleNode.awaitReserve] did when it stopped waiting: everything the untimed form can
 * answer, an [AwaitReserveOutcome], or [TimedOut]. A `when` over this type is exhaustive without an
 * `else`.
 */
public sealed interface TimedReserveOutcome : GovernedTimedReserveOutcome {

    /**
     * The timeout passed and no earmark was taken. Nothing is held for the caller, so there is nothing
     * to cancel. The timed [HeddleNode.withReservation] answers it too, and its block never ran.
     */
    public data object TimedOut : TimedReserveOutcome, TimedReservationResult<Nothing>
}

/**
 * What [HeddleNode.awaitReserve] did when it stopped waiting: took the earmark, or found that the wait
 * could not end in one.
 *
 * There is no "no holdings" arm, because waiting for holdings is the call's whole job. Every arm but
 * [ReserveOutcome.Reserved] is an answer it gives instead of waiting for ever: the group cannot be
 * reserved against as this peer sees the tree now, or the node is gone. A `when` over this type is
 * exhaustive without an `else`, and the untimed call cannot answer [TimedReserveOutcome.TimedOut].
 */
public sealed interface AwaitReserveOutcome : TimedReserveOutcome, GovernedAwaitReserveOutcome {

    /**
     * No reservation can be taken at [leaf] as the tree stands on this peer now, for [reason], so the
     * call did not wait. A waiter already queued there is answered this as soon as the tree changes
     * under it. It is a reading of this peer's view, not a verdict on the tree: a group whose edge has
     * not reached this peer yet reads as [Reason.NoInboundEdge], and one whose last active child
     * closes becomes reservable again. Wait for the tree you need, then call again.
     */
    public data class Unreservable(public val leaf: GroupId, public val reason: Reason) :
        AwaitReserveOutcome,
        ReservationResult<Nothing>

    /** Why [Unreservable]: the three reasons [HeddleNode.reserve] answers `NoHoldings` without reading holdings. */
    public sealed interface Reason {

        /** The group has an ACTIVE child edge, so its holdings are the scheduler's to hand down ([EntitlementLedger.isLeaf]). */
        public data object HasActiveChildren : Reason

        /**
         * Edges into the group are on this peer's view, but no live path runs from it to the root
         * ([EntitlementLedger.lineageOf]): its inbound edge is not active yet, or its lineage is
         * quarantined, with two live inbound edges, a cycle or a divergent record on the way up.
         */
        public data object NoLiveLineage : Reason

        /**
         * No edge into the group is on this peer's view, so there is nothing to charge: it is the
         * root, or a group this peer has not heard of yet.
         */
        public data object NoInboundEdge : Reason
    }

    /**
     * Nothing will serve the wait: the node's scope has been cancelled, or the seam its ledger rides
     * has torn, which closes the replicator, so no merge reaches the ledger and no local write lands
     * on it. A node in that state takes no new wait: a call made after it answers this at once, and
     * every queued waiter is answered it as soon as the scope completes or the seam tears.
     */
    public data object NodeClosed : AwaitReserveOutcome, ReservationResult<Nothing>
}

/**
 * What the timed [HeddleNode.withReservation] did: everything the untimed form can answer, a
 * [ReservationResult], or [TimedReserveOutcome.TimedOut], when the wait ran out and the block never
 * ran. A `when` over this type is exhaustive without an `else`.
 */
public sealed interface TimedReservationResult<out T> : GovernedTimedReservationResult<T>

/**
 * What [HeddleNode.withReservation] did: ran the block with a reservation and answers what it
 * returned, in [Ran], or never ran it, because the leaf cannot be reserved against
 * ([AwaitReserveOutcome.Unreservable]) or the node is gone ([AwaitReserveOutcome.NodeClosed]). In
 * every arm but [Ran] nothing was reserved, so nothing is held. A `when` over this type is exhaustive
 * without an `else`.
 */
public sealed interface ReservationResult<out T> : TimedReservationResult<T>, GovernedReservationResult<T> {

    /** The block ran with a reservation and returned [value]; the reservation has been settled. */
    public data class Ran<out T>(public val value: T) : ReservationResult<T>
}

/**
 * What the timed [GovernedHeddleNode.awaitReserve] did: everything the static node's timed form can
 * answer, a [TimedReserveOutcome], or [GateClosed]. A `when` over this type is exhaustive without an
 * `else`.
 *
 * Each governed type is a supertype of its static counterpart, so a static answer is a governed one,
 * and [GateClosed] is on the governed side only: a static [HeddleNode] has no write gate.
 */
public sealed interface GovernedTimedReserveOutcome

/**
 * What the untimed [GovernedHeddleNode.awaitReserve] did: an [AwaitReserveOutcome], or [GateClosed]
 * when this peer's write gate is shut for a reason other than waiting for its own enrollment. A gate
 * awaiting enrollment is one more thing the call waits for. A `when` over this type is exhaustive
 * without an `else`.
 */
public sealed interface GovernedAwaitReserveOutcome : GovernedTimedReserveOutcome

/**
 * What the timed [GovernedHeddleNode.withReservation] did: a [TimedReservationResult], or
 * [GateClosed], when its block never ran. A `when` over this type is exhaustive without an `else`.
 */
public sealed interface GovernedTimedReservationResult<out T>

/**
 * What the untimed [GovernedHeddleNode.withReservation] did: a [ReservationResult], or [GateClosed],
 * when its block never ran and nothing was reserved. A `when` over this type is exhaustive without an
 * `else`.
 */
public sealed interface GovernedReservationResult<out T> : GovernedTimedReservationResult<T>

/**
 * What [HeddleNode.schedule] and [GovernedHeddleNode.schedule] did: delegated something, found
 * nothing to delegate, stopped because the parent cannot be ordered or its pick met the lifetime
 * limit, or, on a governed node only, was refused because this peer may not author entitlement yet
 * (issue #1892).
 *
 * [NothingToDelegate] clears by itself once holdings or demand arrive. [WeightBudget] does not: it
 * is a property of the parent's children, so every later call at that parent answers the same until
 * the children change. [LifetimeExhausted] lasts while the full edge is picked.
 */
public sealed interface ScheduleOutcome {

    /**
     * [grants] allocation rounds landed, each one a delegation down the tree. Always positive — zero
     * grants is [NothingToDelegate], never `Delegated(0)`. A call that granted and then met a
     * refusal answers this, and the next call at that parent answers the refusal.
     */
    public data class Delegated(public val grants: Int) : ScheduleOutcome {
        init {
            require(grants > 0) { "Delegated needs at least one grant, was $grants; zero is NothingToDelegate" }
        }
    }

    /**
     * The scheduler ran and delegated nothing: it found no holdings to move toward any advertised
     * demand, or no child of the parent is asking for any.
     */
    public data object NothingToDelegate : ScheduleOutcome

    /**
     * The pick at [parent] chose an edge whose effective issuance the grant would carry past the
     * lifetime watermark, `Long.MAX_VALUE` less `LocalHeddle.LIFETIME_HEADROOM`, on this peer's
     * view (#3475), and nothing was written. A full edge that is next in line stalls its parent
     * rather than being skipped, so this lasts while that edge is picked. Peers that each grant
     * under their own view can merge past the watermark: their unmerged grants are absorbed while
     * those on one edge total at most `LocalHeddle.LIFETIME_HEADROOM`, and past `Long` the merged
     * sum throws when read, never wraps. A grant is bounded by the quantum and the holdings it is
     * drawn from, not by `LocalHeddle.MAX_RESERVATION`.
     */
    public data class LifetimeExhausted(public val parent: GroupId) : ScheduleOutcome

    /**
     * [parent]'s active children carry weights whose products a pick forms leave `Long`, so no pick
     * there can be computed, or that are too fine for one full lease, and nothing was written
     * (#3353). The control log refuses such a set act by act, but the replicated ledger can still hold one: two peers each activating a child
     * that fits beside what they see, or one peer receiving a later `Activate` before an earlier
     * `Close`. It clears once one of the children closes.
     */
    public data class WeightBudget(public val parent: GroupId) : ScheduleOutcome
}

/**
 * The write gate is closed: this peer may not author entitlement, so it neither reserved nor
 * delegated anything. Returned by [GovernedHeddleNode.reserve] and [GovernedHeddleNode.schedule]; a
 * static [HeddleNode] has no gate and never returns it.
 *
 * It is one type in both results on purpose. "Closed" is a property of the *node*, not of the call,
 * so a caller can handle it once — and each reason the gate closes, such as a control-log entry this
 * peer cannot read ([Reason.UnreadableControlEntry]), is a [Reason], not a new arm in
 * [ReserveOutcome] or [ScheduleOutcome]. A caller that branches on `GateClosed` and treats [reason]
 * as diagnostic text keeps compiling when one is added; a caller that `when`s over [Reason] does not,
 * which is the point of matching on it.
 *
 * Closed is not always a bug. Every governed node boots closed and opens only when its own
 * post-boot `enroll(self)` has applied, so the gate is legitimately shut for a short window on every
 * start. What used to be the bug is that nothing *said* so (`docs/heddle-ledger-relocation-design.md`
 * §13.2, §14 item 7). Closed for [Reason.UnreadableControlEntry] is the opposite case: it does not
 * clear by itself, and it needs an operator.
 *
 * @property replica the peer whose gate is closed.
 * @property reason why it is closed.
 */
public data class GateClosed(
    public val replica: ReplicaId,
    public val reason: Reason,
) : ReserveOutcome,
    ScheduleOutcome,
    GovernedAwaitReserveOutcome,
    GovernedReservationResult<Nothing> {

    /** Why a governed node's write gate is closed. */
    public sealed interface Reason {

        /**
         * This incarnation has not yet applied its own `enroll(self)`. Normal for a moment after
         * every boot; permanent if the consumer never enrolls, which is the mistake this type
         * exists to make visible.
         */
        public data object AwaitingEnrollment : Reason

        /** This peer applied its own `depart()` and has promised to author nothing more. */
        public data object Departed : Reason

        /**
         * This peer met a log entry it cannot read, at log [index], and has stopped applying the
         * log there. It no longer knows the true control state, so writing from what it does know
         * could break conservation (issue #1738).
         *
         * This is a latch. Nothing in this process clears it: `enroll` is refused, and a restart
         * replays the same log to the same entry and closes again. Recovery is a build that can read
         * the entry, or starting the group on a fresh log. There is no migrator.
         *
         * @property index the log index of the entry.
         * @property version the format the entry's header names: `0` if it has no header, which covers
         *   both an act from before the control log carried one and bytes heddle never wrote, or `null`
         *   if it was cut off before its version byte.
         */
        public data class UnreadableControlEntry(public val index: Long, public val version: Int?) : Reason
    }
}

/** [FairShareAllocator.schedule]'s answer as [HeddleNode.schedule]'s: one arm for one arm. */
internal fun AllocationOutcome.toScheduleOutcome(): ScheduleOutcome = when (this) {
    is AllocationOutcome.Delegated -> ScheduleOutcome.Delegated(grants)
    AllocationOutcome.NothingToDelegate -> ScheduleOutcome.NothingToDelegate
    is AllocationOutcome.LifetimeExhausted -> ScheduleOutcome.LifetimeExhausted(parent)
    is AllocationOutcome.WeightBudget -> ScheduleOutcome.WeightBudget(parent)
}

/**
 * What [HeddleNode.reconcileOwn] did: it moved this peer's own share of a retired edge's accounts,
 * found none of its own left to move, could not move yet, or must not move at all.
 *
 * [NoRetiredEdge] and [NoLiveEdge] clear by themselves as the reweight's steps reach this peer, so
 * call again later. [TwoLiveEdges], [CrossParent] and [Refused] do not: nothing was written, and
 * the strand stays as it is until an operator changes the tree.
 */
public sealed interface ReconcileOwnOutcome {

    /**
     * This peer's share moved from the retired edges [from] onto the live edge [onto]. [credit] is
     * what the old edges carried for this peer, issued less returned. [spent] is the service already
     * charged through them, which moves with it.
     */
    public data class Repaired(
        public val onto: AttachmentId,
        public val from: List<AttachmentId>,
        public val credit: Long,
        public val spent: Long,
    ) : ReconcileOwnOutcome

    /**
     * This peer's rows on the retired edges are already drained: it repaired before, or it never
     * wrote there. Other peers' rows may still be stranded, and each of them repairs its own.
     */
    public data object NothingToRepair : ReconcileOwnOutcome

    /** This peer sees no retired edge into the child: the retire has not reached it yet, or there is none. */
    public data object NoRetiredEdge : ReconcileOwnOutcome

    /** The child has a retired inbound edge and no live one yet: the new edge is not active on this peer's view. */
    public data object NoLiveEdge : ReconcileOwnOutcome

    /**
     * The child has two or more live inbound [edges], so there is no one edge to move onto. The
     * ledger quarantines such a child (`LedgerConflict.DualActiveInbound`), and it does not clear by
     * itself: an operator closes and drains all but one of the edges, and then this peer calls again.
     */
    public data class TwoLiveEdges(public val edges: List<AttachmentId>) : ReconcileOwnOutcome

    /**
     * Some retired edges into the child hang off another parent than its live edge's [liveParent]:
     * [foreign] names each such edge with its parent. A move conserves only within one parent, so
     * nothing moved, the same-parent edges included. It does not clear by itself.
     */
    public data class CrossParent(
        public val liveParent: GroupId,
        public val foreign: Map<AttachmentId, GroupId>,
    ) : ReconcileOwnOutcome

    /**
     * The ledger refused the move, and [reason] says why: this peer's own rows cannot cover what was
     * charged through them, as when it spent credit another peer handed it, or they are inconsistent,
     * as a restart that moved from stale finals can leave them. Nothing was written and the strand
     * stays.
     */
    public data class Refused(public val reason: String) : ReconcileOwnOutcome
}
