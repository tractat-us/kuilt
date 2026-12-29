# Movable Tree

Imagine a shared folder where you and a colleague can both reorganise files at the same time — even when one of you is on a plane with no internet. You move a folder under a new parent; they move the same folder somewhere else. When you reconnect, you end up with the same folder structure. No "merge conflict" dialog. No one's change is silently lost, and the hierarchy is never broken into a cycle.

That's what `MovableTree` is for: a replicated hierarchy where anyone can reparent any node at any time, offline or concurrent, and every device converges to the same valid tree.

**Converges to:** the same acyclic tree on every replica, regardless of the order moves were received.

## Why concurrent moves are hard

A plain "last writer wins" rule fails almost immediately for trees. Take two nodes A and B. Alice moves A under B while Bob — working offline at the same time — moves B under A. If you apply both moves naively, you get a cycle: A is under B, and B is under A. The tree is broken.

The same hazard appears with a single node moved by two people to different parents: whoever's move lands second may contradict the first in ways that leave one replica's tree inconsistent with another's.

The challenge is finding a rule that:
1. Makes both replicas agree on *one* final parent for every node.
2. Never produces a cycle, no matter what concurrent moves happened.
3. Requires no coordination — replicas can apply moves in any order and still converge.

## The mechanism: move-log union and deterministic replay

`MovableTree` records every move as a `MoveOp` stamped with a logical timestamp `(ts, replicaId)`. Merging two replicas takes the **union** of their move-logs, then **replays** every op from that union in a strict total order — smallest timestamp first, `replicaId` lexicographically (ascending) as the tie-break.

At each step of the replay, the algorithm asks: *would applying this op create a cycle?* Specifically, would the node being moved become an ancestor of its proposed new parent in the tree built from ops replayed so far? If yes, the op is skipped. If no, the parent map is updated.

Because every replica replays the same union in the same order and applies the same cycle check, every replica arrives at the same tree. The three semilattice laws hold:

- **Idempotent** — absorbing the same delta twice changes nothing; the same `(ts, replicaId)` op is deduplicated before replay.
- **Commutative** — it doesn't matter whether Alice absorbs Bob's patch or Bob absorbs Alice's first; the union is the union.
- **Associative** — follows from set-union and deterministic replay.

## Concurrent moves: the winning op

When two replicas independently move the same node (or create a cycle together), the higher-timestamped op wins. Ties on timestamp break on `replicaId` — lexicographically ascending, so a larger `replicaId` supersedes a smaller one at the same instant.

The losing op is not discarded — it stays in the log. On merge, it participates in the union but is skipped by the replay (it's the move that would have lost the conflict). The winning op stands alone, and the result is a single parent for that node across all replicas.

## Code example

<!-- verbatim from kuilt-crdt/src/commonSamples/kotlin/us/tractat/kuilt/crdt/CrdtSamples.kt#sampleMovableTree -->

```kotlin
val alice = ReplicaId("alice")
val bob = ReplicaId("bob")

// Shared initial state: root → A, root → B, root → C.
val base = MovableTree.empty<String>()
val (t1, idA) = base.addNode(alice, parent = MovableTree.ROOT_ID, value = "A")
val (t2, idB) = t1.addNode(alice, parent = MovableTree.ROOT_ID, value = "B")
val (t3, idC) = t2.addNode(alice, parent = MovableTree.ROOT_ID, value = "C")

// Alice moves A under B. Bob moves A under C at the same time: both start from t3.
val (aliceState, alicePatch) = t3.move(alice, node = idA, newParent = idB)
val (bobState, bobPatch)     = t3.move(bob, node = idA, newParent = idC)

// Each replica absorbs the other's delta.
val mergedByAlice = aliceState.piece(bobPatch)
val mergedByBob   = bobState.piece(alicePatch)

// Convergence guaranteed: both arrive at the same tree.
check(mergedByAlice == mergedByBob)

// Both moves have the same timestamp, so the larger replica id wins: A ends up under C.
check(mergedByAlice.parentOf(idA) == idC)
```

Neither of the two had seen the other's move, so both moves have the timestamp 4. `bob` sorts after
`alice`, so A ends up under C on both replicas. Both moves remain in the log. Replay puts them in
order and checks each move for cycles.

You don't pass a timestamp. A move gets one that is later than every move its writer has seen, so
it always wins over those. If your app has a clock, pass `ts`: the move is then never earlier than that.
It can be later, and the id of a new node holds the timestamp that it got.

## Cycle prevention in detail

The cycle check runs against the tree as it exists at that point in the replay — the "effective" state built from all ops with a lower timestamp that were not themselves skipped. This means: when two concurrent moves together would form a cycle (Alice moves A under B while Bob moves B under A), the lower-priority move gets to run first (smaller timestamp), and then the higher-priority move is checked against the tree that now includes the first move. One of the two will always be a cycle and be skipped; the other stands. The result is always a valid tree.

Moving a node to itself is also a cycle and is silently skipped.

## Log growth and clean-up

The move-log grows by one entry for every `move` or `addNode` call. `MovableTreeGcCoordinator` prunes it. It runs beside a `Quilter` and drops a move once a later one has overtaken it.

It works through the log in order, and stops at the oldest move that some peer has not received yet. So a phone that is in the room but slow holds up the clean-up of everything after that move. A phone that has left does not.

A clean-up moves no node. An overtaken move can still decide where another node ends, because it decides which moves would have made a cycle. Such a move stays until the one that depends on it is overtaken too.

There is one exception. After a peer has left for good, the others do not wait for it. If a move of its arrives late after all, a node can end somewhere else than it would have without the clean-up. The same can happen while the members do not agree on who is in the room. A node still ends at the same place for everybody, and none is lost.

**Run `MovableTreeGcCoordinator` only on a device that is linked to every other member.** It waits for the members that its own device has a link to, and for nobody else.

- In a full mesh, every device can run it.
- In a star every phone is connected to one host, the hub, and to nobody else. There, run it on the hub only.
- In a partial gossip mesh, run it on a device that is linked to all others, if there is one. If there is none, do not run it. The log then only grows.

One device that cleans up without a link to all is enough to move a node, because what it drops goes to everybody. This is only about `MovableTree`. The coordinators of `Rga` and `Fugue` can run on every device.

**Let each start have a new replica id,** which is what `Quilter` does by default. A peer that comes back under its old id with an older state still counts as having all that it had before. A node can then end somewhere else, or the clean-up waits until that peer has been away long enough to be forgotten.

## When to use

Use `MovableTree` for hierarchical data where any peer can reparent any node: file systems, task hierarchies, scene graphs, card piles. For flat collections, see [ORSet](crdt-orset.md) or [GSet](crdt-gset.md). For ordered sequences within a tree level, combine with [RGA](crdt-rga.md).
