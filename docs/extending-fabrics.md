# Writing a fabric

Your devices already have a way to talk: an RPC library, a serial cable, a radio. You want kuilt's rooms, shared data and games on
it. Then you write a *fabric*, and it is three small classes:

| You write | It says |
|---|---|
| a `Connection` | how to send and receive a message between two devices, and what the link can do |
| a `Loom` | how to host a session and how to join one |
| a test class | nothing of its own: it runs kuilt's contract over the two |

kuilt does the rest, and does it for every fabric alike:

- the two ends say who they are
- a session knows who is there, and when it is over
- a slow reader is waited for, and one that has stopped is let go
- a large message goes in pieces
- a phone that comes back takes the place of its dead link
- an app with another version of kuilt, from 0.8 on, is understood

**You do not write a `Seam`.** That is the session itself, and it has many rules that are easy to break. No transport in this repository writes one.

First, which function opens your links?

| What you have | Use |
|---|---|
| one link between two devices | `greeted()`, in the three steps below |
| a link to each of several devices, which you dial or accept | [`peerMesh()` or `hubMesh()`](#many-peers-peermesh) |
| a radio on which devices find and connect each other | [`fabricMesh()`](#a-radio-that-finds-its-peers-by-itself-fabricmesh) |

## 1. The link

Say you have an RPC library whose sessions carry whole messages. This is all that kuilt needs of it:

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

What each member owes:

- **`send` suspends while the transport is full,** and does not block its thread. Put a blocking write on an IO dispatcher. On Apple, with
  `Dispatchers.Default`, one queue runs all of a link's work, your `Connection`'s members included. A blocked thread there also stops the clock that would
  let a stopped peer go, and slow code holds up that link's reports.
- **`send` never reports a dead link as a cancellation.** Many libraries do just that, Ktor's WebSocket session among them. kuilt would take it for the
  caller's own, and nobody would hear that the link is gone. So the `send` above looks whether its caller was cancelled, and throws an ordinary exception if not.
- **`incoming` gives whole messages in order, and loses none.** kuilt collects it once. When the link is over, the flow ends, and it throws if the stream was cut in the middle of
  a message.
- **`close` returns without waiting for the other end,** and may be called twice. What was sent before it may still go out.
- **`abort` cuts the link now, and ends a `send` that is waiting.** kuilt calls it for a device that has stopped reading, where `close` could wait for ever. That a call returns at once
  is not enough: the `close` of many libraries does, and leaves a waiting `send` where it is. So call the hard end of your library here. It is often named `cancel`, `abort` or `terminate`.

`send` need not wait until the other end has read a message. kuilt counts what the other end has taken, and stays at most 256 KiB ahead.

**`traits` says what the link can do, and has no defaults.** Rooms and shared data act on it, so do not guess a yes. A "no" and a "don't know" each take a reason, for
whoever later asks why.

| Trait | Say |
|---|---|
| `sends`, `receives` | the largest message the transport takes, each way. kuilt's own frames can be larger: they go in pieces. |
| `encrypted` | yes only if nobody between the two ends can read or change a message |
| `flush` | whether this device can tell that a close will not throw away what was sent. [More below](#telling-a-caller-that-the-frames-have-left). |
| `path` | whether the platform tells you when the network goes and comes back. While it is gone, kuilt does not blame the other end. |
| `native` | what the transport does by itself that kuilt would otherwise add. Almost always nothing. |

**If the transport tells you in a callback that the link is lost,** implement `LossSignalled` as well. The end of `incoming` reaches a
session only behind every message before it, and an app that has stopped reading never gets there.

### A stream of bytes

A socket or a pipe has no messages, only bytes. Then you write no `Connection`: `framed()` in `:kuilt-stream` makes one. It puts a length of four bytes in front of each message.

<!-- verbatim from kuilt-tcp/src/jvmTest/kotlin/us/tractat/kuilt/tcp/ProprietaryRpcExampleTest.kt#rpcConnection -->
```kotlin
private fun rpcConnection(socket: Socket): Connection =
    framed(
        source = socket.getInputStream().asSource().buffered(),
        sink = socket.getOutputStream().asSink().buffered(),
    )
```

Hand the result straight to `greeted()` or a mesh. `ProprietaryRpcExampleTest` in `:kuilt-tcp` runs this over a real socket.
[What a real socket asks for](#what-a-real-socket-asks-for) has the rest: threads, and how to close one without losing messages.

## 2. The loom

A `Loom` says what the fabric is, and makes sessions. To host is `Rendezvous.New`, and to join is `Rendezvous.Existing`, with an address that you define as a `Tag`:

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

**`greeted()` returns a session that both ends are in, or it throws.** If it throws, it has cut the link.

| It throws | What happened |
|---|---|
| `HelloFormatException` | The other end said nothing within 10 s, or something that is not kuilt's greeting. `LinkSettings(greetingBound = …)` sets the time. |
| `LinkNotOpenedException` | The link broke, or the other end did not let this one in. |

- **Use the id that the rendezvous names,** and your own only if it names none. An app can be somebody else in each session.
- **If you know beforehand who will answer,** give `greeted()` that id as `remoteId`. Anybody else is refused.
- **`capability()` is a promise for every session you make.** Say yes only where all of them will. The session's own `capability` comes from your link's `traits`, and
  you write none of it but the `roles`.
- **The `dispatcher` has no default.** The session's own work runs there. A test passes one that runs on the test's clock.
- **If something has to be fresh for each dial,** such as a token, take a `Weft<C>` (`suspend () -> C`) in the constructor and call it in `weave`.
  `KtorClientLoom` does so.
- **`policy` bounds what waits for the app.** The default makes the sender wait and loses nothing. `DeliveryPolicy.Lossy` is for a radio where an old
  message is worth less than its memory.

## 3. The test

`SeamConformanceSuite` in `:kuilt-conformance` is the contract as tests: who is listed, order, what a close does, slow readers, message sizes. Tell it how to make a pair:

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

- **Run it three times: with `Paced` at both ends, at the host only, and at the joiner only.** `Paced` is what keeps a slow reader. An app updates one
  device before the other, so your fabric will meet all three. `RpcFabricConformanceTest.kt` has the three classes. `LinkSettings.without` is for tests, and takes a `CoreInternalApi`
  opt-in.
- **Say what your rig cannot show.** Some cases need help, such as killing the transport under a live session (`injectMidSessionDeath`). Until you give it, the
  suite reports a gap by name instead of passing.
- **The suite does not check that `availability` is right.** Test that yourself.

Then hold `send` to its promise about dead links with `ConnectionSendConformanceSuite`. Write one class for each way your link can die: this end closed it, the other end did,
the library gave up. The two at the end of `RpcFabricConformanceTest.kt` are short ones, and `TcpConnectionSendConformanceRig` uses real sockets.
It also asks for a `stalledLink()`, whose far end reads nothing. If a send waits there, `abort` has to end it with an ordinary exception. If your library takes every
send at once, answer `NeverWaits` and say why.

### Over a real network

`TcpConformanceTest` is the one to copy.

- **Real sockets need real time.** They cannot run on a test's virtual clock, so pass real dispatchers. In this repository the import then carries a
  `// ALLOW-realDispatcher: <reason>`.
- **Bind port 0 and read the port back** from the socket you hold. If you look for a free port first and bind it later, somebody else can take it in between. For a Ktor
  `embeddedServer`, ask `server.engine.resolvedConnectors()` after `start(wait = false)`, and pass `host = "127.0.0.1"`.
- **To cut the link under a live session, keep what the loom accepts.** The test hands the listening socket in, so it can wrap it, as `AcceptRecordingServerSocket`
  does. That needs no new API in the fabric.
- **`pacedRig()` can shorten the wait for a stopped reader,** so that the tests need not sit out the full 10 seconds.

## Many peers: `peerMesh()`

Now each device has a link to each of several others. A mesh makes one session of them. You bring a `Connection` for each link, exactly as above, and dial whoever is
missing. The mesh greets, keeps the list of who is there, and keeps one link when two devices dial each other at once.

<!-- condensed from kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/fabric/MeshSeam.kt#peerMesh -->
```kotlin
public suspend fun peerMesh(
    selfId: PeerId,
    connections: List<Connection>,
    dispatcher: CoroutineContext,
    random: Random = Random.Default,
    // … further defaulted parameters: policy, admission, limits, onEvent, onLinkNotOpened
): Mesh
```

| Use | For | When everybody has left |
|---|---|---|
| `peerMesh()` | a session between equals, and a hub's client | it is over |
| `hubMesh()` | a host that waits for whoever comes | it goes on, and ends only when you close it |

Both may start with no link at all. A link that fails at the start costs only itself, and `onLinkNotOpened` tells you which. The call throws only if none is left.

**Give a mesh each later link with `addLink(connection)`.** It answers with an `AddedLink`, which tells you what to do next. A link that fails to open is an exception instead,
and the mesh goes on without it.

| Answer | What became of the link | What to do |
|---|---|---|
| `Live` | It is in use. | Nothing. |
| `Duplicate` | Another link to that peer is in use. | Nothing. |
| `Itself` | It led back to this mesh. | Leave that address out. |
| `Stale` | The peer was let go while this link was still opening. | Dial again now. |
| `Refused` | The peer stalled twice and is kept out for `wait`. | Dial once `Mesh.refused` no longer has it. |
| `SeamOver`, or a `SeamTorn` thrown | The mesh ended: while the link was opening, or before. | Stop. |

| Exception | What happened | What to do |
|---|---|---|
| `LinkNotOpenedException` | The link broke, or the far end did not let you in. It may be keeping you out after a stall, and does not say for how long. | Dial again, with a back-off. |
| `HelloFormatException` | Whoever answered said no Hello within 10 s, or a bad one. A dead address looks like that, and so does another program. | Dial again, with a back-off. |
| `LinkRejectedException` | Your own mesh's `LinkAdmission` turned the peer away. | Do not dial it again until that policy changes. |

### Dialling again

A phone sleeps, its link dies, and it dials again. The other end may not have noticed, and still holds the dead link.

**Keep nothing from one dial to the next.** The new link says that this end has no other, and so it takes the place of the dead one. That holds for a new mesh too,
and for an app that has started again.

**Go on dialling whoever is not in `peers`,** with a back-off. Mostly the first dial is good. In two rare cases the dead link still wins: the peer leaves `peers` again after about 2 s,
or the answer is `Stale`. The next dial wins then. It happens when two links were opening at the same moment and one of them died, and when your mesh
lost more than 1,024 other peers while the link was opening.

**If you doubt a link to a peer that `peers` still lists, say so:** `addLink(connection, redialOf = peer)`. Say the app has just come back to the front.
Without `redialOf` a random draw chooses between the two links, and can choose the dead one.

- **Do it for a reason, and never each time that discovery sees the peer.** Each such dial that opens replaces the link, a healthy one too.
- **Name the peer on every dial until one opens.** A dial that failed has settled nothing.
- **`Duplicate` means that you are done.** Another link opened at the same moment, and is in use.

**A link that was replaced is read to its end.** The other end may have written there, and those frames come first. So `close` may throw away what
nobody has read: the mesh never relies on it.

### A peer that has stopped reading

When nothing has come back from a peer for 10 seconds, the mesh calls `abort()` on its link, and the peer leaves. It may dial again at once, since a phone that froze is healthy when it
wakes. One that stops again within two minutes is kept out for 10 seconds, and each further time doubles that, up to two minutes. Once it has kept up for 10 seconds, it starts from the beginning.

**Leave out the peers in `Mesh.refused` when you dial.** A dial that is made all the same is answered with `Refused`.

### The test for a mesh

`MeshConformanceSuite` runs the contract with more than two peers, and `TcpMeshConformanceTest` is the one to copy. Its question about dead links is easy to miss: does your fabric let a peer back in while the other end still
holds its dead link? You say so in `deadLink()`:

- **`LetsThePeerBack`,** with a `DeadLinkRig` that stages it. `meshDeadLinkPair` and `meshStrangers` build one for a fabric over the shared mesh. Their `lateLoser` is `KeepsTheOrder`.
- **`NeverTwoLinks` or `CannotStage`,** with the reason. Then nothing is run.

**One thing about order.** Frames of one peer arrive in the order it sent them. There is one exception: two devices dial each other at one moment, and the link that loses opens more than 2 s after
the other. What a peer wrote there then comes late, all together. Nothing is lost. [`link-layer.md`](architecture/link-layer.md) says why.

### Tuning a mesh, and logging what it does

`MeshLimits` has the waits and the sizes, and `onEvent` tells you what the mesh did. `kuilt-core` has no logger, so write a line for each
event. Both are parameters of `peerMesh` and `hubMesh`:

<!-- condensed from kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/fabric/MeshSeam.kt#hubMesh -->
```kotlin
val mesh = hubMesh(
    selfId, emptyList(), dispatcher,
    limits = MeshLimits(maxQueuedBytes = 1024 * 1024),
    onEvent = { logger.info { "mesh: $it" } },
)
```

| Event | What happened |
|---|---|
| `Stalled` | A peer stopped reading and was let go. `refusedFor` says how long it is kept out. |
| `LinkLost` | A peer's only link failed, and `why` has the reason. |
| `FramesLost` | Frames queued for a peer were not sent. One event for all that were lost at one time. What the transport had taken is not counted. |
| `MeshDisplacement` | A peer had two links, and one of them was replaced. |

**A peer that leaves in good order is no event, and a transport that ends its stream without an error looks the same.** A WebSocket or TCP socket that is
closed under the link does, as when an app is killed or a proxy restarts. So watch `peers` to know who is there, and not the events.

`KtorMeshClientLoom`, `KtorHubLinkLoom` and `MuxServerLoom` take `limits` and have no `onEvent` yet. Nor have `hostedMesh` and `hostedOverlay`, which log
each event at debug. A server that expects many slow clients may want a smaller queue, since it can hold
`maxQueuedBytes` for each of them. What waits for your own app is limited by the `DeliveryPolicy`, in frames and in bytes. If your transport watches its path, `pathBound` is how long one outage may last.

For a dump when something is wrong, `Mesh.links()` says of each link who is at the far end, how many frames went each way, whether another
link has replaced it, and whether its path is there.

### A radio that finds its peers by itself: `fabricMesh()`

Some transports have many links and make them on their own: phones in one room that discover and dial each other. Use `fabricMesh()` for
one. You keep the discovery and the dialling, and hand each `Connection` to `addLink` as it opens. The mesh does the rest, as
`peerMesh()` does.

<!-- verbatim from kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/fabric/FabricMesh.kt#fabricMesh -->
```kotlin
public fun fabricMesh(
    selfId: PeerId,
    fabric: StateFlow<FabricStanding>,
    whenEmpty: EmptyRoster,
    dispatcher: CoroutineContext,
    random: Random = Random.Default,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    admission: LinkAdmission = LinkAdmission.AcceptAll,
    limits: MeshLimits = MeshLimits(),
    largestFrame: Int? = null,
    onEvent: (MeshEvent) -> Unit = {},
): Mesh = buildFabricMesh(selfId, fabric, whenEmpty, dispatcher, random, policy, admission, limits, largestFrame, onEvent)
```

Two things are yours to say:

- **What it means that nobody is there** (`whenEmpty`). With `EmptyRoster.Waits` the session is `Weaving` until somebody comes, and again
  whenever the last one has left. With `EmptyRoster.WaitsThenEnds(reason)` it waits for the first one, and is over when the last one leaves.
- **What the fabric is, and whether it can be used now** (`fabric`). Change its value when the radio goes off or the permission is taken
  away, and `Seam.capability` follows. The mesh does not close by itself then.

If your links have a largest frame, name it as `largestFrame`. `Seam.maxPayloadBytes` then has a number while nobody is there, and not only from the first
link on.

`FabricMeshTest` and the two radios in this repository, `:kuilt-nw` and `:kuilt-nearby`, show it in use.

## Telling a caller that the frames have left

An app sends a last frame and closes. `close` waits for nothing, so the frame can be lost. `Seam.flush(timeout)` is for that.

**Say `Flush.No` with the reason until you know better.** While both ends have `Paced`, `flush` works all the same: it waits until the far end has reported what it read. Without that the caller gets
`FlushOutcome.Unsupported`, which is honest and costs only a fallback.

Say `Flush.Confirms { timeout -> … }` if your transport can tell that a close goes out behind everything sent before it. It says nothing about the far end.

- **If `send` returns only once the message is handed over,** answer `Drained`, or `Failed` after a close.
- **If `send` returns while the message is still queued in the transport,** ask the transport to wait, inside `flushWithin`. That handles the time limit and the cancellation.
- **If the transport can drop a queued message without a word,** say `Flush.No`. An OkHttp WebSocket is one.

`flush` can run while the session is inside `send`, so do not touch a sink there that is not thread-safe. A close has to end a flush that waits.

Test it with a `FlushFixture` in your `SeamConformanceSuite` class. `HoldableConnection` wraps any `Connection` and stops a send where the transport would, which is how the suite sees that a flush waits.
For a slow reader, use `steppedConnectionPair`: there room comes back half at a time, as on a socket.

## What a real socket asks for

[`TcpConnection.kt`](../kuilt-tcp/src/jvmAndAndroidMain/kotlin/us/tractat/kuilt/tcp/TcpConnection.kt) and
[`TcpLoom.kt`](../kuilt-tcp/src/jvmAndAndroidMain/kotlin/us/tractat/kuilt/tcp/TcpLoom.kt) are a whole fabric on sockets. `framed()` and `greeted()` do most of it. The rest is what
sockets are like:

- **Blocking reads and writes run on an IO dispatcher,** and not on the session's. Reads take `flowOn`, and each write a `launch`.
- **Do not close a socket while the other end may still send.** Its next write would reset the connection, and a reset can take away frames that had arrived and nobody had read yet. Every
  paced end writes reports, also one whose app only reads. So `close` ends this side's stream, and reads on in the background until the other end closes too. That has a limit in time and in bytes.
- **Do not run that on the dispatcher of your blocking reads.** Other links' readers can hold every thread there. Then neither the drain nor its limits ever start.
- **`abort` closes the socket under the stream.** A write that is stuck on another thread fails then.
- **Nobody may be cancelled with an open socket in hand.** `greeted()` cuts the link if it fails, but it has to have started. If your `weave` changes the dispatcher between connecting and greeting, a
  caller cancelled in that gap leaves a socket that nobody closes. `TcpLoom` guards this with `openOn`.
- **Refuse a test's virtual clock.** The clock would run past every limit while the socket is still at work. `checkNotUnderTestDispatcher` says so at once, and the test does not hang.

`TcpClusterExampleTest` builds a mesh of three over real sockets, one of whom comes later.

## When `greeted()` does not fit

- **Both ends know who the other is, and one of them does not speak kuilt's greeting.** `identified(conn, selfId, remoteId, dispatcher)` makes a session with nothing said on the link. With
  no greeting the two ends cannot agree on anything, so the link has none of kuilt's features: a message larger than the transport's own limit cannot be sent, a
  reader that has stopped is not noticed, and `flush` works only if your transport can tell. If both ends run kuilt, use `greeted()` with a `remoteId`.
- **The other end is a program of its own that only says `Hello`.** `greeted()` serves it too. The link then carries your frames and has none of the features either. [`tcp-wire.md`](tcp-wire.md)
  has the bytes of `Hello`, for whoever writes such a program.
- **A test needs an end without any feature.** That is `handshaking()`.

## A session around a session

A class that wraps a `Seam`, such as a view that filters it, is no fabric. It brings no link, and takes `SingleSeamConformanceSuite`. The one member that it needs, `wrap`, puts your wrapper over a session that the
suite brings:

```text
class MyViewSingleSeamConformanceTest : SingleSeamConformanceSuite() {
    override val framingBytes = 1
    override suspend fun wrap(under: Seam, far: PeerId, scope: TestScope): Seam = MyView(under, scope.backgroundScope)
}
```

If your wrapper does something differently on purpose, such as a view whose `close` ends nothing, override the declaration for it. The suite then checks that it does differ.

[`architecture.md`](architecture.md) has the contract itself, and [`link-layer.md`](architecture/link-layer.md) how the shared layer works.
