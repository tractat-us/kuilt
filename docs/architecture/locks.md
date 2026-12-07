# Locks and publication

How kuilt's replicated types guard their state and tell collectors about a change. It covers the
replicator (`:kuilt-quilter`), the fair-share node and its control plane (`:kuilt-heddle`), and
the warp node (`:kuilt-warp`). The rule that shapes all of it (#4128, 2026-12-04): lock-free
first, and where a lock stays, one clean order with no consumer code under it.

The formal model is [`docs/superpowers/formal/publish/`](../superpowers/formal/publish/README.md).

## Invariants

1. **No collector is resumed under a lock.** A collector of `Quilter.state`, of a heddle node's
   ledger or `unreachable`, or of a warp replicator runs with none of the four locks held by its
   thread, on any dispatcher. Enforcer: the `MutableStateFlow` is private to `ReplicatorLock`
   (visibility); for the node, control and warp locks, `HeddlePublishesAfterEveryLockTest` and its
   warp sibling (tests). Becomes one visibility rule under § Future.
2. **One lock order.** control → node → replicator in heddle; warp → replicator in warp. No path
   takes two of them the other way round. Enforcer: `review`, backed by the real-thread tests in
   `:kuilt-heddle`'s `jvmTest`. Becomes a check at every acquisition under § Future.
3. **Nothing suspends under a thread-bound lock.** Enforcer: `forbidSuspendCallUnderLock` (root
   build, a lexical scan that knows each wrapper by name). Becomes a compile error for these locks
   under § Future.
4. **The published value never falls.** Every snapshot comes from one lock-guarded truth and
   carries a version, and publication keeps the higher version. On a chain that is the join.
   Enforcer: `checkPublishIsTheJoin` on every test dispatcher, and `VersionedTest`.
5. **A write shows before its call returns.** The thread that wrote publishes a snapshot holding
   its write once it holds no lock, whether or not another thread took that snapshot first.
   Enforcer: tests (`HeddleNodeReservesOnTheUnpublishedLedgerTest` and the publish tests of
   #4128); the control sink's forced `ledgerWritten` mark has no real-thread test.
6. **A caller that holds a lock of its own writes through the deferred form.** `withLockDeferred`
   on the node lock, `writeWithoutPublishing` on the replicator. Enforcer: `review` only. The
   mutant that puts `quiesceLocally` back on `withLock` stays green (#4167). Stops being a choice
   under § Future.
7. **A section reads the truth, never the flow.** Under a lock, code reads `Quilter.current`: the
   published `state` can lag a write the same hold made. Enforcer: `review`.

## Current design

Four locks do one job, each with its own copy of the code. Each is a reentrant lock that counts
its holds and runs something once the outermost hold on a thread lets go.

| Lock | Module | After release it runs | Deferred form |
|---|---|---|---|
| `ReplicatorLock<S>` | `:kuilt-quilter` | queued `afterRelease` effects, then the `View` snapshot by version guard | `deferred`: effects and the view wait for the next `section` on any thread |
| `NodeLock<P>` | `:kuilt-heddle` | `publish(snapshot())`: the ledger if marked written, and `unreachable` | `withLockDeferred` |
| `ControlLock` | `:kuilt-heddle` | queued `afterRelease` effects | none: it is always outermost |
| `WarpLock` | `:kuilt-warp` | `publish()` on every replicator written through `mutate(quilter)` | none |

- **Publication is already lock-free.** The published view is a max-register on a version,
  written by compare-and-set after the lock is let go. `View`/`ViewField` in the replicator and
  `Versioned`/`VersionedValue` in heddle are two copies of it.
- **Nesting is the caller's job.** A wrapper that holds its own lock around a `Quilter` writes
  with `writeWithoutPublishing`, reads `current`, and calls `publish()` after it lets go. Those
  three are `public` behind `@QuilterInternalApi`, so only kuilt's own modules have them.
- **The control sink publishes by a round trip.** `asControlSink().publish()` takes the node lock
  again and forces the `ledgerWritten` mark, because another thread's hold may have taken the
  mark and not yet published.
- **A consumer has no fix.** A consumer holding a `Quilter` under a lock of its own (the demo's
  `PatchworkSession`) still runs a `state` collector under that lock on an unconfined dispatcher.
  Moving its `mutate` outside the lock instead opens a lost-stitch race against `disconnect`.
- **The guard grows a name per copy.** `forbidSuspendCallUnderLock` lists the four wrappers, and
  its `afterRelease` mask lists the two that declare one.
