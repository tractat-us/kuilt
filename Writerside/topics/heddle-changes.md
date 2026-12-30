# Changing the budget and the teams

The photo teams have been running for a month. Now a third team signs up,
and the company tops up the budget for the busy season. Spending was easy to
spread across devices, because each device spends only what it holds. These
two changes are different. If both halves of a split network could each add
budget, the company would pay for it twice. If two devices moved one team
under two different parents at once, the tree would stop being a tree.

So Heddle sorts its calls into two kinds. Spending never waits for anyone.
Creating budget and reshaping the tree wait for the group to agree. This page
is about the second kind: which front door you need, what agreement costs,
and what to do when a change goes wrong.

## Two front doors

`heddleStatic` is for a group that is decided up front. Every peer is handed
the same root, the same starting budget per peer, and the same tree, so every
peer begins from identical books. Nothing creates budget after that. The tree
can still change, through `prepare`, `activate`, `close` and `retire` on the
node, but each peer decides on its own view and the results merge. That is
fine for a small fixed group with one operator. It is not safe for two
operators: two peers preparing the same edge at once leave its team unable to
compete, for good, on every peer. On this path, one peer decides each edge.

`heddleGoverned` is for a group whose budget and shape change while it runs.
It takes a [Raft](raft.md) node, and every change goes through Raft's agreed
log. A governed node starts with no budget and no tree at all: you create
both through the log once it is up, so every peer builds the same books from
the same entries.

<!-- verbatim from kuilt-heddle/src/commonSamples/kotlin/us/tractat/kuilt/heddle/EntitlementLedgerSamples.kt#sampleHeddleGoverned -->

```kotlin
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
    // …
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
        is GateClosed -> error("enrolled above, yet the write gate is closed: ${outcome.reason}")
    }
```

## What waits for agreement, and what never does

| Agreed through the log | Decided locally, never waits |
|---|---|
| `mint`: create budget | `advertise`: say how much work a team could take |
| `prepare`, `activate`, `close`, `retire`: change the tree | `schedule`: pass this peer's budget down the tree |
| `enroll`, `depart`: who takes part | `reserve`, `complete`, `cancel`: spend it |
| `quiesce`, `reconcile`: bring stranded budget home | `awaitReserve`, `withReservation`: [wait for it](heddle-waiting.md) |

Each agreed call suspends until its entry is agreed and applied on this
peer, then answers a `ControlOutcome`:

- `Applied` when it took effect.
- `Conflict` when the log ordered it behind a change it clashes with. The
  reason is a `ControlConflict`: `DualInbound` when a team would gain a second
  parent, naming the edge that got there first; `WeightBudget` when a weight
  is one a pick cannot do sums on; `Refused` with a message for the rest.
- `Indeterminate` when this peer stopped reading the log with the call still
  in flight, so the act may yet land. Do not treat it as a refusal.

Every peer applies the same log in the same order, so every peer reaches the
same verdict on the same entry. A split network's smaller half cannot reach
agreement at all, so it can create no budget. Its `mint` waits, until the
split heals or a `timeout` you passed runs out.

## The write gate: enroll before you spend

A governed peer may not spend, or pass budget down, until the group has
agreed that it takes part. Until this run's own `enroll(self)` has applied,
`reserve` and `schedule` answer `GateClosed` instead of doing anything.
`isWritable` reads the same thing. The answer names a reason, so a peer that
forgot to enroll shows up as a refusal, never as a scheduler that quietly
does nothing:

- `AwaitingEnrollment`: this run has not yet applied its own enroll.
- `Departed`: this peer said `depart`, and has not enrolled again since.
- `UnreadableControlEntry`: this peer met a log entry it cannot read. It
  names the entry's index and format version.
- `NeedsUpdate`: this peer's Raft is too old for the log. Ask the user for an
  update.

Enroll on every boot, even when the peer was enrolled before. The gate opens
on this run's own applied enroll and nothing else: an enroll an earlier run
left in the log, or one another peer made on this peer's behalf, proves
nothing about what this run has applied. The gate follows log order, so an
older enroll can never reopen a later departure.

`enrolledReplicas()` reads the agreed list back; two peers that have applied
the same log give the same answer. Any peer may enroll any peer, since that
only makes the list longer. Only a
peer may depart itself, because a departure is a promise never to write
again, and only the promiser can make it. Departing gives nothing back: the
peer's holdings stay where they are. Stop its local work first, or a
reservation taken before the departure can still be completed after it.

## A call that gave up may still land

A `timeout`, or a cancel, stops only your wait. The entry may already be in
the log, and it takes effect when it is applied, whether or not your call is
still there to hear it. An `enroll` or `depart` that lands this way still
opens or closes the gate.

So read before you send again. A second `mint` is a second mint, and adds
the budget twice. Never send `enroll` or `depart` again just to fix the gate.

## Restarting a peer: incarnation and epoch

