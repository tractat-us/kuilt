# Using kuilt

How to depend on kuilt, open and join sessions over each fabric, and write +
conformance-test a fabric of your own. For the *why* behind the contract, read
[architecture.md](architecture.md).

## Add the dependency

kuilt publishes to Maven Central under `us.tractat.kuilt:*`. Add the repository
and depend on the modules you need — the BOM is the recommended way to keep every
module on one aligned version:

```kotlin
// settings.gradle.kts or build.gradle.kts
repositories {
    mavenCentral()
}

// build.gradle.kts
dependencies {
    // Import the BOM once; then declare modules without version numbers.
    implementation(platform("us.tractat.kuilt:kuilt-bom:VERSION"))

    implementation("us.tractat.kuilt:kuilt-session")    // membership/room layer
    implementation("us.tractat.kuilt:kuilt-websocket")  // WebSocket fabric
    implementation("us.tractat.kuilt:kuilt-mdns")       // LAN discovery
}
```

The fabric and session modules re-export the `kuilt-core` contract
(`Loom`/`Seam`/`Swatch`), so you don't list `kuilt-core` separately alongside
them. `kuilt-crdt`, `kuilt-bolt` and `kuilt-store` don't — they're plain value
types and a storage interface, with no dependency on the networking contract — so
add `kuilt-core` explicitly if you want both.

