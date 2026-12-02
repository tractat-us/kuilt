package us.tractat.kuilt.heddle

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.quilter.MonotonicMillis
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * Bootstrap a node over a live [Seam] with a fixed roster, advertise appetite, run an
 * allocation round, then reserve and complete leaf work. Every peer that calls
 * [heddleStatic] with the same root, mint, and topology begins from an identical ledger
 * and stays in step over the fabric.
 *
 * [replicationClock] and [random] are what the ledger's replicator times and draws its anti-entropy
 * peer from: an app passes `MonotonicMillis.System` and `Random.Default` (or leaves both out), and a
 * test on virtual time passes `MonotonicMillis { testScheduler.currentTime }` and a seeded `Random`.
 */
@Suppress("unused")
internal fun CoroutineScope.sampleHeddleNode(seam: Seam, replicationClock: MonotonicMillis, random: Random) {
    val root = GroupId("root")
    val leaf = GroupId("leaf")
    val self = ReplicaId(seam.selfId.value)
    val e = AttachmentRecord(AttachmentId("root→leaf"), root, leaf, Weight.ONE)

    val node = heddleStatic(
        seam = seam,
        self = self,
        root = root,
        mint = mapOf(self to 100L),        // this peer starts holding 100 units at the root
        topology = listOf(e),              // root → leaf, prepared and active at bootstrap
        clock = { Instant.fromEpochMilliseconds(0L) },
        config = HeddleConfig(
            policy = PolicyConfig(quantum = 10L),
            maxHoldingsPerPeer = 1_000L,
            random = random, // a seeded Random in a test; production leaves the default, Random.Default
        ),
        epoch = 1L,                        // a persisted monotonic boot counter — bumped every restart
        replicationClock = replicationClock, // monotonic, never the wall clock above
    )

    // The leaf wants work; one scheduling round delegates entitlement down toward it.
    node.advertise(e.id, Demand(targetOutstanding = 100L, maximumUsefulGrant = 100L))
    check(node.schedule(root) is ScheduleOutcome.Delegated)

    // Leaf work reserves a slice, runs, then completes — completing twice charges once.
    val outcome = node.reserve(leaf, maximumCost = 10L)
    check(outcome is ReserveOutcome.Reserved)
    val held = node.ledger.value.holdings(leaf, self)
    node.complete(outcome.id, actualCost = 7L)
    node.complete(outcome.id, actualCost = 7L) // idempotent no-op
    check(node.ledger.value.holdings(leaf, self) == held - 7L) // charged seven, once
    check(node.earmarked(leaf) == 0L) // and the earmark of ten is released
}

/**
 * Bootstrap a **Raft-governed** node: the same data plane as [heddleStatic], but supply and topology
 * are created at runtime through the consensus log, so a split-brain can never both mint and two
 * overlapping reshapes serialize (the loser surfaces as a [ControlConflict]). The spend path
 * (`schedule`/`reserve`/`complete`) never touches the log. Here `raft` is any [RaftNode] over the
 * cluster; in tests it comes from `MultiNodeRaftSim`. [replicationClock] and [random] are passed as
 * in [sampleHeddleNode].
 */
@Suppress("unused")
internal suspend fun CoroutineScope.sampleHeddleGoverned(
    seam: Seam,
    raft: us.tractat.kuilt.raft.RaftNode,
    replicationClock: MonotonicMillis,
    random: Random,
) {
    val root = GroupId("root")
    val leaf = GroupId("leaf")
    val self = ReplicaId(seam.selfId.value)
    val edge = AttachmentId("root→leaf")

    val node = heddleGoverned(
        seam = seam,
        self = self,
        raft = raft,
        root = root,
        clock = { Instant.fromEpochMilliseconds(0L) },
        config = HeddleConfig(
            policy = PolicyConfig(quantum = 10L),
            maxHoldingsPerPeer = 1_000L,
            random = random, // a seeded Random in a test; production leaves the default, Random.Default
        ),
        incarnation = "boot-2026-07-24T00:00:00Z", // fresh per process incarnation — a boot id / epoch / UUID
        epoch = 1L,                                // numeric per-boot counter — bumped every restart
        replicationClock = replicationClock,       // monotonic, never the wall clock above
    )

    // Before enrolling, the write gate is closed and both spend verbs say so rather than looking idle.
    check(node.schedule(root) is GateClosed)

    // Enrolling self is what opens this node's write gate: until it applies, `reserve` and `schedule`
    // answer GateClosed, so an unenrolled peer can never author entitlement (#1693, #1892).
    check(node.enroll(self) is ControlOutcome.Applied)

    // Mint and reshape are serialized through the Raft log — each returns a structured outcome.
    check(node.mint(self, 100L) is ControlOutcome.Applied)
    node.prepare(AttachmentRecord(edge, root, leaf, Weight.ONE))
    node.activate(edge)

    // The spend path is coordination-free — it issues no consensus messages.
    node.advertise(edge, Demand(targetOutstanding = 100L, maximumUsefulGrant = 100L))
    node.schedule(root) // Delegated, or NothingToDelegate if no holdings can move
    when (val outcome = node.reserve(leaf, maximumCost = 10L)) {
        is ReserveOutcome.Reserved -> node.complete(outcome.id, actualCost = 7L)
        ReserveOutcome.NoHoldings -> Unit // lane exhausted — try again once entitlement flows in
        is ReserveOutcome.AtCeiling -> Unit // a ceiling across peers is full — try again once a reservation beneath it ends
        is GateClosed -> error("enrolled above, yet the write gate is closed: ${outcome.reason}")
    }
}

