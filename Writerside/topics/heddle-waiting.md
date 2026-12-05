# Waiting for budget on a peer

A laptop in the photo team wants to resize the next photo. It asks its node
for ten units and hears "not yet": the team's share has not reached this
laptop. Asking again every second works, but it wastes the laptop's time and
lets a small job slip past a big one that asked first. What the laptop wants
is to say "run this when I can afford it", and wait.

`withReservation` is that call. It waits until this peer holds enough budget
at the leaf, sets it aside, runs your block, and settles the bill when the
block ends. Everything on this page runs on one peer, against the share that
peer already holds. It assumes the node from
[Fair share with Heddle](heddle.md), and every code block is quoted from a
compiled sample that a test runs.

## Run a block when the budget is there

<!-- verbatim from kuilt-heddle/src/commonSamples/kotlin/us/tractat/kuilt/heddle/EntitlementLedgerSamples.kt#sampleWithReservation -->

```kotlin
internal suspend fun HeddleNode.sampleWithReservation(leaf: GroupId): String =
    when (val result = withReservation(leaf, maximumCost = 10L) { id -> complete(id, actualCost = 7L); "ran" }) {
        // The block ran and settled its reservation, so the charge at its end does nothing.
        is ReservationResult.Ran -> result.value
        // Nothing was reserved, so there is nothing to settle.
        is AwaitReserveOutcome.Unreservable -> "cannot reserve at ${result.leaf.value}: ${result.reason}"
        AwaitReserveOutcome.NodeClosed -> "node closed"
    }
```

The block is handed the reservation's id. It calls `complete` with what the
work really cost, or `cancel` if the work never ran. The node keeps hold of
the id for the block's whole life, so whatever happens around the call, the
reservation is settled:

- **A block that settles its own** is charged what it said. Settling twice
  does nothing.
- **A block that returns, throws or is cancelled without settling** is
  charged its whole `maximumCost`, and the throw or the cancel carries on to
  the caller. Failing never makes work free, the same rule
  [the single-program pool](heddle-local-pool.md) applies to a slot.

Two answers come back without running the block. `Unreservable` means the
leaf cannot be spent at on this peer's view of the tree: it has an active
child of its own, its edge is not active yet, or this peer has not heard of
it. A peer that has just joined and not yet merged the tree reads the last
one, so wait for the tree, then call. `NodeClosed` means the node's scope was
cancelled or its connection tore, so nothing would ever wake the wait.

## Give up after a while

Pass a `timeout`, and the call answers `TimedOut` once it passes with
nothing taken:

<!-- verbatim from kuilt-heddle/src/commonSamples/kotlin/us/tractat/kuilt/heddle/EntitlementLedgerSamples.kt#sampleWithReservationFor -->

```kotlin
internal suspend fun HeddleNode.sampleWithReservationFor(leaf: GroupId, patience: Duration): String =
    when (val result = withReservation(leaf, maximumCost = 10L, timeout = patience) { id -> complete(id, actualCost = 7L); "ran" }) {
        is ReservationResult.Ran -> result.value
        // The wait ran out; the block never ran, and nothing is held.
        TimedReserveOutcome.TimedOut -> "timed out"
        is AwaitReserveOutcome.Unreservable, AwaitReserveOutcome.NodeClosed -> "not reservable"
    }
```

The timeout bounds the wait, never the work. Once the block starts it runs
for as long as it takes. A timeout of zero never waits: it tries once if
nobody else is waiting at the leaf, and answers `TimedOut` untried if someone
is, since trying would jump their place.

## Who goes first

Waiters at one leaf form one line, and only the front of it tries. While the
front's request does not fit, nobody behind it is served, however small their
request. A plain `reserve` at that leaf answers `NoHoldings` too, so it cannot
jump the line either. A waiter leaves the line only when its call ends, by
reserving, timing out, failing or being cancelled, and then the next one gets
its turn.

That makes one sizing rule matter: a request bigger than the leaf will ever
hold waits forever and holds up everyone behind it. Size requests to what the
tree hands down.

Waiters at different leaves do not wait on one another.

## What wakes a waiter

Two things can free budget at a leaf on this peer:

