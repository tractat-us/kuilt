# Connections

Through a server or straight to a nearby phone: peers need a path to each
other. kuilt calls each way of connecting a **fabric**.

Pick the fabric that fits your devices. Each gives your app the same way
to send and receive, so the code that uses the link stays put.

## Pick a connection path by deployment shape

- Use **WebSocket** when you want the fastest path to cross-platform connectivity.
- Use **mDNS** when peers need local-network discovery before connecting.
- Use **direct device links** when you want peer-to-peer connectivity without a relay server.

## WebSocket fabric (`kuilt-websocket`)

WebSocket is usually the quickest path to a cross-platform session. Setup is
role-split (server accepts, client connects), but once connected both peers use
the same `Seam` API. The split is:

- `KtorServerLoom` — JVM/Android. Supports only `host()`; `join()` throws.
- `KtorClientLoom` — all targets. Supports only `join()`; `host()` throws.

**Server:**

```kotlin
val server = KtorServerLoom(application, path = "/live", selfPeerId = PeerId("server-1"))
scope.launch {
    server.links().collect { seam ->       // one seam for each client that connects
        launch { handleConnection(seam) }  // or the next client has to wait
    }
}
```

**Client:**

```kotlin
val client = KtorClientLoom(httpClient)
val seam = client.join(
    WebSocketAdvertisement(
        url = "ws://192.168.1.10:8080/live",
        serverPeerId = PeerId("server-1"),
        sessionName = "alice",
    ),
)
```

The advertisement includes the server's `PeerId`, and the client refuses a server that says it is another. `join` returns
once the server's app has let this client in, and throws after 10 s without that. An app that collects `links()` lets every
client in as it comes.

## mDNS discovery (`kuilt-mdns`, JVM/Android)

mDNS helps peers find each other on a local network. It is discovery, not
transport: the session still runs over WebSocket. `mdnsLoom(…)` builds a loom
that registers an mDNS service on `host()` and resolves an `MDNSAdvertisement`
to a WebSocket join on `join()`. Discover peers separately with
`MDNSServiceDiscoverer`:

```kotlin
val jmdns = JmDNS.create()
val serviceType = MDNSServiceType("_myapp._tcp")

// Host: registers the mDNS service and starts the WebSocket server.
val host = mdnsLoom(serviceType, application, jmdns, port = 8080) { HttpClient { } }
val hostSeam = host.host(Pattern("alice's game"))

// Joiner: discover then join.
val joiner = mdnsLoom(serviceType, application, jmdns, port = 8080) { HttpClient { } }
val discoverer = MDNSServiceDiscoverer(jmdns)
val ad = discoverer.discoveries().first()
val joinerSeam = joiner.join(ad)
```

Limit your collection with a timeout or `take(n)`, because `discoveries()`
keeps emitting.

## Direct device links

If you want direct device-to-device links — nearby phones talking to each other
with no server in the middle — use one of the peer-to-peer fabrics. They
implement `Loom` like any other fabric, so replacing `InMemoryLoom` with one of
these leaves your app code unchanged. Each uses the same instance for host and
join, because every peer both advertises and looks for others (one in-process
mesh).

- **`kuilt-nw`** (iOS/macOS) — Apple's Network.framework. This is the Apple
  fabric to reach for. Every peer advertises, browses, and dials, and the
  redundant double-dial is folded into one link. It needs a `Pattern.roomKey`:
  the key becomes the shared secret that encrypts the link, and a session
  opened without one is refused. → [Nearby Apple devices](nw.md)
- **`kuilt-nearby`** (Android) — Google Nearby Connections.

`kuilt-webrtc` (wasmJs) provides a WebRTC data-channel fabric. WebRTC sessions
need signaling, but that stays inside the fabric implementation — callers only
see `Loom`/`Seam`.

## Writing your own fabric

Your devices already have a way to talk that kuilt does not ship: an RPC library, a serial cable, a radio. You write two small classes, and
a test that runs kuilt's contract over them. The session on top, a `Seam`, you do not write: `greeted()` makes it.

**A `Connection` is one link.** It sends and receives whole messages, and says what the link can do. A "no" carries its reason:

<!-- verbatim from kuilt-conformance/src/commonTest/kotlin/us/tractat/kuilt/conformance/rpc/RpcFabric.kt#RpcConnection -->
```kotlin
class RpcConnection(private val session: RpcSession) : Connection {
    override val traits = LinkTraits(
        sends = FrameLimit.AtMost(session.maxMessageBytes),
        receives = FrameLimit.AtMost(session.maxMessageBytes),
        encrypted = Claim.No("the RPC runs in the clear"),
        flush = Flush.No("the RPC library does not say when a message has left"),
        path = Path.No("the RPC library does not watch the network"),
        native = emptySet(), // it brings no feature that kuilt would otherwise add
    )

    override val incoming: Flow<ByteArray> = session.messages

    override suspend fun send(frame: ByteArray) {
        try {
            session.send(frame)
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive() // the caller's own cancellation goes on
            throw IllegalStateException("the RPC session is over", e)
        }
    }

    override suspend fun close() = session.close()

    override suspend fun abort() = session.cancel() // and not close(), which leaves a waiting send where it is
}
```

