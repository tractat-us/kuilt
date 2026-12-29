# Quilter

`Quilter<S>` keeps a CRDT replica live over a `Seam`. It collects the `Seam`'s `incoming` flow, merges inbound deltas, and broadcasts outbound deltas as you apply mutations. `state` is a `StateFlow<S>` — always the current converged value.

## Basic setup

{ src="../../kuilt-quilter/src/commonSamples/kotlin/us/tractat/kuilt/quilter/QuilterSamples.kt" include-symbol="sampleQuilterSetup" }

## The id a replica writes under

A CRDT names each write by who made it and by a count. The count starts from what the replica holds, so two
replicas that start empty under one id give their first writes the same names. Merging them then keeps one write
of the two, or neither, and nothing reports it.

So `Quilter` writes under a new id each time you make one, `freshReplicaId(seam.selfId)`. Don't pass
`ReplicaId(seam.selfId.value)`: a peer often has the same id each time its app starts, and one that acts as a
persona always does. Read the id from `replicator.replica` when a write asks for one.

Pass an id of your own only if the app stores the state and restores it before it writes. That is worth doing
where a peer starts often and the data lives for years, because every id that has written stays in the data. For a
set, a counter or an `Rga` that is about 64 bytes for each start that wrote. An `ORMap` keeps one whole value for each
key and each start that wrote it, so for a map store the state and pass one id.

## Two-peer GCounter convergence

{ src="../../kuilt-quilter/src/commonTest/kotlin/us/tractat/kuilt/quilter/QuilterTest.kt" include-symbol="twoPeerGCounterConverges" }

## Late-joiner full-state sync

When a peer joins after others have accumulated state, `Quilter` sends a `FullState` message rather than replaying the delta history. The late joiner converges in one round-trip:

{ src="../../kuilt-quilter/src/commonTest/kotlin/us/tractat/kuilt/quilter/QuilterTest.kt" include-symbol="lateJoinerReceivesFullState" }

## When a write is too large

Each write goes out as one message, and a connection limits how large a message may be. A write over that limit throws `WriteTooLarge`, with the size and the limit in it. Nothing has changed then: your copy is as it was, and the next write goes out as usual. Make the change in smaller writes, or keep a photo or a file somewhere else and share only its name.

The limit can fall when somebody joins over a connection that carries less. A write from just before can then miss a peer, and that peer gets none of your later writes either. The same happens to a newcomer when the whole shared state has grown over the limit. `Quilter` logs a warning for both. So keep the state well under the limit of the smallest connection you expect.

While nobody is connected, `Quilter` keeps the last limit it knew. A write that is too large for it is refused offline too. Before the first peer has joined there is no limit yet.

The last limit also stays when the peers that are left have none to tell, as over a WebSocket. Suppose the guest with the smallest limit leaves. Writes over that limit are still refused, until a connection tells a new one or you make a new `Quilter`.

## Multiplexing multiple replicators over one Seam

`Seam.incoming` is single-collection per the kuilt contract. If two replicators tried to collect the same `Seam` independently, one would starve. `MuxSeam` (`kuilt-core`) solves this: it wraps the underlying seam, owns the single collection via `shareIn`, and prefixes frames with a 1-byte channel tag:

{ src="../../kuilt-core/src/commonSamples/kotlin/us/tractat/kuilt/core/LoomSamples.kt" include-symbol="sampleMuxSeamChannels" }

Each consumer gets a typed `Seam` view that strips the tag on reads and prepends it on writes. This is how `BoundedCounterTransferCoordinator` and `Quilter` share one transport (see [BoundedCounter](crdt-bounded-counter.md)). It is also how `kuilt-session`'s `Room.channel(id)` provides scoped sub-channels.

## Session metadata convergence

`Quilter` + `LWWMap` is the standard pattern for live-converging session metadata (display names, preferences):

{ src="../../kuilt-quilter/src/commonSamples/kotlin/us/tractat/kuilt/quilter/QuilterSamples.kt" include-symbol="sampleQuilterSessionMetadata" }

## Scaling to many peers

By default Quilter garbage-collects against every peer in the room, which is fine for
a handful of peers. For dozens-to-hundreds, replicate over a
[`GossipSeam`](partial-mesh.md) built with `topology = RandomKRegular(random)`, and point
`deltaTargets` at its active-neighbour view:

