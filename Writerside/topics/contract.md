# How connections work

kuilt gives your app one way to send and receive. Learn it once; swap how
devices connect without rewriting the code that uses the link.

At a high level, it is three things:

- **open or join a session** (`Loom`),
- **send and receive frames** (`Seam` + `Swatch`),
- **react when peers join or leave** (`peers`).

Different transports fail in different ways. The contract keeps those differences out of your app code.

| Type | Role |
|------|------|
| `Loom` | Factory — `weave(Rendezvous): Seam`; convenience wrappers `host(Pattern)` and `join(Tag)` |
| `Seam` | One peer's symmetric view of a live session |
| `Swatch` | Immutable binary frame — `payloadSize: Int`, `sender: PeerId?`, `sequence: Long`; read bytes zero-copy via `byteAt` / `decodeToString` / `decode`; copy explicitly with `toByteArray()` |
| `Rendezvous` | Sum type: `New(pattern)` to host, `Existing(tag)` to join |
| `Pattern` | Config for opening a session: display name, max peers |
| `Tag` | Discovery handle for joining a session (`WebSocketAdvertisement`, `MDNSAdvertisement`, …) |
| `PeerId` | Stable identifier for a peer within a session |
| `FabricAvailability` | `Available`, `Unavailable(reason)`, or `Unknown(reason)` (no ground truth yet) |
| `TransportCapability` | A fabric's self-report: its `roles`, its `FabricAvailability`, what it promises, its `Reach`, and its link features |
| `Claim` | `Yes`, or `No(why)` |
| `Reach` | `DIRECT`, `ROUTED` or `FLOODED`: how frames get to the peers |
| `TransportRole` | What a transport does — e.g. `Data`, `Discovery`, `WifiLan`, `WifiDirect`, `Bluetooth`, `WebRtc`, `ServerRelay` |

## Loom

`Loom` is where sessions come from: host a new one or join an existing one.
Formally, it is this method:

```kotlin
suspend fun weave(rendezvous: Rendezvous): Seam
```

Two convenience wrappers delegate to it:

```kotlin
suspend fun host(pattern: Pattern): Seam = weave(Rendezvous.New(pattern))
suspend fun join(tag: Tag): Seam = weave(Rendezvous.Existing(tag))
```

Before you connect, a fabric can tell you *what it is*, *whether it can run right
now* and *what it promises*. All of it comes from one method, `capability()`:

```kotlin
fun capability(): TransportCapability
```

- **Roles** describe what the transport does — carrying data, discovering peers,
  Wi-Fi on a shared network vs. peer-to-peer Wi-Fi, Bluetooth, WebRTC, or
  relaying through a server. A single fabric can hold several roles at once.
- **Availability** says whether you can attempt it now. It is three-valued:
    - `Available` — good to go.
    - `Unavailable(reason)` — a capability that exists in principle but is
      missing *right now* (for example, Play Services absent on an AOSP build).
    - `Unknown(reason)` — nobody has established the answer up front, so the
      only way to find out is to try. The `reason` tells you what was
      never checked (a permission that was not asked for, a radio nobody read).
      A fabric only claims `Available` once it can back the claim up.

  A fabric that is genuinely *absent* on a platform — no class to construct at
  all — simply is not on the classpath. That is different from a fabric that
  ships a placeholder you *can* construct: `kuilt-nw` does exactly that on a
  desktop JVM that cannot load its macOS library, so you really do hold one
  there, and it answers `Unavailable` rather than pretending.
- **What it promises** is three claims, and each no says why. `encrypted`: nobody
  on the way can read or change what is sent. `confirmsFlush`: a `flush` can tell
  you that a close will lose nothing. `watchesPath`: availability follows the
  device's network. Before you connect these are a floor, and a live `Seam`'s own
  `capability` may say more.
- **Reach** says how frames get to the peers. `DIRECT` is over a link to each.
  `ROUTED` means some go through another peer. `FLOODED` means peers pass a
  broadcast on, so it gets further than a `sendTo`.