/**
 * Read what one [HeddleNode.schedule] call did at [root]. Every arm but [ScheduleOutcome.Delegated]
 * wrote nothing to the ledger: the newborns a call seats before its first pick land in the same
 * patch as that pick, or not at all.
 */
internal fun HeddleNode.sampleScheduleOutcomes(root: GroupId): String =
    when (val outcome = schedule(root)) {
        // Granted this many rounds. A call that granted and then met a refusal answers this; the next call answers the refusal.
        is ScheduleOutcome.Delegated -> "delegated ${outcome.grants}"
        // Nothing to move toward any advertised demand: an idle tree, or no holdings at the root.
        ScheduleOutcome.NothingToDelegate -> "idle"
        // The pick chose an edge near the end of its Long lifetime counter. Leave the work queued: nothing clears it.
        is ScheduleOutcome.LifetimeExhausted -> "exhausted at ${outcome.parent.value}"
        // The active children's weights put a pick's sums out of Long, as gossip can merge. Close one of them.
        is ScheduleOutcome.WeightBudget -> "stuck at ${outcome.parent.value}: close a child, its weights cannot be summed"
        // Only a governed node has a write gate; a static node never answers this.
        is GateClosed -> "gate closed: ${outcome.reason}"
    }

/**
 * Repair this peer's own row after an internal group was reweighted under [heddleStatic]: the old
 * edge into [child] is retired, the new one is active, and what this peer spent through the old
 * one is re-homed onto the new one. Every peer runs this for itself.
 */
internal fun HeddleNode.sampleReconcileOwn(child: GroupId): String =
    when (val outcome = reconcileOwn(child)) {
        // Moved: this peer's share of the old edges now rides the live edge.
        is ReconcileOwnOutcome.Repaired -> "moved ${outcome.credit} credit and ${outcome.spent} spent onto ${outcome.onto.value}"
        // This peer's row is already drained. Calling again is harmless.
        ReconcileOwnOutcome.NothingToRepair -> "nothing of mine to move"
        // The retire, or the new edge's activation, has not reached this peer yet. Call again later.
        ReconcileOwnOutcome.NoRetiredEdge -> "no retired edge yet"
        ReconcileOwnOutcome.NoLiveEdge -> "no live edge yet"
        // The rest write nothing and do not clear by themselves: the tree needs an operator.
        is ReconcileOwnOutcome.TwoLiveEdges -> "close all but one of ${outcome.edges.map { it.value }}"
        is ReconcileOwnOutcome.CrossParent -> "retired edges hang off ${outcome.foreign.values.map { it.value }}, not ${outcome.liveParent.value}"
        is ReconcileOwnOutcome.Refused -> "refused: ${outcome.reason}"
    }

/**
 * Wait for holdings at [leaf] instead of polling [HeddleNode.reserve]. The call returns once this
 * peer can earmark the request, in turn behind any earlier waiter at the same leaf, or at once when
 * the leaf cannot be reserved against at all.
 */
internal suspend fun HeddleNode.sampleAwaitReserve(leaf: GroupId): String =
    when (val outcome = awaitReserve(leaf, maximumCost = 10L)) {
        // Holdings came in, or an earlier reservation here finished. Run the work, then charge what it cost.
        is ReserveOutcome.Reserved -> {
            complete(outcome.id, actualCost = 7L)
            "ran"
        }
        // Not a lane on this peer's view of the tree: it has an active child, no live lineage, or no inbound edge yet.
        is AwaitReserveOutcome.Unreservable -> "cannot reserve at ${outcome.leaf.value}: ${outcome.reason}"
        // The node's scope was cancelled, so nothing would ever wake the wait.
        AwaitReserveOutcome.NodeClosed -> "node closed"
    }

