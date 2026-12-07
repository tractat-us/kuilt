# A model of the publish protocol (TLA+)

When a replicator's state changes, its collectors have to hear about it. The write used to tell
them while it still held its locks, and a collector that called back into the node could deadlock
against another thread's write (#4128, the probe's arm 5). The fix moves publication after the
locks are let go. That opens a different race: two threads can publish in either order. This
model checks the candidate ways of publishing against both hazards, and the protocol that shipped
(#4161, #4165) as its own variant, `deferred`. Since #4171 it also checks the one lock primitive
proposed to replace the four copies (`released`), and a consumer that holds a replicator under a
lock of its own.

`Publish.tla` is a PlusCal algorithm with its TLA+ translation, checked by TLC. It is not a gate:
Gradle never builds it and CI never runs it. It searches every interleaving within the scopes
below, and proves nothing beyond them. The tests in #4128's design review (§ 7) stay the gate,
because only they run the shipped code.

## Running it

Nothing is installed. Download the pinned TLA+ tools into scratch and run the script:

```bash
gh release download v1.7.4 -R tlaplus/tlaplus -p tla2tools.jar -D "$SCRATCH"
shasum -a 256 "$SCRATCH/tla2tools.jar"
# 936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88
# (v1.7.4 publishes no checksum; this one was recorded at download)

export TLA2TOOLS=$SCRATCH/tla2tools.jar OUT=$SCRATCH/tlc JAVA_HOME=<a JDK 11 or later>
docs/superpowers/formal/publish/run-tlc.sh join      # one variant, every property at once
docs/superpowers/formal/publish/run-tlc.sh --matrix  # every variant × every property alone
```

`run-tlc.sh` copies the spec and configs into `OUT` and writes each TLC log there. One of the first
seven variants takes about two seconds and a `deferred` or `released` one about a minute. The
matrix runs 272 checks, 17 variants × 16. The first nine variants took about fifteen minutes on two
workers at twelve checks each. `VARIANTS="deferred
deferredUnderControl"` limits it to the variants named.

After editing the PlusCal, translate it again before checking:
`java -cp tla2tools.jar pcal.trans -nocfg Publish.tla`. It rewrites the part between
`BEGIN TRANSLATION` and `END TRANSLATION` and leaves a `Publish.old` beside it; don't commit that.

## What it models

- **Three threads.** Each makes one top-level call, chosen freely: a node write (`schedule`,
  takes node then replicator), a merge from a peer (replicator only), a control-plane apply
  (control, node, replicator), or `reserve` (node only, no write).
- **Three reentrant locks** in one order, control → node → replicator, taken one per step, so
  every interleaving of acquisitions is explored. The replicator lock guards the write core.
- **The write core** is `cur`, the replicator's private state. A write inflates it and captures a
  snapshot under the replicator lock: the effect the section returns. A node write publishes that
  snapshot after its node lock is let go. A `publish()` that re-reads `cur` instead would publish a
  later snapshot of the same chain; that reading is argued, not checked.
- **The deferred protocol.** Under `deferred` a write publishes nothing in its own section. Once
  it has let every lock go, a fresh replicator section takes the snapshot: `cur` as it stands
  then, under the next version only if it changed since the last snapshot. That is
  `Quilter.publish()` after the version bump of #4161. The snapshot is published by version
  guard. A control write first takes and lets go of the node lock, as its sink's `publish` does,
  and its caller is then resumed on the same thread, where it may run a collector: the
  `deferred.complete` of #4165. A write may change nothing, and then returns no new id.
- **Collectors run inline.** Any publish may resume a collector on the publishing thread, as
  `Dispatchers.Unconfined` or `Main.immediate` does. A collector may do nothing, call `reserve`,
  or call `schedule`, whose own publish may resume a collector one level down. Collector depth is
  two.
- **The lattice** is sets of write ids under union. Each write adds a fresh id, so `cur` only ever
  holds `1..n` and a state of the replicator is a prefix.

- **The released protocol** (#4171). One lock type with one entry point. The replicator's hold
  takes the snapshot as it ends, still under the lock, and hands it to the thread. The thread
  publishes it by version guard once it holds no lock at all, and only then is a control caller
  resumed. `Apply` is a control hold around one or two node writes: an `Activate` that also
  flushes a buffered charge, or a `Quiesce`.
- **The consumer.** `Consumer` swaps the menu for a consumer that holds the replicator under its
  own lock S, taken before the replicator's, as the demo's `PatchworkSession` does. `stitch`
  writes the replicator, a peer's merge writes it, `disconnect` copies it to the consumer's board
  under S and detaches it, and a collector may take S (the mirror) or stitch.

These abstractions widen the behaviours the checker sees, never narrow them: a publish may resume
a collector whether or not the value changed, and every thread chooses every operation freely.

### Variants

`Variant` picks how the snapshot is published. Each has a config, `Publish-<variant>.cfg`.

| Variant | Publication |
|---|---|
| `underLock` | Today: the write sets the flow inside its section, holding every lock it took |
| `plainSet` | After the outermost release, `pub := snapshot` |
| `versionGuard` | After release, `update { if (it.version >= v.version) it else v }` |
| `join` | After release, `update { it ⊔ v }` over the whole state: ruling 1's choice |
| `joinDelta` | After release, `update { it ⊔ δ }`, where δ is only what this write added |
| `joinDeltaGuarded` | As `joinDelta` when the view already holds the state δ was made from, else the whole state |
| `drainFlag` | After release; the first publisher takes a flag and publishes `cur` until no one marked it dirty. A publisher that finds the flag taken marks it dirty and returns |
| `deferred` | What shipped: after every lock is let go, a fresh section snapshots `cur`, bumps the version only on a change, and publishes by version guard. A control write's caller resumes after |
| `deferredUnderControl` | As `deferred`, but a control write snapshots, publishes and resumes its caller still holding the control lock: #4161's governed node, before #4165 |

| `released` | The proposal of #4171: the snapshot is taken as the replicator's hold ends and handed to the thread, which publishes it by version guard once it holds nothing |
| `releasedEager` | As `released`, but a lock publishes as its own hold ends, whatever else the thread holds: a nested write back on the plain entry |
| `releasedLeftInLock` | As `released`, but what is pending is one mark left in the lock, taken by whichever thread drains first: `ledgerWritten` without its forced mark |

The consumer scenarios are configs too, each a pairing of `Consumer` and a variant:

| Config | `Consumer`, variant | What the consumer does |
|---|---|---|
| `consumerToday` | `today`, `versionGuard` | The demo as it is: `stitch` writes under S, and the replicator publishes as its own lock lets go, still under S |
| `consumerOutside` | `outside`, `versionGuard` | The fix with today's public API: `stitch` reads the replicator under S, lets S go, then writes |
| `consumerUnder` | `under`, `released` | The proposal: S is the same primitive, the replicator is under it, and `disconnect` copies `current` |
| `consumerReadsState` | `underReadsState`, `released` | As `consumerUnder`, but `disconnect` copies the published `state`, as the demo's does today |
| `consumerEager` | `under`, `releasedEager` | As `consumerUnder`, with the eager mutant |

`joinDelta`, `joinDeltaGuarded` and `drainFlag` are not in #4128's brief. The two delta forms
test the cheaper join that ruling 1 asks the measurement to consider. `drainFlag` is the design review's rejected alternative (§ 4). It
also gives `OwnWriteOnReturn` a positive control that fails nothing else. `deferredUnderControl`
is the positive control for `deferred`: the one lock it keeps must fail `NoLockAtCollector`.

### Properties

| Property | Kind | Says |
|---|---|---|
| Deadlock | TLC's own check | some thread can always move until every thread is done |
| `NoLockAtCollector` | invariant | no collector step runs with a lock held by its thread |
| `NeverFalls` | action property | the published value never goes down: `⊆` in the lattice, and `≤` by version |
| `OwnWriteOnReturn` | invariant | a write's id is published by the time it returns, nested writes included. A write made under its caller's hold is owed when that caller returns |
| `NoLostStitch` | invariant | once the consumer is offline and every call is done, every stitch is on its board |
| `AtRest` | invariant | with no call in flight on any thread, the published view equals `cur`, and under the deferred variants its version is the last snapshot's |
| `PubIsAState` | invariant | the published view is a state the replicator was in |
| `PubWithinCur` | invariant | sanity: nothing is published that was never written |

Five witnesses guard against a vacuous pass. Each is the negation of a state the properties
must be checked through, so TLC must report each one violated, meaning that state was reached: a
write made by a depth-2 collector returning, two threads between release and publish at once,
every write spent with every thread done, a write that changed nothing returning, and a control
write's caller resumed into a collector. The last two exist only under the deferred and released
variants. Three more came with #4171: a thread publishing what a write under an outer hold left
it, an apply that made two writes under one control hold, and a stitch still in flight when the
consumer has gone offline.

## Results (2026-12-05, TLC 2.19 from tla2tools v1.7.4)

Scope: three threads, one call each, at most three writes, collector depth two, thread symmetry.
Each cell is one TLC run checking that property alone. `FAIL@n` means a counterexample of `n`
states (for a witness, the state was reached, which is the expected result).

| Variant | Deadlock | NoLockAtCollector | NeverFalls | OwnWriteOnReturn | AtRest | PubIsAState | PubWithinCur | Witnesses |
|---|---|---|---|---|---|---|---|---|
| `underLock` | **FAIL@12** | **FAIL@8** | pass | pass | pass | pass | pass | all reached |
| `plainSet` | pass | pass | **FAIL@17** | **FAIL@19** | **FAIL@23** | pass | pass | all reached |
| `versionGuard` | pass | pass | pass | pass | pass | pass | pass | all reached |
| `join` | pass | pass | pass | pass | pass | pass | pass | all reached |
| `joinDelta` | pass | pass | pass | pass | pass | **FAIL@15** | pass | all reached |
| `joinDeltaGuarded` | pass | pass | pass | pass | pass | pass | pass | all reached |
| `drainFlag` | pass | pass | pass | **FAIL@18** | pass | pass | pass | depth-2 write not reached |
| `deferred` | pass | pass | pass | pass | pass | pass | pass | all five reached |
| `deferredUnderControl` | pass | **FAIL@18** | pass | pass | pass | pass | pass | all five reached |

The first seven variants never reach the two deferred-only witnesses, as they should not, and
their cells and state counts are unchanged from 2026-12-04's run, before the deferred variants
were added.

The whole state space of each variant, from its `PubWithinCur` run, which passes everywhere and so
explores every state (deadlock checking off):

| Variant | Distinct states | Generated | Depth |
|---|---|---|---|
| `underLock` | 15,707 | 43,999 | 47 |
| `plainSet` | 172,174 | 567,469 | 45 |
| `versionGuard`, `join`, `joinDelta`, `joinDeltaGuarded` | 92,071 | 298,147 | 45 |
| `drainFlag` | 128,356 | 392,436 | 52 |
| `deferred` | 3,427,120 | 11,152,918 | 71 |
| `deferredUnderControl` | 2,500,077 | 8,029,563 | 71 |

At a larger scope, two calls per thread and four writes, `versionGuard`, `join` and
`joinDeltaGuarded` each pass every property and deadlock check: 4,715,587 distinct states,
15,962,303 generated, depth 66, 71–97 s each on two workers.

### The one primitive and the consumer (2026-12-07, #4171)

Same scope, same TLC. `Wit.` is the eight witnesses in the order: depth-2 write, two publishers,
rest after all writes, no-op write, control caller resumed, nested hold drains, two-write apply,
stitch races disconnect. `r` means reached, `-` not reached.

| Config | Deadlock | NoLockAtCollector | NeverFalls | OwnWriteOnReturn | AtRest | PubIsAState | PubWithinCur | NoLostStitch | Wit. |
|---|---|---|---|---|---|---|---|---|---|
| `released` | pass | pass | pass | pass | pass | pass | pass | pass | `rrrrrrr-` |
| `releasedEager` | pass | **FAIL@16** | pass | pass | pass | pass | pass | pass | `rrrrr-r-` |
| `releasedLeftInLock` | pass | pass | pass | **FAIL@22** | pass | pass | pass | pass | `rrrrrrr-` |
| `consumerToday` | pass | **FAIL@13** | pass | pass | pass | pass | pass | pass | `rrr----r` |
| `consumerOutside` | pass | pass | pass | pass | pass | pass | pass | **FAIL@30** | `rrr----r` |
| `consumerUnder` | pass | pass | pass | pass | pass | pass | pass | pass | `rrrr-r-r` |
| `consumerReadsState` | pass | pass | pass | pass | pass | pass | pass | **FAIL@36** | `rrrr-r-r` |
| `consumerEager` | pass | **FAIL@16** | pass | pass | pass | pass | pass | pass | `rrrr---r` |

Every witness a config can reach, it reaches. The heddle configs have no consumer, so no stitch.
The consumer configs have no control plane, and the two on `versionGuard` have no write that
changes nothing. `releasedEager` drains inside the nested write, so its drain never returns to an
apply, and `consumerEager` does the same to a stitch.

| Config | Distinct states | Generated | Depth |
|---|---|---|---|
| `released` | 4,821,801 | 15,725,268 | 82 |
| `releasedEager` | 4,291,543 | 13,914,659 | 88 |
| `releasedLeftInLock` | 6,914,956 | 22,522,150 | 76 |
| `consumerToday` | 51,299 | 146,757 | 66 |
| `consumerOutside` | 151,682 | 450,189 | 66 |
| `consumerUnder` | 833,560 | 2,550,941 | 84 |
| `consumerReadsState` | 911,824 | 2,775,133 | 84 |
| `consumerEager` | 521,977 | 1,546,535 | 86 |

The spec gained variables and a lock for these, all constant under the first nine variants.
`versionGuard` was run again and still has 92,071 distinct states of 298,147 generated. `deferred` was run
through the whole matrix again: every property passes, its five witnesses are reached, and it
still has 3,427,120 distinct states of 11,152,918 generated at depth 71. The other seven of the
first nine were not run again.

- **`released` passes everything.** The snapshot is taken as the replicator's hold ends, so it
  holds the thread's own write, and it travels with the thread until the thread holds nothing.
  Snapshots are still one chain, so the version guard is still the join. Unlike `deferred`, the
  drain takes no lock.
- **`releasedEager` runs a collector under the control lock, in 16 states.** A node write nested
  in an apply publishes as its own locks let go and resumes a collector while its thread holds C.
  This is the mutant #4167 could not pin, `quiesceLocally` back on `withLock`. Under the proposal
  there is one entry point, so the mutant has no spelling.
- **`releasedLeftInLock` returns a write unpublished, in 22 states.** One thread's write leaves
  the mark, a second thread's drain takes it, and the first returns before the second has
  published. It is `drainFlag`'s failure again, and the reason the shipped code forces the
  `ledgerWritten` mark. Handing the snapshot to the thread needs no mark.
- **`consumerToday` runs a collector under the session lock, in 13 states.** The demo as it is.
  It deadlocks nothing and loses nothing.
- **`consumerOutside` loses a stitch, in 30 states.** `stitch` sees the replicator attached and
  lets S go. `disconnect` copies the board and detaches. The stitch then lands in a replicator
  nobody will read.
- **`consumerUnder` passes everything.** The stitch stays under S, and its collectors run after.
- **`consumerReadsState` loses a stitch, in 36 states.** One thread stitches and lets S go, with
  its snapshot not yet published. Another thread's `disconnect` copies the published `state`,
  which lacks the stitch. This is a finding against the proposal as first written: deferring
  publication makes `state.value` under the consumer's lock a lagging read. The fix is to copy
  `Quilter.current`, which has to be public for that.

### What each result shows

- **`underLock` deadlocks as the probe's arm 5 does.** In the 12-state trace, t1's `schedule`
  holds node and waits for replicator. t2's merge holds replicator, publishes under it, and
  resumes a collector inline. The collector calls `reserve` and waits for node. It also fails
  `NoLockAtCollector` in 8 states, and that failure is the cause: the deadlock is one thing a
  collector can do once it runs under a lock. Its publication never falls, because it publishes in
  lock order.
- **`plainSet` regresses.** In the 17-state trace, t1's merge releases with snapshot `{1}`. t2
  merges and publishes `{1, 2}`, then t1 sets `{1}`. The same race loses t2's write before it
  returns, and leaves the view behind `cur` at rest. All three failures are the one race, and
  none involves a lock.
- **`versionGuard` and `join` pass everything, with identical state counts.** Every candidate is a
  snapshot of one `cur` taken under one lock, so the candidates form a chain, and on a chain a
  join is the maximum, which is what the version guard computes. This model cannot tell the two
  apart. It shows the join is correct here, not that it is better.
- **`joinDelta` publishes a state that never existed.** In 15 states: t1's write makes `{1}` and
  releases; t2's makes `{1, 2}`, releases and publishes its delta `{2}` first. The view is `{2}`,
  which the replicator never held. It never falls, own writes show and it settles at rest, so
  only `PubIsAState` sees it. Whether a reader minds depends on the type. A ledger view holding a
  charge without the grant before it is one a reader could misjudge.
- **`joinDeltaGuarded` passes.** When the view already holds the delta's base, `view ⊔ δ` equals
  `view ⊔ (base ⊔ δ)`, which is the whole-state join. So the fast path is exact, provided the
  check that the view holds the base is cheaper than the merge it saves.
- **`drainFlag` loses the loser's write.** In 18 states: t1 takes the flag, and t2 finds it taken,
  marks dirty and returns before t1 has published t2's write. Nothing else fails. A write nested in
  the drainer's own collector returns unpublished the same way, so the depth-2 write witness is
  never reached: that write's depth-1 parent never resumes a collector.
- **`deferred` passes everything, and reaches every witness.** Taking the snapshot in a section
  of its own, after every lock is let go, is still a chain: each snapshot is `cur` at the moment
  of one section, and the version moves only when `cur` did. So the version guard is still the
  join, and a write whose change another thread's drain already published returns with its id
  shown. A write that changed nothing and a control caller resumed into a collector are both
  reached, so neither path is passed vacuously.
- **`deferredUnderControl` fails `NoLockAtCollector` in 18 states.** A control write snapshots,
  publishes and resumes a collector while its thread still holds the control lock, which is what a
  governed node did between #4161 and #4165. It passes everything else: no collector here takes
  the control lock, so holding it longer deadlocks nothing, and the failure is the one #4165 fixed.

### Counterexamples as tests

Each counterexample above maps to a test in the design review's § 7: `underLock`'s deadlock is
test 1 (the forced-deadlock arms), its collector under a lock is test 2, and `plainSet`'s
regression is test 4's control. The two not yet there:

- **`joinDelta`**: a hook between release and publish parks t1 while t2 publishes its delta. The
  view must equal a state the replicator held. Only needed if the delta form is chosen.
- **`drainFlag`**: none, since nobody proposes it. It is the control for test 5, a write's own
  value visible on return.

For #4171's build:

- **`releasedEager`**: a `Quiesce` that flushes a buffered charge, with a hook at the ledger's
  publication asserting the control lock is not held. It lands before the primitive, red on the
  `withLock` mutant.
- **`releasedLeftInLock`**: on real threads, park one thread between its release and its publish
  while a second thread's hold ends. The first thread's write must show before its call returns.
- **`consumerOutside` and `consumerReadsState`**: on real threads, park a `stitch` after it lets
  the session lock go, run `disconnect`, and let the stitch finish. The stitch must be on the
  board. The demo's session is the fixture.

## What it leaves out

- **`StateFlow` itself.** The model's flow is one variable set atomically. It does not model
  conflation, equality-skipping, or the collector being busy when a new value arrives. Its
  collectors run inline at the publish and never queue in Unconfined's nested event loop. A
  queued collector is the case the review's "a write nested in a collector" test covers.
- **Real dispatchers and suspension.** Nothing suspends. A collector dispatched elsewhere is only
  the "not resumed" branch.
- **The multi-field write core.** `cur` is one field, changed in one step. The real section moves
  state, `nextSeq` and the delta buffer together and decides sends and retry jobs. The model takes
  that atomicity as given.
- **Sends under the lock.** The review's other hazard, a consumer's `sendTo` run inline under the
  replicator lock, is not modelled.
- **The reservation core.** `reserve` takes the node lock and reads nothing. The rule that a
  section reads `current`, never the flow (the overspend in the review's § 3), is not modelled.
- **The view's several flows.** One published value stands for the `View` the review proposes;
  the four projections and their consistency are not modelled.
- **A non-chain lattice.** Every candidate is a snapshot of one replicator, so the lattice is
  exercised only as a chain. Laws a real `piece` must obey are taken as given.
- **The control plane's other effects.** A control caller's completion is modelled, as
  `WComplete`. The membership notice an `Enroll` sends and the acknowledgement a `Quiesce`
  launches are the same kind of effect after the same release, and are not modelled on their own.
- **A second published field.** The node's `unreachable` set is published by the node lock's
  drain beside the ledger, through the same version max-register. The model has one published
  value, so that field is covered only by analogy.
- **The barrier's deferred writes.** A quiesce flushes buffered charges under the control lock
  through a node section that publishes nothing, and leaves publication to the control lock's
  release. The model's control write always writes in a section of its own.
- **`WarpNode`.** Its lock is the node lock's shape, with four replicators in place of one, so
  `deferred` and `released` cover it by analogy.
- **The thread's record and the order check.** Under `released` "this thread holds nothing" is
  read off the lock owners in one step. The per-thread slot that would hold it, and the check
  that refuses an acquisition out of order, are taken as given.
- **The drain's order.** One published value and no queued sends, so "innermost lock first,
  effects before the snapshot" is not checked.
- **The consumer's other paths.** An offline stitch, a second `connect`, and a seam that tears on
  its own are left out. The first cannot be lost to this race; the other two are not modelled.
- **Liveness.** Only safety. `AtRest` checks that nothing is left unpublished once calls finish,
  not that publication happens promptly.

## Cost

Under an hour, including the first TLA+ in this repo, to write the spec, run it and write this
up. TLC is fast at this scope, so the matrix costs minutes, not hours. The ruling's expected results held for the brief's four variants. The model added
one finding, the delta form's non-states. A change to the publish design needs a new branch in
`Pub` and a config: around ten lines.

The #4171 extension took about two hours, most of it TLC's wall time: about 130 lines of PlusCal,
eight configs, and one model artefact fixed on the way (a consumer thread with no call left to
make read as a deadlock). It found one thing the design had not said, the `state` read under the
consumer's lock.