```kotlin
val quilter = Quilter(
    seam = gossip,                              // a GossipSeam sampling its neighbours
    initial = GCounter.ZERO,
    valueSerializer = GCounter.serializer(),
    scope = scope,
    deltaTargets = { gossip.activePeers.value },
)
```

This keeps the pending-delta buffer and acknowledgement tracking flat as the group
grows, while Quilter's anti-entropy reconcile still converges every peer. See
[Scaling to many peers](partial-mesh.md) for the full picture.

## `AutoCloseable` lifecycle

`Quilter` implements `AutoCloseable`. Call `close()` to cancel the background collection and release resources. In a `use {}` block or a scope that is cancelled, the replicator shuts down cleanly.

`close()` drops any write that has not left yet. `apply` and `mutate` return before their frame goes out, so a goodbye written just before `close()` never reaches anyone, and the peer looks present until something times it out. When the last write matters, leave with `drainAndClose()` instead:

<!-- verbatim from kuilt-quilter/src/commonSamples/kotlin/us/tractat/kuilt/quilter/QuilterSamples.kt#sampleQuilterDrainAndClose -->
```kotlin
    // Publish the goodbye, then wait for it to reach the seam before closing.
    alice.mutate { it.set(alice.replica, 1L, "alice", "left") }
    kotlinx.coroutines.withTimeout(5.seconds) { alice.drainAndClose() }
```

It waits until every write has been handed to the connection, then closes. Keep the timeout: a slow connection can hold a send for a long time, and the replicator closes even if the timeout fires. "Handed to the connection" is the whole promise. It does not mean the peer received the frame.

## Wire protocol

`Quilter` writes its messages as CBOR. The state in a message is written by your `binaryFormat`. The default is `Cbor { alwaysUseByteString = true }`, so a `ByteArray` in the state takes its own size and a few bytes. Give a `Cbor` of your own the same setting: without it, such an array takes up to twice the space. All peers need the same settings.

A message is a `QuiltMessage`:

- `Delta(seq, patch)` — an incremental update.
- `FullState(state)` — the complete current state, sent to new peers, as a retry on gap
  detection, and in reply to a `FullStateRequest`.
- `StateReply(state)` — the complete state again, sent back when a peer's `FullState`
  arrives older than ours. If it in turn arrives older than its receiver's state, the
  receiver answers with a digest, not a third copy, so two busy peers on a slow link stop
  trading whole states.
- `Ack(seq)` — acknowledgement, used to clear the pending-delta buffer. Also what a peer
  sends back when a `VectorDigest` matches its own state.
- `Resend(fromSeq, toSeq)` — request to re-send the deltas in that range when a gap is
  detected. The answer is the deltas, or one `FullState` when some of them are gone or when
  together they weigh more than the state: a peer that far behind catches up faster from a
  snapshot than from the backlog.
- `VectorDigest(root, seen)` — the background reconcile tick: a 64-bit hash of the state,
  and how far the sender has got with everybody's deltas. A round between peers that already
  agree costs two small frames, this one out and an `Ack` back.
- `FullStateRequest` — the reply a peer sends when its own hash differs and the digest shows
  something it is missing that no `Resend` can bring. It asks for the whole state.
- `Delivered(vector)` — a peer's own summary of what it has applied from everyone, gossiped
  so the group can agree on which history is safely behind everybody and can be discarded.

## When members run different versions

Phones don't all update on the same day. Two versions of kuilt can share one state, as long as
the newer one writes nothing the older one cannot follow. When it does, `peersAhead` names the
peer that is ahead, and nothing of that peer's newer state is applied. Your app can then ask its user to update:

<!-- verbatim from kuilt-quilter/src/commonSamples/kotlin/us/tractat/kuilt/quilter/QuilterSamples.kt#sampleQuilterPeersAhead -->
```kotlin
        tally.peersAhead.collect { ahead ->
            if (ahead.isNotEmpty()) notices += "Update this app to see what ${ahead.size} player(s) add"
        }
```

Local writes go on, and the other peers still read them.

**The values you store are your side of this.** kuilt cannot tell whether an older version of your
app can read a value that a newer one writes. If it cannot, it drops everything that peer writes from
then on, and logs one warning. So keep to values every installed version can read, and put a new kind
of value in a second `Quilter`. [When people in a room run different versions of your app](https://github.com/tractat-us/kuilt/blob/main/docs/usage.md#when-people-in-a-room-run-different-versions-of-your-app)
says what else to watch for, and what each way costs.

