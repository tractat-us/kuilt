# Fabrics

A fabric is the part of kuilt that actually moves bytes — over the internet, over a local
network, or directly between two devices over the local radio — so everything built on top
of it (rooms, shared data, turns) works the same no matter which connection two devices
happen to share. Look here for finding other devices in the first place, for building a
transport of your own when kuilt doesn't already ship the one you need, and for the things
every transport has to get right: sending a message to yourself, how big a single message
may be, reading from a connection for as long as a session lasts, and telling a connection
that has ended for good from one that has merely gone quiet. It is also where to keep
bytes safely on disk so they survive the app being closed, and where a host with no domain
name mints the certificate that encrypts its local network connections.

## Discovery

**Intent:** merge several `PeerDiscoverySource` feeds (mDNS, Multipeer, …) into one live roster for a lobby UI — "who can I currently see?"
**Primitive:** `discoveryRoster(sources, scope)` (`us.tractat.kuilt.core.discovery`). Folds `discoveries()` minus `departures()`, keyed on `Tag.peerKey`, into one `StateFlow<Set<Tag>>`. Don't hand-roll the merge.

It returns only **this peer's current best view** — not an agreement. It is **not** an election input: pick a host from `Seam.peers` once connected, never from this roster. And note the ghost caveat — a source whose `departures()` returns `emptyFlow()` is add-only, so departed peers linger forever. There is no interface default for `departures()`: a source with no leave signal has to write the `emptyFlow()` out, so you can tell which of your sources the caveat applies to by reading them.

**An ordinary transport failure costs you that transport, not the roster.** Each source's `discoveries()` and `departures()` is isolated separately, so a feed that throws mid-session just stops reporting while every other source carries on — don't wrap the sources in your own try/catch or `SupervisorJob`. `:kuilt-core` is logger-free, so pass `onSourceFailure` if you want to know which transport died; that callback is the only signal there is, and the throwable's trace names the feed. The dead feed's peers **linger** — nothing observed them leave, so it is the ghost caveat by a second route, not a claim anyone is still reachable. An `Error` from a feed or the callback escapes instead: it ends the roster's backing coroutine without being reported as a source failure.

<!-- verbatim from kuilt-core/src/commonSamples/kotlin/us/tractat/kuilt/core/discovery/DiscoverySamples.kt#sampleDiscoveryRoster -->
```kotlin
// One StateFlow the lobby UI renders directly — no hand-rolled merge.
val roster = discoveryRoster(listOf(mdns, multipeer), backgroundScope)
runCurrent()

mdnsPeers.emit(InMemoryTag("alice"))
mdnsPeers.emit(InMemoryTag("bob"))
runCurrent()
check(roster.value.map { it.peerKey }.toSet() == setOf("alice", "bob"))

// A departure removes the peer, keyed on Tag.peerKey.
mdnsGone.emit("alice")
runCurrent()
check(roster.value.map { it.peerKey }.toSet() == setOf("bob"))
```

### Who is nearby, before anyone joins

**Intent:** you want to show the phones around you before the person taps "play". You are about to weave an `NwLoom` just to read `visiblePeers`, which also advertises this device and dials everyone it finds. Or you are about to wrap `NWBrowser` yourself.
**Primitive:** `appleNwDiscoverySource(serviceType)` (`:kuilt-nw`, Apple targets). It is a `PeerDiscoverySource` that only browses, and it has a browser of its own, so it can run beside a live weave. Fold it with `discoveryRoster`:

<!-- verbatim from kuilt-nw/src/commonSamples/kotlin/us/tractat/kuilt/nw/samples/NwLoomSamples.kt#whoIsNearby -->
```kotlin
val nearby = discoveryRoster(listOf(appleNwDiscoverySource("_kuilt._tcp")), scope)
// A device that is advertising sees itself, so leave it out of its own list.
return nearby.map { peers -> peers.filter { it.peerKey != selfId.value } }
```

On a Windows or Linux JVM it is `desktopNwDiscoverySource(serviceType)`, from `:kuilt-nw-sockets`, and on Android `androidNwDiscoverySource(context, serviceType)`, from the same module. The rest is the same.

A listed peer is nearby and advertising, no more. `peerKey` is the id its seam will show, but the list is for display: pick a host from `Seam.peers`. The tag has no room key, so you cannot join with it. An empty list may also mean the person refused the iOS Local Network prompt, which browsing can raise; kuilt cannot tell you which.

### A peer id off the wire, straight into a `Set<PeerId>`

**Intent:** you are writing a fabric, and a remote has just told you who it is — a display name, a handshake payload, a native callback's string. You are about to write `PeerId(bytes.decodeToString())` and `peers.update { it + peer }`, and decide the session is over when `peers == setOf(selfId)`.

**Primitive:** `PeerIdentityRegistry` (`:kuilt-core`). Those bytes are the least trustworthy input a fabric handles, and every path that judged them for itself judged them differently — three times, over #1432, #1466, #1494 and #1821. Key membership by the underlying **device identity** and ask the registry:

<!-- verbatim from kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/PeerIdentityRegistry.kt#bind -->
```kotlin
public fun bind(
    id: PeerId,
    token: T,
): BindResult =
    lock.withLock {
        when {
            id.value.isBlank() -> BindResult.REFUSED_BLANK
            id == selfId -> BindResult.REFUSED_SELF
            else ->
                when (bound[id]) {
                    null -> {
                        bound[id] = token
                        BindResult.BOUND
                    }
                    token -> BindResult.ALREADY_BOUND
                    else -> BindResult.COLLISION
                }
        }
    }
```

Derive the roster from `registry.peers + selfId`, evict with the identity-scoped `unbind(id, token)` so a drop can only ever remove the device that actually holds the id, and `clear()` at teardown so a post-tear callback cannot recompute the roster from stale bindings.

Three things a bare set gets wrong, each of which has shipped:

- **Two devices on one id merge, then one drop evicts both.** A set has one entry; whoever leaves first takes the other with them. `COLLISION` refuses the newcomer instead, and the incumbent keeps the id.
- **A peer registers *itself*.** A symmetric advertise+browse fabric is handed its own advertisement, dials it, and the eventual drop of that self-link evicts the peer from its own roster — the #1466 signature. `REFUSED_SELF`.
- **A blank id is unaddressable and wedges teardown.** `PeerId("")` in the roster makes a `remaining == setOf(selfId)` end-of-session test unsatisfiable forever, so the seam never tears, `incoming` never completes, and the session slot is never freed. `REFUSED_BLANK` — and ask `registry.peers.isEmpty()` rather than comparing a set that peer-supplied strings can pollute.

**Decoding is still yours.** The registry judges an id, not bytes: `ByteArray.decodeToString()` defaults to *lossy*, mapping every malformed sequence to U+FFFD, so two entirely different announcements arrive as the same id and there is nothing left for a collision check to see. Decode with `throwOnInvalidSequence = true` and refuse what does not decode.

**The one thing it cannot do** is un-merge what the layer beneath already merged. If your transport hands up only the id string with no device handle to key by, pass the id as its own token: you still get the refusals and the identity-scoped eviction, but `COLLISION` is unreachable and closing it means changing the layer below. Say so where a reader will hit it, rather than leaving the arm looking covered.

### Peers pile up and are never removed

**Intent:** the list of nearby games only ever grows. Someone closes the app, walks out of the building, or turns their Wi-Fi off, and their name stays on the screen; tapping it connects to nothing. You are about to write a sweeper that quietly drops anyone you have not heard from in thirty seconds.
**Primitive:** don't — the removal already exists. `discoveryRoster` drops a peer the instant one of its sources emits that peer's `Tag.peerKey` from `departures()`, so a roster that only grows means some source never emits. Read each source's `departures()` body: there is **no interface default**, so a source with no leave signal has the `emptyFlow()` written out where you can see it, and those sources — only those — are the ones the ghost caveat covers.

If you own the source, `departures()` is the thing to fix and `DiscoverySourceConformanceSuite` (`:kuilt-conformance`) is how you find out whether it works — binding an existing backend to it is also how you learn what it does *not* yet do, since each backend's own conformance test is where its standing is recorded. Subclass, say how a peer arrives, and declare the leave signal: `DepartureFixture.Emits { … }` when there is one, `DepartureFixture.NoLeaveSignal` when there honestly isn't. The second arm is a claim the suite then checks, not an exemption — a source that declares it and emits anything at all fails.

<!-- verbatim from kuilt-conformance/src/commonTest/kotlin/us/tractat/kuilt/conformance/ReferenceDiscoverySourceConformanceTest.kt#ReferenceDiscoverySourceConformanceTest -->
```kotlin
class ReferenceDiscoverySourceConformanceTest : DiscoverySourceConformanceSuite() {
    override fun newSource(): PeerDiscoverySource = ReferenceDiscoverySource()

    override suspend fun causeArrival(source: PeerDiscoverySource) {
        (source as ReferenceDiscoverySource).advertise()
    }

    override fun departureFixture(source: PeerDiscoverySource): DepartureFixture =
        DepartureFixture.Emits { (source as ReferenceDiscoverySource).withdraw() }
}
```

Two traps that shipped here, and that the suite exists to catch. **Emitting *something* is not enough** — the roster removes by exact key, so a departure carrying a display name, a socket address, or another transport's handle leaves precisely the same ghost while looking correct in a log. And **a leave signal that only works while somebody is watching arrivals is not a leave signal** — `discoveryRoster` merges the two feeds, and `merge` subscribes to inner flows in separately launched coroutines, so a departure feed fed off the `discoveries()` session can lose the event to its own sibling.

The reason this is more than a missing `override`: on every mDNS platform the goodbye carries only the service **name**, never the TXT map the peer id lives in. Read the id off the removal event and you get null, on all three backends. The peer id has to be remembered at resolution time and looked up when the name goes away — which also means a service that never resolved emits nothing, exactly as it emitted nothing on arrival.

## Your own transport

