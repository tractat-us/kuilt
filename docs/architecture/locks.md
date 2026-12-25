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
   (visibility); for the node, control and warp locks, `HeddlePublishesAfterEveryLockTest` and
   `WarpNodePublishesAfterItsLockTest` (tests). Becomes one visibility rule under § Future.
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

## Future

### One lock primitive, `PublishingLock` (#4171)

Decided by @keddie on 2026-12-06: one shared primitive replaces the four copies. This entry is the
design. It is not built. It folds into the `Quilter` KDoc and the replication cookbook page.

**Lock-free or not.** Split the question in two.

- *Publication* is lock-free today and stays so. It is a join: a compare-and-set that keeps the
  higher version of snapshots that form a chain.
- *The write core* keeps a lock. Three reasons, each enough alone. A heddle section must change
  the node's maps and the ledger in one step (`quiesceLocally` marks an edge and reads its finals
  with no charge between), and a compare-and-set covers one reference, not two objects. A
  replicator section decodes and merges a frame or encodes the whole state, so a retry loop would
  starve the long writer behind the short ones. And a section decides its sends as it writes, so
  every lost retry would have to throw its effects away.
- What the lock guards is then kept small: nothing a consumer wrote runs under it, nothing
  suspends under it, and the order is checked. The rest of this entry is how.

**The primitive.** `PublishingLock<P>`, public, in `:kuilt-quilter`.

```kotlin
public class PublishingLock<P : Versioned>(
    under: PublishingLock<*>?,          // the lock taken before this one, or null for a root
    initial: P,
    snapshot: () -> P,               // under the lock, as its outermost hold ends
) {
    public val published: StateFlow<P>                 // written only by this class
    public fun <T> withLock(block: () -> T): T         // not inline: see "No suspension"
    public fun afterRelease(effect: () -> Unit)        // fails outside a hold
    public fun isHeldByThisThread(): Boolean           // reads the thread's own record; never waits
}
public fun PublishingLock(under: PublishingLock<*>? = null): PublishingLock<Unpublished>   // effects only
public interface Versioned { public val version: Long }
```

There is one way in, `withLock`. `withLockDeferred`, `deferred`, `writeWithoutPublishing`,
`Quilter.publish()` and `WarpLock.mutate(quilter)` have no successor.

**How a hold ends.** Each thread keeps a record of the `PublishingLock`s it holds (a per-thread
slot: `ThreadLocal` on the JVM and Android, `@ThreadLocal` on native, a plain variable on wasmJs,
the shape `:kuilt-otel-logging` already uses).

1. As a lock's outermost hold ends, still under it, the lock takes `snapshot()` and hands the
   snapshot and its queued effects to the thread's record. Then it unlocks. Nothing is left
   behind in a lock no thread holds.
2. If the thread still holds another `PublishingLock`, that is all.
3. If the thread now holds none, it drains its record: grouped by lock, innermost first; within a
   lock, its effects in the order queued, then its snapshot by version guard. So a replicator's
   sends start before its view is published, the ledger is published before the node's
   `unreachable`, and both before a control caller is resumed.
4. Every effect runs and every snapshot is published even when an earlier one throws. The first
   throwable is rethrown with the rest suppressed, unless the block's own is already on its way
   out, which then carries them all.

So whether a hold publishes is decided by what the thread holds, not by which method the caller
picked. The mutant "`quiesceLocally` back on `withLock`" cannot be written: it is the same call.
The snapshot is taken in the hold, not in a later section of its own as #4161 does, so a drain
takes no lock. The model checks both.

**The order.** `under` declares it: control → node → replicator, warp → replicator, and for a
consumer, its own `PublishingLock` → replicator. A lock's ancestors exist before it does, so the
declared order cannot hold a cycle. Every acquisition that is not a re-entry checks the thread's
record: the innermost lock held must be an ancestor, and a root must be taken holding none.
Anything else throws `IllegalStateException` at once, in production, on every target. An
inversion then fails the first time its path runs, on one thread, with no race needed.
`Quilter` takes `under` as a constructor parameter; `HeddleNode` passes its node lock, which is
itself under the control lock in a governed node; `WarpNode` passes its lock to its four
replicators. Two replicators under one parent are siblings and are never held together.