- **Features** are what kuilt's shared link layer can add to a fabric, such as keeping
  a slow reader and letting a stopped one go. For each, a fabric says `Native`,
  `Shared`, or `None` with a reason. No fabric has one yet.

`availability()` is a convenience shortcut for the availability half of
`capability()`; fabric authors override `capability()`, never `availability()`.

A host composing fabrics should skip the ones that have ruled themselves out,
rather than keep only the ones that have proved themselves — a fabric saying
"I don't know" is usually still worth trying, and is often the honest answer:

```kotlin
val activeLoom = looms.first { it.availability() !is FabricAvailability.Unavailable }
```

At runtime the same report is available live per session as `Seam.capability`,
so a host can react as a transport's real-world reachability changes.

A `Loom` can also *combine* other `Loom`s rather than pick one: `CompositeLoom`
runs several transports as one bonded session for the same peer. See
[Multipath](multipath.md).

## Seam

`Seam` is the API your app actually uses at runtime. It is one peer's symmetric
view of a multi-peer session. There is no client `Seam` and no server `Seam` —
every peer holds the same interface.

```kotlin
interface Seam {
    val selfId: PeerId
    val peers: StateFlow<Roster>            // this peer and the others
    val incoming: Flow<Swatch>              // single-collection
    suspend fun broadcast(payload: ByteArray)
    suspend fun sendTo(peer: PeerId, payload: ByteArray)
    suspend fun flush(timeout: Duration): FlushOutcome  // whether what was sent has left this device
    fun arrivedFrom(peer: PeerId): Long?    // bytes from a peer, unfinished frames included: a sign of life
    suspend fun close(reason: CloseReason = CloseReason.Normal)
}
```

## The rules

These are the load-bearing invariants. Violating them breaks consumers in ways the type system won't catch:

### `incoming` is single-collection

One `Flow<Swatch>` carries all peers' frames, in send order, delivered to **one** collector. Collect it once per `Seam`. A second concurrent collector races and is unsupported.

If several parts of your application need the frames, wrap with `shareIn`:

```kotlin
val shared = seam.incoming.shareIn(scope, SharingStarted.Eagerly)
// now multiple collectors on `shared` are safe
```

### `Swatch` is binary-only

No text-frame variant. The wire layer never interprets the bytes — that is the consumer's job.

### `sender` and `sequence` are stamped on receipt

Sending peers leave `sender` null and `sequence` zero. The receiving `Seam` stamps them:

```kotlin
```
{ src="../../kuilt-core/src/commonSamples/kotlin/us/tractat/kuilt/core/LoomSamples.kt" include-symbol="sampleSwatchSenderField" }

### No client/server split

A 2-peer WebSocket connection is the degenerate `peers.size == 2` case of the symmetric model. This is why the WebSocket fabric and an N-peer Network.framework mesh share one contract.

### `close()` is idempotent

Calling `close()` twice must not throw:

```kotlin
```
{ src="../../kuilt-core/src/commonSamples/kotlin/us/tractat/kuilt/core/LoomSamples.kt" include-symbol="sampleCloseIsIdempotent" }

When a peer closes, it is removed from every other peer's `peers` set atomically and sending to it becomes an error.

## `peers` tracks membership

`peers: StateFlow<Roster>` says who the seam can reach. A `Roster` is a `Set<PeerId>` that always has this peer in it, and
`peers.value.others` is everybody else. When peers join and leave, the flow emits the updated set on every `Seam` in the session:

```kotlin
```
{ src="../../kuilt-core/src/commonSamples/kotlin/us/tractat/kuilt/core/LoomSamples.kt" include-symbol="sampleCloseRemovesPeer" }

## Sequence numbers

The receiving `Seam` assigns a monotonically increasing sequence number per receiver. Sequence numbers are receiver-local — A and B have independent counters:

```kotlin
```
{ src="../../kuilt-core/src/commonSamples/kotlin/us/tractat/kuilt/core/LoomSamples.kt" include-symbol="sampleSequenceMonotonicallyIncreasing" }
