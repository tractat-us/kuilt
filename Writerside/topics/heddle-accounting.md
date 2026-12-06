# Inside Heddle

A job reserves ten units, spends seven, and frees three. Follow the books
as devices lose touch and teams change.

## Where the allowance lives

The budget starts at a root group and flows to its children. Each child has
a weight relative to its siblings. Teams can divide their shares among
subgroups. Heddle calls these groups **tenants** and their links **attachments**.

The `EntitlementLedger` records allowance created, delegated, returned,
transferred, and spent. Each peer writes its own counters; peers merge copies
without counting the same grant twice. For valid operations, created budget
equals holdings plus spending. Passing a unit to a child leaves no second
copy for its parent.

## Reserve, then charge

A team advertises **demand**: how much work it could usefully take.
`schedule(parent)` uses demand and weights to pass allowance toward children.
Demand expires and can be stale; it never grants permission to spend.

Once a leaf holds allowance, work reserves a maximum cost:

<!-- verbatim from kuilt-heddle/src/commonSamples/kotlin/us/tractat/kuilt/heddle/EntitlementLedgerSamples.kt#sampleHeddleNode -->

```kotlin
val outcome = node.reserve(leaf, maximumCost = 10L)
check(outcome is ReserveOutcome.Reserved)
val held = node.ledger.value.holdings(leaf, self)
node.complete(outcome.id, actualCost = 7L)
node.complete(outcome.id, actualCost = 7L) // idempotent no-op
check(node.ledger.value.holdings(leaf, self) == held - 7L) // charged seven, once
check(node.earmarked(leaf) == 0L) // and the earmark of ten is released
```

The reservation earmarks ten units on this node. Other local jobs cannot
use them; other peers can spend only their own holdings. Completing at seven
removes the earmark and leaves three available.

A reservation the leaf cannot cover returns `ReserveOutcome.NoHoldings`.
A governed node that may not spend returns `GateClosed` instead, with a reason,
so it never looks like a team with nothing left. That happens before it enrolls
itself, after it departs, and once it meets a log entry it cannot read. Cost must lie between zero and the
reserved maximum; an invalid cost throws without discarding the reservation.
Repeated completion on the same node charges once. Reservations are not
durable receipts across a restart. To wait for holdings instead of hearing
`NoHoldings`, see [Waiting for budget on a peer](heddle-waiting.md).

For setup, use `heddleStatic` with the same root, mint distribution, and tree
on every peer. Supply an advancing clock and a persisted epoch that increases
on each boot. The [compiled sample](https://github.com/tractat-us/kuilt/blob/main/kuilt-heddle/src/commonSamples/kotlin/us/tractat/kuilt/heddle/EntitlementLedgerSamples.kt)
shows the wiring.

## Who gets the next turn

Service counts when allowance is **issued**. Sitting on unused grants
cannot make a team look underserved. The policy divides issued
service by weight to track each child's **virtual time**.

Among children with demand that are not ahead of the weighted average,
it chooses the earliest virtual finish time for the next grant. This is
*earliest eligible virtual deadline first* (**EEVDF**).

Handed the same picture, every peer picks the same winner—no clock, no
randomness, no floating point. Their pictures can differ while updates travel.

`boundMetrics(parent)` reports the fairness bounds and observed gap. Weights describe service units,
not completion times. An idle child does not compete or bank credit for
all the work done while it slept.

A `schedule` call says what it did, so an idle tree never looks like a stuck
one:

<!-- verbatim from kuilt-heddle/src/commonSamples/kotlin/us/tractat/kuilt/heddle/EntitlementLedgerSamples.kt#sampleScheduleOutcomes -->

```kotlin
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
```

A refusal writes nothing. `WeightBudget` can reach a static node when two
peers each activate a sibling that fits on its own, and gossip merges a set
that does not; it clears when one of those children closes.
`LifetimeExhausted` comes only once one edge has issued close to 9 × 10¹⁸
units, the end of its 64-bit counter less a safety margin.

## When the network splits

Peers can spend their existing holdings locally. Shares may be temporarily
uneven; a peer that exhausts its holdings must wait. Silence cannot justify
reclaiming another peer's budget: it might still be spending.
Automatic revocation of a crashed peer's holdings is not implemented.

Use operation results to decide whether work can proceed. The ledger's
`validate()` report is diagnostic: an incomplete view of a multi-hop transfer
can briefly report a problem that clears when updates arrive.

## When teams change

`heddleGoverned` adds [Consensus](raft.md) for creating supply, changing
attachments, and enrolling or departing peers. Grants and charges stay
local, and send no consensus messages at all.

Attachments move through **prepared → active → closing → retired**.
Closing stops new delegation; retirement requires observed allowance to
drain. On a static node, a prepared attachment that nothing has crossed can
skip ahead and retire at once. A governed node retires only a closing one.

A local observation cannot prove that all peers have stopped writing, so a
retire that races another peer's grant can strand allowance on the retired
edge. It stays safe: nobody can spend it twice.
[Changing the budget and the teams](heddle-changes.md#bringing-stranded-budget-home)
shows how to bring it home. That page also covers the write gate a governed
peer must open before it spends, a call that times out but still lands, and
a peer that meets a log entry it cannot read.

Before a clean departure, stop new work and finish outstanding reservations.
Departure alone does not reclaim that peer's holdings.

Next: [connect a Warp job to its allowance](warp-jobs.md), or read the
[ledger design](https://github.com/tractat-us/kuilt/blob/main/docs/heddle-ledger-design.md)
for the algebra. These APIs are in beta and can still change.
