# kuilt-primitives — replication

Routes for state every peer converges on: the CRDTs and replicating them, a room too big for all-to-all, fair dealing, an unbiasable random, dedup, a total that must not wrap, an archive beside the replica, sealed boxes.
Each `Jump to` names a section of `docs/agent-cookbook/<file>`; fetch it by the ladder in this skill's `SKILL.md`.
Rows pair `;`-separated groups in order.

|You're about to write…|Use instead|Jump to|
|---|---|---|
|a last-write-wins register, a grow-only or add/remove set; trimming a log that only grows; wanting the *edits* not the value|`LWWRegister`/`LWWMap`, `GSet`/`GCounter`/`PNCounter`, `ORSet`/`ORMap` (values: `LWWRegister`, `LWWMap`, `GSet`), `BoundedCounter`, `Causal`, `CausalMap`, `EphemeralMap` (`Patch`); `Rga.dropWindow` + `VersionVector.contiguous`; `OpLogCrdt` (`operations`/`classify`/`dotOf`)|`replication.md#replicated-data`|
|a shared JSON document, rows named by an index, a map of documents|`JsonCrdt.edit(replica) { … }` in `Quilter.mutate`; `ElementId`; catch `ElementGoneException`|`replication.md#a-shared-document-people-edit`|
|replicating a CRDT by hand; "claim it only if it's free"; a hop so two guests can see each other; averaging model updates privately; comparing two peers' state as one number; a write lost to close; a peer on a newer version; a replica id; a wrapper's own `TimeSource.Monotonic` clock|`Quilter`; `Quilter.mutateOrSkip { … }`; `Room.channel(id)`; `FedAvg` + `TrainingUpdate`; `canonicalDigest`; `Quilter.drainAndClose`; `Quilter.peersAhead`; `freshReplicaId(selfId)`; forward `MonotonicMillis.System`|`replication.md#replicated-data`|
|a new field or enum word in a shared value, a new kind of move, while others run your older app|a new key, or a second `Quilter` beside the old value|`replication.md#a-new-version-of-your-app-in-a-shared-room`|
|`maxOf(now(), last + 1)`, or a bare `now()`, to stamp a last-write-wins write|`LWWTimestampSource`, one per replica; `advancePast(map)` after a restart|`replication.md#replicated-data`|
|a session too big for all-to-all|`GossipSeam(topology = RandomKRegular(random))`, only if all are linked to each other, + `deltaTargets = { gossip.activePeers.value }` (`recommendedActiveViewSize`, `hostedOverlay`)|`replication.md#scaling-to-many-peers`|
|a hostless lobby where not every device links to every other; a phone in range that catches up slowly|`Quilter` over `GossipSeam` at its default topology (every link), `antiEntropyInterval` a few seconds|`replication.md#a-lobby-on-a-partial-mesh`|
|relaying signed entries where only each author's newest counts, through devices you don't trust|`GossipSeam(relay = RelayPolicy.NewestPerAuthor(read, verify))`|`replication.md#relaying-signed-entries-where-only-the-newest-counts`|
|dealing cards nobody can peek at|`DealSession` + `SraScheme()`|`replication.md#dealing-cards-nobody-can-peek-at`|
|a shared random nobody could steer — a seed, a die roll|`FairRandom.roll()`|`replication.md#nobody-chose-that-number`|
|a `seenIds` set|`GSet`/kuilt dedup|`replication.md#dedup`|
|decoding a peer's CBOR; an out-of-memory from a small frame|`BoundedCbor(Cbor { … })`|`replication.md#a-peers-cbor`|
|a `Long` total that must not wrap; cross-multiplied fractions, `a * b / c`|`plusOrNull`/`timesOrNull`; `compareProducts`, `mulDiv`, `WideSum`, `Int128`|`replication.md#counting-past-what-a-long-holds`|
|a longer-lived copy of a replicated log; replaying it, a resume cursor|`BoltDecorator` + `AppliedOpSink` (`WarpLogRecordExporter(appliedOps = …)`); `Bolt.replay` + `ReplayScope` → `CleanTail`/`Truncated`; `Bolt.durability()`|`replication.md#archiving-what-the-live-replica-forgets`|
|encrypting to a public key, bytes only one recipient can open|`SealedBox.seal`/`open` + `SealPublicKey`/`SealPrivateKey`|`replication.md#sealed-boxes`|