/**
 * The untimed [HeddleNode.awaitReserve] inside `withTimeoutOrNull`, for a caller that already has a
 * timeout around its work. Prefer the timed form. Here a timeout, or a cancel of this caller, can win
 * after the wait has returned and before the block does, and `withTimeoutOrNull` then drops the
 * reservation the wait took. So the id is kept outside the block and handed back unless the caller
 * got it.
 */
internal suspend fun HeddleNode.sampleAwaitReserveWithin(leaf: GroupId, patience: Duration): ReservationId? {
    var taken: ReservationId? = null
    var kept = false
    try {
        val id = withTimeoutOrNull(patience) {
            (awaitReserve(leaf, maximumCost = 10L) as? ReserveOutcome.Reserved)?.id?.also { taken = it }
        }
        kept = id != null
        return id
    } finally {
        // The wait took an earmark the caller never got: hand it back, or it stays earmarked for good.
        if (!kept) taken?.let { cancel(it) }
    }
}

/**
 * Wait at most [patience] for holdings at [leaf]. The timeout bounds only the waiting, never the
 * reservation, so a call that timed out holds nothing and the timeout cannot drop a reservation it
 * made. The id is the caller's to settle from here, and a cancel at any suspension before the caller
 * keeps it drops it; [sampleWithReservationFor] has no such point.
 */
internal suspend fun HeddleNode.sampleAwaitReserveFor(leaf: GroupId, patience: Duration): ReservationId? =
    when (val outcome = awaitReserve(leaf, maximumCost = 10L, timeout = patience)) {
        is ReserveOutcome.Reserved -> outcome.id
        // Nothing was taken, so there is nothing to cancel.
        TimedReserveOutcome.TimedOut -> null
        is AwaitReserveOutcome.Unreservable, AwaitReserveOutcome.NodeClosed -> null
    }

/**
 * Wait for holdings at [leaf], run the work with the reservation, and charge what it cost. The node
 * holds the id for the block's whole life: a block that throws, is cancelled, or returns without
 * settling is charged the whole `maximumCost` for it, so nothing stays earmarked whatever the
 * caller's scope does, and failing never makes work free. A block whose work never ran calls
 * `cancel(id)` to pay nothing.
 */
internal suspend fun HeddleNode.sampleWithReservation(leaf: GroupId): String =
    when (val result = withReservation(leaf, maximumCost = 10L) { id -> complete(id, actualCost = 7L); "ran" }) {
        // The block ran and settled its reservation, so the charge at its end does nothing.
        is ReservationResult.Ran -> result.value
        // Nothing was reserved, so there is nothing to settle.
        is AwaitReserveOutcome.Unreservable -> "cannot reserve at ${result.leaf.value}: ${result.reason}"
        AwaitReserveOutcome.NodeClosed -> "node closed"
    }

/**
 * Wait at most [patience] for holdings at [leaf], then run the work as [sampleWithReservation] does.
 * The timeout bounds the wait, never the work.
 */
internal suspend fun HeddleNode.sampleWithReservationFor(leaf: GroupId, patience: Duration): String =
    when (val result = withReservation(leaf, maximumCost = 10L, timeout = patience) { id -> complete(id, actualCost = 7L); "ran" }) {
        is ReservationResult.Ran -> result.value
        // The wait ran out; the block never ran, and nothing is held.
        TimedReserveOutcome.TimedOut -> "timed out"
        is AwaitReserveOutcome.Unreservable, AwaitReserveOutcome.NodeClosed -> "not reservable"
    }

/**
 * Wait at most [patience] for a governed node's write gate and holdings at [leaf], then run the work
 * as [sampleWithReservation] does. A node that has not yet applied its own enroll waits for it; one
 * that departed, or met a control entry it cannot read, answers `GateClosed` at once.
 */
internal suspend fun GovernedHeddleNode.sampleGovernedWithReservation(leaf: GroupId, patience: Duration): String =
    when (val result = withReservation(leaf, maximumCost = 10L, timeout = patience) { id -> complete(id, actualCost = 7L); "ran" }) {
        is ReservationResult.Ran -> result.value
        // The block never ran and nothing is held: this peer may not author a slot.
        is GateClosed -> "gate closed: ${result.reason}"
        TimedReserveOutcome.TimedOut -> "timed out"
        is AwaitReserveOutcome.Unreservable, AwaitReserveOutcome.NodeClosed -> "not reservable"
    }
