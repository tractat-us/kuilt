# Module kuilt-heddle

Shares a pool of work fairly across a group of peers — even when some of them
can't talk to each other for a while.

Imagine several teams drawing from one shared budget of computing time. You want
each team to get the slice it was promised (say, three parts to one), you want a
team that isn't using its share right now to lend it to a busier team, and you
want all of this to keep working while the network is flaky — no central referee
handing out permission slips. That is what heddle does. It keeps a running,
tamper-evident tally of who was granted what, who passed their grant down to a
sub-team, and who actually spent it, and every peer can merge its own copy of
that tally with anyone else's and always agree on the result.

The name is a weaver's word: a *heddle* is the part of a loom that lifts one set
of threads so another can cross. Here it lifts one group's claim so another's can
pass through — the same fair-share idea, mechanical instead of computational.

## The ledger and the policy

The tally itself — the ledger, its merge rule and lifecycle, the scheduling policy, and the
`FairShareAllocator` loop that drives it — lives in **`:kuilt-heddle-core`**, which this module
re-exports, so a consumer of `:kuilt-heddle` needs no second dependency. Read that module's
documentation for what the ledger keeps, how it merges, and how the next child is picked. This
module adds what it takes to run all of that between peers.

If every worker you schedule lives in one program, you do not need this module at all:
`:kuilt-heddle-core`'s `LocalHeddle` is the whole scheduler in one process, with leases, reloads
and a snapshot to survive a restart, and no `Seam` or Raft underneath.

## Types at a glance

- `FairShareExecution` — the spend surface both nodes share (`reserve`/`complete`/`cancel`/
  `earmarked`), so code that only spends, such as `:kuilt-warp-heddle`'s admission gate, takes
  either node.
