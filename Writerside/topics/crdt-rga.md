# RGA

An ordered list for collaborative text and sequences. Every element gets a stable unique id, so concurrent insertions from different devices always resolve to the same final order — no index collisions, no lost edits.

**Converges to:** the same ordered sequence on every replica, regardless of the order concurrent insertions and removals arrived.

## The key idea

Every element gets a globally unique id = `(lamportTimestamp, replicaId)`. Insertions say "place this element *after* element with id X" rather than "place it at index 3" — because index 3 means something different on every replica. When two replicas independently insert after the same predecessor, they get a deterministic order: **larger id wins the slot immediately after the predecessor**.

## Tombstone-based removal

`remove(id)` adds a tombstone to the op-log; it does not delete the element's op. A later `insert(newId, after = removedId)` still needs to know where the removed element stood.

`toList()` renders only non-tombstoned elements in sequence order.

## History windowing

For long-running sequences (e.g. a chat log), the `RgaGcCoordinator` + `WindowPolicy.byCount(n)` combination drops the leading visible prefix beyond `n` elements via a `Compact` operation. Their values go, and each leaves its place behind, in a few bytes:

```kotlin
// see RgaWindowByCountIntegrationTest.byCountDropsLeadingPrefixAndWindowRenders
val coordinator = RgaGcCoordinator(
    state = quilter.state,
    cutFrontier = quilter.cutFrontier,
    applyCompaction = { patch -> quilter.apply(patch) },
    windowPolicy = WindowPolicy.byCount(100),
    scope = scope,
)
// WindowPolicy trims the leading visible prefix beyond 100 elements;
// a late joiner receives the windowed FullState and never materialises the dropped prefix.
```

A late joiner receives the windowed state via `FullState` and never materialises the dropped prefix. The places in it still grow, by a few bytes for each element there ever was. Only what a replica drops
of its own with `Rga.dropWindow` leaves nothing, since one number for each author covers all of it. The elements after it can then change places.

## Causal stability and GC

Tombstones accumulate over time. `RgaGcCoordinator` implements a distributed garbage-collection protocol: once a removed element is *causally stable* (every peer that is here has had it), the coordinator emits a `Compact` patch that takes the element's value and its tombstone out of the op-log.

The element's place stays for good, in 2 to 15 bytes, so the elements that are left never move. The log is therefore much smaller than without it, but it has no upper limit: it
grows a little with every element there ever was.

See `docs/architecture/list-compaction.md` in the repository for what stays and why, and `docs/adr-003-rga-tombstone-gc-history-windowing.md` for the protocol.

## The values you put in

An element must equal its own decoded copy, so its `equals` has to compare content. Data classes, strings and
numbers do. A `ByteArray` does not: wrap it in a class that compares its bytes.

This matters because two copies of one element can meet with different values, sent by a faulty peer. No rule says which
is right, and each replica has to answer alike, so none of them shows the element. A value that does not
equal its own copy looks the same as that, and disappears.

## Code example

<!-- verbatim from kuilt-crdt/src/commonSamples/kotlin/us/tractat/kuilt/crdt/CrdtSamples.kt#sampleRga -->
```kotlin
val a = ReplicaId("A")
val b = ReplicaId("B")

val (rgaA, opA) = Rga.empty<String>().insertAt(a, 0, "Hello")
val (rgaB, opB) = Rga.empty<String>().insertAt(b, 0, "World")

// Both replicas absorb both ops.
val mergedByA = rgaA.apply(opB)
val mergedByB = rgaB.apply(opA)

// Convergence: both produce the same list regardless of delivery order.
check(mergedByA.toList() == mergedByB.toList())
```

## When to use

Use `Rga` (RGA) for ordered sequences where concurrent insertions and deletions are possible — chat messages, command history, collaborative text. For unordered collections, prefer [ORSet](crdt-orset.md) or [GSet](crdt-gset.md). For collaborative text where concurrent runs must not interleave, see [Fugue](crdt-fugue.md).
