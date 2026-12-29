# Op-log CRDT compaction design

**Status:** Design note — implemented for `Rga`, `Fugue`, and `MovableTree` (#714, #725)

## The problem, in plain terms

A replicated session that runs for a long time — a shared document that people edit for days, a task hierarchy that a team rearranges over weeks — keeps growing in the background even when it looks idle to users. Every insert, every move, every delete is recorded as an operation and kept in an op-log. The log is never trimmed.

This is invisible at first. But it compounds: every time a new peer joins, they receive the **entire op-log** as their starting state. And whenever the background sync — the process that keeps replicas from drifting apart — finds two replicas out of step, closing that gap sends the full log again. A session with M operations costs O(M) every time a repair is needed, and M grows without bound. (Since #1955 the background sync only pays that cost when it detects a difference; a check between replicas that already agree is a small fixed size. That removes the cost of the *idle* case, not of the repair this note is about.)

Three types in `:kuilt-crdt` accumulate ops this way: `Rga`, `Fugue`, and `MovableTree`. They are the **op-log CRDTs** — their state *is* the log. (The other types in the module — `ORSet`, `MVRegister`, `ORMap`, `ResettableCounter` — carry a compact dot-context that self-trims; they are not discussed here.)

`Rga` already has a working compaction path, implemented in #262/#639; `Fugue` and `MovableTree` now do too, following the same design (#714, #725). This note:

1. Explains what "safe to discard" means for each type.
2. Proposes the `causalDots()` and compaction API each should implement.
3. Notes the open questions before implementation begins.

---

## Background: how `Rga` compaction works today

### Causal stability

A distributed system has no central clock. "Has everyone seen op X?" is answered by the `Quilter` replicator, which gossips each peer's **delivered version vector** — the highest contiguous sequence number each peer has applied per author. From these, two quantities are derived:

- **Stable cut `S`** — the elementwise minimum over all live peers' delivered VVs. An op with dot `(author, seq)` is **causally stable** once `seq ≤ S[author]`: every live peer has applied it. No peer can ever produce a concurrent op that predates it.
- **Frontier max `F`** — the elementwise maximum of the dots told of by live peers and self. This tells the compactor "is there any op that I may still get from somebody here?" Only `MovableTree` asks.

### The `causalDots()` hook

`Quilted.causalDots()` is the bridge. A CRDT overrides it to expose the `(author, seq)` dots it has delivered. `Quilter` folds these into the delivered VV it gossips. Without an override, the default returns `emptySet()` — the CRDT is invisible to the GC machinery and its ops are never considered for compaction.

`Rga` overrides this: it emits one dot per `Insert` op, plus the compacted ids recorded in any `Compact` op (to keep the contiguous frontier intact after GC removes raw inserts from the log).

### The `causalFloor()` hook

`causalDots()` is only half the delivered surface. Re-emitting from a `Compact` op keeps the frontier gap-free, but that op retains one `(id → predecessor)` pair per dropped element **forever**, so the record is Θ(elements ever) — fatal for a log that windows continuously. `Rga.dropWindow` therefore folds a contiguous run of the replica's **own** dots into a downward-closed per-author floor (`Rga.compactedBelow`) instead, which is O(authors). A floor keeps no ids, so those dots simply vanish from `causalDots()`.

`Quilted.causalFloor()` is what reports them. It defaults to `VersionVector.EMPTY`, so every CRDT that does not compact this way is unaffected. **A consumer folding a delivered frontier must read both**: a dot is delivered if it is in `causalDots()` *or* at-or-below `causalFloor()`. Reading only the dots pins the author's high-water below the floor forever and stalls all further GC for that author.

`Quilter` does exactly that: its contiguous-frontier walk starts each author at `causalFloor()[author]` rather than at `0`, so a floored prefix is bridged and only a genuine gap *above* the floor truncates. The walk costs O(dots above the floor), never O(floor) — which is the whole point of recording a compacted prefix as a high-water instead of an id set.

The floor can only describe a *downward-closed* compacted set. Everything `dropWindow` cannot fold — a foreign author's dots, or own dots above the first retained one — keeps an explicit `Compact` entry that `causalDots()` still re-emits. `dropWindowPastUnheld` also folds across own dots the state does not hold at all, for a caller that drops its own records in arrival order. A replica rebuilt from part of its log has such holes, and list order is not arrival order after one, so `WarpLogRecordExporter` widens each pass to every own record that arrived before one it drops (#3447). It crosses a hole only below a seq it drops, so a clear, which must also forget a hole above every held seq, raises the floor to the seq high-water through `dropAllOwn` (#3513). A CRDT whose compaction is not downward-closed leaves `causalFloor()` defaulted and keeps re-emitting.

### The `Rga.compact()` safety conditions

A tombstoned `Insert(id)` is eligible to be dropped when ALL of:

1. **Tombstoned** — a `Remove(id)` is in the log. Its `Insert` is held too: a `Remove` may arrive first, or name an `Insert` that never comes.
2. **Causally stable** — `id.seq ≤ S[id.author]`.

Nothing is asked of writes that are still on their way (#4829). Others may stand after `id`. Its predecessor stays in the `Compact` record, so the order is still built from every element there ever was, and none that is left moves (#4750). Why the place has to stay, and what it costs, is in [`list-compaction.md`](architecture/list-compaction.md).

The compacted ids are broadcast as a `RgaOp.Compact` delta so peers can trim their own logs. Compacted ids are re-emitted in `causalDots()` so the contiguous frontier does not develop holes after GC.

---

## The taxonomy: op-log vs. dot-store CRDTs

This distinction determines whether a CRDT author needs to implement `causalDots()` and a compaction path:

| Category | Types | GC mechanism |
|----------|-------|--------------|
| **Op-log** | `Rga`, `Fugue`, `MovableTree` | Must implement `causalDots()` + explicit compaction; the log never shrinks without it |
| **Dot-store** | `ORSet`, `MVRegister`, `ORMap`, `ResettableCounter` | State carries an embedded `DotContext`; operations self-compact via the existing dot-store join — no `causalDots()` needed |
| **Value / counter** | `GCounter`, `PNCounter`, `LWWRegister`, `LWWMap`, `GSet`, `TwoPhaseSet`, `BoundedCounter`, `EphemeralMap` | No per-op log; state is a fixed-size lattice value — already O(peers), not O(ops) |

A new CRDT author must decide which category applies. The test: does the CRDT's state grow proportionally to the number of **operations ever performed**, regardless of current observable value? If yes, it is op-log and needs `causalDots()`.

Op-log CRDTs carry one more implementation constraint: any traversal that *materializes* the sequence or tree from the log (`Rga.computeSequence`, `Fugue.buildTree`, and friends) must be iterative — no native-stack recursion whose depth scales with persisted structure size. A long append-only chain degenerates into a deep, near-linear spine, and a naive recursive DFS over it overflows the stack once the chain is long enough; this hit production as a real crash (see #1206, #1207). Each op-log CRDT type should carry a regression test that builds a large (~100k element) linear/append-heavy chain to catch a reintroduction of unbounded recursion.

---

## `Fugue` compaction

### The structure

`Fugue` is a sequence CRDT. Its op-log is a set of `FugueOp` values — either `Insert` (adds a node to the tree, carrying tree-placement metadata) or `Remove` (tombstones a node). The sequence is materialized by a depth-first traversal of the tree built from the insert ops.

`Fugue` currently returns `emptySet()` for `causalDots()`. Its op-log is unbounded.

### What a `FugueId` needs

`FugueId` today carries `(lamport, replicaId)`. Like the pre-ADR-003-addendum `RgaId`, this is not a dense per-author sequence — a replica's lamport timestamps are monotonic but can jump. The causal-stability barrier needs a dense `(author, seq)` dot.

**Required change:** add a `seq: Long` field to `FugueId`, exactly as was done for `RgaId`. This is a wire-format break. It is cheap to make now (pre-1.0, format explicitly unstable) and expensive to retrofit after consumers lock in.

### Which ops are safe to compact?

A `FugueOp.Insert(id, ...)` paired with a `FugueOp.Remove(id)` is a candidate once:

1. **Tombstoned** — `Remove(id)` is in the log. Its `Insert` is held too: a `Remove` may arrive first, or name an `Insert` that never comes.
2. **Causally stable** — `id.seq ≤ S[id.replicaId]`.

The `parent` field plays the same structural role in Fugue that `after` plays in Rga: it is the positional anchor. The side and the `rightOrigin` place an element among its siblings. So a `Compact` op carries `positions: Map<FugueId, FuguePlace>`, a place being all three, and `buildTree` builds from the inserts and the places alike. Other elements may still hang from the one that goes (#4750, [`list-compaction.md`](architecture/list-compaction.md)).

### `causalDots()` shape

```kotlin
override fun causalDots(): Set<Dot> =
    ops.asSequence()
        .flatMap { op ->
            when (op) {
                is FugueOp.Insert -> sequenceOf(op.id.dot)   // dot = (replicaId, seq)
                is FugueOp.Compact -> op.positions.keys.asSequence().map { it.dot }
                is FugueOp.Remove -> emptySequence()          // same reasoning as Rga: Remove mints no dot
            }
        }
        .toSet()
```

The `Remove` exclusion matters for the same reason as in `Rga`: a `Remove(id)` reuses the target insert's id and mints no new dot. Counting it would over-claim when a `Remove` arrives before its corresponding `Insert`.

### Broadcast mechanism

A `FugueOp.Compact` op (analogous to `RgaOp.Compact`) carries the places of the compacted elements. A log keeps one, and joins every new one to it. It is retained in the log after application (GC keeps the Compact, drops the Insert + Remove). Peers that receive it apply it via `piece` or `apply`. A late-joining peer receives a `FullState` that already reflects the compaction; they cannot re-introduce the dropped ops.

---

## `MovableTree` compaction

### The structure

`MovableTree` is a replicated tree that supports concurrent reparent operations (`move()`). Its state is a sorted `List<MoveOp>`. On every merge, the log is replayed in timestamp order; each op is applied unless it would create a cycle. The effective parent map (`effectiveParents`) is derived entirely from this replay.

Unlike Rga and Fugue — where every op is either an insert or a tombstone — a `MoveOp` can be the **winning op**: the one whose effect the replay keeps. This makes compaction subtler. An `Rga` tombstone GC is always "discarding a losing op"; a `MovableTree` compaction must sometimes discard a *winning* op because a later winning op has superseded it.

`MovableTree` currently returns `emptySet()` for `causalDots()`. The KDoc on the class notes the op-log is unbounded; this issue tracks closing that gap.

### What a `MoveOp` needs

`MoveOp` today carries `(ts, replica, node, newParent, value?)`. `ts` is a Lamport timestamp — monotonic per replica but not dense. The causal-stability barrier needs a dense `seq` per `(ts, replica)` pair.

**Required change:** add a `seq: Long` field to `MoveOp`, or derive a dense per-replica sequence separately (e.g. use the insertion position in the sorted log as the seq — this works because `insertSorted` preserves order and deduplicates by `(ts, replica)`). The wire format change is the same as for `FugueId`: cheap now, expensive later.

### Which ops are safe to compact?

A `MoveOp(ts, replica, node, newParent)` may be dropped once it is both causally stable **and** its effect has been superseded by a later stable op on the same node. Specifically, an op `opA` on node `n` is redundant if:

1. **Causally stable** — `opA.seq ≤ S[opA.replica]`.
2. **Superseded** — there exists a later causally stable op `opB` on the same node `n` (i.e. `opB.ts > opA.ts` or `opB` wins the tiebreak) whose effect is what the current replay actually keeps. In other words, `opA` does not determine the current parent of `n`.
3. **Not a creation op** — `opA.value != null` means it is the op that first registered node `n`. It carries the node's value, so it always stays.
4. **Nothing that stays depends on it** — every op that remains does what it did before: it takes effect, or it is skipped because it would make a cycle.

The replay determines which op wins for each node: the winning op for node `n` is the highest-priority non-cycle-inducing op on `n` in the final replay state. Every other op on `n` is "losing" and is a compaction candidate once causally stable.

**Why the fourth condition is needed.** A superseded op does not decide where its own node ends, but it can decide where another one does. Say C is under B. C moves to the root, B moves under C, and C moves on to another place. The move of C to the root is superseded. Without it, though, C is still under B when B moves under C, so that move is skipped, and B jumps back. This note once argued that a superseded op cannot matter. In random histories of three members, 17 of 11,386 clean-ups moved a node that nobody had moved.

**Which ops go.** `MovableTree.compact` works on the *settled front* of the log: everything up to the first op that is not causally stable. It goes through the front once, in order. After each op it lets go what the tree no longer needs at that point: an op that is skipped, and an op that this one replaces, if every op between the two is applied without it as well. An op that has to stay is looked at again once something that held it is gone (`MoveLogCleanUp`). A replaced op also stays if an op between the two made a node and was skipped. That one stays in the log for its value, and could count without the replaced op. It takes a move of a node before the op that makes it, so an app gets one only by guessing an id, or from two nodes with the same id.

**Why step by step, and why only the front.** Two members may clean up at the same time with different cuts. A move can be skipped for two reasons. If each member drops another one of the two, the move counts once they have exchanged their clean-ups, and a node jumps. That happened in 9 of 37,544 random pairs of clean-ups with the rule of #4840, which looked at the end of the log only, although each of the two was right alone. Every member has the same ops in the settled front, and what goes after an op depends on nothing that comes later. So a member with a longer front has dropped all that one with a shorter front has. For the same reason a clean-up may stop anywhere and go on later. One that is too large for a message goes in parts, in the order in which the ops went, so any part may be the last (#3144). It also means that all builds in a room must use this one rule, so a test vector pins what goes.

**What the front rests on.** Three things, and each has a test that fails without it.

- A new op sorts after all that its writer has seen (`MovableTree.move`). A writer that has delivered the front can then add nothing to it.
- The replica has delivered all that a live peer has told of (`delivered[x] ≥ F[x]` for all x). Say C writes m1 and then hears of A's m2, which sorts after m1. C's row covers m2, and also its own m1, which A has not got. So A waits. Its own log could not show the gap.
- The last op of the front stays, also if it was skipped, so that nobody loses the latest time.

**What it costs.** A clean-up waits for the oldest op that is not stable. A peer that is here but slow holds it up. A large tree takes little time: 10,000 nodes with 20,000 random moves took 0.7 s in 12 passes, and other coroutines run between two passes. But there is a log of ordinary moves for which the time grows with the cube of its length (#4872).

**A member that has left is not waited for,** since nobody may be able to send its last write any more (#4829). The same goes for a member that only some of the others see: see *Who may clean up* below. A move from there that arrives late can end in another place than it would have without the clean-up. It ends in the same place for everybody, and no node is lost. In 9,983 random histories with such a late move, 670 ended with a node elsewhere, 921 nodes of 67,864. `applyCompact` works the parents out again, because the log it trims can hold an op that the compacting replica had not seen.

**Who may clean up: only a member that is linked to every other one should run `MovableTreeGcCoordinator`.** In a full mesh that is everybody. In a star it is the hub. In a partial gossip mesh it is a device that happens to be linked to all others, and if there is none, nobody should run it. The log then only grows.

The reason is that `Seam.peers` names the members that this one has a link to, and the cut asks only them. In a star, a spoke's cut leaves out all other spokes for as long as the room lives. In 150 random rooms with a hub, three spokes, and one of them up to half a second late, 58 had a node elsewhere when everybody cleaned up. When only the hub did, none of 150 had, nor with a spoke that was three seconds late. The hub knows every spoke, and what it drops reaches them all. `Rga` and `Fugue` need no such rule, since a late write stands in its place there. In a partial mesh it is the same: with four devices in a line and everybody cleaning up, 9 of 60 rooms had a node elsewhere, and none in a full mesh. One device that is not linked to all is enough, as `MovableTreeCleanUpsInARoomTest` shows with three in a line. #4871 is about a cut that asks for all.

**A peer needs a new replica id at each start,** which is the default of `Quilter`. Under its old id, a peer that comes back with an older state still counts as having all that it told of before. A late move of its can then end elsewhere, or the clean-up waits until it is evicted (#4863).

**Creation ops.** The `addNode()` op doubles as the creation record, so it always stays. A tree has no operation that removes a node.

### `causalDots()` shape

```kotlin
override fun causalDots(): Set<Dot> =
    log.mapTo(mutableSetOf()) { op -> Dot(op.replica, op.seq) }
```

Unlike Rga/Fugue, there is no "Compact" op that carries compacted dots — a simpler approach is to maintain a separate `compactedDots: Set<Dot>` recorded at compaction time, and include those in `causalDots()` so the contiguous frontier survives GC. (This mirrors the `Rga` pattern where `Compact.positions.keys` re-emit the compacted ids' dots.)

### Broadcast mechanism

A `MovableTree.Compact` value carries the set of `(ts, replica)` pairs that were dropped. Peers apply it by removing those ops from their own log. Because `replayLog` is deterministic, if two replicas start from the same full log and one broadcasts a compact, the other can apply it safely — they end with the same log, so with the same tree.

---

## Open questions

### 1. `FugueId` and `MoveOp` seq fields (wire-format break)

Both types need a dense `seq` per author before `causalDots()` can be implemented. This is the first step of each implementation PR. It should happen before any consumer locks in on the wire format.

### 2. `MovableTree` creation-op retention rule

Answered: a creation op always stays. A log therefore never gets smaller than one op for each node.

### 3. MovableTree full-log replay-from-scratch on every `piece()` (#728)

`MovableTree.piece()` triggers a full `replayLog` on every merge. `replayLog` is O(n × depth) — O(n²) for a deep tree. This is a correctness-independent performance problem that matters under eager-flood gossip. It is tracked separately at #728 but is worth coordinating: the compaction design should not foreclose the incremental-parent-map fix that #728 proposes.

### 4. Writes of an evicted peer — answered (#4829)

The v3 barrier kept what an evicted peer had told of (`retainedFrontier`), and waited for it. That could stop the clean-up for good. It is gone: nothing waits for a peer that has left.

### 5. `Compact` op as a sealed variant vs. a side-channel

`Rga` encodes `Compact` as a `RgaOp<Nothing>` variant inside the existing op sealed hierarchy. The alternative is a separate side-channel (a parallel `sealed interface RgaControl`). The chosen approach — single hierarchy — is simpler and produces one serializer. Fugue and MovableTree should follow the same pattern. If the compacted-positions map is large, consider whether a bloom filter or summary is sufficient for the propagation step (not needed for correctness but may matter for wire size).

---

## Suggested implementation order

1. **#714 — `Fugue`:** wire-format break first (add `seq` to `FugueId`), then `causalDots()` override, then `compact(stableCut)` + `FugueOp.Compact`, then a `FugueGcCoordinator` mirroring `RgaGcCoordinator`.
2. **#725 — `MovableTree`:** wire-format break first (add `seq` to `MoveOp`), then `causalDots()`, then `compact()`, then a coordinator.
3. **#728 — `MovableTree` replay perf:** independent of compaction but should be reviewed alongside #725 so the two designs stay compatible.

Each of #714 and #725 is a separate PR chain (wire break → causalDots → compact primitive → coordinator). They do not depend on each other and can be dispatched in parallel.

---

## Reference: `Rga` compaction call graph

For implementors using `Rga` as a template:

```
Quilter.cutFrontier
    └─ RgaGcCoordinator
           └─ rga.compact(stableCut)
                  ├─ emits Pair<Rga<V>, RgaOp.Compact>?
                  └─ coordinator calls quilter.apply(patch)
                         └─ quilter broadcasts RgaOp.Compact as delta
                                └─ peers: rga.apply(RgaOp.Compact)
                                       └─ purges Insert + Remove, retains Compact
```

`Fugue` and `MovableTree` follow the same shape with their own `Compact` op types and coordinators.