You already have a way for two machines to talk — a TCP socket, an in-house RPC, a serial
link, something a customer insists on — and you want a kuilt room on top of it: a roster,
reconnect, shared state. You are about to write a length prefix, a read loop that
reassembles it, and a small "who are you?" exchange so each end learns the other's name.

**Intent:** turn a byte stream you already have into a `Seam`.
**Primitive:** `framed(source, sink)` (`:kuilt-stream`), then `greeted(connection, selfId, dispatcher, roles)`
(`:kuilt-core`). Between them that is the whole bridge; the only transport-specific code left is your
own connect/accept. `framed` wraps a kotlinx-io `Source`/`Sink` as a `Connection` with a 4-byte
big-endian length prefix per frame, and `greeted` negotiates identity in-band and hands back a
2-peer `Seam` — after which `Room`, `Quilter` and `GameSession` all work unchanged, because they only
ever knew about `Seam`.

<!-- verbatim from kuilt-tcp/src/jvmTest/kotlin/us/tractat/kuilt/tcp/ProprietaryRpcExampleTest.kt#ProprietaryRpcExampleTest -->
```kotlin
private fun rpcConnection(socket: Socket): Connection =
    framed(
        source = socket.getInputStream().asSource().buffered(),
        sink = socket.getOutputStream().asSink().buffered(),
    )

/** Wrap a connected socket as a 2-peer kuilt [Seam], identity negotiated in-band. */
private suspend fun weaveSeam(socket: Socket, selfId: PeerId): Seam =
    greeted(rpcConnection(socket), selfId, Dispatchers.IO, roles = setOf(TransportRole.Data))
```

`greeted` also agrees on features, and with them the seam keeps a slow reader and lets go of one that has
stopped for 10 s. A far end that says who it is and offers no feature gets a plain link. One that says nothing, or
something else, is refused by name. `:kuilt-tcp` and `:kuilt-webrtc` are built this way. `handshaking` is the same with every
feature off, for a test that plays an older end.
A transport that hears of a lost link in a callback also implements `LossSignalled`, so that the seam ends even when the
app has stopped reading.

If you write your own `Connection`, subclass `ConnectionSendConformanceSuite` (`:kuilt-conformance`) once per way your link can die: it holds `send` to throwing an ordinary exception into a live caller rather than a `CancellationException`, and to leaving a cancelled caller cancelled. `abort()` must not flush or wait for the peer, whatever `close()` does: a mesh calls it on a link that has not taken a frame within `stallBound` (10 s by default, a parameter of `peerMesh` and `hubMesh`).