**No suspension.** `withLock` takes a plain `() -> T` and is not `inline`, so a suspending call in
its body does not compile. That costs one lambda per hold and non-local `return` from a body.
`forbidSuspendCallUnderLock` drops
the four wrapper names and the `afterRelease` receiver list in the same PR that removes the last
copy: the scan keeps the raw `reentrantLock` and `synchronized` sites it was written for. The
`afterRelease` mask problem (#4167 review, finding 1) goes with the list: one type declares
`afterRelease`, and its body is a non-suspending lambda the compiler already checks.

**No consumer code under it.** The flow is private to the lock, as in `ReplicatorLock`. What still
runs under a lock is what does today: `transform`, `deltaTargets`, the serializer, `piece`, the
clock, all pure by contract.

**`Versioned` and `View`.** One max-register, in the primitive. `View<S>` implements `Versioned`.
Heddle's `Versioned<T>` class becomes a small holder implementing the interface, and
`publishNewer` is deleted. `ViewField` already projects any field of any source and is kept
(generic over the snapshot type); `VersionedValue` is `ViewField` with the identity projection and
is deleted.

**The control sink.** `ControlLedgerSink.publish()` is deleted, not shortened. The control plane's
apply writes the ledger under control → node → replicator, and its thread publishes when the
control lock lets go. The node-lock round trip, `markLedgerWritten`, the `ledgerWritten` flag and
`NodePublication` all go. So does the simplification #4171 offered (`publish()` calling
`ledgerReplicator.publish()` directly): there is no call left to shorten.

**What a consumer gets.** A consumer that guards a `Quilter` with a lock of its own makes that
lock a `PublishingLock` and passes it as `under`. Its `mutate` stays under its lock, so there is no
lost-stitch race against `disconnect`, and its collectors run after its lock lets go. Two
obligations come with it. Under its lock it reads `Quilter.current`, which becomes plain public:
`state` lags a write the same hold made, and a `disconnect` that copies `state.value` under the
lock can lose another thread's stitch (the model's `consumerReadsState`). And a `Quilter` built
without `under` and written under the consumer's `PublishingLock` throws on its first write, so the
forgotten parameter is loud. A consumer whose lock is a plain `reentrantLock` or a `Mutex` is
where it is today.

**Visibility.** Plain `public` under `explicitApi()`, with no opt-in marker: an opt-in is for
internals shared across a module split, and this is meant for consumers. `Quilter.current` loses
`@QuilterInternalApi`. `isLockHeldByThisThread` keeps it, as a test's witness. The ABI dumps
record the additions and the three removals.

**What the model says.** `Publish.tla`'s `released` variant is this protocol, with a control hold
around two node writes, and `consumerUnder` is a consumer's lock over a replicator. Both pass
every property within the model's scope (three threads, one call each, three writes). The
controls fail as they should: a nested write that publishes at once runs a collector under a
lock, pending work left in the lock returns a write unpublished, and both consumer alternatives
lose a stitch. The model has one published value, so it does not check the drain's order between
locks, and it takes the thread's record and the order check as given. Results and counts are in
the model's README.

**The build, as a stack.** One behaviour move per PR.