- `ReserveOutcome` / `ScheduleOutcome` / `GateClosed` — what a spend call did. `reserve` answers
  `Reserved` or `NoHoldings`; `schedule` answers `Delegated` or `NothingToDelegate`, or
  `WeightBudget` when the parent's children cannot be ordered at all, or `LifetimeExhausted`
  when the first grant would carry the picked edge's effective issuance past the lifetime
  watermark on this peer's view, `Long.MAX_VALUE` less `LocalHeddle.LIFETIME_HEADROOM`
  (#3475). Nothing is published then, and no call throws at the counter. No position stops a
  pick: a pick compares the full 128-bit position. Nothing rebases a busy parent (#3472), so a
  long-running one passes the ceiling past which the ledger's virtual-time reads saturate, and
  `boundMetrics` reports how far its peak child stands against it; no pick depends on it. Only a
  governed node adds `GateClosed`, with a `Reason`, when this peer may not author entitlement at
  all. `ReservationResult` is what `HeddleNode.withReservation` answers: `Ran` with the block's
  value, or `Unreservable` / `NodeClosed` when the wait could never end in a reservation, and the
  timed form's `TimedReservationResult` adds `TimedOut`. `AwaitReserveOutcome` and
  `TimedReserveOutcome` are the same for `HeddleNode.awaitReserve`, with `Reserved` in place of
  `Ran`.
- `HeddleNode` / `heddleStatic` — the node that runs the tally, demand board, reservations,
  and liveness over a `Seam`, and its fixed-roster bootstrap (see below).
- `GovernedHeddleNode` / `heddleGoverned` — the same node with runtime supply creation and
  reshapes serialized through `kuilt-raft`; its control calls return a `ControlOutcome`
  (`Applied` / `Conflict` / `Indeterminate`) so an overlapping reshape's loser surfaces, never
  silently drops.
- `HeddleConfig` — the pick policy, `maxHoldingsPerPeer` (the per-peer cap the §8.2 worst case
  is built from), the demand-staleness window, and the injected replication/liveness/RNG knobs.
- `ControlOutcome` / `ControlConflict` — what a governed control call did: `Applied`, `Conflict`
  with a `DualInbound`, `WeightBudget` or `Refused` reason, or `Indeterminate` when the peer stopped
  at an unreadable entry with the call in flight.
- `ReconcileOwnOutcome` — what `HeddleNode.reconcileOwn` did: `Repaired`, `NothingToRepair`,
  `NoRetiredEdge` / `NoLiveEdge` (not yet seen here, call again), or `TwoLiveEdges` / `CrossParent`
  / `Refused`, which write nothing and need an operator.
- `RevocationSeam` / `RevocationOutcome` — the reclamation seam a governed node exposes as
  `revocation`; every call answers `NotShipped` today.
- `DemandBoard` — one peer's advertised appetite across the edges it serves; the value
  carried in that peer's slot of the presence-style demand board.
- `ReservationId` — the handle a leaf earmark is completed against.
- `BoundMetrics` — the three consistent pieces of the temporary fairness-error bound at a
  parent (§8.2): the configured worst case, the current state-dependent bound, and the
  fairness gap actually observed.

## Running it over a network

`HeddleNode` is the piece that puts the tally, the policy, and the schedule onto a live
connection between peers. Start one with `heddleStatic` — you hand it the connection, this
peer's identity, the root group, the starting supply (who begins with how much), and the
starting shape of the tree; every peer that starts with the same inputs begins from an
identical tally, and from then on their copies stay in step over the wire on their own.

What a node does for you:

- **Keeps every peer's tally in step.** Grants, returns, and charges are exchanged as they
  happen and reconciled in the background, so a peer that was briefly cut off catches up on
  reconnect — no referee, no lost history.
- **Collects "who wants work right now."** Each peer advertises appetite per child with
  `advertise`; a peer that stops refreshing (say, it crashed) has its appetite quietly
  expire, so stale wants can't keep pulling work its way. Appetite is only advice — it can
  never authorize spending.
- **Hands out and charges for work.** `schedule(parent)` runs allocation rounds, delegating
  this peer's share down toward the children that want it. Leaf work `reserve`s a slice,
  runs, then `complete`s it — and completing the same reservation twice charges exactly once.
- **Lets work wait its turn.** `withReservation(leaf, maximumCost) { id -> … }` is `reserve` that
  waits instead of answering "no holdings": once this peer's own scheduling, a merge, or a
  finished reservation at that leaf frees enough, it runs the block with the reservation, and
  settles it when the block ends. The block completes it at what the work cost, or cancels it
  if the work never ran; one left open, because the block returned, threw or was cancelled, is
  charged its whole `maximumCost`, so failing never makes work free. Waiters at one leaf are
  served first come, first served, so a small late request never slips past a big early one. It
  answers at once, without running the block, when the leaf cannot be reserved against on this
  peer's view of the tree (`AwaitReserveOutcome.Unreservable`) or the node has shut down or lost
  its seam (`NodeClosed`). To give up after a while, pass a `timeout`: the call then answers
  `TimedOut` holding nothing. `awaitReserve` is the same wait handing the id to the caller, for an
  id that must outlive a block. The caller then owns it, and a cancel landing while the answer
  crosses a `withContext`, an `async`/`await` or a `withTimeoutOrNull` drops it, earmarked for
  good, so prefer `withReservation`. A `GovernedHeddleNode` has both too, and waits on its write
  gate as well: before its own enroll applies it waits, and after a `depart` or an unreadable
  control entry it answers `GateClosed`, to every waiter at once. Neither limits anything across
  peers: each peer's waiters wait on that peer's own holdings.
- **Notices when a peer goes quiet.** It distinguishes a temporary split from a real crash
  and reports it (`partitionEvents`). It deliberately does **not** claw back a crashed peer's
  share: a wrong reclaim would let two peers spend the same units, so a crashed peer's share
  simply sits unused until an operator recovers it.
- **Publishes how far off fair it could be.** `boundMetrics(parent)` reports the worst-case,
  current, and actually-observed fairness gap, so a consumer never claims tighter fairness
  than it can prove while peers are still reconciling.
- **Lets a static peer repair its own row.** Reweighting a group that has children of its own,
  after work ran under it, leaves that work charged through the old edge, and the group's
  holdings read negative. `reconcileOwn(child)` moves this peer's own share of the retired edges
  onto the live one. Every peer calls it for itself: each moves only the slots it wrote, so the
  repairs join in any order, across a partition, and the ledger validates clean once every peer
  that spent through the old edge has called it. Repair after a restart only once the peer has
  caught up on its own earlier writes. A governed node has no such call; `reconcile` does it
  through the log.

## Creating supply and reshaping at runtime

`heddleStatic` is the fixed-roster front door: the supply is decided once, at start-up, and
every peer is handed the same starting tree. Its sibling **`heddleGoverned`** is for when supply
and shape have to change *while the system is running* — a new tenant arrives, a lane is added,
entitlement is topped up. Those few decisions are the only ones that genuinely need everyone to
agree on an order, so `heddleGoverned` runs them through a small agreement step (`kuilt-raft`)
and nothing else does:

- **Creating supply can't be double-counted.** Minting new entitlement (`mint`) goes through the
  agreement step, so if the network splits, the smaller half simply can't create supply — two
  halves of a split can never both mint against the same pool.
- **Two conflicting reshapes don't corrupt the tree.** If two peers try to re-attach the same
  child to different parents at once, the agreement step picks an order: the first wins, and the
  second comes back as a **structured conflict** (`ControlConflict.DualInbound`) for the operator
  to resolve — never a silent overwrite, never a coin-flip on a timestamp. Reshapes that don't
  touch the same child don't wait on each other at all.
- **A weight the scheduler cannot do sums on is turned away.** Each pick multiplies the weights
  of a parent's children together, so a big enough weight, or a big enough mix of them, leaves a
  64-bit number and every pick there would fail. A weight set too fine for one full lease is
  turned away too: keep every weight's denominator at or below 30,719; a finer weight set is
  refused when it is applied. The limit holds at any lease size, because it is sized for the
  largest lease, `MAX_RESERVATION`, and no grant is larger. It is necessary, not sufficient:
  several fine weights whose denominators share no factor are refused below it too. Past it, one
  lease charged a little under its size used to leave a child where no rebase was due, and the
  next lease overflowed, and the parent stopped for good. `prepare` refuses such a weight on its own,
  and `activate` refuses one that only fails beside its siblings, each answering
  `ControlConflict.WeightBudget`. Every peer decides it from the same log, so every peer refuses.
  `heddleStatic` checks the same weights in its starting tree and in `prepare` and `activate`,
  which answer `false`. But a static peer checks only what it can see itself, so two peers
  activating siblings at once can still add up past the limit together. `schedule` catches that
  when it reads the tree: it answers `WeightBudget` for the parent and hands nothing out there.
- **Upgrading.** Durable state that holds a weight set this now refuses, a governed log with
  such a `Prepare` or a `LocalHeddle` snapshot, needs those edges closed before the upgrade, or a
  fresh log, because a replay refuses them. `LocalHeddle.restore` does not check the budget, so a
  restored parent over it keeps running, but a new sibling there is refused.
- **The everyday path is untouched.** Handing out and charging for work — `schedule`, `reserve`,
  `complete` — never goes through the agreement step, at any rate. That is the whole point:
  agreement appears only at the two rare moments that need it.

- **Who is taking part is written down, not guessed.** A peer says `enroll` when it joins and
  `depart` when it leaves cleanly, and both go through the agreement step — so every peer agrees on
  exactly who the participants are, and *when* each of them joined or left. That matters for any
  operation that has to wait for *everyone* to answer: without an agreed list, "everyone" has no
  meaning. Only a peer itself may say it is leaving; a peer that has crashed stays on the list (and
  keeps its share) until it comes back — see `revocation` below.
- **A peer that has not said `enroll` cannot spend, and it says so.** Until its own `enroll`
  lands, `reserve` and `schedule` answer `GateClosed` — never the same "nothing here" answer an
  idle peer gives — so forgetting to enroll shows up as a refusal with a reason rather than as a
  scheduler that quietly does nothing.
- **A peer that cannot read the agreed record stops, and it says so.** The agreed record is the
  truth about who holds what. A peer that meets an entry it cannot read, say one written by a newer
  version, no longer knows that truth, so it refuses to spend rather than guess. `reserve` and
  `schedule` answer `GateClosed` naming the entry, and this one does not clear by itself: it takes a
  version that can read the entry, or starting the group on a fresh record. The stop reaches the
  whole group, because everyone reads the same record: the same entry on the same version stops
  every peer, and one peer on a newer version stops the older ones until they upgrade. That cost is
  accepted, because there is no way to skip an entry. So upgrade a group together.
- **The agreed record has to be heddle's alone.** An entry heddle did not write stops the group the
  same way, because a peer cannot tell it from an act it has lost the means to read. So give the
  agreement step a Raft node of its own: one proposal from anything else on that node stops everyone.
  Leave that node on its default `ClientIdentity.Auto`: heddle replays its record from the start on
  every boot and restarts its request serials, which a `ClientIdentity.Durable` cannot describe.
- **A saved record from v0.7.3 does not carry over.** Its `Mint` and `Prepare` entries no longer
  read, so a peer stops at the first one. Start a fresh record. There is no migrator: this is the
  accepted price of a reader that never guesses, not a gap waiting to be filled.
- **A reused `incarnation` can cost a mint, never double one.** Every act but a mint carries a
  per-run nonce in its idempotency key, so a reused `incarnation` cannot touch it (#3057). A mint's
  key carries none, because its ledger id derives from the key. A mint under a reused key is
  refused with `ControlConflict.Refused`, and logged as an error, when the key is already applied,
  or is first applied by a different act or by an entry the Raft node proves this run did not
  propose (`RaftNode.mayHaveProposed`, #3731). Where the Raft node cannot tell runs apart, an
  identical mint is answered by the earlier entry and mints once: too little supply, never too
  much.
- **A call that gave up may still land.** Each control call waits for its act to be agreed, and a
  `timeout` or a cancellation stops only the wait. The act can still be agreed afterwards, and it
  takes effect when it is — an `enroll` or `depart` included, which opens or closes the spend gate
  then. So read before you resubmit (a second `mint` is a second mint), and never re-issue `enroll`
  or `depart` just to repair the gate.
- **Budget stranded by a race can be brought home.** Retiring an edge checks locally that it has
  drained, and a peer's grant still in flight can slip past that check, leaving budget stranded on
  the retired edge. `reconcile(child)` moves it, with the service already charged through it and any
  hand-offs made on it, onto the child's live edge. First every enrolled peer promises never to write
  the old edge again (`quiesce`), and the amount is worked out from those recorded promises, so a
  peer with a stale view cannot move a wrong one. Expect to call it twice; `pendingAcks(edge)` shows
  who it is still waiting for, and a peer that is down holds it up, on purpose.

`heddleGoverned` returns a `GovernedHeddleNode`: the same data-plane calls as `HeddleNode` plus
`mint`/`prepare`/`activate`/`close`/`retire`, `quiesce`/`reconcile` and `enroll`/`depart`, each of
which returns a
`ControlOutcome` — `Applied` when it took effect, `Conflict` carrying the structured reason when it
was refused, or `Indeterminate` when the peer stopped at an unreadable entry with the call still in
flight, so the act may yet land and must not be retried blindly (`enrolledReplicas()` reads back the
agreed list). Reclaiming a
crashed peer's stranded share is a fenced control-plane act whose seam is **defined but not yet
shipped** (`revocation`): a wrong reclaim would let two peers spend the same units, so v1 leaves the
share safely stranded.

## Further reading

The guide teaches this module in four pages:
[Fair share with Heddle](https://tractat-us.github.io/kuilt/guide/heddle.html),
[Waiting for budget on a peer](https://tractat-us.github.io/kuilt/guide/heddle-waiting.html),
[Changing the budget and the teams](https://tractat-us.github.io/kuilt/guide/heddle-changes.html),
and, for an audit, [What Heddle promises](https://tractat-us.github.io/kuilt/guide/heddle-guarantees.html),
which states each guarantee beside the test that pins it.

See `docs/heddle-design.md` and `docs/heddle-ledger-design.md` for the full model.
