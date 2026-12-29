# Module kuilt-quilter

Live CRDT replication over a `Seam`. Depends on `:kuilt-core` (transport contract)
and `:kuilt-crdt` (value types); `:kuilt-crdt` itself has no transport dependency.

## Core types

- **`Quilter<S>`** — runs any `Quilted<S>` CRDT live over a `Seam`. Collects
  `Seam.incoming`, merges inbound deltas, broadcasts outbound deltas on `apply()`.
  `state: StateFlow<S>` is always the current converged value. See `QuilterConfig`
  for eviction, anti-entropy, and retry tuning. It writes under a new `ReplicaId` by
  default (`freshReplicaId`), so a peer that restarts empty names no write twice.

- **`QuiltMessage`** — sealed wire message hierarchy: `Delta`, `Ack`, `FullState`,
  `StateReply`, `Resend`, `Delivered`, `VectorDigest`, `FullStateRequest`.
  `VectorDigest` and `FullStateRequest` are the anti-entropy tick: it ships a
  `VectorDigest`, a 64-bit hash of the state plus what the sender has seen of every
  replica's deltas, and the peer asks for something only when its own hash differs and
  the digest shows something it lacks. So a converged round costs one small frame instead
  of the whole CRDT (#1955, #3622). `FullState` is the always-correct fallback that every
  convergence guarantee traces to. `StateReply` is the same whole state, pushed back when a
  peer's `FullState` lands behind; one that lands behind in turn draws digests rather than
  another whole state (#3629). A `Resend` is answered with the deltas it names, or with one
  `FullState` when some are gone or they weigh more than the state (#4452).

- **`RgaGcCoordinator`** — causal-stability GC coordinator for `Rga`. Consumes
  `Quilter.cutFrontier` + `deliveredLocal` and emits `Compact` patches that evict
  stable tombstones from the op-log.

- **`BoundedCounterTransferCoordinator`** — distributed quota-transfer protocol for
  `BoundedCounter` (Rung 9). Runs alongside a `Quilter<BoundedCounter>` over a
  `MuxSeam`.

## Convenience factory

The top-level `Quilter(seam, initial, valueSerializer, scope, …)` function derives
the message serializer automatically:

```kotlin
val tally = Quilter(seam, PNCounter.ZERO, PNCounter.serializer(), scope)
tally.mutate { it.increment(tally.replica, 3L) }
```

The full constructor `Quilter(replica, seam, initial, stateSerializer, scope, …)` takes
the same serializer and lets you name the replica first. Both take a `binaryFormat`, for a
state whose serializer needs a `SerializersModule` of its own. The default is
`Cbor { alwaysUseByteString = true }`. Keep that setting in a `Cbor` of your own, or a
`ByteArray` in the state takes up to twice the space. All peers need the same settings. An `Rga` takes
`Rga.wireSerializer(serializer<T>())`.

## Members that run different versions

A message is read in two layers. The message itself is kuilt's own CBOR, and a field that this
build does not know is skipped, as is a kind of message it does not know. The state inside it is a
byte string, written and read by your `binaryFormat`, which refuses an unknown field unless you
say otherwise.

- **A peer on a newer kuilt that this build cannot follow** is named in `Quilter.peersAhead`. Its
  states say, in a number called `needs`, that a reader has to know something this build does not.
  They are neither applied nor acked. Ask your user to update. Until then this member goes on with
  the changes that it can read, but it can miss everything that such a peer writes from some point
  on: after five minutes apart in which that peer wrote, or after a restart of this app.
- **A state that your own serializer refuses** is dropped and not acked, and logged as a warning
  once for each peer. This is about your app's versions, so it adds nobody to `peersAhead`. From
  then on this member misses everything that peer writes, so don't write a value that an older
  version of your app cannot read until every member has updated.
- **A state that can be read but not merged** is treated the same way. Two `BloomFilter`s of
  different sizes are an example. The replica keeps what it has and goes on.

Which changes to these messages a later kuilt may make is in
[`docs/architecture/session.md`](https://github.com/tractat-us/kuilt/blob/main/docs/architecture/session.md).
