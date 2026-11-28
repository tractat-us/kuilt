package us.tractat.kuilt.heddle

/**
 * The coordination-free **spend/reserve** surface a consumer gates work on — the honest
 * "either node type" contract shared by both heddle front doors.
 *
 * Both [heddleStatic]'s [HeddleNode] (no consensus) and [heddleGoverned]'s [GovernedHeddleNode]
 * (an H5 governed node) implement this, so an adapter that only needs to reserve-and-charge
 * entitlement — e.g. warp's `HeddleAdmissionControl` — accepts *either* without knowing which
 * front door minted the supply. The reservation lifecycle here is exactly the H4 data plane
 * (design §4.4): it is local, coordination-free, and never touches any consensus log.
 *
 * A reservation earmarks entitlement, the work runs, then [complete] charges the ledger exactly
 * once (or [cancel] releases it charging nothing). The verbs are idempotent by local single-writer
 * discipline: a second [complete]/[cancel] for the same [ReservationId] is a no-op.
 */
public interface FairShareExecution {

    /**
     * Earmark up to [maximumCost] service units against this peer's holdings at leaf [leaf]
     * (design §4.4). The earmark is local state, not replicated. Returns
     * [ReserveOutcome.Reserved] carrying the [ReservationId] to complete against;
     * [ReserveOutcome.NoHoldings] when available holdings at [leaf] cannot cover it, when [leaf]
     * cannot be reserved against at all, or, on a [HeddleNode], while a caller waits in
     * [HeddleNode.awaitReserve] at [leaf], since a reserve never jumps that queue; or
     * [GateClosed] when this peer may not author entitlement at all — only a governed node, before
     * its own `enroll(self)` applies or after it departs (issue #1892).
     */
    public fun reserve(leaf: GroupId, maximumCost: Long): ReserveOutcome

    /**
     * Complete reservation [id], charging [actualCost] (`0 ≤ actualCost ≤` the reserved maximum)
     * and releasing the earmark (design §4.4). Idempotent: a later call for the same [id] is a
     * no-op, and an unknown [id] is silently ignored.
     */
    public fun complete(id: ReservationId, actualCost: Long)

    /**
     * Cancel reservation [id] — a completion charging zero service (design §4.4). It is for work
     * that never ran. Work that held its earmark settles with [complete] at what it cost, however it
     * ended, since a cancel of work that ran is charged nothing and its siblings pay for the ride.
     */
    public fun cancel(id: ReservationId)

    /**
     * This peer's total outstanding earmark at leaf [leaf] — reserved-but-not-yet-completed
     * service (design §4.4). The spendable-now amount is `holdings(leaf, self) − earmarked(leaf)`.
     */
    public fun earmarked(leaf: GroupId): Long
}