Without the BOM, pin each module explicitly (`us.tractat.kuilt:kuilt-core:VERSION`).
Replace `VERSION` with the [latest release](https://central.sonatype.com/artifact/us.tractat.kuilt/kuilt-core).

To check which commit built a jar you downloaded, read its manifest:
`unzip -p kuilt-core-jvm-VERSION.jar META-INF/MANIFEST.MF`. Every JVM class jar and
every sources jar names its version in `Implementation-Version` and the full commit
SHA in `SCM-Revision`. The Android AAR carries the same pair in its own
`META-INF/MANIFEST.MF`, at the root of the AAR rather than inside its `classes.jar`:
`unzip -p kuilt-core-android-VERSION.aar META-INF/MANIFEST.MF`. The sources jars of `kuilt-base` also hold
`GeneratedVersion.kt`, which the build writes and the tag does not contain, so
leave it out when you diff a sources jar against the tag.

The whole surface is `Loom` (make a session), `Seam` (use it), `Swatch` (the
frames). Everything below is those three types over different wires.

## The shape of every interaction

```kotlin
// 1. Get a Seam — either by hosting a session or joining one.
val seam: Seam = loom.host(Pattern(sessionName = "alice", maxPeers = 4))

// 2. Collect incoming frames EXACTLY ONCE. Fan out with shareIn if you need to.
scope.launch {
    seam.incoming.collect { swatch ->
        println("from ${swatch.sender}: ${swatch.decodeToString()}")
    }
}

// 3. Send. broadcast() goes to all peers; sendTo() targets one.
seam.broadcast("hello everyone".encodeToByteArray())
seam.sendTo(somePeerId, "just for you".encodeToByteArray())

// 4. Watch membership.
scope.launch { seam.peers.collect { current -> render(current) } }

// 5. Close when done. Idempotent.
seam.close()
```

> **Flush before you close.** A send that has returned may still be queued on this device, and `close`
> throws the queue away. Call `seam.flush(timeout)` between a last `broadcast` or `sendTo` and `close`.

> **Keep collecting `incoming`.** To the other peers, an app that stops looks like one that has gone
> away. On `:kuilt-nw` they drop it after about 10 seconds.

> **Collect `incoming` once.** It is a single-collection flow — all peers' frames
> arrive on it in order, delivered to one collector. A second concurrent collector
> races. If several parts of your app need the frames, do
> `val shared = seam.incoming.shareIn(scope, SharingStarted.Eagerly)` and collect
> `shared`.

## In-memory (tests and the layer above)

`InMemoryLoom` needs no network. Every `Seam` it produces shares one in-memory
mesh, so it's how you test code built on top of kuilt:

```kotlin
val loom = InMemoryLoom()
val host = loom.host(Pattern("host"))
val joiner = loom.join(InMemoryTag("joiner"))

val received = async { joiner.incoming.take(1).toList() }
host.broadcast(byteArrayOf(1, 2, 3))
assertEquals(host.selfId, received.await().first().sender)
```

## The membership layer (`kuilt-session`)

`Seam` is pure transport: `peers` is whoever the wire says is connected. Most
applications want more — *who has identified themselves*, *who is the host*,
*has someone dropped and might reconnect*. That's `kuilt-session`. It wraps any
`Loom` and adds an **admit/identify handshake** on top: a connected peer becomes
an admitted `Member` only after the handshake completes, and only admitted
members appear in the `roster` or deliver frames to `incoming`.

`SeamRoomFactory` wraps a `Loom` and produces `Room`s. Because it takes any
`Loom`, the same code runs over `InMemoryLoom` in tests and over the WebSocket
or mDNS fabrics in production:

```kotlin
// loom = any Loom; scope owns the room's coroutines; the store holds this device's key, and
// deviceId gives the app's own id for the device, read at every join (a persona room sends its own).
val factory: RoomFactory = SeamRoomFactory.systemClock(loom, scope, deviceKeyStore, actAs = { ActAs.Device }, deviceId = { appDeviceId() })

// Host a room (this peer becomes the Host) or join one (becomes a Joiner).
val room: Room = factory.host(
    Pattern(sessionName = "alice", maxPeers = 4),
    // Who gets in: this lets everyone in. Write your own AdmissionPolicy to decide.
    admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64)),
)
// val room = factory.join(someTag)   // on the joining peer

// The roster holds admitted members only — never raw, unidentified peers.
scope.launch { room.roster.collect { members -> render(members) } }

// Membership transitions: Joined / Left / Partitioned / Recovered / WindowOpened / Resumed / Readmitted / HostLost.
scope.launch { room.events.collect { event -> handle(event) } }

// Frames from admitted members, tagged with the sender. Single-collection, like Seam.incoming.
scope.launch { room.incoming.collect { frame -> consume(frame.sender, frame.payload) } }

room.broadcast("hello room".encodeToByteArray())
room.sendTo(somePeerId, "just for you".encodeToByteArray())

room.leave()  // idempotent
```

**The factory needs a key store.** `deviceKeyStore` holds this device's key,
and every room the factory makes shares it, because they are all one device.
`InMemoryDeviceKeyStore()` forgets the key when the process ends, so the app is
a new device every run. That suits tests, and apps that choose not to be
remembered.

**A factory that joins also needs a device id.** `deviceId` is a provider of
the app's own id for the device (a persona room sends its own). Each join reads it, so a join after the app
mints a new id sends the new one. The host records it as the member's
`MemberIdentity.deviceId`. A device that only hosts, such as a server, builds a
`SeamHostRoomFactory` instead. It takes no device id and cannot join.

**Host loss is terminal — there is no auto-election.** When a joiner's link to
the host drops permanently, the room emits `MembershipEvent.HostLost` and
`broadcast`/`sendTo` become silent no-ops. The room does not promote a new host;
the consumer decides what to do (tear down, start a new session, etc.). A room of either role that
can no longer read its seam ends the same way, with `Left(self, LeaveReason.Error(…))`: treat that as
terminal too.

**Reconnect/resume.** Keep the existing room after a transport tear. A
`SeamRoomFactory` joiner says Hello again automatically within the host's reconnect
window, and the device key its Hello proves restores the held seat, unless the
device was revoked since it was admitted (then the host's `AdmissionPolicy` decides
it afresh at that Hello); there is no token and nothing to call. The loom must heal the same seam instance with the same
`selfId`; `MuxClientLoom` and `NwLoom` provide this. A loom that returns a new seam
leaves the old room torn and reconnect ends in `HostLost`. So does a host that
restarts under its old peer id with a new device key or a new `Room.roomId`: a room
is pinned to the host that first admitted it, so join again with a fresh one. A rebuilt room needs
no token: its `Hello` proves the device key, and a host still holding the seat under
the same peer id restores it. Under a new peer id it takes over a held seat of its
key whose member is partitioned, and the old member leaves with
`LeaveReason.Superseded`; beside a connected seat it gets a seat of its own. Peer ids
are per-process: while the successor holds the seat, a Hello under the superseded id,
is refused with `RejectCode.Superseded`. The replaced process ends `Left(self, Superseded(by))`,
and a new one reusing the id ends in `AdmissionFailed`, so never reuse one. See the
[resume recipe](agent-cookbook/session.md#rejoin--reconnect).

`SeamRoomFactory` takes an injectable `clock: () -> Instant` and a
`HeartbeatConfig`; tests pass virtual time and tight intervals, production uses
real defaults. Conformance-test your own `RoomFactory` by subclassing
`RoomConformanceSuite` (the `Room` analogue of `SeamConformanceSuite`).

## WebSocket fabric (`kuilt-websocket`)

Asymmetric *setup*, symmetric *use*: a server accepts connections, a client
joins, and both ends end up holding an ordinary 2-peer `Seam`.

**Server (JVM/Android)** — mount `KtorServerLoom` on a Ktor application and pull
connections off it:

```kotlin
val server = KtorServerLoom(application, path = "/live", selfPeerId = PeerId("server-1"))
scope.launch {
    server.links().collect { seam ->           // one seam for each client that connects
        launch { handleConnection(seam) }      // in its own coroutine, so the next client is not kept waiting
    }
}
```

**Client (any target)** — `join` a `WebSocketAdvertisement`. `KtorClientLoom.host`
throws (clients don't host); always `join`:

```kotlin
val client = KtorClientLoom(httpClient /* Ktor HttpClient with WebSockets installed */)
val seam = client.join(
    WebSocketAdvertisement(
        url = "ws://192.168.1.10:8080/live",
        serverPeerId = PeerId("server-1"),     // must match the server's selfPeerId
        sessionName = "alice",
    ),
)
```

**`join` returns once the server's app has let the client in.** The two ends greet each other first, and the server's half
of that waits for its app to collect `links()`, or to call `nextLink()` or `host`. `links()` greets every client as it comes, so a
slow one holds up nobody. `nextLink()` lets one client in, and a loop of it lets them in one after another. While the block you
collect with is busy, nobody is let in, so hand each seam to a coroutine of its own as above. A client waits 10 s for the whole greeting, and then `join` throws. Put a shorter
`withTimeout` round `join` if your app cannot wait that long: the socket is closed, and the server never sees that client.

The client refuses a server that is not the one that `serverPeerId` names (`HelloUnexpectedPeerException`). The server takes the
client's id from the `?peer=` in the URL, which `KtorClientLoom` puts there.

**Both ends need kuilt 0.8 or later.** An older kuilt, or a client that sends its own bytes first, is refused at the
first message. The server says why in the WebSocket's Close frame and in its log.

A peer that reads slowly keeps its seat. One that has stopped taking anything is let go after about 10 s, and until then a
`broadcast` to it waits.

A `KtorRoomHost` whose rooms act as a persona presents that persona's own peer
id, derived from its key and the host's pattern, rather than its `serverPeerId`.
Advertise `host.advertisedPeerId(actAs)`, which is the derived id for a persona
and `serverPeerId` for the device: a client told any other id refuses the host.

### Per-dial credentials

Suppose your server wants a fresh, single-use auth ticket on every connection.
You could bake one into the `url` above — but kuilt reconnects transparently
behind your back when a link drops, and it re-dials the *same* advertisement, so
that one-shot ticket is already spent by the first reconnect. What you want is a
way to mint a *new* ticket for each dial. That's a **weft**: a small function
kuilt calls right before every connection attempt, including every reconnect.

Pass it as the `weft` argument. On each dial, kuilt runs your function and folds
the result into the outgoing WebSocket request:

```kotlin
val client = KtorClientLoom(
    httpClient,
    weft = { WebSocketDialContext(queryParams = mapOf("ticket" to mintTicket())) },
)
```

`WebSocketDialContext` carries two maps: `queryParams`, appended to the dial URL
(percent-encoded), and `headers`, set on the upgrade request. Nothing is cached
— `mintTicket()` runs afresh for every connection, so a single-use credential
survives kuilt's reconnects. The value is generic: the same hook can carry a
trace id or a client-version header just as well as a ticket.

The WebRTC signaling channel (`kuilt-webrtc`) takes the same idea, but its weft
yields a plain `Map<String, String>` of query params only —
`WebSocketSignalingChannel(baseUrl, weft = { mapOf("ticket" to mintTicket()) })`.
Query params, not headers, because the browser's `WebSocket` constructor can't
set custom request headers at all — the URL is the only channel available, so
ticket-in-query is the honest ceiling there.

### Dialling a hub again

A client of a hub (`KtorMeshClientLoom`, or `KtorHubLinkLoom` for a persona) gets a new `Seam` with each `join`.
Say your phone sleeps and its socket dies. The hub may not have noticed, and still
holds the dead link when you dial. You are back in at the first dial all the same, also with a new loom or after your app has started again.
In [two rare cases](extending-fabrics.md#n-peer-cluster-meshseam) a hub with one mesh for everybody takes a second dial.

- **`MuxServerLoom` writes to the link it last heard you on,** so your new one takes over as soon as your room says its
  first word there. It holds an id only
  against someone signed in as somebody else.
- **`hostedMesh` and `hostedOverlay` have one mesh for everybody,** and both ends have to choose the same link of the two.
  Your new link says that you have no other, so the hub takes it. Where it still keeps the dead one, your `Seam` ends after about 2 s, or
  the `join` throws. Join again, as after any loss. Mostly that is after you gave up a dial and dialled again at once.

## mDNS discovery (`kuilt-mdns`, JVM/Android)

mDNS is *rendezvous over the LAN*; the actual session still runs over WebSocket.
`mdnsLoom(…)` builds a `Loom` that registers an mDNS service on `host` (and runs
the embedded WebSocket server underneath), and resolves an `MDNSAdvertisement`
to a WebSocket join on `join`. Discover peers separately with
`MDNSServiceDiscoverer`, which emits an `MDNSAdvertisement` per peer found:

```kotlin
val jmdns = JmDNS.create()

// Host: host() registers the mDNS service and waits for the first joiner.
val host = mdnsLoom(
    serviceType = MDNSServiceType("_myapp._tcp"),
    application = application,
    jmdns = jmdns,
    port = 8080,
) { HttpClient { /* … */ } }
val hostSeam = host.host(Pattern("alice's game"))

// Joiner: discover, then join one of the advertisements.
val discoverer = MDNSServiceDiscoverer(jmdns)
val ad = discoverer.discoveries().first()      // apply your own timeout / take(n)
val joinerSeam = host.join(ad)
```

`mdnsLoom` follows the same argument order as every other fabric factory: the
fabric's own required arguments first, then the universal knobs — here `selfId`
(this peer's identity, advertised when hosting and presented when joining) and
`dispatcher`. It takes no `policy` or `weaveTimeout`, because neither is
something this fabric can honour; `mdnsLoom`'s KDoc says why.

mDNS service resolution is timing-sensitive — bound your collection with a
timeout or `take(n)` rather than collecting `discoveries()` forever.

## Bonding multiple transports (composite fabric)

When one peer should ride several transports at once — say a relay WebSocket
*and* a direct LAN link, for redundancy — wrap the per-transport `Loom`s in a
`CompositeLoom`. It weaves each as a *ply* and hands back a single `Seam` over the
union, so the rest of your code is unchanged:

```kotlin
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.composite.CompositeLoom

val loom = CompositeLoom(
    listOf(
        PlyId("ws")  to wsLoom,   // e.g. KtorClientLoom to the relay
        PlyId("lan") to lanLoom,  // e.g. a direct LAN/TCP fabric
    ),
)
val seam = loom.join(tag)         // one Seam, bonded over both plies
```

The composite keeps a single stable `selfId` across plies coming and going,
collapses a remote multi-homed peer to one entry in `peers`, sends over every live
ply, and drops the duplicate copy that arrives over the second path. A path
failing over is **not** a membership change — tear one ply and the survivor keeps
the peer present. Because the bonding sits below the `Seam`, you can feed the
composite straight into the layers above:

```kotlin
// Same wiring as any other Seam — Raft/CRDT never know there are two transports.
val replicator = Quilter(
    replica = freshReplicaId(seam.selfId),
    seam = seam,
    initial = GCounter.ZERO,
    stateSerializer = GCounter.serializer(),
    scope = coroutineScope,
)
```

To attach or detach plies on a live session (an overlay that lights up when peers
come into proximity), construct `CompositeLoom` from a
`StateFlow<List<Pair<PlyId, Loom>>>` and emit a new list. See
[architecture.md](architecture.md#multipath-one-peer-several-transports) for the
design and [`ply-roadmap.md`](ply-roadmap.md) for what is deliberately deferred.

## Splitting one Seam into logical channels

`incoming` is single-collection per the kuilt contract — a second concurrent
collector races and is unsupported. When several independent consumers (e.g. a
`Quilter` and a Raft transport) must share one underlying `Seam`, use a channel
splitter to fan the flow out safely.

**`MuxSeam` — byte-tagged, up to 256 channels.** Each channel is a `Seam` view
prefixed with a 1-byte tag. `channel()` is idempotent and thread-safe.

```kotlin
import us.tractat.kuilt.core.MuxSeam

val mux = MuxSeam(seam, scope)
val raftSeam: Seam = mux.channel(0x00.toByte())
val crdtSeam: Seam = mux.channel(0x01.toByte())
```

**`NamedMux` — string-keyed, unbounded namespace.** Frames carry a UTF-8 name
prefix (1–255 bytes). Use it when the 256-slot ceiling of a byte tag is too
small — for example, for open-ended application channel names. `NamedMux` and
`MuxSeam` compose by nesting: assign one `MuxSeam` byte-tag to the `NamedMux`
subtree so only that subtree pays the wider header.

```kotlin
import us.tractat.kuilt.core.NamedMux

// Nest NamedMux under MuxSeam byte-tag 0x03.
val mux = MuxSeam(seam, scope)
val named = NamedMux(mux.channel(0x03.toByte()), scope)

val chatSeam: Seam = named.channel("chat")
val cursorSeam: Seam = named.channel("cursors")
```

Each splitter subscribes a channel before returning it, so an immediate send
can receive a reply even before the caller collects `incoming`. The channel
buffers those replies. Both splitters use `replay = 0`: frames emitted before
the matching channel is created are not replayed.

Consume created views promptly: each has a bounded, suspending spool. An unread
or slow view can fill that spool and the shared buffer, stalling all channels
on the same mux. Separate channel names do not isolate backpressure.

**Closing one channel does not close the others.** `close()` on a channel view
ends only that view: its `incoming` completes, its `state` becomes `Torn` and its
`peers` collapses to just your own id, while the underlying `Seam` — and every
other channel over it — stays live. Send on a closed view and you get a
`SeamTorn`, the same as on any torn seam; the shared transport
closes only when you call `closeBase()` (or close the underlying `Seam`
yourself). What the *other end* sees is unchanged, though: a per-channel close is
local, so a peer holding the same channel name is not told about it.

## Writing your own fabric

Implement `Loom` (and a private `Seam`), then **prove it conforms** by
subclassing `SeamConformanceSuite`:

```kotlin
class MyFabricLoom : Loom {
    override suspend fun weave(rendezvous: Rendezvous): Seam = when (rendezvous) {
        is Rendezvous.New -> TODO("host")
        is Rendezvous.Existing -> TODO("join")
    }
    // Override capability(), never availability() — the latter is derived from it.
    // A fabric that has checked nothing says Unknown, with the reason, and never Available:
    // an app turns this into guidance for the person holding the device.
    override fun capability(): TransportCapability = TransportCapability(
        roles = setOf(TransportRole.Data),
        availability =
            if (myRadioPresent()) FabricAvailability.Available
            else FabricAvailability.Unavailable("my radio is off"),
        // A no carries its reason. Say yes only where every seam you weave will.
        encrypted = Claim.No("my radio sends in the clear"),
        confirmsFlush = Claim.No("my radio does not say when its queue is empty"),
        watchesPath = Claim.No("nothing here watches the radio once a session is up"),
        reach = Reach.DIRECT,
        features = LinkFeatures.none("my fabric opens its own links"),
    )
}

// In commonTest — this is your contract test. If it's green, you conform.
// Return the same Loom instance twice for in-process radio fabrics (shared mesh),
// or distinct host/joiner Looms for role-split fabrics.
class MyFabricConformanceTest : SeamConformanceSuite() {
    override fun newLoomPair(): Pair<Loom, Loom> {
        val loom = MyFabricLoom()
        return loom to loom  // adjust for role-split fabrics: hostLoom to joinerLoom
    }
}
```

Things the suite will hold you to (see [architecture.md](architecture.md) for the
full list): `weave(Rendezvous.New(...))` returns a usable `Seam` with a non-empty
`selfId`; `broadcast`/`sendTo` deliver and stamp `sender`; `peers` tracks
membership; `incoming` is single-collection and ordered; `close` is idempotent.
Keep any real-network smoke tests in a separate, `-P`-gated test so the conformance
suite stays fast and deterministic.

## Provide your own `Tag` for discovery

`Tag` is an open interface, not sealed, so each fabric defines its own
(`WebSocketAdvertisement`, `MDNSAdvertisement`, …). A custom fabric supplies its
own `Tag` carrying whatever its `join` needs (`sessionName` + a stable `peerKey`
are the only required fields).

## Live-converging state (`kuilt-crdt`)

`kuilt-crdt` provides the delta-state CRDT zoo and `Quilter`, which
propagates any `Quilted<S>` over a `Seam` with no application-level merge
calls. For collaborative JSON documents, use `JsonCrdt`:

```kotlin
// Write by path. All that the block writes goes on the wire as one change, whatever else the document holds.
val venues = JsonPath("venues")
quilter.mutate {
    it.edit(replica) {
        insert(venues, after = elements(venues).lastOrNull(), JsonContent.Object("name" to JsonContent.Value("Café")))
        set(JsonPath("title"), JsonContent.Value("Dinner"))
    }
}

// Outside a replicator, absorb the change to hold the resulting document:
val doc = JsonCrdt.empty().piece { it.edit(replica) { set(JsonPath("title"), JsonContent.Value("Hello")) } }

// Each edit says who makes it. Reuse an earlier id only if `bytes` holds every write ever made
// under it and nobody else is writing as it (the `ReplicaId` KDoc states the rule).
val received: JsonCrdt = cbor.decodeFromByteArray(JsonCrdt.serializer(), bytes)
```

Two values written to one place at once are both kept, until one more write settles it. `set` throws `ElementGoneException`
if somebody has removed the list element on its path. The `JsonCrdt` KDoc has the rest.

The format of a `JsonCrdt` is not final yet. Until it is, all members of a room that share one must run the same kuilt version, and a stored document may be refused by the next one.

For live presence and awareness (cursors, typing indicators, per-peer ephemeral
state), use `EphemeralMap` with `EphemeralMapTracker`. For who is nearby in a lobby, where
devices relay each other, use `LeasedPresence` from `:kuilt-presence` instead.

```kotlin
val tracker = EphemeralMapTracker<String>(ttlMs = 5_000)

// On each local heartbeat / state change:
val next = tracker.snapshot().put(myReplica, "cursor=42", clock = localClock++)
tracker.received(next)   // stamps local receive time
sendDelta(next)          // broadcast the update over the Seam

// On receiving a remote delta:
tracker.received(decoded)

// Read live peers (departed and TTL-expired entries are hidden):
val live: Map<ReplicaId, String> = tracker.live()
```

TTL eviction is the sole recovery mechanism after a peer restart — see
`EphemeralMap` KDoc for the reconnect / clock-reset contract.

## Consensus layer (`kuilt-raft`)

`kuilt-raft` adds a Raft consensus layer on top of any kuilt `Seam`. Use it
when you need strongly-consistent, replicated state across multiple nodes —
for example, a shared game state machine or a distributed lock.

For **turn-based games**, prefer the `kuilt-game` facade
(`gameNode` / `gameHost` / `gameJoin`): it returns a `GameSession` that hides the
cluster / transport / storage wiring shown below and layers a typed
`TurnSequencer` on top. Reach for the raw `kuilt-raft` API directly for non-game
coordination — distributed locks, durable workflow steps — or when you need to
drive `RaftNode` internals yourself.

```kotlin
// 1. Describe the cluster.
val cluster = ClusterConfig.ofVoters(listOf(NodeId("a"), NodeId("b"), NodeId("c")))

// 2. Wrap a Seam as the transport (one per node).
val seam: Seam = loom.host(Pattern("raft-cluster"))
val transport = SeamRaftTransport(seam)

// 3. Provide storage. In production, DurableStoreRaftStorage over the platform's
//    DurableStore — one store per node — so term, vote and log survive a restart:
//      DurableStoreRaftStorage.open(FileChannelDurableStore(nodeDirectory))
val storage = InMemoryRaftStorage()

// 4. Start the node — its lifetime is tied to the scope. A torn seam does NOT end it: the node
//    stays up and drops every send (tracked by #3053), so watch seam.state and call
//    node.close() or cancel the scope. A follower's propose needs a caller timeout.
val node: RaftNode = scope.raftNode(cluster, transport, storage)

// 5. Apply committed entries on every node.
scope.launch {
    node.committed.collect { entry -> applyToStateMachine(entry.command) }
}

// 6. Propose from any node — forwards to the leader automatically (Raft §8).
scope.launch {
    try {
        val committed = node.propose("set x=1".encodeToByteArray())
        println("committed at index ${committed.index}")
    } catch (e: LeadershipLostException) {
        // retry with idempotent key
    }
}
```

**To add a voter while the group runs, add it as a learner first.** The leader makes a node a voter
only once that node has caught up with the present voters, and throws `VoterNotCaughtUpException` before that:

<!-- verbatim from kuilt-raft/src/commonSamples/kotlin/us/tractat/kuilt/raft/RaftSamples.kt#sampleAddAVoter -->
```kotlin
val now = leader.membership.value

// A learner first. The leader sends it the log, and it counts toward no majority. A joiner that never comes costs nobody anything.
leader.changeMembershipWithRetry(ClusterConfig(now.voters, now.learners + joiner))

// Then a voter. This tries for about four seconds, until the joiner has caught up.
try {
    leader.changeMembershipWithRetry(ClusterConfig(now.voters + joiner, now.learners - joiner))
} catch (e: VoterNotCaughtUpException) {
    // It is away, or still reading a long log. The group goes on without its vote. Try again later.
}
```

See the KDoc on `RaftNode` and `ClusterConfig` for the full API, and
`docs/superpowers/specs/2026-06-05-raft-design.md` for the design rationale.

## Server-cluster topology (`kuilt-cluster`, JVM/Android)

`:kuilt-cluster` packages the server-cluster topology as two high-level types:
`ServerCluster` (the server side — a voter mesh plus a relay accept loop) and
`ClusterClient` (the client side — a learner that proposes through the leader
and observes the committed stream).

Add the dependency:

```kotlin
implementation("us.tractat.kuilt:kuilt-cluster")
```

### Server side

`CoroutineScope.serverCluster()` wires `m` voter `RaftNode`s in-process
(complete-graph `K_m` channel transport) and mounts a `KtorRoomHost` relay
accept loop that admits learner clients as they connect. Voter nodes start
immediately; call `start()` in a `launch` to run the accept loop:

```kotlin
val host = KtorRoomHost(
    application = application,
    path = "/ws/cluster",
    serverPeerId = PeerId("server-1"),
    pattern = Pattern("cluster-room"),
    deviceKeyStore = serverKeyStore,          // this server's key; each server has its own
    actAs = { ActAs.Device },                 // each room speaks as this server itself
    admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64)), // who each room lets in
)

val serverScope = CoroutineScope(coroutineContext + Job())
val cluster = serverScope.serverCluster(
    host = host,
    voterIds = listOf(NodeId("server-1")),   // m=1 for single-server; use 3 or 5 for fault-tolerance
    raftConfig = RaftConfig(/* … */),
)

serverScope.launch { cluster.start() }      // admit loop — runs until scope is cancelled

// Wait for a leader before accepting clients, if you need the guarantee.
val leader = cluster.awaitLeader()

// Collect committed entries on the server side (optional).
serverScope.launch {
    cluster.committed.collect { committed ->
        if (committed is Committed.Entry) applyToStateMachine(committed.entry.command)
    }
}
```

**NodeId ↔ PeerId alignment.** Each voter's `NodeId` must equal
`NodeId(serverPeerId.value)`. The server carries the true voter as the
`RaftRelay.origin` on every relayed frame (never re-stamped with the relaying
server's fabric sender); the client's player relay transport maps that `origin`
back to a `NodeId` for Raft routing and credit. Mismatched IDs cause silently
dropped AppendEntries.

### Client side

The `CoroutineScope.clusterClient()` extension is the whole client: it joins the
server relay room, wires the **player relay transport** (the client speaks the
same `RaftRelay` dialect as the server both ways, so a plain `SeamRaftTransport`
no longer interoperates — every Raft send is wrapped as a `RaftRelay(dest =
leader)` addressed to the single relay server, and what the server relays back
arrives under the name of the node that sent it, `RaftRelay.origin`), runs an
automatic reconnect loop over a swappable `ManagedSeam`, and returns a
`ClusterClient`. The one alignment rule: construct the client's loom with its
`selfPeerId` pinned to the client `NodeId`, so the wire identity the server
admits equals the `NodeId` Raft routes and credits on.

```kotlin
val clientScope = CoroutineScope(coroutineContext + Job())
val clientNodeId = NodeId("my-client")

// Pin the loom's selfPeerId to the client NodeId: wire identity == Raft identity.
val clientLoom = KtorClientLoom(
    httpClient = createClient { install(WebSockets) },
    selfPeerId = PeerId(clientNodeId.value),
)

val client: ClusterClient = clientScope.clusterClient(
    loom = clientLoom,
    clusterEndpoints = ClusterEndpoints(
        listOf(
            WebSocketAdvertisement(
                url = "ws://your-server-host/ws/cluster",
                serverPeerId = PeerId("server-1"),
                sessionName = "my-client",
            ),
        ),
    ),
    clientNodeId = clientNodeId,
    clusterConfig = ClusterConfig(
        voters = setOf(NodeId("server-1")),
        learners = setOf(clientNodeId),
    ),
    raftConfig = RaftConfig(/* … */),
    deviceKeyStore = clientKeyStore,          // this client's key, shared by every room it rejoins
    actAs = ActAs.Device,                     // every rejoin speaks as this device itself
    deviceId = { appDeviceId() },             // the app's id for this device, read at every rejoin
    clock = { Clock.System.now() },
)

// Observe committed entries.
clientScope.launch {
    client.committed.collect { committed ->
        if (committed is Committed.Entry) applyToStateMachine(committed.entry.command)
    }
}

// Propose a command. Forwards to the leader; suspends until committed.
val entry: LogEntry = client.propose("action:move=1".encodeToByteArray())
println("committed at index ${entry.index}")

// For cross-crash exactly-once, see "Exactly-once proposals" below. It takes a durable identity,
// and one of those refuses the one-argument form above.
val entry2: LogEntry = client.propose("action:move=2".encodeToByteArray(), requestId = 42L)

client.close()
```

### Failover (round-robin endpoints)

On transport tear, `ServerClusterReconnect` advances to the next endpoint from
the ordered `ClusterEndpoints` list and reconnects. Cross-server resume always
degrades to fresh-join (see #532): each server keeps its seats and reconnect
windows in memory, per room instance, so server-B holds no seat for the client's
device key. Reconnect is correct, and it costs a re-snapshot on the learner's log.

### Exactly-once proposals

`propose(command)` auto-mints a monotonic `requestId`, which is at-least-once
across a crash. For cross-crash exactly-once, build the client with
`ClientIdentity.Durable(clientId, issuedThrough)` and use `propose(command,
requestId)`. That identity refuses the one-argument form with an
`AutoSerialRefusedException`. The recipe:

1. **Before each new command**, read the last serial from your own store, add one,
   and commit the new serial and the command's bytes together. That serial is what
   you hand back as `issuedThrough` at the next boot.
2. **Propose** under that serial.
3. **After a crash, a failover or your own timeout**, retry the same serial with the
   stored bytes, and do that before issuing a new serial. A higher serial abandons
   every lower one: a retry of a lower one after that returns success, commits, and
   is dropped.

Duplicates are skipped where you fold `ClientSessionTable.shouldApply` into your
apply loop, not by the transport. `ClientIdentity.Durable`'s KDoc says what a floor
behind the truth gets, and a clean boot does not rule one out.

### Current scope

- M=3 voter mesh is proven under simulation; M=1 is proven over real sockets
  (`ServerClusterE2ETest`, S3b-3 of #513). Real-socket M>1 E2E is #545.
- Failover/resume across an entry-server change is unit-tested and
  sim-proven; the production `clusterClient(loom, …)` reconnect path is
  pending a stable client identity on the loom (see #544). Use
  `clusterClientWithNode()` for caller-managed transport in the meantime.

See `docs/architecture.md#server-cluster-topology` for the topology design and
safety rationale.

## When people in a room run different versions of your app

Ann updates your app on Monday, and Bob in a month. In between they still open the same room. From kuilt 0.8 on, a room
lets both in, and what they share goes on being shared. A build from before 0.8 is refused by name, with
`RejectCode.ProtocolMismatch`.

kuilt takes care of its own messages. **What your app puts into them is up to you,** because kuilt carries it without
reading it.

### What not to change until everybody has updated

| Don't | What it costs |
|---|---|
| write a value that an older version of your app cannot read | One such value is enough. Bob's phone cannot use the change that holds it, nor anything else that its author writes after it. It cannot catch up from a whole copy either, as the value is in there too. |
| add a field to a value that you share, or a word to its enum | The same: by default Bob's phone refuses a field that it does not know. Set to skip it, his phone keeps the value without the field, and hands that on. The two copies then never agree again. In a list the entry even disappears from the phones that *have* updated. |
| change the settings of the `binaryFormat` that you give a `Quilter` | The same data gets other bytes. The phones take each other for out of step, and send whole copies back and forth for as long as both are there. |

Your app sees none of this as an error. **The log shows only the first kind:** one warning on Bob's phone for each person
whose data it cannot read. The room cannot clean up either until he updates or leaves. It drops what was deleted only when every
member says that it has caught up, and his phone never does. A skipped field and changed settings leave no trace in the log.

### What to do instead

- **Put something new beside the old, never inside it.** It may go under a new key if the key is plain text, and the value is of a
  type that Bob's version already reads. His version must also ignore a key that it does not know. Anything of a new shape goes in a second `Quilter`, on a channel of its own.
- **Know what that second `Quilter` costs while Bob is there.** His phone never opens its channel, but he counts as somebody who still has
  to catch up. So the others keep every change in memory, and clean up nothing in it. That ends when Bob updates or leaves.
- **Release the reading first, and the writing later.** The version that can read a new value goes out some weeks before the first
  one that writes it. If it opens the new channel too, the second `Quilter` costs nothing extra.
- **Let each phone say which version it runs,** in the shared data. kuilt does not tell your app what the others run. Then
  the app can wait with the new thing until everybody there knows it. Somebody with an old version can still come in later.

### The same for the moves of a game

A game with `:kuilt-game`, or anything else on `:kuilt-raft`, keeps one list of moves that everybody follows in the same order. There the same care is needed, and a bit more:

| Don't | What it costs |
|---|---|
| make a move that an older version of your app cannot read: a new kind of move, or a new field in one | Bob's game stops there. `TurnSequencer.events` fails at that move, and at each new start again. Nothing after it reaches him. |
| let an old kind of move do something else than before | Everybody has the same moves, and Bob sees another game than Ann. Nothing reports it. |
| write the state of a snapshot in a new shape | Each phone makes its own, and sends it to whoever has missed too much. If that is Bob, he cannot read it, and the moves before it are gone. |

- **Let the first move of a game say which rules it plays by.** A new version of your app can then play an old game by the old rules. It starts one with new rules only
  when everybody at the table can read them.
- **Don't skip a move that you cannot read.** What comes after it was made in a game that has it. Stop there, and ask for an update.
- **Read both shapes of a snapshot before you write the new one,** as with any other value.

### Tell people when it is time to update

A later kuilt may one day write something that today's cannot follow. It then says so, and `peersAhead` names who
sent it:

<!-- verbatim from kuilt-quilter/src/commonSamples/kotlin/us/tractat/kuilt/quilter/QuilterSamples.kt#sampleQuilterPeersAhead -->
```kotlin
backgroundScope.launch {
    tally.peersAhead.collect { ahead ->
        if (ahead.isNotEmpty()) notices += "Update this app to see what ${ahead.size} player(s) add"
    }
}
```

What such a person writes may be missing here until the app is updated. Then it all arrives. `peersAhead` is only about
kuilt's version. If one version of *your* app cannot read what another wrote, nobody is listed.

**A game says it in two ways.** `needsUpdate` is about this phone: from some move on it cannot follow, and it can make none either. `groupWaitsForUpdate` is about the
others. Nobody who is there can lead the game: whoever may do so cannot read all of it, or was asked more than once and did not get enough votes. Then the game stands still, and goes on when one of them has updated or
somebody with a newer version comes back. No move is lost:

<!-- verbatim from kuilt-raft/src/commonSamples/kotlin/us/tractat/kuilt/raft/RaftSamples.kt#sampleGroupWaitsForUpdate -->
```kotlin
combine(node.needsUpdate, node.groupWaitsForUpdate) { thisOne, group ->
    when {
        thisOne -> "Update this app to go on."
        group -> "The game waits until the others have updated."
        else -> null
    }
}.distinctUntilChanged().collect(show)
```

`node` is the `node` of your `GameSession`. A host who comes back with a stored game that is too new for the app gets no session. `gameHost` throws `LogNeedsUpdateException`, and the game is still there
after the update. The others can play on meanwhile if one of them can lead. But only the host's phone gives out seats and takes them away, so nobody joins the game or is removed from it until then.

### What a phone has stored

A newer build reads what a build since 0.8 has stored. The other way round does not work: an older build may refuse
what a newer one wrote. So keep an app that was set back to an old version from opening the new files, or let it start afresh.

A stored `JsonCrdt` is the exception, and kuilt cannot convert one. An app can
[carry its content over](architecture/json-document.md#what-an-app-has-stored).

### Where everybody needs the same build

The promise above does not cover these. If a room uses one, all in it run the same version of kuilt:

- **`JsonCrdt`,** until its format is final;
- **card dealing, fair-share scheduling, reading another device's log, and warp:** `:kuilt-deal`, `:kuilt-heddle`,
  `:kuilt-otel-tap` and `:kuilt-warp`.

A room refuses a build from before 0.8. **A server cluster does not.** Its servers, and the clients that dial them, keep an agreed order of moves without a room, so there an
old build is only left out, and has to be updated. See
[which versions can share a group](../kuilt-raft/module.md#which-versions-can-share-a-group).

To keep versions apart, put a number where the phones look for each other:

- On the local network that is the `serviceType`, such as `_myapp2._tcp` in place of `_myapp._tcp`. The name that people see on a room keeps
  nobody apart.
- A WebSocket room has no such name. Put the number in the address that the phones dial, such as `wss://example.com/v2/room`.

What a later kuilt may change, and why, is in
[`architecture/session.md`](architecture/session.md#the-version-range-at-admission).

## Consuming kuilt from Swift

If your iPhone or Mac app is written in Swift, you can call kuilt from it today.
Nothing special is needed to get started: your build turns kuilt into a framework
your Swift code links against, and the calls come out looking like ordinary Swift.

```swift
// Illustrative — Swift is not compiled by this repository.
let seam = try await loom.host(pattern: pattern)
try await seam.broadcast(payload: bytes)
```

There is one thing you do **not** get for free, and it is worth knowing before
you build much on top: **stopping work part-way through.** In Swift, cancelling a
task normally unwinds everything it started. By default that stops at the
boundary — the Swift side gives up waiting, but the work still running inside
kuilt is never told. Much of what `Loom` and `Seam` promise is about what happens
when you stop early, so this is the substantive gap, not a matter of syntax.

The fix is one plugin in **your** app's build, not in kuilt. kuilt publishes klibs
and never builds a framework itself, so the framework your Swift code links is
produced by your own module — and that is where the Swift-interop layer belongs.
Applying it there covers everything kuilt exports, and kuilt adopting it would
change nothing about what you receive.

```kotlin
// The APP's build.gradle.kts — the module that produces the framework.
plugins {
    id("co.touchlab.skie")
}
```

Everything below was measured against a real `Seam` in the spike on #1418.

### What changes once it is applied

- **Cancellation propagates.** A cancelled Swift task now cancels the underlying
  Kotlin coroutine, so `close`, `weave`, and every `suspend` call on the contract
  behave the way their KDoc describes.
- **Flows become `for await` loops.** `Seam.incoming` arrives as a typed sequence
  of `Swatch` instead of an untyped `Flow` you have to hand a collector object to.
- **`StateFlow` keeps its element type.** `seam.peers.value` comes back as a set
  rather than as `Any?` you have to cast.
- **Sealed types get compiler-checked switches.** `CloseReason`, `SeamState` and
  `Rendezvous` can be switched over exhaustively with `onEnum(of:)`, so adding a
  case upstream becomes a compile error in your app rather than a silent
  fall-through:

```swift
// Illustrative — Swift is not compiled by this repository.
switch onEnum(of: seamState) {
case .weaving: return "weaving"
case .woven:   return "woven"
case .torn(let t): return "torn: \(t.reason)"
}
```

### What still leaks

Two things survive the interop layer, so plan around them rather than expecting
them to be fixed by a build setting:

- **Default arguments do not bridge for interface methods**, and kuilt's contract
  is interfaces all the way down. So a call that reads `seam.close()` in Kotlin
  needs its argument spelled out from Swift — `try await seam.close(reason: …)`.
- **Identity types erase.** `PeerId`, `PlyId` and `Principal` are Kotlin value
  classes and arrive on the Swift side untyped, with or without the interop
  layer. That is a kuilt-side gap no consumer tooling can close; it is tracked in
  #2273.

One operational note: the interop plugin refuses to build against a Kotlin
version it has not yet added support for, and that support lands some weeks
behind each Kotlin release. That is a cost your app absorbs on its own schedule,
which is another reason it belongs in your module rather than in kuilt's.

## On Android and the JVM: seeing kuilt's log lines

Your app doesn't have to set up logging for kuilt to run. Out of the box, kuilt's
log lines on Android and the JVM go nowhere. Here is how to see them.

kuilt logs through kotlin-logging, which on Android and the JVM hands each line to
SLF4J. Every kuilt module that logs brings `slf4j-api` with it, so an app with no
logging setup still runs. SLF4J then prints one warning and drops kuilt's lines.
Pick one of these to keep them:

- **Give SLF4J a provider.** It must be an SLF4J **2** provider: `slf4j-api` 2
  ignores 1.7-era bindings. On the JVM that is Logback 1.3 or later; on Android,
  `logback-android` 3.x. The older `slf4j-android` and `logback-android` 2.x are
  1.7 bindings, and kuilt's lines would still go nowhere.
- **On Android, send them to logcat.** Call
  `System.setProperty("kotlin-logging-to-android-native", "true")` before anything
  in the process creates its first kotlin-logging logger. kotlin-logging reads the
  property once, the first time it is used. `Application.onCreate` is early enough
  unless a `ContentProvider` or an androidx.startup initializer logs first. The
  property is process-wide, which is why kuilt leaves it to the app. On the JVM,
  `-Dkotlin-logging-to-jul` sends them to `java.util.logging` the same way.
- **Record them on the device.** `:kuilt-otel-logging`'s `installLogCapture` routes
  kotlin-logging into kuilt's own telemetry buffer, which you can read back later.

kuilt once left this to the app, and an app with neither a provider nor the property
crashed on the first kuilt class that logged (#3744).

## On iPhone and Mac: keeping the first error log cheap

The first time your app logs an error with a stack trace attached, something has
to turn a list of raw memory addresses into function names and line numbers you
can read. On Apple platforms the default way of doing that asks a shared system
service, off in another process. When the machine is quiet the answer comes back
in a few hundredths of a second. When the machine is busy, that service is
competing for the same CPU as everything else, and the answer can take **seconds**.

That slow first answer happens once per app launch. But "the machine is busy and
the network is misbehaving" is one situation, not two, so the once is reasonably
likely to land at the worst moment. Every later trace is not free either: on a
debug build each rendered one costs tens of milliseconds, so code that attaches a
trace to every event pays that on every event the logger renders.

There is a one-line build setting that removes the variability, and it costs you
nothing in debuggability: your traces still have function names and `file:line`, they are just
resolved inside your own process instead of by asking a neighbour. It does not make
the later traces any cheaper (see below).

```kotlin
// The APP's build.gradle.kts. This configures a final binary, so it belongs in
// the application module — a library like kuilt ships klibs and cannot set it
// for you.
kotlin {
    targets.withType<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>().configureEach {
        binaries.all {
            binaryOptions["sourceInfoType"] = "libbacktrace"
        }
    }
}
```

### What was measured

`coresymbolication` is the Apple-target default and does the cross-process call;
`libbacktrace` resolves in-process. Cost of the **first** stack trace materialized
in a process — `Throwable.stackTrace`, `stackTraceToString()`, or any
`logger.warn(e) { … }` that gets rendered:

| `sourceInfoType` | first trace, idle box | first trace, saturated box |
|---|---|---|
| `coresymbolication` (default) | ~65 ms (~356 ms cold) | **~6.0–6.5 s** |
| `libbacktrace` | ~7 ms | **~7 ms — flat** |

The ~100× gap under load is the whole of the *first-trace* effect: idle, it is not
worth thinking about.

Every trace after the first costs its own resolve, and that one does not go away.
Inside kuilt's own `macosArm64` debug test binary (#3532), every trace — a forced
`stackTraceToString()`, or the one kotlin-logging renders for a `logger.warn(e) { … }`
— cost **~25 ms with `libbacktrace` and ~23 ms with `coresymbolication`** on a
16-core dev Mac at load 8–22, and **50–70 ms** on a 3-vCPU CI runner. A test that logged 448
throwables took 12.2 s on that Mac with the throwable attached and 0.03 s with it dropped. A
`logger.warn { … }` with no throwable never resolves anything at all (~2.5 µs).

These were not measured side by side with the first-trace table above, so do not
read its ~7 ms first trace against the ~25 ms per trace: the binaries differ, and
so may the depth of the stacks they unwound. Neither a release build nor a real
device has been measured.

### What has *not* been confirmed

This is a measured effect, with a known lever for the first trace, **not a confirmed shipped defect** —
be sceptical of it in the following ways:

- The numbers are from **debug binaries on a development Mac** (macosArm64,
  16-core), plus a 3-vCPU CI runner for the per-trace cost. A release build for a
  real device may behave differently.
- The "saturated" column used **synthetic CPU saturation** (`yes > /dev/null` ×32).
  Whether a real iOS device under realistic load starves the same system service
  comparably is **unverified**.
- kuilt ships **klibs**, so nothing here is a property of kuilt's artifacts — the
  consuming application picks `sourceInfoType` for the binary it builds, and this
  section is telling you the choice exists.

kuilt sets `libbacktrace` for its **own test binaries** (see
[`build-logic/src/main/kotlin/kuilt.kmp-library.gradle.kts`](../build-logic/src/main/kotlin/kuilt.kmp-library.gradle.kts)),
where the same one-time cost was landing inside whichever test happened to log a
throwable first and reading as a load-dependent flake.

### Why kuilt does not just stop logging traces

The obvious alternative is for kuilt to stop attaching throwables to its own log
lines. Against the first-trace spike it is the wrong trade, because that spike is
**one-time per process**: any one of the ~40 throwable-attached log sites in the
library could be the one that pays it, so removing the exposure would mean
converting essentially *all* of them. That trades away stack traces everywhere,
permanently, to avoid a single cost — and it only helps a consumer who has not
already set `libbacktrace`, which is flat under load anyway.

The per-trace cost is different: it is paid at every site, every time. A site
that fires once on an unexpected failure pays ~25 ms once, which buys the trace
that explains the failure. A site that fires on every event of a routine kind
pays it per event, and that is the site where the trade has to be weighed.

So kuilt drops the trace only where the failure is routine and the exception's
type and message say everything the trace would (an unreachable telemetry
collector; a log entry that was never meant to decode). Everywhere the failure is
genuinely unexpected, or the throwable came out of your own code, the trace
stays. `SpeculativeSequencer` is the case that tests the rule: when your `apply`
refuses a committed action it logs the refusal with the throwable, so an app
whose `apply` refuses often pays a trace per refusal wherever the logger renders it.
That was measured on macOS; in kuilt's iOS-simulator test binary os_log had WARN
disabled, so nothing rendered unless forced, and a forced render cost the same. It
keeps the throwable (#3537): it was thrown by your `apply`, so its trace is the
diagnostic. If refusals are routine in your app, `libbacktrace` will not remove
the per-trace cost, but a release build may differ and is worth measuring.

## For coding agents

If you develop against kuilt with a coding agent (Claude Code, Cursor, …), install
the `kuilt-primitives` skill so the agent reaches for existing primitives instead of
reinventing them. One step — copy the skill folder into your repo:

    cp -r <kuilt>/.claude/skills/kuilt-primitives .claude/skills/

(When kuilt is checked out side-by-side via `includeBuild("../kuilt")`, `<kuilt>` is
`../kuilt`.) Copy the whole folder, not just `SKILL.md`: the skill is a short router, and
the routes for each family live beside it in `reference/<family>.md`. A sync job that
keeps your copy fresh should mirror the folder the same way. Those routes lead to the
`docs/agent-cookbook.md` index and its family files (`docs/agent-cookbook/<family>.md`),
a symptom→primitive lookup for reconnect, replicated state, liveness, consensus, and
dedup.