- **The ledger changing.** This peer's own `schedule` passing budget down to
  the leaf is one. A merge is the other, when it brings back this peer's own
  earlier grants, as after a restart.
- **A local `complete` or `cancel` at the leaf**, which hands back what a
  finished reservation had set aside.

Another peer's `schedule` never wakes this one. Each peer passes down only
the budget it holds itself, so another peer's grant can never land in this
peer's holdings.

## When you need the id outside a block

`awaitReserve` is the same wait without the block. It hands the id back, and
the caller settles it. Under both calls is the same code a plain `reserve`
runs: a waiter makes its reservation itself, on its own coroutine, so a
reservation only ever reaches the caller that made it.

The cost of holding the id yourself is that you can lose it. If a cancel
lands while the answer crosses back into your code, through `withContext`
onto another dispatcher, `async { … }.await()`, or a `withTimeoutOrNull`
around the call, the id is dropped and its budget stays set aside for good.
A `finally` that cancels what you got does not help, because you never got
it. So prefer `withReservation`, and when the id really must outlive a block,
keep it from inside the boundary:

<!-- verbatim from kuilt-heddle/src/commonSamples/kotlin/us/tractat/kuilt/heddle/EntitlementLedgerSamples.kt#sampleAwaitReserveWithin -->

```kotlin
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
```

The timed form, `awaitReserve(leaf, maximumCost, timeout)`, has no such gap
inside the call: its timeout is never in force while the reservation is
made, so a call that timed out holds nothing.

## On a governed node

A [governed node](heddle-changes.md) has a write gate: it may not spend until
its own `enroll` has been agreed and applied. Its `awaitReserve` and
`withReservation` wait on that gate as well as on the budget:

<!-- verbatim from kuilt-heddle/src/commonSamples/kotlin/us/tractat/kuilt/heddle/EntitlementLedgerSamples.kt#sampleGovernedWithReservation -->

```kotlin
internal suspend fun GovernedHeddleNode.sampleGovernedWithReservation(leaf: GroupId, patience: Duration): String =
    when (val result = withReservation(leaf, maximumCost = 10L, timeout = patience) { id -> complete(id, actualCost = 7L); "ran" }) {
        is ReservationResult.Ran -> result.value
        // The block never ran and nothing is held: this peer may not author a slot.
        is GateClosed -> "gate closed: ${result.reason}"
        TimedReserveOutcome.TimedOut -> "timed out"
        is AwaitReserveOutcome.Unreservable, AwaitReserveOutcome.NodeClosed -> "not reservable"
    }
```

- **Waiting to enroll is waiting.** A call made before this run's own enroll
  has applied joins the line, and tries again when the enroll applies, inside
  its timeout.
- **Any other closed gate answers at once.** After a `depart`, or once the
  peer has met an agreed entry it cannot read, the call answers `GateClosed`
  straight away, and so does every waiter already in line.
- **A gate that closes while a block runs does not cut it short.** That
  reservation was taken while the gate was open.

One window is the caller's to close. The gate is read under the node's lock
but moved under the control plane's, so a `depart` that applies between a
waiter's read and its reservation can still let that one waiter through, as
it can a plain `reserve`. Stop local work before you call `depart`.

## What it does not do

- **No limit across peers.** Each peer's waiters wait on that peer's own
  budget. Two peers' waiters at one leaf never see each other. A cap on how
  many jobs run at once across all peers is planned, not built; the
  single-program engine's `maxConcurrent` is the only such cap today.
- **No waiting inside a write.** A waiter never runs while the `schedule` or
  `complete` that woke it holds a lock, on any dispatcher. On one that
  dispatches, or an immediate one such as `Dispatchers.Main.immediate`, it
  never runs inside that call at all. On `Dispatchers.Unconfined` it can,
  once the call has let go of its locks. One exception remains for now: in a
  governed node, a change the control plane makes wakes the waiter while the
  control plane still holds its own lock.
- **The clock is the node's.** The timer runs on the node's scope, so a
  timeout is measured by that scope's dispatcher.

[What Heddle promises](heddle-guarantees.md#waiting) lists the tests behind
each rule on this page.
