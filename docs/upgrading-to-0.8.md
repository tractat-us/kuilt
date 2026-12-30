# Upgrading from 0.7 to 0.8

Read this before you move an app from kuilt 0.7 to 0.8. It lists everything that breaks against v0.7.9, for every published module.

**In short:**

1. **Everybody in a room updates together, this once.** An app on 0.7 and one on 0.8 cannot share a room. From 0.8 on, an old version and a newer one can.
   [What to watch for then](usage.md#when-people-in-a-room-run-different-versions-of-your-app) is on a page of its own.
2. **Compile everything anew,** your own libraries on top of kuilt as well. Code built against 0.7 can fail while it runs, even where its source needs no change.
3. **Look at what your app has stored.** Two things cannot be read any more: a JSON document, and a `Fugue` list that was compacted. For those, you need the old build once more
   to get the content out.
4. **Give `flush` a time limit, and expect some new exceptions.** They are under [What your app sees differently](#what-your-app-sees-differently).

kuilt is still built with Kotlin 2.4.

## On the wire

| What | An app on 0.7 |
|---|---|
| a room | is refused with `RejectCode.ProtocolMismatch`. The protocol goes from 17 to 38, and 38 is the oldest that 0.8 speaks. |
| a mesh, a hub, WebRTC, or a WebSocket between two peers | is refused as the link opens |
| `:kuilt-nw`, between Apple devices | the same |
| Nearby | is not found, and does not find the new one |
| TCP between two peers | still links |
| shared data (`Quilter`), Raft, and the messages of a game | neither reads the other's |
| the servers of a cluster | nothing checks a version between them, so **update them together** |

A WebSocket between two peers now needs kuilt at both ends. A program that sends bytes of its own there is refused.

## In stored data

Going back is not possible for most of these: what 0.8 has written, 0.7 may not read.

| What an app has stored | In 0.8 |
|---|---|
| a Raft log or snapshot, and with it a game | is read, and from then on written in a new format, which 0.7 refuses |
| a `JsonCrdt` | **cannot be read.** Write it out as plain JSON with the old build. [Then one device puts it into a new document](architecture/json-document.md#what-an-app-has-stored). |
| a `Fugue` that was compacted | **cannot be read.** Take the list from a copy that was not compacted, or write its elements out with the old build. |
| a `Fugue` that was never compacted, and any `Rga` | is read |
| an `ORMap` of counters, sets with removal, lists or documents | has no type any more, see [below](#shared-data). Take the values out with the old build. |
| a `HyperLogLog`, or a type of yours with a `ByteArray` | is read if you go on using the format that you wrote it with. `Quilter` now has `Cbor { alwaysUseByteString = true }` as its default, and that and a plain `Cbor` do not read each other's byte arrays. |
| the log of a game whose actions have a `ByteArray` | fails with a `SerializationException` at the first such action. Pass `format = Cbor` to `TurnSequencer` to go on reading it. |
| every other shared type, such as an `ORSet`, a counter or a `MovableTree` | is read |
| the logs and spans of `:kuilt-otel` | are read. What a device writes gets a new author id if its store was lost. That id is one more key in the store, `otel.logs.author`, so copy it too if you copy the store by name. |
| device keys, personas and passes | are read |
| a `StoreKey` whose name is not well-formed text, with half a surrogate pair in it | throws. Only the in-memory store and the browser ever took one. |

## In Kotlin

### Rosters

`Seam.peers`, `GossipSeam.peers`, `ElectionLobby.peers` and `FaultySeam.peers` are flows of `Roster`, where they were flows of `Set<PeerId>`. A
`Roster` is such a set, so code that only reads one nearly always compiles as before.
Code that makes one, a fake `Seam` for example, writes `Roster(self, others)`. The device itself is always in it.

On the JVM, a `Seam` that was built against 0.7 still links. Then it fails with a `ClassCastException` when somebody reads its roster, or, under a `MuxSeam`, shows up as a channel
that is torn at once.

### Shared data

- **`Quilter`** takes the serializer of the state itself, where it took that of `QuiltMessage`. `QuiltMessage` has no type parameter, its data is bytes, and `RootDigest` is gone.
- **`JsonCrdt`** has a new API. You write by path in one `edit` block, with plain content, and say who writes. `set`, `remove`, `withReplica` and `JsonNode` are gone, and
  `empty()` takes no replica. `JsonValue` is a plain type with no serializer and one more case, `Newer`. [The guide](https://tractat-us.github.io/kuilt/guide/crdt-jsoncrdt.html) shows it.
- **`ORMap`** takes only values that are `Restartable`: `LWWRegister`, `LWWMap` and `GSet`. `ORMap<String, JsonCrdt>` no longer compiles. Keep one `JsonCrdt` with a key for each
  document. [Why, and what to do with the others](https://tractat-us.github.io/kuilt/guide/crdt-ormap.html).
- **`Rga.compact` and `Fugue.compact`** take the stable cut and nothing else. `RgaGcCoordinator` and `FugueGcCoordinator` lose `delivered`. Drop those arguments.
- **`FugueOp.Compact`** holds a `FuguePlace` for each element, where it held the id of its parent.

### A game, Raft or a cluster

- **A `RaftStorage` of your own** has to store `needs`, with each `LogEntry` and in `SnapshotMeta`. `RaftStorageConformanceSuite` checks it.
- **A `RaftNode` of your own** needs `needsUpdate` and `groupWaitsForUpdate`.
- **`playerRelayTransport`** loses `voters`.
- **An exhaustive `when`** over `RefusalGate` needs `TimeoutNowSelfTooOld`.

### Rooms and identity

- **A `Room` of your own** needs `hostId`.
- **An exhaustive `when`** over `GrantVerdict` needs `DelegationNotShown`.
- **If you read or write the messages of an admission yourself:**
  - `AdmitMessage.Notice` replaces `Farewell`, `Paused` and `Unpaused`. `Goodbye` is a class and carries a signature.
  - `Welcome.membership`, `Reject.supersededBy` and `Reject.superseded()` are gone.
  - A `Hello` without a version, a key or a nonce takes an opt-in, `@HelloWireForm`, since every host refuses one.
  - `ProtocolVersion.SUPPORTED` replaces `MAX_SUPPORTED` and `isSupported()`.
  - `Challenge.signV3` replaces `signV2`, and `HostWelcomeV3` replaces `HostWelcome`.

### Heddle

- **`ControlOutcome.Indeterminate.halt`** is a `GateClosed.Reason.LogStopped`, where it was an `UnreadableControlEntry`.
- **An exhaustive `when`** over `GateClosed.Reason` needs `NeedsUpdate`: this peer is too old for its log, and an update is what helps.

### A `Seam`, a `Loom` or a fabric of your own

- **A `Seam`** has to say `flush`, `capability` and `arrivedFrom`. A `Loom` has to say `capability()`. None of them has a default any more. Once it has torn, a `Seam` refuses a send with
  `SeamTorn`, which the conformance suite asks for.
- **`TransportCapability`** has five new required fields: `encrypted`, `confirmsFlush`, `watchesPath`, `reach` and `features`.
- **A `Connection`** has to say `traits` and `abort`. `maxFrameBytes` and the member `flush` are gone, since `traits` says both. `flush` is an extension function now, so its callers add an import.
- **`PeerIdentityRegistry`** and `PeerIdentityRejectedException` are gone. The shared mesh does that work.
- **An exhaustive `when`** over `PlyReconcileException.Phase` needs `SEND`.
- **`ActiveSeamSlot`, `DiscoveryKind.Multipeer` and `NwCrossProcessProbe`** are gone. Nothing in kuilt used them. An app declares a `DiscoveryKind` of its own as before.

[How to write a fabric](extending-fabrics.md) has the shape that it takes now.

### A mesh of your own, and Nearby

- **`meshSeam` is gone.** Use `peerMesh` or `hubMesh`. They take a `MeshLimits` in place of `drainBound` and `orderingHoldCapacity`, and `onEvent` in place of `onDisplacement`.
- **`Mesh.addLink`** returns an `AddedLink`, where it returned nothing. It can say that the peer is kept out for now, and it throws if the link does not open.
- **A `Mesh` of your own** needs `links()` and `refused`.
- **A `when` over `MeshDisplacement`** needs an `else`, since more cases can come.
- **Nearby:** `ChunkCodec` and `DecodedChunk` are gone, and so is `maxChunkPayload`, a parameter of `NearbyLoom` and `nearbyLoom`. A `NearbyApi` of your own has to report `payloadLost`, and its
  `sendBytesPayload` has to end when it is cancelled.

### Tests

- **`QuiltedConformanceSuite`** is in `:kuilt-crdt-test`, where it was in `:kuilt-conformance`. Its package stays, so only the dependency changes. The types that it uses, such as `RetirementReAssertion`, went with it.
- **`SeamCapabilities` and `capabilityGaps()`** are gone, also from `MatrixEntry`. The suite reads `capability` instead.
- **`SeamConformanceSuite`** has a new case, `loomSaysEveryFeatureItsSeamHas`, and every subclass inherits it. If it goes red, your seam has a feature that your loom says it
  lacks. Give the loom's `capability()` the features that its seams have.
- **`ConnectionSendConformanceSuite`** asks for `stalledLink()`, a link whose far end reads nothing. Say that a send `Waits` there, or that it `NeverWaits` and why. If it
  waits, `abort()` has to end it with an ordinary exception.
- **`MeshConformanceSuite`** asks for `deadLink()` and `stalledMember()`, `DurableStoreFilenameConformanceSuite` for `plantInterruptedWrite()` and `rawFileNames()`, and
  `PersonaKeyStoreFixture` for six more ways to break a store.
- **`LatticeLawHarness`** takes its operations in a builder, where it took a list.
- **`HoldableConnection`** in `:kuilt-test` loses `maxFrameBytes` and `flush`.

## What your app sees differently

This compiles as before, and does something else.

### Shared data

- **A write that is too large throws `WriteTooLarge`,** and nothing has changed then. `Quilter` used to keep it on this device and tell nobody. The limit is that of the
  connection, and the last one stays while you are offline. A `JsonCrdt` refuses content more than 100 levels deep with an `IllegalArgumentException`.
- **`Quilter` writes under a new replica id at each start.** `quilter.replica` is no longer the peer id. Pass `replica` if you need the old behaviour, and then restore your stored state before the first write.
- **The `binaryFormat` that you pass to `Quilter` has to refuse unknown fields,** as a plain `Cbor` does. With `ignoreUnknownKeys = true`, two devices on different versions of
  your app can hold the same write with different values, and never agree again. Nothing fails when you pass one. kuilt's own message around the state no longer uses your format.
  [What to do when a value needs a new field](usage.md#when-people-in-a-room-run-different-versions-of-your-app).
- **A write from inside a `mutate` block on the same `Quilter` throws** an `IllegalStateException`. Both writes used to get lost.

### Leaving, sending and connecting

- **`Room.leave` can take up to 5 s,** if a member's app has stopped reading.
- **`flush` over nw, Nearby and WebRTC waits for the far end.** An app there that reads slowly can hold it up for minutes. Always name a time limit.
- **Over nw, `sendTo` and then `close` at once can lose the frame.** Call `flush` between them.
- **`sendTo` throws `PeerNotConnected` if the link fails before the frame is out,** also `Room.sendTo`. It used to return as if the frame had gone.
- **`sendTo` can wait before the frame is out, and a frame whose send you cancel then is not sent.** On a mesh or a hub it often went out at once before. So do not
  cancel a coroutine right after it has begun to send.
- **A dial that the far end does not let in throws `LinkNotOpenedException`.** A mesh used to hand back a `Seam` that ended at once.
- **`KtorClientLoom.join` returns once the server's app has woven for it,** and throws after 10 s without that. A WebRTC `weave` returns once the two ends have met, or throws, so nobody sees
  such a `Seam` in the state `Weaving`.
- **`KtorClientLoom` refuses a server that is not the one advertised,** with `HelloUnexpectedPeerException`. Nothing compared the two ids before. So give `KtorServerLoom` a `selfPeerId`,
  and the client the same one as `WebSocketAdvertisement.serverPeerId`. Without `selfPeerId` a server has a random id.
- **A host's `weave` over TCP throws after 10 s** if somebody connects and says nothing.
- **A slow reader is kept, and one that has stopped is let go after 10 s,** on every link but `InMemoryLoom`'s. If it stops again within two minutes, a mesh keeps it out for a while.
- **A hub never gives a peer id that is in use to another principal.** So what your server says a client's principal is has to stay the same when that client reconnects. If it names a session or a token,
  a client whose link died is kept out until the hub notices that, about 30 s over WebSocket.
- **An mDNS host with a `wsPath` that no joiner would dial throws** an `IllegalArgumentException`, for example `/my room`. Nobody ever found such a host.

### A room

- **Over nw, a phone that is out of range is let go after about 10 s.** The others could list it until it came back before. A room may then report `ReconnectReason.TransportClosed` where it
  said `LinkTimeout`, so treat both the same way.
- **A member no longer follows a host that comes back with a new key or a new room id.** Its room ends with `HostLost` once the reconnect window is over, 60 s by default. Join again then.

### A game and Raft

- **`propose` fails at once with `LogNeedsUpdateException`** on a node that is too old for its own log, and `gameHost` throws it too. Nothing in 0.8 causes that yet, but a later release can. Ask the user for an update then.
- **`gameJoin` and `gameSpectate` wait until a leader has answered.** Somebody who comes back with an old log used to get a session at once, also without a seat or a host. Now it is `JoinTimeoutException` or `SpectateTimeoutException`
  if no leader is there, and `RosterFullException` if the seat is taken.
- **`SpectatorsClosedException` comes up to `electionTimeoutMax` later,** 300 ms by default.
- **A slow player can lose the last seat** to a faster one who came later, and gets `RosterFullException`.
- **`GameSession.leave` frees the seat at once.** It used to stay taken until the reconnect window was over.
- **`changeMembership` throws `VoterNotCaughtUpException`** for a node that has not caught up. Add it as a learner first, then make it a voter, with `changeMembershipWithRetry`. It throws `PayloadTooLarge` if the change does not fit the transport.
- **`clusterClient` refuses a config without voters.**

### Gossip

- **`GossipSeam` relays to every link by default.** It used to relay to a random sample, and some devices then got nothing. In a large room where everybody is linked to everybody, this costs more: 361 frames for each
  broadcast among 20 devices, and 95 with a sample. Pass `topology = RandomKRegular(random)` to go on with the sample.
- **A frame that a full buffer refuses closes the `GossipSeam`,** and an nw `Seam` too. That happens only with `Overflow.FAIL`.

### Keys, telemetry and Warp

- **`PersonaStore.open` throws `PersonaKeyStoreUnavailableException`** if the key store cannot be reached at all, on a locked iPhone for example. It used to open with every persona hidden.
  It is a `RuntimeException` and no `IllegalStateException`, so catch it by name.
- **A browser key that is stored but cannot be read throws** an `IllegalStateException`. It used to count as no key.
- **The SDK exporters fail** what is still queued if their scope is cancelled, and `shutdown` says so.
- **`Draft` refuses node ids** that are not 0, 1, 2 and so on, in order. Warp is outside what later releases keep stable.