`heddleGoverned` asks for two values that must be new on every start of the
process, and `heddleStatic` asks for the first. `epoch` is a counter you save and raise each boot, kept below
2³¹. It keeps a restarted peer's demand ahead of the one it replaced.
`incarnation` is a string, such as a boot id or a fresh random id, and it
names this run's changes so a retry is never counted twice.

Getting `incarnation` wrong has a cost with a known limit, and it is worth
knowing exactly what it is:

- **Every change but a mint also carries a value fresh to this run**, so a
  reused incarnation cannot touch it.
- **A mint carries no such value**, because its id in the ledger must come out
  the same in two identical runs. So a reused incarnation makes a mint repeat
  an earlier run's key. Heddle refuses that mint with `Refused` naming the
  key, and logs an error, whenever it can tell. It can tell when the key is
  already applied, or when it is first applied by a different act, or by an
  entry the Raft node says this run did not propose (`RaftNode.mayHaveProposed`).
- **What it cannot tell apart** is an identical mint from a Raft node that
  cannot tell its runs apart, such as one with a durable client id. That mint
  is answered by the earlier run's entry and mints once. The error is always
  too little budget, never too much.

Give the Raft node the default `ClientIdentity.Auto`. Heddle replays its log
from the start on every boot, so a client id that survives restarts cannot
describe the requests it sends.

## When a peer cannot read the log

The log is the truth about who holds what. A peer that meets an entry it
cannot read, written by a newer version or by something that is not Heddle,
no longer knows that truth, so it stops spending rather than guess. Its gate
closes with `UnreadableControlEntry`, no later enroll reopens it, and a
restart stops at the same entry. It takes a version that can read the entry,
or a fresh log, to recover.

Raft can be too old for the log as well, when a newer kuilt wrote an entry
that only a newer Raft can read. The gate then closes with `NeedsUpdate`, and
what you should do is ask for an update. This stop alone can end without one:
if the entry was never agreed on, another leader replaces it. The peer has then
missed nothing, and its gate goes back to what the log says.

In both cases a call made after the stop is refused, and one that was in flight
answers `Indeterminate`. No call is left waiting for an entry that this peer
will not get.

That stop reaches the whole group, because everyone reads the same log. One
peer on a newer version can stop the older ones until they upgrade, so
upgrade a group together. And give Heddle a Raft node of its own: one entry
from anything else on that log stops every peer the same way. A log saved by
v0.7.3 does not carry over; start a fresh one.

## Bringing stranded budget home

Retiring an edge checks, on this peer's view, that nothing is left on it. A
grant another peer made a moment earlier may not have arrived yet, so the
check can pass while budget is still on the edge. That budget is then
stranded, and `validate()` reports the conflict it leaves. Nothing is lost,
and nothing can spend it twice, but it needs bringing home.

On a governed node, `reconcile(child)` moves it onto the team's live edge:

1. It asks every enrolled peer, through the log, to stop writing the old edge
   and report its final figures. That request is `quiesce`, and
   `pendingAcks(edge)` lists who has not answered.
2. Once everyone has, the amount to move is worked out from those reports, on
   every peer, as the entry is applied. The peer that asked sends no numbers,
   so one with an out-of-date view cannot move a wrong amount.

Expect to call it twice: the first call usually answers a `Refused` conflict,
naming the peers it is waiting for. A peer that is down holds it up, on purpose. That
peer may hold a reservation nobody else has seen, and its promise is the one
the move cannot do without. A move across two parents is refused, since
nothing balances across two parents.

On a static node the same strand appears after a reweight, and there is no
log to move it through. Instead **every peer repairs its own row**:

<!-- verbatim from kuilt-heddle/src/commonSamples/kotlin/us/tractat/kuilt/heddle/EntitlementLedgerSamples.kt#sampleReconcileOwn -->

```kotlin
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
```

Each peer moves only the figures it wrote itself, so no peer needs to trust
another's numbers, and the repairs join cleanly in any order, partitioned or
not. The books read clean once every peer that spent through the old edge has
called it. A reservation still open across the old edge is safe: completed
afterwards, it charges the new edge. One caution: after a restart, repair
only once the peer has caught up on its own earlier writes. Repairing before
they arrive moves too little, and a late write stays stranded on the old edge.

## Retiring an edge nothing has used

On a static node, a prepared edge that nothing has crossed retires at once,
with no closing step. A governed node refuses that: its `retire` takes only an
edge that is closing in log order.

## What is not built

- **Taking back a crashed peer's share.** A silent peer might still be
  spending, so nothing reclaims its budget. The `revocation` seam exists on a
  governed node and answers `NotShipped`. A crashed peer's share sits unused
  until it comes back.
- **A preview of a new tree on the node.** Showing an admin what a change
  would do before it lands is the single-program engine's `previewApply`, in
  [Letting an admin reshape the tree](heddle-local-editor.md#previewing-and-saving-only-if-nothing-moved).
  Neither node offers one.

[What Heddle promises](heddle-guarantees.md#agreed-changes) lists the tests
behind each rule on this page.