**A `Loom` hosts and joins.** It gets a link, and hands it to `greeted()`:

<!-- verbatim from kuilt-conformance/src/commonTest/kotlin/us/tractat/kuilt/conformance/rpc/RpcFabric.kt#RpcLoom -->
```kotlin
class RpcLoom(
    private val selfId: PeerId,
    private val dispatcher: CoroutineDispatcher,
    private val server: RpcServer? = null,
    private val settings: LinkSettings = LinkSettings(),
) : Loom {
    override fun capability() = TransportCapability(
        roles = ROLES,
        availability = FabricAvailability.Unknown("nobody has checked for a network"),
        encrypted = Claim.No("the RPC runs in the clear"),
        confirmsFlush = Claim.No("only a far end that reports what it has read can tell"),
        watchesPath = Claim.No("the RPC library does not watch the network"),
        reach = Reach.DIRECT,
        features = LinkFeatures.of { feature ->
            when (feature) {
                Paced -> FeatureSupport.Shared // `greeted` offers it on every link
                Replaceable -> FeatureSupport.None("a session of two has one link")
            }
        },
    )

    override suspend fun weave(rendezvous: Rendezvous): Seam {
        val session = when (rendezvous) {
            is Rendezvous.New -> requireNotNull(server) { "this loom has no server to host on" }.accept()
            is Rendezvous.Existing -> (rendezvous.tag as RpcAddress).server.connect()
        }
        return greeted(RpcConnection(session), rendezvous.selfId ?: selfId, dispatcher, ROLES, settings = settings)
    }

    private companion object {
        val ROLES = setOf(TransportRole.Data)
    }
}
```

**The test makes a pair of looms, and `SeamConformanceSuite` does the rest:** who is listed, order, slow readers, message sizes, what a close does. Green means that rooms, shared data and
games will run on it.

<!-- verbatim from kuilt-conformance/src/commonTest/kotlin/us/tractat/kuilt/conformance/rpc/RpcFabricConformanceTest.kt#RpcFabricConformance -->
```kotlin
abstract class RpcFabricConformance(private val host: LinkSettings, private val joiner: LinkSettings) : SeamConformanceSuite() {
    private val server = RpcServer("office")

    override fun newLoomPair(): Pair<Loom, Loom> = error("this harness needs the test's clock")

    override fun newLoomPair(testScope: TestScope): Pair<Loom, Loom> {
        val dispatcher = StandardTestDispatcher(testScope.testScheduler)
        return RpcLoom(PeerId("host"), dispatcher, server, host).saying(host) to
            RpcLoom(PeerId("joiner"), dispatcher, settings = joiner).saying(joiner)
    }

    override fun joinTag(): Tag = RpcAddress(server)

    override fun joinerRosterOrigin(): JoinerRosterOrigin =
        JoinerRosterOrigin.TheJoinPath("the greeting: the joiner reads the host's id off the wire before its seam is made")

    override fun flushFixture(): FlushFixture =
        if (host === PACED && joiner === PACED) {
            FlushFixture.CannotHold("the RPC library has no hook that would stop a send halfway")
        } else {
            FlushFixture.Unsupported(CapabilityGaps.FLUSH)
        }

    override fun payloadBudgetGap(): String? = null
}
```

Most fabrics have a loom for each end, as here. A radio that lives in one process returns the same loom twice.

The suite does not check that `availability()` is right. Test that yourself, and keep a test over the real network apart from this one, so that this one stays fast.

The guide in the repository, `docs/extending-fabrics.md`, goes through it step by step. It also has byte streams, sockets, and sessions of more than two.

## `Tag` and custom discovery

`Tag` is an open interface. Each fabric defines its own (`WebSocketAdvertisement`,
`MDNSAdvertisement`, …). A custom fabric provides a `Tag` with whatever its
`join()` call needs.

## The membership layer (`kuilt-session`)

`Seam` is pure transport — `peers` reflects whoever the wire says is connected.
When your product needs room semantics (identified members, host role,
reconnect behavior), add `kuilt-session`.

`SeamRoomFactory` wraps any `Loom` and produces `Room`s with an admit/identify handshake, a roster of admitted members, key-bound return, and partition detection:

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/AgentCookbookSamples.kt#roomTourSample -->
```kotlin
// The store holds this device's key. Every room the factory makes shares it. This device only
// hosts, so it needs no device id; one that joins builds a SeamRoomFactory, which needs one.
val factory: HostRoomFactory = SeamHostRoomFactory.systemClock(loom, scope, deviceKeyStore, actAs = { ActAs.Device })
val room: Room = factory.host(
    Pattern(sessionName = "alice", maxPeers = 4),
    // Who gets in: this lets everyone in. Write your own AdmissionPolicy to decide.
    admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64)),
)

scope.launch { room.roster.collect { members -> render(members) } }
scope.launch { room.events.collect { event -> handle(event) } }
scope.launch { room.incoming.collect { frame -> consume(frame.sender, frame.payload) } }

room.broadcast("hello room".encodeToByteArray())
room.leave()
```

Because `SeamRoomFactory` accepts any `Loom`, the same code runs over `InMemoryLoom` in tests and over WebSocket or mDNS in production.
