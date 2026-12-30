# Fabric kit

Most users should start with packaged fabrics and never touch this page. Reach
for the **fabric kit** when you already have raw peer links and want to expose
them as a standard kuilt `Seam` without reinventing session semantics.

It is the layer *below* packaged `Loom`s ([WebSocket, mDNS, Near
fabrics](fabrics.md)): a small set of `kuilt-core` primitives that assemble a
`Seam` from point-to-point links.

Three pieces, two of them topology builders:

- **`Connection`** — the SPI one duplex link implements.
- **`greeted()`** — one `Connection` → a 2-peer `Seam`.
- **`peerMesh()`** — N `Connection`s → one fully-connected N-peer `Seam`.

See [Composing a Seam](composing-a-seam.md) for how these sit alongside
`CompositeLoom` (multipath) and `MuxSeam` (channel splitting) on the
`Connection`↔`Seam` axis.

## `Connection` — the point-to-point SPI

A `Connection` is a duplex, message-framed link between **exactly two** peers. It is
the minimal contract a message transport (WebSocket, a gRPC bidi stream,
Nearby) implements to become a kuilt fabric — it is **not** a `Seam`
itself:

```kotlin
```
{ src="../../kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/fabric/Connection.kt" include-symbol="Connection" }

Each frame is a whole message; the link preserves frame boundaries and FIFO
order. Stream transports (TCP) don't implement `Connection` directly — they expose a
kotlinx-io `Source`/`Sink` and use `framed()` to obtain one. Writing a `Connection`
for your own transport is the subject of the implementer tutorial
(`docs/extending-fabrics.md` in the repository); this page is about *consuming*
the kit once you have `Connection`s in hand.

### Stream transports: `:kuilt-stream` and `:kuilt-tcp`

**`:kuilt-stream`** provides `framed(source, sink)`, which adapts a kotlinx-io
`Source`/`Sink` byte-stream into a `Connection` using a 4-byte big-endian length
prefix per frame. Oversize prefixes throw `FrameTooLargeException` before any
allocation. A clean EOF at a frame boundary completes `incoming` normally. A
stream cut anywhere else, even inside a length prefix, throws `EOFException`.

**`:kuilt-tcp`** (`tcpLoomHost` / `tcpLoomJoin`, JVM/Android only) is the worked
example: it wires a Ktor socket's channels through `framed()` into a `Connection`,
then hands that to `greeted` for in-band identity negotiation, yielding a
2-peer `Seam`. The pattern — obtain a socket, call `framed()`, call `greeted` —
is everything a stream transport needs to become a kuilt fabric.

## `greeted()` — a 2-peer link

`greeted()` makes a 2-peer `Seam` of one link. The two ends first say who they are, so you name only yourself:

```kotlin
val seam: Seam = greeted(connection, selfId = me, dispatcher, roles = setOf(TransportRole.Data))
```

It returns once both ends are in, or it throws and has cut the link. If you know who has to answer, pass that id as `remoteId`,
and anybody else is refused.

What you get beyond the link itself:

- a slow reader is waited for, and one that has stopped reading is let go
- a message larger than the transport's own limit goes in pieces
- the seam ends when the link does: `CloseReason.RemoteRequested` when the other end closed it, and `CloseReason.Error` when it broke

The `dispatcher` is **required** — it is the scope for the seam's read/write
loops, never a substitute for mutual exclusion. Production passes a real
dispatcher; tests pass one derived from the test scheduler.

### `identified()`, without a greeting

`identified(connection, selfId, remoteId, dispatcher)` says nothing on the link. Use it when both ends already know each other and the other
one cannot greet. The two ends agree on nothing then, so none of what `greeted()` adds is there: a message larger than the
transport's limit cannot be sent, and a reader that has stopped is not noticed. The seam is `Woven` at once:

```kotlin
```
{ src="../../kuilt-core/src/commonTest/kotlin/us/tractat/kuilt/core/fabric/LinkSeamTest.kt" include-symbol="wovenAtConstructionAndDeliversFromRemote" }

(`connectionPair()` is a test helper that returns the two ends of an in-memory `Connection`;
production supplies a real link.)

## `peerMesh()` — an N-peer mesh

Given one `Connection` to each prospective peer, `peerMesh()` weaves them into a single
fully-connected N-peer `Seam`. Unlike `identified()` it does **not** need you to
name the remotes: it greets the far end of each link to learn the remote `PeerId`. Two
peers that dial each other at the same moment end up on the same single link with no
coordination.

```kotlin
val mesh: Mesh = peerMesh(me, connections = listOf(connectionToB, connectionToC), dispatcher)
```

Say your phone's link dies and you dial again. The other end may still
hold the old link. Your new one says that you have no other, so both ends take it. You keep nothing from one dial to the next.

`peerMesh()` suspends until every greeting completes, then returns a `Mesh` (a
`Seam` plus `addLink`). Each peer's roster includes itself and every reachable
remote:

```kotlin
```
{ src="../../kuilt-conformance/src/commonMain/kotlin/us/tractat/kuilt/conformance/MeshConformanceSuite.kt" include-symbol="eachPeerSeesMeshSize" }

A `broadcast` from any peer reaches every other peer, stamped with the
broadcaster as `sender`:

```kotlin
```
{ src="../../kuilt-conformance/src/commonMain/kotlin/us/tractat/kuilt/conformance/MeshConformanceSuite.kt" include-symbol="broadcastReachesAllPeers" }

(`newMeshOfSize(n)` is the conformance harness that builds an `n`-peer in-memory
mesh and returns one `Seam` per peer. Any mesh binding proves itself by
subclassing `MeshConformanceSuite`.)

A peer that errors or disconnects is dropped from `peers` and the mesh goes on with the others.
When the last one has gone, a `peerMesh` is over. A host that waits for whoever comes next uses `hubMesh`, which
ends only when you close it. A peer that dials in *after*
construction is admitted live with `Mesh.addLink(connection)`, which runs the same
greeting and dedup before adding it to the roster. It answers what became of the link:
in use, a duplicate, or turned away and for how long.

If you doubt the link to a peer that `peers` still lists, because your app has come back
to the front, say, dial it again with `addLink(connection, redialOf = peer)`. Then the new
link wins at both ends, and the peer never leaves `peers`.

## Beyond two topologies

- To bond several **finished** `Seam`s for one peer-set into a single multipath
  `Seam`, see [Multipath](multipath.md) — that's the `Seam → Seam` direction, the
  mirror of the mesh builder.
- To prove your own `Connection`/`Loom` against the contract, subclass
  `SeamConformanceSuite` (or `MeshConformanceSuite` for a mesh binding) — see
  [Connections](fabrics.md#writing-your-own-fabric).
