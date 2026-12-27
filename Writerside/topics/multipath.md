# Multipath

Your users should not notice when the network path changes. `CompositeLoom`
(`kuilt-core`, package `us.tractat.kuilt.core.composite`) lets one peer use
multiple transports at once and exposes them as one logical `Seam`.

A phone can reach others over a relay WebSocket **and** a direct LAN link at
the same time, while the app above still sees one session.

Because the result is an ordinary `Seam`, everything layered above — `kuilt-raft`,
`kuilt-crdt`, `kuilt-session` — is unchanged. The bonding lives *below* the
contract, so a path failing over is invisible to consensus and replication: no
election, no membership churn, no full-state resync.

`CompositeLoom` bonds **finished** `Seam`s (the `Seam → Seam` direction). Its
mirror image is [`meshSeam()`](fabric-kit.md#meshseam-an-n-peer-mesh), which
*builds* a `Seam` out of raw point-to-point links (`Connection → Seam`) — see
[Composing a Seam](composing-a-seam.md) for how the two relate.

## Bonding two transports

Give `CompositeLoom` a list of `(PlyId, Loom)` and `weave()`/`host()`/`join()`
returns a single `Seam` over the union of plies:

```kotlin
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.composite.CompositeLoom

val loom = CompositeLoom(
    listOf(
        PlyId("ws")  to wsLoom,   // relay WebSocket
        PlyId("lan") to lanLoom,  // direct LAN/TCP
    ),
)
val seam = loom.join(tag)         // one bonded Seam
```

What the composite does underneath:

- mints **one stable `selfId`** that survives plies attaching and detaching, so a
  path change is not an identity change;
- says **hello** to each peer on each ply, and lists the peer once it has answered. A
  friend on two paths is **one entry** in `peers`;
- **sends every frame on every live ply that reaches the peer**, with a number that
  counts what was sent to *that peer*. The far side drops the second copy and puts the
  frames **in order**.

## A slow path does not hold up the others

Each path to each peer has its own queue. `broadcast` returns once one path has
taken the frame for each peer, and the other copies stay queued. So when a radio
stalls, friends who are also on the WebSocket hear you at once, and your call does not
wait for the radio. A friend who is on the radio alone does hold the call, until the
radio takes the frame or drops them.

A queue holds up to 4 MiB for one peer on one path. When one is full, the next call
waits for room. To be sure that everything has left before you close, call `flush()`:
it waits for every path. Once a call has returned, nobody is told if a slower path
then fails.

`sendTo` works the same way, for its one peer. It fails with `PeerNotConnected` only
once every path has refused the frame. So a message to one friend on two paths is sent
twice, and heard once.

## When you can start talking

You join a friend's game and want to say hello straight away. Wait for `state` to be `Woven`. By then either somebody
is there and can hear you, or nobody is.

Friends who turn up later don't change that. The seam stays `Woven`, and each friend appears in `peers` once the two of
you have met on a path, a round trip after the path finds them. What you broadcast before that, they miss. So if you
have something for every newcomer, watch `peers` and send it to each one as they appear.

A device can be on the path and never answer, because its app is too old. Then the seam may never be `Woven`, so give
up after a while. A `Room` does that for you.

A friend whose app restarts under the same name is heard at once. Until the old
connection ends, `sendTo` goes to both lives of that name.

All devices in a room must run versions that speak the same protocol. Two that do not never see each
other, and each hears why through `onPlyFailure`.

## Exactly-once delivery across plies

A frame goes out over every ply, so it arrives over both. The app hears it once:

```kotlin
```
{ src="../../kuilt-conformance/src/commonTest/kotlin/us/tractat/kuilt/conformance/CompositeMultiPlyTest.kt" include-symbol="frameOverTwoSharedPliesIsDeliveredExactlyOnce" }

(`makeLoom` builds a `CompositeLoom` over the two plies with an
`UnconfinedTestDispatcher`; `DelayedWovenLoom` lets the test drive each ply's
lifecycle explicitly.)

## Failover is not a membership event

Tear one ply and a peer still reachable on another stays present — the aggregate
stays `Woven` and `peers` does not flap. Lose every ply at once and the
aggregate degrades to `Weaving` — recoverable, not the terminal `Torn` — so a
ply reattaching (or an existing one reconnecting) can restore `Woven` with no
membership event. `Torn` is reserved for closing the session; a transient
all-plies-down moment on its own never tears it.

```kotlin
```
{ src="../../kuilt-conformance/src/commonTest/kotlin/us/tractat/kuilt/conformance/CompositeMultiPlyTest.kt" include-symbol="onePlyTearingDoesNotRemoveAPeerStillOnAnother" }

## Attaching and detaching plies live

The ply set need not be fixed at `weave()`. Construct `CompositeLoom` from a
`StateFlow<List<Pair<PlyId, Loom>>>` of the *desired* set and emit a new list to
attach or detach a ply on a live session — an overlay (a LAN radio, a WebRTC
link) that lights up when peers come into proximity and drops when they leave.
The fixed-list constructor is the degenerate single-emission case.

Sometimes a connection you asked for just won't come up: the radio is off, the
permission hasn't been granted yet, the far side isn't listening. Once the
session is running that's survivable — the other connections in the same list
still come up, and the one that failed is simply tried again the next time you
publish a list. To see *why* it failed, pass `onPlyFailure` when you build the
`CompositeLoom`; it hands your logger a `PlyReconcileException` naming the
connection and the cause. The hook also hears when a running connection refuses a
message for a friend it still lists. kuilt keeps no logger of its own, so that hook
is the only place this surfaces.

Starting the session is stricter: if any connection in the *first* list can't be
made, `weave()` itself fails and you get no session at all — so `onPlyFailure`
never sees it, and with the fixed-list constructor there is no later list to
retry from. It is still tidy about it: the connections that *did* come up before
the failure are closed on the way out, so a failed start leaves nothing open
behind it. Put only connections you expect to work in the list you start with,
and add the opportunistic ones by publishing a new list afterwards.

## A path that relays is refused

A composite reaches exactly the peers that its paths can `sendTo`. A `GossipSeam`
passes a broadcast from device to device, so it reaches further than that, and as a
path it would lose the far devices without a word. `weave()` throws
`IllegalArgumentException` for one, and one that you add later is reported through
`onPlyFailure`. A `Seam` that relays says `Reach.FLOODED` in its `capability`. Put the
relay above the composite instead.

## Feeding the layers above

Because a composite is just a `Seam`, hand it to consensus or replication exactly
as you would any other:

```kotlin
val replicator = Quilter(
    replica = ReplicaId(seam.selfId.value),
    seam = seam,                 // the composite Seam
    initial = GCounter.ZERO,
    messageSerializer = QuiltMessage.serializer(GCounter.serializer()),
    scope = coroutineScope,
)
```

Raft sees one `NodeId`, the replicator tracks one peer, and a WebSocket→TCP
failover reaches them as nothing at all.

Capabilities deliberately deferred until a consumer needs them —
application-layer gateway forwarding and primary-ply-per-peer send — are recorded
in the ply roadmap in the repository (`docs/ply-roadmap.md`).