**The size ceiling is symmetric, and publishing it matters as much as enforcing it.**
`maxFrameSize` (default `DEFAULT_MAX_FRAME_SIZE`, 16 MiB) is checked in both directions: an oversize
`send` throws `FrameTooLargeException` before writing a byte, and a hostile length prefix on the wire
throws *before anything is allocated for it*. The same number then travels upward as
`LinkTraits.sends` and surfaces as `Seam.maxPayloadBytes` — the budget
[Payload limits](#payload-limits) tells callers to chunk to. A fabric that says `Unknown` leaves
that whole mechanism inert, which is why TCP is the in-tree fabric held to the number rather than
declaring the gap away.

<!-- verbatim from kuilt-stream/src/commonTest/kotlin/us/tractat/kuilt/stream/FramedTest.kt#rejectsOversizePrefixWithoutAllocating -->
```kotlin
val wire = Buffer()
wire.writeInt(Int.MAX_VALUE)        // hostile length prefix — validates before allocating
val conn = framed(source = wire, sink = wire, maxFrameSize = 16)
assertFailsWith<FrameTooLargeException> { conn.incoming.toList() }
```

Two assumptions to hold on to. Reading uses `Source.readByteArray`, which **blocks the collecting
coroutine** until the bytes arrive — so collect on a real IO dispatcher, never under a virtual-time
test scheduler, where a blocking read never advances and the test hangs rather than fails. And a
clean EOF *at a frame boundary* completes `incoming` normally, while an EOF anywhere else — inside a
body or partway through a length prefix — propagates as an `EOFException`: a truncated frame is an
error, not a tidy end of stream.

### Plain TCP is already assembled

**Intent:** the transport really is just TCP and you are about to do the plumbing above by hand.
**Primitive:** `TcpLoom.host(serverSocket, selfId, selector)` and `TcpLoom.join(selfId, selector)`
(`:kuilt-tcp`, JVM/Android), joining a `TcpAddress`. It is `framed()` + `greeted()` already
wired, and it is held to the same `SeamConformanceSuite` as every other fabric.

<!-- verbatim from kuilt-tcp/src/jvmTest/kotlin/us/tractat/kuilt/tcp/TcpRoundTripTest.kt#framesTravelInBothDirections -->
```kotlin
val hostLoom = TcpLoom.host(serverSocket, PeerId("host"), selector)
val joinerLoom = TcpLoom.join(PeerId("joiner"), selector)
// …
val joiner = joinerLoom.join(TcpAddress("127.0.0.1", port))
```

A far end that connects and says nothing costs the host's `weave` 10 s, and then it throws `HelloAbsentException`.
Weave again for the next one. A joiner waits 10 s too, from the moment the bound socket takes its connection. So weave
within 10 s of publishing the address, and weave again after a `LinkNotOpenedException`: that joiner had given up.

Bind the `ServerSocket` yourself before calling `host` — `aSocket(selector).tcp().bind(host, 0)`, then
read the port back off the socket you are holding. Probing for a free port and re-binding the number
is a TOCTOU another process can win in the window between the probe closing and the real bind. And
`weave` refuses outright to build under a `TestDispatcher`: this is real socket IO, and under virtual
time it would deadlock silently instead of failing. Test the layers above it over an in-memory
`Connection` pair instead.

### The other end is not written in Kotlin

**Intent:** a program in another language has to talk to a kuilt `TcpLoom` peer, and you are about
to read `framed()` and `Hello` to work out the bytes — or to invent a bridge protocol beside them.
**Primitive:** the wire is a written contract, [`docs/tcp-wire.md`](../tcp-wire.md): a `u32`
big-endian length per frame, one versioned `Hello` frame each way, then opaque payload frames, and
close as EOF at a frame boundary. Implement it natively, and run its golden vectors,
`kuilt-stream/wire/tcp-wire-v1.vectors.json`, as a table test. A program that also wants a slow reader kept and a
stopped one let go sets one flag, and follows section 8 with `tcp-wire-v1-paced.vectors.json`. kuilt's own build checks
the same files on every target, so the vectors cannot drift from what a kuilt peer actually sends.

### Telling a caller the frames have left

**Intent:** your fabric queues frames, or your transport does, and a caller wants to send and then close without losing them. You are about to add a drain to `close`, or leave a seam that reports success for a queue it never looked at.
**Primitive:** `LinkTraits.flush` on a `Connection`, which is `Flush.Confirms` with your wait or `Flush.No` with the reason, and `Seam.flush(timeout)`, which has no default either. Then `flushWithin` for the part every implementation has to get right. `close` stays free of waits, because it is also how a caller gets out from under a stalled writer. Over a `Connection`, `greeted()` and `identified()` already do the seam's half: they order a marker through their own queue, then ask your connection, so a connection that says `Flush.No` makes the seam say `Unsupported`, unless the link is `Paced`. Then the far end's reports of what it has read answer instead.

<!-- verbatim from kuilt-core/src/commonSamples/kotlin/us/tractat/kuilt/core/AgentCookbookSamples.kt#flushWithinSample -->
```kotlin
public suspend fun flushWithinSample(timeout: Duration, queueDrained: CompletableDeferred<Unit>): FlushOutcome =
    flushWithin(timeout) {
        queueDrained.await()
        FlushOutcome.Drained
    }
```

Report `Drained` only when a close after it goes out behind the frames, so it cannot be what throws them away on this device. If your `send` returns only once the frame is handed over, that is true at once: answer `Drained`, or `Failed` after a close. Otherwise ask the transport to wait. If the transport can drop a queued frame without saying so, as an OkHttp WebSocket session does, say `Flush.No`, also when the link is paced: the reason then tells why the reports are asked. A decorator with no queue of its own delegates, and class delegation already does; one with a queue drains it first. To hold your fabric to it, take a `FlushFixture` arm in its `SeamConformanceSuite` harness. Only `FlushFixture.Holdable` can prove a flush waits, so prefer it where a test can reach the point a send blocks.

## A Mac and an iPhone in one room

**Intent:** a desktop JVM build on a Mac has to join the same nearby room as a phone, and you are about
to run a WebSocket relay just for the desktop, or wrap the dylib by hand.
**Primitive:** `appleNwLoom(serviceType, roomKey)` (`:kuilt-nw`). The Apple targets and the desktop JVM
each have one, with the same parameters, so the wiring is the same on both; on the JVM it drives the
bundled `libkuilt.dylib`. Pass the loom to `SeamRoomFactory.electLobby` and both builds run one host
election:

<!-- verbatim from kuilt-nw/src/commonSamples/kotlin/us/tractat/kuilt/nw/samples/NwLoomSamples.kt#electOneLobbyOnDesktopAndPhone -->
```kotlin
val loom = appleNwLoom("_kuilt._tcp", roomCode)
if (loom.availability() is FabricAvailability.Unavailable) return null
return roomFactoryOver(loom).electLobby(Pattern("quick-play", roomKey = roomCode), priority = 0)
```

The room code is the TLS key, so a peer with another code never connects. The desktop loom is
`darwin-aarch64` only: on another JVM it reports `Unavailable` and a weave on it throws, which is the
cue to offer another fabric. Launch the JVM with `--enable-native-access=ALL-UNNAMED`. On teardown,
leave the room, then call `loom.close()`: it destroys the dylib runtime at once, or as soon as a call
into the dylib still in flight returns, rather than whenever a `Cleaner` notices the dropped loom. A
weave still waiting for its first peer fails at once with the close's `IllegalStateException`.

### A Windows or Linux desktop and an iPhone

**Intent:** the same, where there is no Network.framework: you are about to put a relay between them, or to
write TLS-PSK and mDNS yourself.
**Primitive:** `desktopNwLoom(serviceType, roomKey)` (`:kuilt-nw-sockets`, JVM). The phone keeps calling
`appleNwLoom`:

<!-- verbatim from kuilt-nw-sockets/src/commonSamples/kotlin/us/tractat/kuilt/nw/sockets/samples/DesktopNwSamples.kt#meetIPhonesFromADesktop -->
```kotlin
val seam = loom.host(Pattern("quick-play", roomKey = roomCode)) // returns once somebody is there
```

Both must be on one local network that passes multicast, and the desktop's firewall must let the app receive.
Nothing says so when that is missing, so `availability()` is `Unknown`, never `Available`: set a
`weaveTimeout` you can bear, and offer another fabric when it runs out. Do not refuse on `Unknown`. Close the
loom when done, because its threads outlive a loom that is only dropped.

### An Android phone and an iPhone

**Intent:** the same on Android: you are about to use Nearby Connections, which no iPhone speaks, or to drive
`NsdManager` and sockets yourself.
**Primitive:** `androidNwLoom(context, serviceType, roomKey)` (`:kuilt-nw-sockets`, Android), any context.

<!-- verbatim from kuilt-nw-sockets/src/commonSamples/kotlin/us/tractat/kuilt/nw/sockets/samples/AndroidNwSamples.kt#meetIPhonesFromAnAndroidPhone -->
```kotlin
val seam = loom.host(Pattern("quick-play", roomKey = roomCode)) // returns once somebody is there
```

All that is said of a desktop holds, and they need a Wi-Fi network in common. An app that targets API 37 must
declare and request `ACCESS_LOCAL_NETWORK` before it weaves, or it finds nobody and is not told why. Do not declare
it for a lower target. Weave while the app is in front: Android keeps multicast from the others.

### A lobby the first device opens alone

**Intent:** a nearby lobby that devices join and leave, where whoever opens it first is alone. You are about to
re-weave in a loop each time `weave` throws `NwUnreachableException`, which leaves gaps in which the device is not
listed, or to pass a `weaveTimeout` of `Duration.INFINITE`, which never returns while alone and silences the
formation dump.
**Primitive:** `weaveReturns = NwWeaveReturn.AtOnce` on `appleNwLoom`, `desktopNwLoom` or `androidNwLoom`
(`:kuilt-nw`, `:kuilt-nw-sockets`), for example `appleNwLoom("_kuilt._tcp", roomCode, weaveReturns = NwWeaveReturn.AtOnce)`:

<!-- verbatim from kuilt-nw/src/commonSamples/kotlin/us/tractat/kuilt/nw/samples/NwLoomSamples.kt#openALobbyAlone -->
```kotlin
// Returns with nobody else there: `peers` is this device alone and the state is Weaving, until somebody comes.
// Nothing times out. When the lobby ends, close the seam, then the loom: on a desktop or an Android phone
// only the loom's close gives back its sockets and threads.
return lobbyLoom.host(Pattern("lobby", roomKey = roomCode))
```

The seam goes on advertising and accepting, and turns `Woven` when the first peer arrives. A peer whose own loom
keeps the default still returns once it has reached this one, so only the device that may be first needs the
option. The weave timeout still bounds the wait for a previous session to finish closing.

## A WebSocket server with many clients

**Intent:** your server calls `nextLink()` in a loop, or runs several such loops, and clients on a slow
network time out, or two silent ones shut everybody else out.
**Primitive:** `KtorServerLoom.links()` (`:kuilt-websocket`, JVM and Android), a `Flow` with one `Seam` for
each client that connects. For a `Room` for each client, `KtorRoomHost` does the same.

<!-- verbatim from kuilt-websocket/src/jvmTest/kotlin/us/tractat/kuilt/websocket/ManyClientsAtOnceTest.kt -->
```kotlin
loom.links().collect { seam ->
    launch { seam.incoming.collect { } }
}
```

`nextLink()` greets one client at a time, and a greeting takes a round trip, or 10 s for a client that says its
`Hello` and then nothing. A client waits 10 s in all. `links()` greets them side by side.

**Give each seam a coroutine of its own.** While the block is busy, no other client is taken, and one that waits
10 s is turned away. Close the seams you are given: `links()` closes only those it never gave you.

**Collect it once.** A second collector is not refused, and each client goes to one of the two.

**Set `maxFrameSize` in your own `install(WebSockets)`**, at the largest message you expect. Ktor sets no limit
by default, and one frame header then makes the server hold as much memory as it names.

## A cancelled dial

**Intent:** you are opening a WebSocket with Ktor's `webSocketSession`, or you wrote a wrapper to stop
what it leaks, or the far end still sees you connected after you cancelled the join.
**Primitive:** `HttpClient.ownedWebSocketSession(url) { … }` (`:kuilt-websocket`, every target). It
takes the same arguments and returns the same session. `KtorClientLoom`, `KtorMeshClientLoom` and
`voterMeshOverWebSockets` all dial through it, so reach for it only when you open a session yourself.

<!-- verbatim from kuilt-cluster/src/jvmAndAndroidMain/kotlin/us/tractat/kuilt/cluster/WebSocketVoterMesh.kt -->
```kotlin
dial = { _, peer -> WebSocketConnection(httpClient.ownedWebSocketSession(dialUrlByPeer.getValue(peer))) },
```

Ktor runs the handshake on the client's own scope and only waits for it, so cancelling ends the wait
and the handshake carries on. When it finishes, the socket stays open with nothing holding it, until
the session ends from outside or the `HttpClient` closes. Measured on real sockets: the far end saw no
close within 15 s, on CIO, OkHttp and Darwin alike. Here a cancel mid-handshake aborts the request on
CIO and Darwin, and a cancel landing as the session arrives gives that session a normal close. Only a
return makes the session yours.

**Pick CIO or Darwin if a far end might never answer.** OkHttp does not abort a dial. After a cancel
its socket waits on OkHttp's read timeout, about 10 s by default, and with `readTimeout(0)` it was still
open at 30 s. A far end that answers late gets a finished upgrade and then a `1011` Close frame. kuilt
cannot reach that socket. Darwin has one narrow exception: an answer written right behind the cancel,
on the first dial of a process, can beat it. The function's KDoc has the numbers.

Two failures change shape too. A closed `HttpClient` with no session left on it throws `IOException`,
where Ktor's call hangs forever. With another session still open, its job stays active and the dial
simply goes ahead: on CIO and OkHttp it reached the far end and returned a session. And a cancellation
that is not yours arrives as `IOException` rather than cancelling you.

It does not put a clock on the dial, and an `HttpClient` closed during one does not end it. Bound the
dial with a timeout around the call, which is an ordinary cancel. `install(HttpTimeout)` will not do it:
Ktor turns the request timeout off for a WebSocket request, and a socket timeout also kills a healthy
session that has gone idle.

The same promise is what `Loom.weave` asks of any fabric: see its KDoc if you are writing one.

## Proving the device's key on every dial

**Intent:** a server wants to know which device is knocking before a room starts, and the request
carries nothing but a URL: a browser's WebSocket upgrade, or a plain HTTP call. You are about to put
a signed token in the query, cache one proof for the life of the app, or read the issuer or the
origin to sign for out of the server's answer.
**Primitive:** `DeviceProofDialer` (`:kuilt-websocket`, every target), passed to `KtorMeshClientLoom`
or `KtorClientLoom` as the `weft`. Each `dialContext(url)` call fetches a fresh nonce, signs a
`DeviceProof` for the origin and path of `url` with the device's own key, and answers the
`WebSocketDialContext` that carries it as `kuilt-proof`, with the named issuer's pass as
`kuilt-pass`.

<!-- verbatim from kuilt-websocket/src/commonSamples/kotlin/us/tractat/kuilt/websocket/WebSocketSamples.kt#sampleDeviceProofDialer -->
```kotlin
internal suspend fun sampleDeviceProofDialer() {
    // The device, and the pass the board's host gave it last time.
    val store = InMemoryDeviceKeyStore()
    val host = DeviceKey.generate()
    store.keepGrant(Grant.issue(host, store.deviceKey().id, GrantScope.AnyRoomOfIssuer, issuedAt = 0, notAfter = Grant.NO_EXPIRY))

    // The app names the host whose pass to show; the server never gets to choose it.
    // fetchNonce is a GET to the server's nonce route, base64url-decoded; here it is canned.
    var fetched = 0
    val dialer = DeviceProofDialer(store, issuer = host.id, roomId = "board-1") { _ ->
        fetched++
        "nonce $fetched".encodeToByteArray()
    }

    // Wire it in as the loom's weft, so every dial, reconnects too, proves the key afresh:
    //   KtorMeshClientLoom(httpClient, weft = { dialer.dialContext("wss://boards.example/board") })
    val first = dialer.dialContext("wss://boards.example/board")
    val second = dialer.dialContext("wss://boards.example/board")
    check(fetched == 2) // one nonce per dial: a replayed proof would be refused

    // The proof names the origin and path dialled, wss as https, and the device's own key.
    val proof = checkNotNull(DeviceProof.decode(DeviceProofDialer.WIRE_BASE64.decode(first.queryParams.getValue("kuilt-proof"))))
    check(proof.audience == "https://boards.example" && proof.resource == "/board")
    check(proof.subject == store.deviceKey().id && proof.isSignedBySubject())
    check("kuilt-pass" in second.queryParams) // and the host's pass rides beside it
}
```

The server spends each nonce once, so a proof that is reused is refused: a reconnect to the URL used
last would replay itself. That is why it is a weft, which the loom runs on every dial, and never a
value baked into the URL. The audience is the origin of the URL you pass, `ws` as `http` and `wss` as
`https`, never anything the server sends. So a hostile server relaying a real one's nonce gets a
proof made out to itself. The issuer is the app's to name, from the pass it was given, so a server
cannot fish for another host's pass. Pass the URL the loom dials: each of kuilt's WebSocket client
looms refuses a dial whose proof names another origin or path than the advertisement's URL, before
the upgrade, so a hostile advertisement is sent neither the proof nor the pass. Pass its path already percent-encoded, `/board/caf%C3%A9` and never
`/board/café`: the proof names the path as written and the server checks the path as sent, so
`dialContext` refuses a path an engine would re-encode or normalise. It refuses a URL with a fragment
too, even an empty `#`: the proof rides in a query appended after the URL, so it would land in the
fragment, which a client never sends. The server's half is the next section.

## Checking a device's key at the server

**Intent:** your Ktor server must answer the dialer above: serve it nonces, check the proof on a
plain request, and put the proven key on a hub link before the link joins the mesh. You are about
to write a `GET` that hands out random tokens, read `kuilt-proof` out of the query by hand, check
the proof in a route plugin before the upgrade, or ask an `AdmissionPolicy` about a hub newcomer.
**Primitive:** `KtorDeviceProof` (`:kuilt-websocket`, JVM and Android), all over one
`DeviceProofGate`: `Route.deviceProofNonce(gate)` serves nonces at `KtorDeviceProof.NONCE_PATH`,
`ApplicationCall.deviceProof(gate)` answers the gate's verdict, and
`KtorDeviceProof.principal(gate, newcomer)` is the `principalExtractor` a hub link is attested by.

<!-- verbatim from kuilt-websocket/src/jvmTest/kotlin/us/tractat/kuilt/websocket/KtorDeviceProofTest.kt#aGoodUpgradePutsTheProvenKeyOnTheHubRoster -->
```kotlin
val source = KtorConnectionSource(
    application,
    HUB_PATH,
    principalExtractor = KtorDeviceProof.principal(server.gate, { newcomers += it; false }, server.wall),
)
application.routing { deviceProofNonce(server.gate) }
```

A plain request asks for the verdict itself, and answers a refusal with its `refusalStatus`: 400
for `Malformed`, 503 for `Overloaded`, 401 for the rest. A `null` verdict means the request carried
no proof at all, so look for another credential.

<!-- verbatim from kuilt-websocket/src/jvmTest/kotlin/us/tractat/kuilt/websocket/KtorDeviceProofTest.kt#anHttpCallAnswersEachStatusInTheTable -->
```kotlin
get(BOARD_PATH) {
    val verdict = call.deviceProof(server.gate, server.wall)
    when (val status = verdict?.refusalStatus) {
        null -> call.respondText(verdict?.toString() ?: "no proof", status = HttpStatusCode.OK)
        else -> call.respondText(verdict.toString(), status = status)
    }
}
```

Your own gate can read the proof before the upgrade and the hub read it again: every read of one
call gives the first verdict, as long as both use the same `DeviceProofGate` and the same clock. Do
not carry a verdict from one to the other by hand. The same proof on another call is `Replayed`.

The extractor attests a key whose pass is `GrantVerdict.Valid`, a device the server knows. Every
other proven key is a newcomer, a revoked one included, and `newcomer` decides it: admit or refuse,
with no pass promised, since a hub link has no `Welcome` to carry one back. An app that lets in only
devices it knows answers `{ false }`. Give the route and the check one gate, so the route cannot
serve nonces the check never accepts. A pass that does not decode is refused as `Malformed`, never
read as absent. The proof is checked for the path the request came in on, so mount the source at
the path the device dials.
The `clock` argument on `principal` and `deviceProof` is a test hook for driving a pass's expiry;
production passes none and gets the system clock.

## A hub that proves a persona

**Intent:** a device dials your hub as one of a persona's devices, and the link should carry the
persona as well as the key. You are about to read the first WebSocket frame in your accept handler,
parse statements out of it by hand, or put a bare persona id on the link.

**Primitive:** `KtorConnectionSource`'s session-aware constructor with the session-aware
`KtorDeviceProof.principal(gate, newcomer, graphFrameTimeout, judgements)` (`:kuilt-websocket`, JVM
and Android). A device whose proof names a persona sends the persona's statements as its first frame,
an empty list when the hub holds the persona already. The accept reads that one frame, has the gate
judge the claim, and answers a `HubLinkAcceptance`: `Attest`, `Unattested`, or `Close` with a
`HubCloseCode`.

<!-- verbatim from kuilt-websocket/src/jvmTest/kotlin/us/tractat/kuilt/websocket/KtorPersonaHubAcceptTest.kt#personaSource -->
```kotlin
fun personaSource(
    app: ApplicationTestBuilder,
    path: String,
    graphFrameTimeout: Duration = 30.seconds,
    judgements: Semaphore = this.judgements,
    newcomer: suspend (GrantPresenter) -> Boolean,
): KtorConnectionSource = KtorConnectionSource(
    app.application,
    path,
    DEFAULT_PING_PERIOD,
    KtorDeviceProof.principal(gate, newcomer, graphFrameTimeout, judgements, wall),
)
```

The principal is `HubPrincipal.of(presenter)`: `Principal(key.value)` for a device dialling as
itself, exactly as before, and `<persona id>/<did:key>` for a persona's device. `HubPrincipal.parse`
reads either back as a `GrantPresenter`, and `null` for any string it did not write. `newcomer` is
asked about a `GrantPresenter`, so an app sees which persona a pass-less device proved. The
request-only `principal(gate, newcomer)` cannot read the frame, so it leaves a persona claim
unattested rather than attesting the bare key. The wait for the frame is required: a link that
sends nothing is closed with `GraphTimeout`. A refused proof that names a persona is closed with
`PersonaUnproven`, so the dialer is not left to the mesh's drop, unless the hub refused it for being
full of spent nonces (`Overloaded`): that one is closed `Busy`, since nothing about the device was
judged.

`judgements` is one `Semaphore` for the whole hub: how many persona claims it judges at once. A
stranger's graph can cost about a thousand signature checks, so the permits are what keep a flood
of them from taking every core. A link's wait for a permit counts against `graphFrameTimeout`, and a
link whose frame came but whose permit did not is closed `Busy`, so its dialer backs off.

The source lowers the session's frame limit to the graph frame's bound while it decides a link, so
Ktor refuses a longer frame before buffering it, and restores the host's limit before the mesh reads
the link. Everything the mesh reads is bounded by the host's limit alone, and Ktor's default is
none: set your own `maxFrameSize` when you install `WebSockets`, at the largest frame your mesh
sends.

## Dialling a hub as a persona

**Intent:** the device side of the section above. The app lets a person act as one of several
personas, and each should reach the hub as itself. You are about to send the persona's statements as
a first frame by hand, build a new loom per persona, present whichever pass the store holds, or read
"the handshake ran out of frames" as the hub's answer.

**Primitive:** `KtorHubLinkLoom` (`:kuilt-websocket`, every target) with
`DeviceProofDialer.hubDialContext(url, actAs, label)` as its `weft`. Each dial reads `actAs` afresh:
`ActAs.Device` proves the device's own key, as `dialContext` does, while `ActAs.Persona` proves the
persona's key on this device with a proof naming the persona, and the link sends the persona's
statements first, an empty list included. The link's peer id is `KeyedPeerId(key, label)`, so each
persona is its own peer on the hub.

<!-- verbatim from kuilt-websocket/src/commonSamples/kotlin/us/tractat/kuilt/websocket/HubDialSamples.kt#samplePersonaHubDial -->
```kotlin
internal suspend fun samplePersonaHubDial(store: DeviceKeyStore, personas: PersonaStore) {
    // A device with a persona of its own; the app chooses, per dial, who to dial as.
    val work = ActAs.Persona(personas.mint(Random(1)), personas)
    var actAs: ActAs = work
    val host = DeviceKey.generate()
    val dialer = DeviceProofDialer(store, issuer = host.id, roomId = "board-1") { "a fresh nonce".encodeToByteArray() }

    // Wire it in as a KtorHubLinkLoom's weft: each weave reads actAs, so switching persona needs no new loom.
    //   KtorHubLinkLoom(httpClient, dispatcher, weft = { dialer.hubDialContext(url, actAs, label = "tab-1") })
    // The loom dials only the URL the proof names: an advertisement naming any other is refused.
    val dial = dialer.hubDialContext("wss://boards.example/board", actAs, label = "tab-1")

    // The proof is the persona's key on this device, naming the persona; the id is under that key.
    val wire = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).decode(dial.dialContext.queryParams.getValue("kuilt-proof"))
    val proof = checkNotNull(DeviceProof.decode(wire))
    check(proof.subject == work.persona.key.id && proof.persona == work.persona.id)
    check(dial.peerId == KeyedPeerId(work.persona.key.id, "tab-1").peerId)
    check(dial.sendsPersonaGraph) // the persona's statements go first on the link, before the Hello

    // Dialling as the device itself is the same call: its own key, no persona, no first frame.
    actAs = ActAs.Device
    check(!dialer.hubDialContext("wss://boards.example/board", actAs, label = "tab-1").sendsPersonaGraph)
}
```

The pass a persona dial presents is the named issuer's newest pass to that persona or to its key on
this device, for this room: never the device's own pass, another persona's, or one a persona issued.
A hub that closes the link with a `HubCloseCode` makes `weave` throw `HubLinkRefusedException`, whose
`code` says what to do: `Busy` judged nothing, so back off and dial again; `PersonaUnproven` is worth
one fresh dial, since a stale or foreign nonce or a skewed clock ends there too; `GraphMalformed` and
`GraphTooLarge` will fail the same way again. A 1009 close on a dial that sent a graph is
`GraphTooLarge`. A hub that cannot read the graph frame drops the link with nothing a dialer can tell
from a later drop, so `weave` may return a seam that is already torn, and the persona's key never
reaches its roster. One on the request-only accept attests nothing for a persona's proof; one from
before personas attests the bare key at the upgrade, and only the graph frame going first keeps the
link off. The loom dials only the URL its proof names, and refuses any other before the upgrade.
`KtorMeshClientLoom` stays the loom for one fixed peer id; a hub sends its codes to persona dials
only, so it reads none.

## A hub id only its own key can claim

**Intent:** your hub knows which device key each link proved, and you are about to write a
`LinkAdmission` that compares the principal with the id the link announced, a prefix check on a
string, or a map from key to the ids it may use. Or a link signed in as one device announced
another device's id and took its traffic.

**Primitive:** `KeyedPeerId` and `LinkAdmission.keyed()` (`:kuilt-websocket`, every target). A keyed
id is `<did:key>/<label>`: the device's key, then a label of its own choosing, one per tab.
`LinkAdmission.keyed()` admits a link only when its principal names a key, `Principal(key.value)`
or a persona device's `HubPrincipal`, and the id it announced is a `KeyedPeerId` under that same key.
The id binds to the key, never the persona, so another device of the persona cannot take it.

<!-- verbatim from kuilt-websocket/src/commonSamples/kotlin/us/tractat/kuilt/websocket/KeyedPeerIdSamples.kt#sampleKeyedPeerId -->
```kotlin
internal suspend fun sampleKeyedPeerId() {
    // A device names each of its tabs under its own key, one label per tab.
    val device = DeviceKey.generate()
    val tab = KeyedPeerId(device.id, "tab-1")
    check(tab.peerId.value == "${device.id.value}/tab-1")

    // The hub reads the key back out of the id the link announced.
    check(KeyedPeerId.parse(tab.peerId) == tab)

    // A keyed hub admits a link only when the key its link proved is the key the id sits under.
    // Pass it as the `admission` of `hubMesh` or `hostedOverlay`.
    val admission = LinkAdmission.keyed()
    val proven = Principal(device.id.value)
    check(admission.admit(proven, tab.peerId))
    check(admission.admit(proven, KeyedPeerId(device.id, "tab-2").peerId)) // a second tab joins too

    val anotherKey = Principal(DeviceKey.generate().id.value)
    check(!admission.admit(anotherKey, tab.peerId)) // another key cannot take this device's id
    check(!admission.admit(null, tab.peerId)) // nor can a link that proved no key
    check(!admission.admit(proven, PeerId("tab-1"))) // and an id under no key is refused
}
```

The check runs where every `LinkAdmission` runs: after the Hello, before the mesh's
duplicate-link tiebreak. So a link under another key is closed before it can win that tiebreak and
displace the live link. Under `LinkAdmission.AcceptAll` it would, by sending a nonce that sorts first.

A label is never empty and never contains `/`, and the constructor refuses one that does, so an id
splits back into its key and label one way only. `KeyedPeerId.parse` reads the key with
`DidKey.parse`, so it checks the point is on the curve too, and `parseOrNull` answers `null` for an
id that is not keyed.

Keyed ids are for hub links, and a room's host checks no id against a key. A room acting as a
persona over a `KtorHubLinkLoom` built with `keyedHub = true` presents one anyway, its per-room id
as the label (`TransportCapability.keyedPeerIds`). It is the app's call because a loom cannot see
a hub's admission before it dials, and it costs something: on a mesh hub every spoke sees every
other spoke's id, so one key under two labels ties a persona's rooms there together. Two tabs acting
as one persona derive one such label, so give each tab's room factory its own instance name,
`SeamRoomFactory(…, instance = tabId)`, as the `tab-1`/`tab-2` labels above do for a device; see
"Two tabs, or two processes, as one persona in one room" in `session.md`. The principal must be the key a
link proved when it was accepted, not one the link asserts: on a hub with no such proof, every
principal is `null` and `keyed()` refuses every link.

On a Ktor hub the whole path is three arguments: `KtorDeviceProof.principal(gate, newcomer)` as the
`KtorConnectionSource`'s `principalExtractor`, `LinkAdmission.keyed()` as `hostedOverlay`'s
`admission`, and on the device a `KtorMeshClientLoom` with `selfPeerId = KeyedPeerId(key, label).peerId`
and `weft = { dialer.dialContext(url) }` over a `DeviceProofDialer`. `KeyedHostedOverlayTest` in
`:kuilt-websocket` runs exactly that. It binds ids on a `Mesh` hub only: a `MuxServerLoom`'s rooms
take no `LinkAdmission`, and their `RoomAuthorizer` never sees a principal, so keyed ids bind
nothing there. What such a hub does by itself is refuse a connected peer's id to a link attested as
another principal, or as none, until that peer's link ends; see `RoomHubSeam`.

## Sending to yourself

**Intent:** loop a frame back to your own peer — replay your own move locally, feed your own replicator, treat "everyone" uniformly by iterating `peers` and sending to each.
**Primitive:** `Seam.broadcast` / `Room.broadcast`. **Not** `sendTo(selfId, …)`, which throws `IllegalArgumentException` on every fabric.

`broadcast` is the loop-back surface; `sendTo` names *another* peer. The refusal is deliberately not `PeerNotConnected` — `selfId` **is** in `peers`, always, so reporting the peer as absent would state something false and push a caller into reconnecting over what is really a bug in its own addressing.

The trap is the uniform loop. `peers` includes you, so `peers.value.forEach { seam.sendTo(it, frame) }` sends to yourself on the first or last iteration, and before #2428 what happened next depended on which fabric you were on — a 2-peer link delivered the frame to the *other* peer and reported success. Filter, or broadcast:

<!-- verbatim from kuilt-core/src/commonSamples/kotlin/us/tractat/kuilt/core/AgentCookbookSamples.kt#sendToEveryoneElseSample -->
```kotlin
// Wrong — `peers` includes selfId, so this self-sends:
//     seam.peers.value.forEach { seam.sendTo(it, frame) }
// Either filter…
seam.peers.value.filter { it != seam.selfId }.forEach { seam.sendTo(it, frame) }
// …or just broadcast, which is what "everyone else" means at this layer.
seam.broadcast(frame)
```

Order matters if you are catching: the `Torn` check runs first, so a self-send on a closed seam is a `SeamTorn`, not this. Pinned for every fabric by `SeamConformanceSuite.sendToSelfIsRefused`.

## Payload limits

**Intent:** pick a chunk size for a big payload — or explain a `FrameTooLargeException` that appears only after somebody drops out.
**Primitive:** `Room.channel("blob")` (`:kuilt-session`) and the returned `Seam.maxPayloadBytes` (`:kuilt-core`). Send arbitrary chunks through the channel, each of 64 KiB or the budget, whichever is less. The budget already subtracts the channel header.

`null` means **unknown, not unbounded** — the honest answer from a fabric that names no ceiling. A non-null value is a promise: a payload that size or smaller will not be refused for being too big, *whatever route the frame takes*.

**It is the largest frame, and not a good size for a chunk.** Everything behind a frame waits for the whole of it. At 200 KiB/s a frame of 16 MiB takes 80 s, and nothing else gets through in that time. A room keeps a peer whose bytes still arrive, but not for more than 10 minutes with no whole frame. That is too short for 16 MiB below 27 KiB/s. On a link with `Paced` the budget is the largest frame that the far end takes in, and at most 16 MiB, or one message of this end's transport where that is more. So two browsers have 16 MiB, though one browser message is far smaller.

"Whatever route" is the whole point. On a star, a spoke's frame reaches only the host, so once the roster diverges from what the transport can address the payload is wrapped in a relay envelope and forwarded — and the wrapper costs bytes. The budget holds them back **unconditionally**, even while no relay is in use, because routing flips the instant a member enters its reconnect window: a limit that moved with the route would be a trap for a caller that checked it and then sent. A `room.channel(id)` view reports a further-reduced budget, since its own framing costs bytes too.

Every layer that wraps a seam answers the same way, so read the budget off the seam you actually hold rather than the fabric at the bottom. A `MuxSeam`/`NamedMux` channel view subtracts its channel header; a `CompositeSeam` reports the tightest of its **live** plies less its own envelope, so the number moves as plies attach and detach; a tiered union reports the tighter of its two tiers; a gossip overlay subtracts its relay header even on the `sendTo` route that does not pay it. Where several routes are folded, a member that names no ceiling is skipped rather than collapsing the answer — a bond of one bounded and one unknown transport is still bounded by what it does know — and `0` is a real answer, not a bug: it means the framing above you has eaten the whole ceiling underneath.

The number is a **promise, not the refusal threshold** — refusal is measured on the frame that actually goes on the wire, so a payload above the budget that still fits (a direct send, where no envelope is applied) is delivered rather than rejected. Stay within the budget anyway: it is the only number that holds whichever route the frame takes.

It is also **a reading, not a lease.** Route-independent is not the same as time-independent: a mesh reports the minimum across its live links, so a peer attaching over a tighter transport lowers the number under you. Re-read it per send rather than once per batch.

When a frame genuinely will not fit, each call keeps its own contract: `sendTo` raises `PayloadTooLarge` (addressed sends report), `broadcast` drops it with a debug log (it is lossy-without-error by contract). Neither lets the fabric's own oversize error out.

A `Quilter` write is one frame too, and `Quilter` refuses one that is over the budget: `apply` and `mutate` throw `WriteTooLarge` (`frameBytes`, `limitBytes`) with nothing changed. Split the change, or replicate a reference to the blob. Don't catch it and retry the same write. The budget can fall when a peer joins, and a write accepted just before is then only a warning in the log, as is a whole state that has outgrown it.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/AgentCookbookSamples.kt#chunkToTheRoomsBudgetSample -->
```kotlin
val ch = room.channel("blob")
var start = 0
while (start < blob.size) {
    // Re-read per chunk, not once for the loop: the budget is a reading, not a lease. On a mesh
    // it is the minimum across live links, so a peer attaching over a tighter transport lowers
    // it under you mid-blob. null means "this fabric names no ceiling" — unknown, not
    // unbounded; floored at 1 because the budget is legitimately 0 on a fabric whose ceiling is
    // under the relay and channel reservations.
    // And no more than 64 KiB, whatever the budget is. Everything else waits behind the frame
    // before it, so one of 16 MiB on a slow link would hold it all up for minutes.
    val chunk = minOf(ch.maxPayloadBytes ?: DEFAULT_CHUNK_BYTES, LARGEST_CHUNK_BYTES).coerceAtLeast(1)
    val end = minOf(start + chunk, blob.size)
    // Index arithmetic, not `asSequence().chunked()` — the latter boxes every byte and builds
    // an ArrayList<Byte> per chunk. On a blob big enough to need chunking that is the point.
    // A frame that will not fit the wire makes sendTo report PayloadTooLarge (addressed sends
    // do) while broadcast drops it with a log (lossy by contract) — neither surfaces the
    // fabric's own oversize error. A chunk within the budget fits on every route.
    ch.sendTo(peer, blob.copyOfRange(start, end))
    start = end
}
```

## Long-lived pumps

**Intent:** collect a flow for the life of a session — a peer's state, a roster, an inbound frame stream — without one throw ending the *collector* rather than the item. Don't write `flow.onEach { try { … } catch (…) { … } }.launchIn(scope)`.
**Primitive:** `Flow.pumpIn(scope, onFailure, name) { … }` (`:kuilt-core`), where `onFailure` returns a `PumpVerdict`.

There are **two** ways such a collector dies and a hand-written `try` only covers one. `onEach { … }.launchIn(scope)` desugars to `scope.launch { flow.onEach { … }.collect() }`, so your `try` sits *inside* the collector: it sees what the body throws and never sees a throw raised by the **flow itself**, which ends the flow and escapes the `launch` entirely. On Kotlin/Native that escape is not a dead coroutine, it is a dead **process** — an unhandled coroutine exception reaches the runtime's default handler and aborts, and a `SupervisorJob` is the mechanism rather than the protection. `pumpIn` is one call owning both halves for exactly that reason, and `PumpFailure.ITEM` / `PumpFailure.UPSTREAM` tells your handler whether the pump survived.

It also settles the cancellation question you would otherwise get wrong: `runCatchingCancellable` discriminates on *type*, which cannot tell your own cancellation from a `CancellationException` a callee minted (a consumer's `withTimeout` inside `sendTo`). Rethrown from a pump, that one **cancels it silently** — no report, no stack trace. `pumpIn` uses `currentCoroutineContext().ensureActive()`, which decides it at runtime; cancelling your scope still cancels the pump.

`onFailure` also decides whether the pump goes on. Return `PumpVerdict.CONTINUE` when each item stands alone, so one that failed is no reason to stop. Return `PumpVerdict.STOP` when items build on each other, so applying the next one on top of a half-applied step would be worse than stopping. A stop ends this pump before the next item: nothing more is reported, the scope is untouched, and the pump's `Job` completes normally once the flow lets the stop through. A flow that catches it around `emit` never reaches the body again, but the pump ends only when that flow does or its scope is cancelled, as with `take`. Don't stop a pump from its own `onFailure` by cancelling the `Job` that `pumpIn` returns. When the first item runs inside the `pumpIn` call, under `UNDISPATCHED` or an immediate dispatcher, that `Job` does not exist yet, and the pump consumes the item you meant to stop before. If `onFailure` itself throws, the pump continues: a pump stopped by its own logger would be a dead pump nothing reported.

An `Error` is the one throw `pumpIn` does not absorb. One raised by the body, by the flow or by `onFailure` itself is rethrown and never reported, so the pump's `Job` fails with it. An `Error` means the process, not the item, is in trouble, and a handler can only log it and carry on.

`name` is **required**, and it is not decoration. `launchIn` keeps the `onEach` lambda out of the suspended continuation chain, so every pump of this shape parks at the same frame with no library frame in its stack at all — a coroutine dump renders your whole pump set as one indistinguishable blob, which looks the same whether they are healthy or one of them is wedged. `pumpIn` attaches the name as a `CoroutineName` on the launch, so anything reading `CoroutineInfo.context` can attribute a parked pump to the pump it belongs to. Make it distinct **per pump instance**, not per call site: where several pumps of one kind run side by side, qualify it (`"room-peers[$roomId]"`) so a census can group by kind and still name the instance.

If the pump must be listening before `pumpIn` returns, pass `start = CoroutineStart.UNDISPATCHED`. By default the pump has not yet subscribed when the call returns, so a hot flow with no replay drops anything emitted in that gap — a reply a peer sends the instant it reads your hello, say. `UNDISPATCHED` runs the pump in your frame up to its first suspension, which for a `SharedFlow` is after it subscribes. It is only as good as that first suspension: a flow that suspends before it subscribes to its source is still not listening when the call returns.

<!-- verbatim from kuilt-core/src/commonSamples/kotlin/us/tractat/kuilt/core/PumpInSamples.kt#samplePumpIn -->
```kotlin
// A consumer-authored flow that hands over one item the body cannot apply, and then fails outright.
val updates = flow {
    emit("apply-me")
    emit("i-will-not-apply")
    error("…and then the flow itself gave up")
}

val pump = updates.pumpIn(
    scope = backgroundScope,
    // ITEM: that update was lost, the pump lives. UPSTREAM: the pump is over — say so, loudly.
    onFailure = { half, _ ->
        reported += half
        // Each update stands alone, so one that failed is no reason to stop applying the rest.
        PumpVerdict.CONTINUE
    },
    // What a coroutine census calls this pump when it is the one that wedged.
    name = "sample-updates",
) { update ->
    if (update == "i-will-not-apply") error("this update could not be applied")
    applied += update
}
pump.join()
```

A pump whose items build on each other stops at the first one that fails:

<!-- verbatim from kuilt-core/src/commonSamples/kotlin/us/tractat/kuilt/core/PumpInSamples.kt#samplePumpInStop -->
```kotlin
// Deltas, not whole values: each one only makes sense on top of every delta before it.
val deltas = flowOf(+5, -99, +3)

val pump = deltas.pumpIn(
    scope = backgroundScope,
    // The ledger is now missing a step, so every later delta would be applied to the wrong total.
    onFailure = { _, _ -> PumpVerdict.STOP },
    name = "sample-ledger",
) { delta ->
    require(delta > -10) { "this delta could not be applied" }
    ledger += delta
}
pump.join()
```

### When the next item should cancel the last one's work

**Intent:** the body holds something until it is cancelled, or runs for longer than its item stays true: replicators bound to one round of a game, a countdown to a deadline that can move. `pumpIn` runs its items one after another, so it would never reach the second round. Don't reach for `collectLatest`, and don't put `mapLatest` in front of `pumpIn`.
**Primitive:** `Flow.pumpLatestIn(scope, onFailure, name) { … }` (`:kuilt-core`).

`mapLatest` in front of `pumpIn` loses both guarantees. A throw from the body arrives as `UPSTREAM` and ends the pump. A `CancellationException` that a callee inside the body threw is swallowed with no report at all, and `collectLatest` has that hole too. `pumpLatestIn` reports both as `ITEM`, and waits for the next item.

The next item cancels the running body **and waits for it to end**, so the old body's `finally` has completed before the new body's first statement. A body can release there what the next one is about to acquire. A body that is slow to clean up holds the next item back for that long.

A replaced item is not a failure, and nothing it throws is reported. `PumpVerdict.STOP` ends the pump even while the flow is idle, without waiting for another item. The rest is `pumpIn`'s: `onFailure` and `name` are required, `start` means the same, and an `Error` is never absorbed.

<!-- verbatim from kuilt-core/src/commonSamples/kotlin/us/tractat/kuilt/core/PumpInSamples.kt#samplePumpLatestIn -->
```kotlin
val screen = mutableListOf<String>()

// Ten seconds on the clock, and then the deadline moves: only two are left.
val secondsLeft = flow {
    emit(10)
    delay(1_500.milliseconds)
    emit(2)
}

val pump = secondsLeft.pumpLatestIn(
    scope = backgroundScope,
    // A countdown that failed is no reason to ignore the next deadline.
    onFailure = { _, _ -> PumpVerdict.CONTINUE },
    name = "sample-countdown",
) { seconds ->
    try {
        for (left in seconds downTo 1) {
            screen += "$left"
            delay(1.seconds)
        }
        screen += "time's up"
    } finally {
        screen += "cleared"
    }
}
pump.join()

// The first countdown got as far as 9, and cleared the screen before the second one drew on it.
assertEquals(listOf("10", "9", "cleared", "2", "1", "time's up", "cleared"), screen)
```

## A seam's terminal state

**Intent:** publish your fabric's `SeamState` when two different threads write it — a transport callback promoting `Weaving → Woven`, and `close()` latching the terminal `Torn`.
**Primitive:** `SeamStateGate` (`:kuilt-core`).

A `Seam` has **two** state writers and they are genuinely concurrent: the promotion runs on whatever thread your transport calls back on (a JNA trampoline, MC's private delegate queue, a socket reader), while `close()` runs on the consumer's. So this, which is what everyone writes, is a **check-then-set**:

```text
if (_state.value is SeamState.Weaving) _state.value = SeamState.Woven   // ← read and write are not atomic
```

A tear landing between that read and that write is stamped over with `Woven`. It is **permanent**, not transient: the spool is closed, `incoming` has completed, `peers` has collapsed, and both writers have retired, so no later emission can correct it. Every consumer on `state.first { it is Torn }` hangs forever, and a factory that frees its seam slot on `Torn` never frees — so no later `weave()` succeeds either.

**A `closed` flag does not fix it.** The flag read and the flow write are still two steps, so a callback can read `closed == false`, be preempted by a complete `close()`, and resume into the same clobber. Check-a-flag-then-write *is* the race. This is not hypothetical: four fabrics hand-rolled a latch while this type was `internal`, and three wrote precisely that shape (#1803).

`update` no-ops once `tear` has latched, and `tear` returns `true` for exactly one caller — so it **replaces** your single-shot atomic rather than sitting beside it. Publish `Torn` through `tear`, never `update`: `update` refuses it, because a `Torn` published without latching is the same bug through the front door.

<!-- verbatim from kuilt-core/src/commonSamples/kotlin/us/tractat/kuilt/core/SeamStateGateSamples.kt#sampleSeamStateGate -->
```kotlin
val gate = SeamStateGate(SeamState.Weaving)

// The transport callback's promotion. Unconditional: `Woven` over `Woven` conflates, and once
// the gate has latched it cannot land at all — so no `if (state.value is Weaving)` guard, which
// was never a promotion rule but the read half of a race.
gate.update(SeamState.Woven)
assertIs<SeamState.Woven>(gate.state.value)

// The close decision. Single-shot: `true` for the one winning caller, so this IS the seam's
// terminal latch and it needs no separate `closed` atomic beside it.
assertTrue(gate.tear(CloseReason.Normal))
assertEquals(false, gate.tear(CloseReason.RemoteRequested), "a second tear loses; the first reason stands")

// The whole point: a promotion still in flight when the tear landed. Before the gate this write
// stamped `Woven` over the terminal `Torn` — permanently, because both writers then retire and
// every `state.first { it is Torn }` waiter hangs forever.
gate.update(SeamState.Woven)
assertIs<SeamState.Torn>(gate.state.value)
```

**Two shapes genuinely do not need it**, and churning them onto the gate buys nothing: one shared mutual-exclusion primitive covering *every* write to the flow (`NwSeam`'s two writers, the live one and the terminal latch, both take its own lock), and a single-threaded target, where nothing can run between the read and the write (a seam that exists on wasmJs only).

### A send that a torn seam refused

**Intent:** drop a send because the seam is over, and still let a programming error reach you.
**Primitive:** `SeamTorn` (`:kuilt-core`).

Every kuilt seam refuses `broadcast` and `sendTo` after its tear with `SeamTorn`, a subclass of `IllegalStateException`. Catch that type:

```text
try { seam.sendTo(peer, bytes) } catch (torn: SeamTorn) { /* the link is over; drop it */ }
```

**Don't catch `IllegalStateException` and read `state` to learn which it was.** The two can disagree. A seam that sits over others, such as a tiered or a resumable one, passes on the refusal of the link it sent on. By the time you look, it can be `Woven` again on another link, and the tear looks like a bug (#3048). So the type says why this send failed, and `state` says whether your own seam is over.

A cancellation is an `IllegalStateException` as well, which is one more reason to catch the narrow type.

**Writing a seam?** Throw `SeamTorn` yourself. `SeamConformanceSuite.sendOnTornSeamThrows` asks for it, and `SingleSeamConformanceSuite` asks a wrapper to keep it. A fabric built on a `Connection` has it from the kit.

## Who a seam can reach

**Intent:** publish your fabric's `peers` when a transport callback can add a peer while `close()` is emptying the list. The callback that comes last would leave a dead seam naming peers for ever.
**Primitive:** `RosterGate` (`:kuilt-core`).

A flag beside a `MutableStateFlow<Set<PeerId>>` does not fix it unless both are read and written in one step. An atomic update of the set alone does not either: the callback often comes after the close is done, and then there is nothing to collide with. The gate keeps the roster and "it has ended" in one value, so `peers` is this peer alone by the time anybody sees `Torn`.

You say what it means that nobody else is there: nothing for a hub (`EmptyRoster.SaysNothing`), `Weaving` for a room that waits (`Waits`), or the end for a session between peers (`Ends`). `update` answers `ENDED` to the one caller that took the last peer away, and that caller cleans up. If your seam's state follows something else than who is there, keep a `SeamStateGate` for the state and tear the roster first.

<!-- verbatim from kuilt-core/src/commonSamples/kotlin/us/tractat/kuilt/core/RosterGateSamples.kt#sampleRosterGate -->
```kotlin
val me = PeerId("me")
val ann = PeerId("ann")
val roster = RosterGate(me, EmptyRoster.Ends(CloseReason.RemoteRequested))

// Nobody has come yet, so nothing is over.
assertIs<SeamState.Woven>(roster.state.value)

assertEquals(RosterUpdate.TAKEN, roster.update { it + ann })
assertEquals(setOf(me, ann), roster.peers.value)

// The last peer leaves. One caller is told that this ended the seam, and does the cleaning up.
assertEquals(RosterUpdate.ENDED, roster.update { it - ann })
assertIs<SeamState.Torn>(roster.state.value)

// A callback that was still under way. It cannot put a peer on a dead seam.
assertEquals(RosterUpdate.REFUSED, roster.update { it + ann })
assertEquals(setOf(me), roster.peers.value)

// So a close that comes now has nothing left to do.
assertFalse(roster.tear(CloseReason.Normal))
```

## A peer that comes back

**Intent:** dial a hub again after your link died, and be let in, while the hub still believes in the old link.
**Primitive:** a plain dial, over `peerMesh`, `hubMesh` or `Mesh.addLink` (`:kuilt-core`). Do not keep a drop counter, a dial timestamp or a generation number.

A link can die at one end only. A phone sleeps, wakes, finds its socket closed and dials. The hub has heard nothing of it, so it
now has two links to one phone and has to keep one. A nonce would decide by luck, and could favour the dead link every time.
So each end says, as a link opens, whether it has a link to the other that it trusts. If one of them has none, both take the new one. That holds for an app
that has just started again, too, and nothing has to be kept from one session to the next.

<!-- verbatim from kuilt-core/src/commonSamples/kotlin/us/tractat/kuilt/core/fabric/RedialSamples.kt#HubDialer -->
```kotlin
internal class HubDialer(private val dial: suspend () -> Connection, private val dispatcher: CoroutineContext) {
    suspend fun join(selfId: PeerId): Mesh = peerMesh(selfId, listOf(dial()), dispatcher)
}
```

**Neither end may have noticed.** Your app comes back to the front, or the network changes, and `peers` still has everybody. Dial with
`mesh.addLink(connection, redialOf = peer)`. Then the new link wins at both ends, and the peer never leaves `peers`. `addLink` answers what
became of yours (`AddedLink`): in use, a duplicate, or turned away and for how long.

Never dial like that each time discovery sights the peer, since every such dial replaces the link. Go on dialling a peer that is not in `peers`: in
[two rare cases](../extending-fabrics.md#n-peer-cluster-meshseam) the first dial can still lose to the dead link, and the next one wins.

This is about two links in one mesh: `hostedMesh`, `hostedOverlay`, or a mesh of your own. A `MuxServerLoom` gives each link a mesh
of its own, and writes to the link it last heard the peer on. So a new link takes over with its first frame.

## How long a mesh waits, and what it did

**Intent:** let go of a peer that has stopped reading sooner or later than after 10 s, keep less queued for each client, or find out why a peer went.
**Primitive:** `MeshLimits` and `MeshEvent` (`:kuilt-core`): the `limits` and `onEvent` of `peerMesh` and `hubMesh`. Do not put a timeout of your own round
`broadcast`, a queue of your own in front of it, or a watcher that guesses from `peers` why somebody left.

<!-- condensed from kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/fabric/MeshSeam.kt#hubMesh -->
```kotlin
val mesh = hubMesh(
    selfId, emptyList(), dispatcher,
    limits = MeshLimits(maxQueuedBytes = 1024 * 1024),
    onEvent = { logger.info { "mesh: $it" } },
)
```

`onEvent` is for a log line, and must return soon. Do not keep a roster from it: a peer that leaves in good order is no event, and neither is a socket
that was closed without an error. `KtorMeshClientLoom`, `KtorHubLinkLoom`, `MuxServerLoom`, `hostedMesh` and `hostedOverlay` take `limits` and no `onEvent`.
[Tuning a mesh](../extending-fabrics.md#tuning-a-mesh-and-logging-what-it-does) has the events.

## A radio that finds its peers by itself

**Intent:** write a fabric for a transport that discovers its peers and has a link to each of them.
**Primitive:** `fabricMesh` (`:kuilt-core`). Keep the discovery and the dialling, and give the mesh each `Connection` as it opens. Do not keep a map of links,
a choice between two dials, a roster or a queue for each peer: the mesh has them.

<!-- condensed from kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/fabric/FabricMesh.kt#fabricMesh -->
```kotlin
val mesh = fabricMesh(selfId, standing, whenEmpty = EmptyRoster.Waits, dispatcher) // standing: StateFlow<FabricStanding>
radio.connections.collect { conn -> launch { mesh.addLink(conn) } }                // and its AddedLink says whether to dial again
```

`whenEmpty` says what a session with nobody in it means: `Waits` for the next one, or `WaitsThenEnds(reason)` once the last one has left.
[The guide](../extending-fabrics.md#a-radio-that-finds-its-peers-by-itself-fabricmesh) has the rest. `Mesh.links()` lists the open links for a dump.

## Durable storage

**Intent:** keep a blob of bytes under a name so it is still there after a restart or a crash — "save this to disk", "persist it across launches", "write it somewhere it won't be lost". Don't hand-roll a write-temp-then-`fsync`-then-atomic-rename dance, an `expect`/`actual` file helper per platform, or an IndexedDB wrapper.
**Primitive:** `DurableStore` (`:kuilt-store`) — `read` / `write` / `delete` under a `StoreKey`. `InMemoryDurableStore` in tests; `FileChannelDurableStore` (JVM/Android), `NSFileManagerDurableStore` (iOS/macOS) and `IndexedDbDurableStore` (wasmJs) in production.

The contract is about *timing*, not just storage: **`write` returns only once the bytes are committed**, so the caller can report its own success at that moment rather than holding everything open until something downstream confirms. That is what makes an offline-first exporter possible — and each implementation's KDoc names the exact instant it treats as the commit, plus where its guarantee stops (the Apple store, and the JVM store on Windows, do not force the directory after the rename, so there a power cut can bring back the previous record where a process crash cannot — #2875).

It is deliberately small: no iteration, no query, no transaction across two keys, no opinion about what the bytes mean. So to wipe a browser store, such as on a device wipe, don't delete the keys your own index lists: a key it lost survives. Call `IndexedDbDurableStore.clear()`, which erases every record in one transaction while other tabs keep the database open. A write that starts after the clear stays, so stop the writers first. `IndexedDbDurableStore.drop(dbName)` deletes the database itself, name included, but can't finish until every tab has closed its connection. If you want history you can replay and forget, that is `Bolt` (`:kuilt-bolt`); if you want state that merges across peers, that is the CRDT zoo (`:kuilt-crdt`).

<!-- verbatim from kuilt-store/src/commonSamples/kotlin/us/tractat/kuilt/store/Samples.kt#sampleDurableStore -->
```kotlin
// Every platform has its own crash-safe implementation; a test uses the in-memory one.
val store: DurableStore = InMemoryDurableStore()
val key = StoreKey("draft")

// A successful `write` returns only once the bytes are committed.
store.write(key, byteArrayOf(1, 2, 3))

// A later session (a fresh store over the same backing directory or database)
// reads back exactly what was committed; an unwritten key reads back null.
val recovered: ByteArray? = store.read(key)
check(recovered.contentEquals(byteArrayOf(1, 2, 3)))
check(store.read(StoreKey("never-written")) == null)

store.delete(key)
check(store.read(key) == null)
```

### Which kuilt wrote what you saved

**Intent:** record which kuilt release wrote something you keep, such as a snapshot, a saved ledger or a log header, so a later run can tell old data from new. Don't copy the version string into your own code: the copy goes stale on the next upgrade, and a snapshot build never matches it.
**Primitive:** `us.tractat.kuilt.KuiltVersion.VERSION`, in `:kuilt-base` — a value generated from the version the build publishes: `<line>.0-dev` locally, `<line>.0-dev.<run>` in a snapshot, the tag's `x.y.z` in a release.

Declare `us.tractat.kuilt:kuilt-base` yourself: no other kuilt module brings it with it, because every snapshot stamps a new version into it and anything compiled against it would recompile on every snapshot (#3464). It depends on nothing, so it brings nothing along, even to a `LocalHeddle` app that keeps coroutines off its classpath. Under the BOM it needs no version, and `KuiltVersion.VERSION` is the version of `:kuilt-base`, so the BOM keeps every kuilt module at that version.

It is a plain `val`, not a `const`, so it names the kuilt actually running, not the one your code compiled against. A `const` would be copied into your code at compile time, and would make every kuilt release recompile everything built on `:kuilt-base`.

<!-- verbatim from kuilt-base/src/commonSamples/kotlin/us/tractat/kuilt/KuiltVersionSamples.kt#sampleKuiltVersion -->
```kotlin
// Save the version beside the bytes it describes.
val snapshotHeader = mapOf("writtenBy" to KuiltVersion.VERSION)

// A later run compares it with the kuilt it is running now.
val writtenByThisKuilt = snapshotHeader["writtenBy"] == KuiltVersion.VERSION
check(writtenByThisKuilt)
```

## A host-minted certificate

**Intent:** serve `wss://` from a host on a local network that has no domain name. You want a certificate the host mints itself, kept across restarts, that a joining device trusts from one short value handed over with the join code. Don't hand-roll a self-signed certificate per run, a `keytool` step, an `X509TrustManager` that accepts anything, or a pin on the leaf's whole certificate. That last one breaks the moment the laptop's address changes.
**Primitive:** `HostCertificateAuthority` (`:kuilt-websocket`, JVM and Android). `mint` makes an ECDSA P-256 CA that is name-constrained to `PermittedNames`, and `issue` signs a leaf of at most 825 days (`LeafLifetime`). `HostTlsIdentity.encode`/`decode` keep the pair. On every start `needsReissue` says whether the names changed or the leaf nears its end, and `reissue` re-signs the leaf under the same key. The peer side is `caPinningTrustManager(CaPin, clock)`, a plain `X509TrustManager` that checks the chain against the CA's pin.

The pin names the CA, not the certificate, so re-signing for a new address costs no peer a thing. A `CaPin` has one form: base64url SHA-256 of the CA's public key, 43 characters, safe in a URL. The trust manager refuses a leaf the pinned key did not sign, an expired leaf, and a leaf naming anything outside the CA's constraints. The server must send `certificateChain`, the leaf and then the CA, since the peer finds the CA there. A browser can't pin, so it installs `certificatePem()` instead. Because the CA is constrained, a phone that installs it trusts it for LAN names alone. The bytes from `encode` hold both private keys: keep them with a `DurableStore` (above) somewhere only the host's user can read.

<!-- verbatim from kuilt-websocket/src/jvmAndAndroidTest/kotlin/us/tractat/kuilt/websocket/tls/HostTlsStoryTest.kt#aHostMintsKeepsAndReissuesWhileAPeerPinsTheCa -->
```kotlin
val clock = mintClock

// First start: mint the CA and a leaf for today's names, and keep both.
val authority = HostCertificateAuthority.mint("Alice's laptop", PermittedNames.LocalNetwork, 3650.days, clock)
val names = HostNames(listOf("localhost", "alice.local"), listOf(InetAddress.getByName("192.168.1.20")))
val kept: ByteArray = authority.issue(names, LeafLifetime.Maximum, clock).encode()

// The pin travels out of band, beside the join code: 43 characters, URL-safe.
val pin: String = authority.pin.encoded

// Next start, on a new network: load, and re-sign when the address changed or the leaf is
// within a month of its end. Keep it again after a re-sign.
val loaded = HostTlsIdentity.decode(kept)
val moved = HostNames(listOf("localhost", "alice.local"), listOf(InetAddress.getByName("10.0.0.7")))
val identity = if (loaded.needsReissue(moved, clock, renewBefore = 30.days)) {
    loaded.reissue(moved, LeafLifetime.Maximum, clock)
} else {
    loaded
}

// A peer holding only the pin trusts the re-signed leaf: same CA, same pin.
val trust = caPinningTrustManager(CaPin.parse(pin), clock)
trust.checkServerTrusted(identity.certificateChain.toTypedArray(), "ECDHE_ECDSA")
assertEquals(loaded.leafCertificate.publicKey, identity.leafCertificate.publicKey)
```

**Serving it.** `hostTlsConnector(identity, host, port)` adds an HTTPS connector to a Ktor server that presents the leaf and then the CA; `identity.keyStore(alias, password)` is the same store for wiring a connector by hand. It needs an engine that serves HTTPS, such as Netty, because Ktor's CIO server refuses an HTTPS connector at start. The engine reads the key once, when it starts, so a reissued leaf is served only after a restart; peers keep their pin across it. `HostTlsServingTest` serves the chain on a loopback socket:

<!-- verbatim from kuilt-websocket/src/jvmTest/kotlin/us/tractat/kuilt/websocket/tls/HostTlsServingTest.kt#serve -->
```kotlin
embeddedServer(Netty, configure = { hostTlsConnector(identity, host = LOOPBACK_HOST, port = 0) }) { respond() },
```

**Renewing without a restart.** On the JVM, a Netty server can take `renewableHostTlsConnector(identity, host, port)` instead, where `identity` is a function the server calls for each new connection. Keep the current identity where it reads it, such as an `AtomicReference`, and store the reissued one there. The next handshake presents the new leaf, and a `wss` session already open keeps its own. Set `enableHttp2 = false` first, or the call throws: with HTTP/2 on, Ktor builds a TLS connection's pipeline only after its handshake. `HostTlsRenewalTest` reissues while a session is open:

<!-- verbatim from kuilt-websocket/src/jvmTest/kotlin/us/tractat/kuilt/websocket/tls/HostTlsRenewalTest.kt#serve -->
```kotlin
embeddedServer(Netty, configure = {
    enableHttp2 = false
    renewableHostTlsConnector(identity, host = LOOPBACK_HOST, port = 0)
}) { respond() },
```

A peer hands the trust manager to its client engine. OkHttp takes it beside a socket factory:

<!-- verbatim from kuilt-websocket/src/jvmTest/kotlin/us/tractat/kuilt/websocket/tls/HostTlsServingTest.kt#okHttpGet -->
```kotlin
val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
val client = OkHttpClient.Builder()
    .sslSocketFactory(context.socketFactory, trust)
    // A fence for a hang, not a verdict: a refusal is read from the failure's causes.
    .callTimeout(FENCE.toJavaDuration())
    .build()
```

Ktor CIO takes it in its `https` block, which must also set `serverName` to the host the client dials:

<!-- verbatim from kuilt-websocket/src/jvmTest/kotlin/us/tractat/kuilt/websocket/tls/HostTlsServingTest.kt#cioGet -->
```kotlin
HttpClient(CIO) { engine { https { trustManager = trust; serverName = host } } }.use { client ->
    withTimeout(FENCE) { client.get("https://$host:$port/").bodyAsText() }
}
```

Without `serverName`, dialling an IP address makes CIO check the leaf against a reverse DNS lookup of that address. Dialling `192.168.0.139` may then look for `mac.localdomain`, which the leaf doesn't name, and the handshake fails. Loopback hides the mistake, because `127.0.0.1` looks up as `localhost`, which the leaf does name. So does a network whose DNS has no name for the address. OkHttp checks the host in the URL and needs no such setting.

The trust manager checks the chain, not the address dialled. Both clients check that themselves against the leaf's names: OkHttp's hostname verifier after the handshake, CIO's TLS during it. So dial a name or address the leaf carries. The test's two LAN rows check this off loopback: with `-Pserver.realnet.tests=true` they bind a private address of a real interface and dial it, and a leaf naming another address in the same block is refused by both clients.