0. *Tests first, on today's code.* Pin `quiesceLocally`: a `Quiesce` that flushes a buffered
   charge, with the governed fixture's `beforeLedgerPublishForTest` asserting the control lock is
   not held (red on the #4167 mutant). And a `jvmTest` on real threads, parked at
   `beforeLedgerPublishForTest`, that a control write shows before it returns though another
   thread's hold took the mark. Both assert outcomes, so they outlive the code they first pin.
1. *The primitive.* `PublishingLock`, `Versioned`, the per-thread slot, its tests (order check, drain
   order, the exception rule, real threads), a compile-fail control for a suspending body, the
   ABI dump, and **its reference documentation, in the same PR** (@keddie, 2026-12-07: it is a
   general concept to reach for elsewhere, not a quilter detail):
   - KDoc on `PublishingLock`, `withLock`, `afterRelease` and `Versioned`, each with an `@sample`
     in `kuilt-quilter/src/commonSamples/`: a guarded value published on release, a nested hold
     whose effects wait for the outer one, and an order violation throwing.
   - A `PublishingLock` section in `kuilt-quilter/module.md` that states the concept in plain
     words before any type name: *never run someone else's code, or publish, while holding a
     lock; queue it, and run it once this thread holds none.* Then the rules (the outermost hold
     drains, innermost lock first, effects before snapshot, every effect runs even when one
     throws) and the declared order.
   - A symptom→primitive entry in `docs/agent-cookbook/replication.md` (a callback or flow
     collector that deadlocks or re-enters under your lock; a published view that lags its own
     write; nested locks that each want to publish), quoting a compiled sample, with its row in
     the `docs/agent-cookbook.md` index.
   - A row in the `kuilt-primitives` skill's `reference/replication.md`. A trigger goes in its
     `description` only by displacing one, under `verifySkillDescriptionBudget`.
   - A Writerside topic on the pattern, top-down: the story of a lock that called out and
     deadlocked (#4128) first, then the primitive.
   Nothing uses it yet.
2. *Quilter.* `ReplicatorLock` becomes a `PublishingLock<View<S>>`; `under` and public `current`
   arrive. `writeWithoutPublishing` and `publish()` stay for one slice as thin shims.
3. *Heddle.* `NodeLock` and `ControlLock` go; the sink's `publish`, the mark and `Versioned`'s
   copy go. Slice 0's second test now pins the thread's own drain.
4. *Warp.* `WarpLock` goes.
5. *Close.* Delete the shims, collapse the guard's lists, move the demo's `PatchworkSession` onto
   `under`, update this doc: the design moves to § Current and this entry is deleted. Name
   `PublishingLock` in `AGENTS.md`'s thread-safety rule as the shape for any scope-owning type
   whose lock publishes state or calls out, so the next lock is built on it rather than copied.

## Settled — don't reopen

Each line is an option rejected by the design above (#4237). A reason that stops holding reopens it.

- **A lock-free write core** (one immutable record, compare-and-set). A heddle section spans the
  node's maps and the ledger; a long merge would starve under retry; a lost retry must discard
  its effects. Publication is the lock-free half, and it already is.
- **Two entry points, `withLock` and `withLockDeferred`.** The choice is the caller's, and the
  wrong one stays green (#4167).
- **Pending work left in the lock for the next section on any thread** (`deferred`,
  `ledgerWritten`). Another thread takes it and publishes after the writer returned, so the
  writer needs a forced mark to publish again. The thread's own record needs none.
- **One drain flag shared by threads.** The model's `drainFlag`: the loser's write returns
  unpublished.
- **Finding the outer hold by `tryLock` on a declared parent.** It needs no per-thread slot, but
  each probe takes the parent for a moment, on every frame a replicator merges, and a forgotten
  parent is silent.
- **A hold token passed down the call** (`child.withLock(hold)`). A callee can ignore the token it
  was handed and take the plain entry, which is the mutant again.
- **Detecting the order only in tests.** An inversion in production then deadlocks under a race
  instead of throwing on its first run.
- **An inline `withLock` policed by the scan.** A compile error is a stronger tier than a lexical
  scan with a name list.
- **The platform lock's ownership query in place of the per-thread record** (for example,
  `ReentrantLock.isHeldByCurrentThread` on the declared `under` parent). The mutual exclusion is
  the platform's already, since `PublishingLock` wraps one. But the order check needs every lock
  the thread holds, which only the record knows, and a query misses a nesting nobody declared.
- **An opt-in marker on the primitive.** Opt-in marks internals shared across a module split; it
  is not for an API meant for consumers.
- **`asControlSink().publish()` calling `ledgerReplicator.publish()` directly.** The call is
  deleted instead.

## Ruled

@keddie ruled the eight open questions on 2026-12-07 (#4171 issuecomment-7474315372):

1. **A per-thread record of held locks:** yes. Slice 1 measures its cost before anything migrates.
2. **A non-inline `withLock`:** yes. Slice 1 adds a compile-fail control for a suspending body.
3. **Throw on a lock-order violation, in production too:** yes.
4. **Home:** `:kuilt-quilter`, plain public, no opt-in.
5. **Name:** `PublishingLock`, read as "a lock that publishes". It was `ReleaseLock` in the first draft.
6. **`Quilter.current` public:** yes.
7. **The demo's `PatchworkSession`:** migrates in this stack, last.
8. **The follow-up-2 test:** lands first, as slice 0, written against the outcome.
