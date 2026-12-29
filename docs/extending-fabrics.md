# Implementing a custom RPC fabric

This tutorial walks you through wiring any existing RPC transport —
message-based or stream-based — into a kuilt `Seam` in roughly 30 lines of
transport-specific code. Everything above the transport layer (Raft, CRDTs,
session, dealing) just works on the result.

Two tracks are presented side by side:

| | Track A — message RPC | Track B — stream RPC (TCP headline) |
|---|---|---|
| Transport surface | already delivers whole messages | exposes a byte stream (`Source`/`Sink`) |
| Framing | none required | `framed()` — 4-byte length prefix |
| Pump needed? | **No** | **No** — `greeted()`/`peerMesh()` wrap the cold connection internally |
| Reference | *(hypothetical in-process fabric)* | `:kuilt-tcp` — cite every line |

## The SPI: `Connection`

`Connection` is the only interface a transport must implement. It models a
point-to-point, message-framed, full-duplex link between exactly two peers.

<!-- verbatim from kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/fabric/Connection.kt#Connection -->
```kotlin
public interface Connection {
    /**
     * Send one whole message. Suspends until the transport accepts it (backpressure).
     *
     * A send failure must **not** be reported as a cancellation — see [us.tractat.kuilt.core.Seam.close].
     * That includes a link that has died: a transport reporting its own closure as a cancellation is
     * the commonest way to break this, and Ktor's WebSocket session does it (#3083). Catch the
     * cancellation, call `currentCoroutineContext().ensureActive()` so the caller's own still
     * propagates, and throw an ordinary exception.
     * `ConnectionSendConformanceSuite` holds a transport to this only where that transport subclasses
     * it; a binding nobody wrote is not checked.
     *
     * **Suspend rather than block the thread.** Every link of a `MeshSeam` has a writer on the seam's own dispatcher, so one that
     * blocks takes a thread from the others.
     *
     * Not for concurrent use: `MeshSeam` and `LinkSeam` send one frame at a time on a link.
     */
    public suspend fun send(frame: ByteArray)

    /** Whole messages received from the peer, in order. Single-collection. */
    public val incoming: Flow<ByteArray>
    // …
    public val traits: LinkTraits
    // …
    public suspend fun close()
    // …
    public suspend fun abort()
}
```

Stream transports (TCP, pipes, gRPC bidi stream) do not implement `Connection`
directly — they go through `framed()` first.

## Track A — message RPC fabric

Use this track when your transport already delivers whole messages: WebSocket,
gRPC unary-over-bidi, Nearby, an in-process channel, …

### Step 1 — implement `Connection`

Wrap your transport's send and receive, and say what the link can do:

```kotlin
class MyRpcConnection(private val rpc: YourRpcSession) : Connection {
    override val traits = LinkTraits(
        sends = FrameLimit.AtMost(rpc.maxMessageBytes),
        receives = FrameLimit.AtMost(rpc.maxMessageBytes),
        encrypted = Claim.Yes,                              // the RPC runs over TLS
        flush = Flush.No("the RPC library does not say when a message has left"),
        path = Path.No("the RPC library does not watch the network"),
        native = emptySet(),                                // it has no feature that kuilt would otherwise add
    )

    override suspend fun send(frame: ByteArray) = rpc.send(frame)
    override val incoming: Flow<ByteArray> = rpc.frames()   // already hot
    override suspend fun close() = rpc.close()
    override suspend fun abort() = rpc.cancel()             // must not wait for the peer
}
```

`LinkTraits` has no defaults. "No" and "cannot tell" both take a reason, for whoever later asks why a room cannot
flush, or how large a message may be. Do not guess a yes: the layers above act on it.

If your transport hears in a callback that the link is lost, implement `LossSignalled` beside `Connection`. The end of
`incoming` reaches an app only after it has read everything before it, and an app that stopped reading never gets there.

The `incoming` flow from a message-based RPC is already hot (the transport
delivers frames in the background; you just consume them). No pump needed.

If `rpc.send` can throw a cancellation once the session has closed, as a Ktor session's
does, this one-line `send` passes it on and breaks the contract above.
[The send suite](#if-you-wrote-a-connection-connectionsendconformancesuite) shows the
guard and holds you to it.

### Step 2 — choose an identity strategy

**Out-of-band identity** — if you know both peer IDs before the connection
(e.g. from an authentication layer), call `identified()` directly:

<!-- verbatim from kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/fabric/LinkSeam.kt#identified -->
```kotlin
public fun identified(
    conn: Connection,
    selfId: PeerId,
    remoteId: PeerId,
    dispatcher: CoroutineContext,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
): Seam = LinkSeam(FormedLink.ungreeted(conn, remoteId), selfId, dispatcher, policy)
```

**In-band identity** — if the peers must tell each other who they are, call `greeted()`. This is the
one to use for a new fabric. Each end says who it is, then that it has let the other in, and you get a
seam that keeps a slow reader and lets go of one that has stopped:

<!-- condensed from kuilt-webrtc/src/wasmJsMain/kotlin/us/tractat/kuilt/webrtc/WebRTCPeerLinkFactory.kt#connect -->
```kotlin
return greeted(
    conn = DataChannelConnection(facade),
    selfId = selfId,
    dispatcher = currentCoroutineContext()[ContinuationInterceptor] ?: Dispatchers.Default,
    roles = WEBRTC_ROLES,
)
```

- **It returns a seam that is `Woven`, or it throws and has cut the link.** The far end has 10 s by default, which
  `LinkSettings(greetingBound = …)` changes. A far end that says nothing, or speaks something else, is a
  `HelloFormatException`.
- **The seam's `capability` comes from your `Connection.traits`.** You give `roles` and write no more of it.
- **Your loom's `capability()` says what every link of yours will.** So say `FeatureSupport.Shared` for `Paced`.
- **`send` need not wait for the far end.** The far end counts what it has taken, and a sender is held to a window of
  256 KiB ahead of that. `incoming` must not lose a frame, though: a lost one is counted against the link.

`:kuilt-webrtc` and `:kuilt-tcp` are the examples to read: a `Connection`, a `Loom`, and no lifecycle of their own.

**A far end that speaks `Hello` and nothing after it** — `greeted()` serves that too. A program written against
[`tcp-wire.md`](tcp-wire.md) that sets no flag is one, and so is an older kuilt. Nothing is agreed then, and the link
carries your frames and no more. Only an end that must not *offer* a feature, such as a test's old peer, needs
`handshaking()`:

<!-- verbatim from kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/fabric/Handshaking.kt#handshaking -->
```kotlin
public suspend fun handshaking(
    conn: Connection,
    selfId: PeerId,
    dispatcher: CoroutineContext,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
): Seam = greeted(conn, selfId, dispatcher, roles = emptySet(), policy, LinkSettings().without(Paced))
```

Every exit that does not return a seam cuts the connection first, so a refused hello
never leaves either end holding a half-open link.

All three take a `policy: DeliveryPolicy` that bounds the woven seam's inbox — capacity and
overflow strategy. It defaults to `DeliveryPolicy.Reliable` (bounded, backpressured,
lossless); pass `DeliveryPolicy.Lossy` for a radio-like fabric where a stale frame is
worth less than the memory it occupies. Expose it on your `Loom` factory so a consumer
can choose.

`Hello` is one frame each way. Its body opens with a magic and a version, so a
peer that is not kuilt, or speaks a different layout, is refused by name instead of
being misread as an identity:

| Bytes | Field |
|---|---|
| 4 | magic `0x6B 0x75 0x69 0x6C` (ASCII `kuil`) |
| 1 | version, `u8`, `0x01` |
| 2 | flags, `u16` big-endian: a bit for each feature the sender offers. A receiver ignores a bit it does not know |
| 2 | `idLen`, `u16` big-endian, 1 to 65535 |
| `idLen` | the `PeerId`, UTF-8 |

`idLen` must match the rest of the body exactly. `Hello.decode` refuses a body that breaks
the layout with a named `HelloFormatException` subclass: a wrong magic, an unsupported
version, a body shorter than the header, a length mismatch, an empty id, or invalid UTF-8.
A link that closes before any hello is `HelloAbsentException`, and a remote claiming your
own id is `HelloSelfConnectionException`. Both ends must speak this layout. Before v1 the preamble was the bare UTF-8 id, and a peer still sending
that is refused as `HelloBadMagicException`.

### Step 3 — write a `Loom`

A `Loom` has two abstract methods. `weave(Rendezvous): Seam` dials or accepts,
depending on the rendezvous variant. `capability()` says what the fabric is and
whether it can be tried here, and what it promises:

```kotlin
class MyRpcLoom(private val selfId: PeerId, private val dispatcher: CoroutineContext) : Loom {
    override fun capability(): TransportCapability =
        TransportCapability(
            roles = ROLES,
            availability = FabricAvailability.Unknown("nobody has checked for a network"),
            // Say yes only where every seam you weave will. A no carries its reason.
            encrypted = Claim.No("my RPC runs in the clear"),
            confirmsFlush = Claim.No("my RPC does not say when its queue is empty"),
            watchesPath = Claim.No("my RPC is not told when the network goes"),
            reach = Reach.DIRECT,
            // `greeted` offers Paced on every link of mine. A session of two has no second link to replace the first.
            features = LinkFeatures.of { feature ->
                when (feature) {
                    Paced -> FeatureSupport.Shared
                    Replaceable -> FeatureSupport.None("a session of two has one link")
                }
            },
        )

    override suspend fun weave(rendezvous: Rendezvous): Seam {
        val session = when (rendezvous) {
            is Rendezvous.New      -> MyRpcServer.accept()       // host role
            is Rendezvous.Existing -> MyRpcClient.connect(rendezvous.tag as MyRpcAddress)
        }
        // As the id the rendezvous chose.
        return greeted(MyRpcConnection(session), rendezvous.selfId ?: selfId, dispatcher, ROLES)
    }

    private companion object {
        val ROLES = setOf(TransportRole.Data)
    }
}
```

A rendezvous may choose the id the seam presents (`Rendezvous.selfId`), so one
loom can weave each session as a different identity. Present it whenever it is
set, and your own id only when it is `null`; `SeamConformanceSuite`'s
`chosenSelfIdIsHonouredAtBothEnds` checks that the far end sees it too.

The `dispatcher` is **required** (not optional). See [Dispatcher](#dispatcher-is-a-required-parameter).

If your fabric needs a value computed fresh on *every* dial — a credential that
must be refreshed on reconnect, a per-attempt trace id — take a `Weft<C>`
(`suspend () -> C`) on your `Loom`'s constructor and invoke it inside `weave()`,
so it recomputes on the first dial and every redial rather than being fixed at
construction. `KtorClientLoom`'s `weft` is the reference consumer.

---

## Track B — stream RPC fabric (TCP headline)

Use this track when your transport exposes a byte stream — TCP, Unix sockets,
a gRPC raw stream, a pipe pair. The whole adapter is ~30 lines of
transport-specific code split across three focused types in `:kuilt-tcp`.

### Step 1 — `framed()`: length-prefix framing

A byte stream has no message boundaries. `framed()` from `:kuilt-stream`
adds a 4-byte big-endian length prefix and reassembles frames at the other
end:

<!-- verbatim from kuilt-stream/src/commonMain/kotlin/us/tractat/kuilt/stream/Framed.kt#framed -->
```kotlin
public fun framed(
    source: Source,
    sink: Sink,
    maxFrameSize: Int = DEFAULT_MAX_FRAME_SIZE,
): Connection = FramedConnection(source, sink, maxFrameSize)
```

`Source` and `Sink` are from `kotlinx-io`. For a JVM socket they come from
the Ktor IO adapters or the plain `InputStream`/`OutputStream` adapters.

### Step 2 — the cold-`Connection` single-collection model (read this)

`framed()` returns a *cold* `Connection`: its `incoming` flow drives blocking reads
from the underlying source and **must be collected exactly once**. But
`greeted()` (and `peerMesh()`) reads `incoming` more than once in sequence:

1. the first frame is read as the far end's `Hello`, and the next as its `Open` (a collection each).
2. the inner seam's read loop installs another collection.

Earlier versions of this kit asked every stream fabric to pump the cold flow
itself before handing it on. That step is now **gone** — `greeted()` and
`peerMesh()` wrap the connection internally with a private `singleCollection` adapter:
one pump coroutine collects `incoming` exactly once and re-publishes frames
through a bounded `Spool`, so the greeting and the read loop draw from
that single re-collectable stream. The transport just hands its raw `framed()`
`Connection` straight in.

The rule: **a stream fabric hands `framed()` directly to `greeted()`/
`peerMesh()` — no pump of its own.** Message-based fabrics (Track A) already
deliver frames through a hot channel; they too pass straight in. The internal
wrap also keeps blocking reads off the seam's scheduling dispatcher when the
transport pins `incoming` to an IO dispatcher (see `tcpConnection`'s `flowOn` below),
so the seam's state loop is never stalled by a slow read.

### Step 3 — `TcpConnection`: the full adapter

`:kuilt-tcp`'s `tcpConnection` shows the complete pipeline for a Ktor TCP socket:

<!-- verbatim from kuilt-tcp/src/jvmAndAndroidMain/kotlin/us/tractat/kuilt/tcp/TcpConnection.kt#tcpConnection -->
```kotlin
internal fun tcpConnection(
    socket: Socket,
    ioDispatcher: CoroutineDispatcher,
    lateness: Lateness = Lateness(),
): Connection {
    val reading = socket.openReadChannel()
    val writing = ByteChannel(autoFlush = true)
    val sending = socket.attachForWriting(writing)
    val appReads = AppReads(reading)
    val draining = AtomicBoolean(false)
    val source = appReads.asSource().buffered()
    val sink = writing.toOutputStream().asSink().buffered()
    val framed = framed(source, sink)
    return object : Connection {
        // The write blocks its thread while the socket is full, so it must not be the caller's. Cancelling
        // does not interrupt it: a frame that has started is written whole, or the socket is cut by [abort].
        // `launch` and not `withContext`, which stays on the thread of a caller already on this dispatcher.
        override suspend fun send(frame: ByteArray) {
            coroutineScope { launch(ioDispatcher) { framed.send(frame) } }
        }

        // `framed`'s answer to a flush stops at the socket's write channel. That is enough for what a flush
        // promises: a close ends that channel behind what is in it, and `Socket.close` lets the socket's writer
        // finish before it closes the socket, so an orderly close cannot lose what got this far.
        override val traits: LinkTraits = framed.traits.copy(
            encrypted = Claim.No("a plain TCP socket encrypts nothing"),
            path = Path.No("a TCP socket is not told when the network under it goes"),
        )

        // Only the read side is re-dispatched.
        override val incoming: Flow<ByteArray> = framed.incoming.flowOn(ioDispatcher)

        // Ends the write channel, on which Ktor shuts the socket's output once the last byte is out.
        override suspend fun close() {
            try {
                framed.close()
            } finally {
                closeOnceTheFarEndHas()
            }
        }

        /**
         * Takes the read side from the app and reads on. A child of the socket's own job, so that it ends with that.
         * An [abort] fails [reading], which ends it too.
         *
         * Not on [ioDispatcher], where the readers of other links can hold every thread for as long as they are open.
         * This would then never start, and neither would its limits. Nothing in it blocks, so it needs no thread of its own.
         */
        private fun closeOnceTheFarEndHas() {
            if (!draining.compareAndSet(false, true)) return
            CoroutineScope(socket.socketContext).launch(Dispatchers.Unconfined) {
                appReads.stop()
                withTimeoutOrNull(lateness.total) {
                    // A reset ends the wait as well as the end of the stream does.
                    runCatchingCancellable { reading.discardUntilSilent() }
                }
                socket.close()
                if (withTimeoutOrNull(lateness.unsent) { sending.job.join() } == null) socket.cut()
            }.invokeOnCompletion { socket.close() } // Not in the coroutine: with the socket's job cancelled, that never runs.
        }

        /** Until the stream ends, or nothing comes for [Lateness.silence], or [Lateness.bytes] have come. */
        private suspend fun ByteReadChannel.discardUntilSilent() {
            val scrap = ByteArray(SCRAP_BYTES)
            var left = lateness.bytes
            while (left > 0) {
                val got = withTimeoutOrNull(lateness.silence) { readAvailable(scrap, 0, scrap.size) } ?: return
                if (got < 0) return
                left -= got
            }
        }

        // Not [close]: that flushes, which waits for the peer to read. Failing the channels ends a stuck write
        // and the reader, with an ordinary exception, where cancelling the socket's job first would give them a
        // cancellation nobody asked for. After a close the write channel has ended and cannot fail.
        override suspend fun abort() {
            val cause = IOException("the TCP link was aborted")
            writing.cancel(cause)
            reading.cancel(cause)
            socket.cut()
        }
    }
}
```

Bridge Ktor channels to `Source`/`Sink`, add length-prefix framing, and keep blocking
work off the caller's thread: reads with `flowOn`, writes with a `launch`. The cold,
single-collection `Connection` goes straight to `greeted()` — no pump. `abort()` cuts the
link without waiting for the peer to read.

`close()` ends this side's stream, and leaves the socket open until the peer closes too. **Do not close a socket while
the peer may still send.** The peer's next write would reset the connection, and a reset can take away frames that the peer
had received and not read yet. A paced peer writes a report for what it reads, so this happens to a peer whose app only reads.
The drain runs in the background, so `close()` returns at once, and it has a limit in time and in bytes. Don't run it on
the dispatcher that your blocking reads use. The readers of other links can hold every thread there, and then neither the
drain nor its limits ever start.
(`AppReads` is an `InputStream` over the Ktor channel that a close can stop, since a channel takes one reader at a time.)

For the proprietary-socket case — a plain `java.net.Socket` with no Ktor —
the bridge is even simpler, using the `kotlinx-io` JVM adapters directly:

<!-- verbatim from kuilt-tcp/src/jvmTest/kotlin/us/tractat/kuilt/tcp/ProprietaryRpcExampleTest.kt#rpcConnection -->
```kotlin
private fun rpcConnection(socket: Socket): Connection =
    framed(
        source = socket.getInputStream().asSource().buffered(),
        sink = socket.getOutputStream().asSink().buffered(),
    )
```

`framed()` straight to `greeted()` — the proprietary and Ktor adapters are
structurally identical. Swap in whatever `InputStream`/`OutputStream` your RPC
exposes.

### Step 4 — `TcpAddress`: the discovery handle (~7 lines)

The `Tag` a joiner passes to `weave(Rendezvous.Existing(tag))` is just a data
class in `commonMain`:

<!-- verbatim from kuilt-tcp/src/commonMain/kotlin/us/tractat/kuilt/tcp/TcpAddress.kt#TcpAddress -->
```kotlin
public data class TcpAddress(
    val host: String,
    val port: Int,
    override val sessionName: String = "$host:$port",
) : Tag {
    override val peerKey: String get() = "$host:$port"
}
```

Your own fabric can inline a similar type or reuse an existing address class.

### Step 5 — `TcpLoom.weave`: the dial/accept loop (~10 lines)

<!-- verbatim from kuilt-tcp/src/jvmAndAndroidMain/kotlin/us/tractat/kuilt/tcp/TcpLoom.kt#weave -->
```kotlin
override suspend fun weave(rendezvous: Rendezvous): Seam {
    // The real-IO TCP seam must never be built under a virtual TestDispatcher — its blocking
    // socket reads would never advance under virtual time, deadlocking the test silently. The
    // in-memory LinkSeam/MeshSeam are virtual-time-safe by design and deliberately omit this.
    checkNotUnderTestDispatcher(
        scope = CoroutineScope(seamDispatcher),
        typeName = "TcpLoom",
        substitute = "an in-memory connectionPair()/identified() seam",
        strict = true,
        expectVirtualTime = false,
    )
    val socket = when (rendezvous) {
        is Rendezvous.New -> requireNotNull(serverSocket) {
            "TcpLoom.host requires a bound ServerSocket"
        }.accept()
        is Rendezvous.Existing -> {
            val address = rendezvous.tag
            require(address is TcpAddress) { "TcpLoom only joins a TcpAddress, got ${address::class}" }
            aSocket(selector).tcp().connect(address.host, address.port)
        }
    }
    val link = tcpConnection(socket, ioDispatcher)
    return link.openOn(ioDispatcher) {
        greeted(link, rendezvous.selfId ?: selfId, seamDispatcher, TCP_ROLES, policy, linkSettings)
    }
}
```

Guard against virtual time, dial-or-accept, build the `Connection`, and open it. `openOn` runs
`greeted` on the IO dispatcher, since the greeting's time limit runs on its caller's clock. A caller that is cancelled before
the greeting has begun, or just as the seam comes back, would leave a socket that nobody else could close. So `openOn` aborts the link
in the first case and closes the seam in the second. It is kuilt's own helper, behind `@CoreInternalApi`. If your fabric moves to another
dispatcher to call `greeted`, do the same two things there. That is the complete transport-specific code.

---

## Gotchas

### 1. The cold-`Connection` double-collection trap (handled for you)

Covered in Step 2 above. `greeted()` (and `peerMesh()`) collects `incoming`
more than once — for the greeting, then in the inner read loop. A `framed()` `Connection` is cold and
single-collection, so a *direct* double-collect would hang.

You no longer guard against this yourself: `greeted()`/`peerMesh()` wrap the
connection with an internal `singleCollection` adapter, so handing your raw `framed()`
`Connection` straight in is correct. A message-based (hot-channel) `Connection` is also safe
to pass directly.

### 2. Framing — stream fabrics only

`framed()` handles the 4-byte big-endian length prefix and oversize
protection (`FrameTooLargeException`). You do not write framing yourself.
Message-based transports skip `framed()` entirely — their link is already
frame-delimited.

### 3. Identity — in-band vs. out-of-band

- **`greeted(conn, selfId, dispatcher, roles, policy, settings)`** — negotiate over the wire, features
  included. Use this for a new fabric.
- **`handshaking(conn, selfId, dispatcher, policy)`** — `greeted` with every feature off: ids only.
  Use it to play an older end in a test.
- **`identified(conn, selfId, remoteId, dispatcher, policy)`** — skip the handshake.
  Both identities are known (e.g. from TLS certificates, a session token, a
  shared discovery layer). The resulting `LinkSeam` is immediately usable.

`policy` is optional on all three and defaults to `DeliveryPolicy.Reliable`; it bounds the
seam's inbox.

### 4. Lifecycle — map your transport to `Woven`/`Torn`

`weave()` returns a `Seam` in state `SeamState.Woven`. Your `Connection.close()`
must be idempotent and must complete `incoming` on call. On transport EOF or
error, `LinkSeam`'s internal read loop catches the exception and calls
`tearDown()`, which transitions the seam to `SeamState.Torn` and closes the
`incoming` channel. You do not implement `Torn` yourself — just map transport
close/error to a completed `incoming` flow.

After the tear, `LinkSeam` refuses every send with `SeamTorn`. A `Seam` you write by
hand must throw that type too: `SeamConformanceSuite.sendOnTornSeamThrows` asks for it.

This is the single-transport picture: one `Connection` dying has nowhere to go
but `Torn`. A multipath rollup (`CompositeSeam`, `TieredSeam`) built out of
several such fabrics is different — losing every underlying ply at once is
*recoverable* degradation, not death, so the rollup reports `Weaving` (see
[Multipath](architecture.md#multipath-one-peer-several-transports)) and only
transitions to `Torn` on its own close decision or on a ply reporting its own
terminal, self-driven death.

### 5. Dispatcher is a required parameter

`greeted()`, `identified()` and `handshaking()` all take a `dispatcher: CoroutineContext`.
This is **required** — never optional, never defaulted by the kit.

For real-network IO (TCP, WebSocket), pass real production dispatchers.
`:kuilt-tcp` uses two:

<!-- verbatim from kuilt-tcp/src/jvmAndAndroidMain/kotlin/us/tractat/kuilt/tcp/TcpLoom.kt -->
```kotlin
seamDispatcher: CoroutineContext = Dispatchers.Default.limitedParallelism(1),
ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
```

- `seamDispatcher` — the *scheduler* for the seam's read/write coroutines, not a
  mutex. `LinkSeam` thread-safety is enforced by atomics/locks, so the dispatcher
  only orders the seam's own coroutines.
- `ioDispatcher` — runs the blocking socket reads. `tcpConnection` pins `incoming` to it
  with `flowOn` (and the internal `singleCollection` pump inherits it). Real
  sockets cannot run on a virtual test clock; blocking reads belong here.

Test callers inject a `TestCoroutineScheduler`-derived dispatcher so the
seam's read/write loops share the same virtual clock as `withTimeout` in the
test body. (The real-IO `TcpLoom.weave` rejects a virtual `TestDispatcher`
outright — drive virtual-time tests with an in-memory `connectionPair()`-backed seam
instead.)

---

## Prove it: `SeamConformanceSuite`

Every new fabric passes the contract by subclassing `SeamConformanceSuite` and
implementing `newLoomPair()`. The suite tests open, send, receive, peer membership,
single-collection ordering, and close idempotency. It does not test whether
`Loom.availability()` verdicts are justified; fabric-specific tests must check that.

`:kuilt-tcp`'s conformance test is the copy-paste template:

<!-- verbatim from kuilt-tcp/src/jvmTest/kotlin/us/tractat/kuilt/tcp/TcpConformanceTest.kt#TcpConformance -->
```kotlin
abstract class TcpConformance(
    private val hostSettings: LinkSettings,
    private val joinerSettings: LinkSettings,
) : SeamConformanceSuite() {

    // …

    private val selector = SelectorManager(Dispatchers.IO)
    private lateinit var serverSocket: AcceptRecordingServerSocket
    private var port: Int = 0

    @BeforeTest
    fun setUp() = runBlocking {
        // …
        serverSocket = AcceptRecordingServerSocket(aSocket(selector).tcp().bind("127.0.0.1", 0))
        port = (serverSocket.localAddress as InetSocketAddress).port
    }

    @AfterTest
    fun tearDown() {
        serverSocket.close()
        selector.close()
    }

    override fun newLoomPair(): Pair<Loom, Loom> {
        // …
        return loom(PeerId("tcp-host"), hostSettings, serverSocket) to loom(PeerId("tcp-joiner"), joinerSettings, serverSocket = null)
    }
    // …
    override fun pacedRig(): PacedRig = PacedRig(STALL_BOUND, Dispatchers.IO)

    override fun joinTag(): Tag = TcpAddress(host = "127.0.0.1", port = port)
    // …
}
```

Key points:

- **Run it three times: with `Paced` at both ends, at the host only, and at the joiner only.** An app updates one device
  before the other, so your fabric meets all three. `loom(…)` here calls the same constructor as your factory does, with the
  `LinkSettings` it is given. `LinkSettings.without` and `withStallBound` are for tests, and take a `CoreInternalApi` opt-in.
  Where both looms say `Paced`, the suite also checks that a slow reader is kept and that a stopped one goes. Each stopped
  case waits out the stall limit, so `pacedRig()` says what you shortened it to.
- **Bind port 0; never probe one.** `bind("127.0.0.1", 0)` lets the kernel pick, and
  the port is then read back off the socket you already hold. The tempting
  alternative — probe a free port with a throwaway `ServerSocket(0).use { it.localPort }`
  and re-bind that number — is a TOCTOU: the probe is closed before the real bind, so
  on a loaded box another process can take the port in that window and the fabric's
  `@BeforeTest` dies with `BindException: Address already in use` on a PR that cannot
  have caused it (#1590, #1750). The root build's `forbidPortProbeRebind` check
  **rejects** the probe form, so a test written that way will not merge. For a Ktor
  `embeddedServer` the equivalent read-back is
  `server.engine.resolvedConnectors().first().port` after `start(wait = false)`.
  Pass `host = "127.0.0.1"` to that `embeddedServer` too: test servers bind and dial
  `127.0.0.1`, and the root build's `forbidWildcardBoundTestServer` check enforces it.
  If your fabric needs the port as an **input** — a discovery fabric advertises it, so
  the object that carries it looks like it has to be built inside the `embeddedServer`
  module lambda, which runs during `start()` and so before `resolvedConnectors()` can
  answer — leave the lambda empty and construct that object on `server.application`
  *after* `start()`. It is the same `Application` the lambda receives, and mounting a
  route on a started one works: `:kuilt-mdns`'s `MDNSConformanceTest` drives the whole
  `SeamConformanceSuite` over a route mounted that way (#1749).
- **Real IO, real dispatchers.** A real-network fabric cannot use virtual time —
  `runTest` and `StandardTestDispatcher` are off the table. The suite runs over a
  real loopback socket with `runBlocking`. This matches `:kuilt-websocket`'s
  conformance harness.
- **One marker on the way in, and only one.** The repo bans production
  dispatchers in test sources to catch accidental real-clock leaks, so a
  deliberate real-network harness declares itself with a line-tight
  `// ALLOW-realDispatcher: <reason>` on the `import kotlinx.coroutines.Dispatchers`
  line, which clears the whole-tree guard (`forbidProductionDispatcherInTests`)
  and requires the reason. An `@Suppress("…")` is **not** a mechanism — those
  name detekt rules, and the repo has no detekt (#2540, #1329, #1934).
- **`newLoomPair()` returns distinct host and joiner looms** wired to reach each
  other over the shared `serverSocket`. The suite drives `host()` and `join()`
  concurrently; the host's `accept()`-then-handshake suspends until the joiner
  connects, satisfying the suite's concurrent weave contract.
- **Decorate the handle you already own to reach the live transport.** The suite's
  `injectMidSessionDeath` hook proves the remote-disconnect half of the
  `incoming`-completes contract, and it needs a way to kill the transport *under* a live
  pair. A loom that dials or accepts internally exposes nothing — but the harness passes
  the listening socket **in**, and Ktor's `ServerSocket` is an interface, so
  `AcceptRecordingServerSocket` above wraps it and keeps whatever the loom accepts. Reach
  for that before adding production API: it is the harness's own object, so nothing on the
  fabric's public surface changes. Two things make the rig honest rather than merely
  green — assert both seams were live *before* the kill, and return how many links you
  **actually** severed, so a partial injection reads as unproven (#1442, #2637).
- **The rig need not wait for the tear.** For a harness that declares `Proven`, the suite
  waits in real time for both seams to reach `Torn`, so a socket FIN still crossing loopback
  is not a failure. If the tear never comes, `midSessionDeathDeclarationIsHonest` fails and
  names the harness (#2640).

### A seam that wraps another

A `Seam` that some class puts around another by itself comes from no `Loom`, so it takes `SingleSeamConformanceSuite`.
Its one required member, `wrap`, puts your wrapper over a seam that the suite brings:

```text
class MyViewSingleSeamConformanceTest : SingleSeamConformanceSuite() {
    override val framingBytes = 1
    override suspend fun wrap(under: Seam, far: PeerId, scope: TestScope): Seam = MyView(under, scope.backgroundScope)
}
```

If your wrapper answers something differently on purpose, such as a view whose `close` ends nothing, override the
declaration for it. The suite then checks that it does differ.

### If you wrote a `Connection`: `ConnectionSendConformanceSuite`

A transport often reports its own closure as a cancellation, because that is what a
cancelled channel throws. Your `send` must not pass that on: the guards in `MeshSeam` and
`LinkSeam` rethrow any `CancellationException`, so the dead link is never evicted and the
caller is cancelled rather than failed. Catch it, call
`currentCoroutineContext().ensureActive()` so the caller's own cancellation still
propagates, and throw an ordinary exception.

`ConnectionSendConformanceSuite` holds a transport to this. Subclass it once for each way
your link can die, return the dead link from `deadLink()`, and say what your `send` does
for a cancelled caller in `cancelledCaller()`. `WebSocketConnectionSendConformanceRig` and
`TcpConnectionSendConformanceRig` are the templates. The suite needs a real transport: an
in-memory pair that drops a frame sent after a close cannot reach the failure, and the
suite fails a link that never refuses one.

### If your fabric is a mesh: `MeshConformanceSuite`

It runs the contract with more than two peers. One of its questions is easy to miss. A phone sleeps, its peer drops
the link and dials again, and the phone still holds the dead link. Two links now join the same two peers, and if your
fabric keeps the dead one, the peer stays out. `deadLink()` says what yours does:

- `LetsThePeerBack` or `KeepsThePeerOut`, with a `DeadLinkRig` that stages it. `OneSidedLink` in `:kuilt-test` kills a
  link so that only one end finds out.
  - `pair` makes two peers joined by one link. `meshDeadLinkPair` does it for a fabric over the shared mesh.
  - `strangers` makes two peers that have no link yet, and `meshStrangers` does that. The suite has both dial at one moment.
  - `lateLoser` says what your fabric does when the link that loses opens last, after the winner has brought frames (`crossWithALateLoser`). Over the
    shared mesh that is `KeepsTheOrder`. `ComesLate`, with the reason, is for a fabric that does not wait for the older link, and it is run too.
- `NeverTwoLinks` or `CannotStage`, with the reason. Nothing is run for these.

`TcpMeshConformanceTest` is a template over real sockets.

**Frames of one peer arrive in the order it sent them, with one exception.** Two peers may dial each other at one moment, so that two links open
at once and one of them loses. If the loser opens more than 2 s after the winner, what a peer wrote there comes late, as one run in its own order, and
nothing is lost. The suite allows no change of order at all, so a rig has to open its links within that time.
[`link-layer.md`](architecture/link-layer.md) says why.

---

## Running the proprietary-socket example end to end

The `ProprietaryRpcExampleTest` in `:kuilt-tcp` is the end-to-end sanity check
for non-Ktor consumers. It uses a plain `java.net.Socket` — no Ktor required —
and runs under `runBlocking`:

<!-- verbatim from kuilt-tcp/src/jvmTest/kotlin/us/tractat/kuilt/tcp/ProprietaryRpcExampleTest.kt#aProprietarySocketRpcBecomesAKuiltSeam -->
```kotlin
@Test
fun aProprietarySocketRpcBecomesAKuiltSeam() = runBlocking {
    withContext(Dispatchers.IO) {
        ServerSocket(0).use { server ->
            withTimeout(10.seconds) {
                coroutineScope {
                    // Weave both ends concurrently: greeted exchanges Hellos
                    // in-band, so each side's weave suspends until the other has begun.
                    val hostDeferred = async { weaveSeam(server.accept(), PeerId("rpc-host")) }
                    val client = weaveSeam(
                        Socket("127.0.0.1", server.localPort),
                        PeerId("rpc-client"),
                    )
                    val host = hostDeferred.await()

                    val clientReceives = async { client.incoming.first() }
                    host.broadcast("hello from the in-house RPC".encodeToByteArray())

                    assertEquals(
                        "hello from the in-house RPC",
                        clientReceives.await().decodeToString(),
                    )
                }
            }
        }
    }
}
```

The `weaveSeam` helper is the complete transport bridge from Step 3 and Step 4
of Track B — `framed()` + `greeted()` (which wraps the cold connection internally) —
all in:

<!-- verbatim from kuilt-tcp/src/jvmTest/kotlin/us/tractat/kuilt/tcp/ProprietaryRpcExampleTest.kt#weaveSeam -->
```kotlin
private suspend fun weaveSeam(socket: Socket, selfId: PeerId): Seam =
    greeted(rpcConnection(socket), selfId, Dispatchers.IO, roles = setOf(TransportRole.Data))
```

---

## N-peer cluster: `peerMesh()`

For the N-peer case — peers connected directly to each other — `peerMesh()`
aggregates a list of point-to-point `Connection`s into a single fully-connected
`Mesh` (a `Seam` that also exposes `addLink`). It greets the far end of each link,
all of them at once. When two links join the same two peers, both ends keep the same
one with no coordination: the later one, if either end had lost or doubted the other link by then, and
otherwise the one with the smaller nonce. It handles per-link failures
gracefully (the `Seam` stays `Woven` until the last peer has gone; a `hubMesh` stays so even then), and guards all
mutable mesh state with a lock — the injected `dispatcher` schedules the per-link
read loops, it is not a mutex:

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

**Keep nothing from one dial to the next.** A dial after your link died takes over from the dead
link that the far end may still hold, since your new link says that you have no other.

Each `Connection` is wrapped with `singleCollection` before the greeting, so the
greeting and the read loop share ONE collection of `incoming` — the cold,
single-collection `Connection` a stream fabric's `framed()` produces works directly,
no hot-reader pump needed. Pass one `Connection` per peer; `peerMesh()` handles the
rest. A late joiner that dials in after construction is admitted with
`Mesh.addLink(connection)`
(`kuilt-core/.../MeshSeam.kt`), which runs the same greeting and
dedup, then launches the new link's read loop.

`addLink` answers with an `AddedLink`, which tells whoever dials what to do next. A link that fails to open is an exception instead,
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

**If you dial a peer that the mesh still lists, say so:** `addLink(connection, redialOf = peer)`. A phone comes back to the front, say,
and doubts the link it has. Without `redialOf` a random draw chooses between the two links, and can choose the dead one. With it the
new one wins at both ends.

- **Do it for a reason, such as those two, and never each time that discovery sights the peer.** Each such dial that opens replaces the link, a
  healthy one too.
- **For each reason, name the peer on every dial until one opens.** A dial that failed has settled nothing.
- **If the answer is `Duplicate`, there is nothing more to do.** Another link opened at the same moment, and is in use.

**Go on dialling whoever is not in `peers`.** Mostly the first dial after a loss is good, but a dead link can still beat it in two rare cases. The peer then leaves `peers`
again after about 2 s, or the answer is `Stale`. Dial again, and that link wins.

- Two links were opening at the same moment, and one of them died, or was given up by the end that had dialled it.
- Your mesh lost more than 1,024 other peers while the link was opening.

**A deduplicated loser is drained, not dropped — at construction and via `addLink`
alike — so your `Connection.close` owes the mesh nothing.** Whichever link loses the
tiebreak stays open and keeps being read
until the remote's in-band goodbye arrives, and the surviving link's frames are held
behind that tail; only then is the loser closed. This matters when writing a fabric:
a `Connection` whose `close` discards buffered input is *fine* — the mesh never
relies on a close to deliver anything (#2474). What a transport does still owe is
frame boundaries and per-link FIFO, exactly as `Connection`'s KDoc states.

### Telling a caller the frames have left

A caller who sends a last frame and closes can lose it, because `close` waits for
nothing. It calls `flush(timeout)` in between, and your link's `traits.flush` says what
a returning `send` means.

Say `Flush.No` with the reason until you know better. On a paced link, which every link of a
mesh is, `flush` then waits until the far end has reported what it read, and says `Drained`.
On any other the caller gets `FlushOutcome.Unsupported`: it is honest, and it costs the caller nothing but a fallback.
Otherwise say `Flush.Confirms { timeout -> … }`, which answers this way:

- `send` returns only once the frame is handed over, such as after a sink flush or
  an awaited send completion: answer `Drained`, or `Failed` after a close.
- `send` returns with the frame still queued in the transport: ask the transport to
  wait, inside `flushWithin`, which handles the timeout and the cancellation rules.

If the transport can drop a queued frame without saying so, say `Flush.No`, however
orderly its close looks. An OkHttp WebSocket session is the example.

`Drained` promises one thing: a close after it goes out behind those frames, so it cannot
be what throws them away on this device. It says nothing about the remote peer. A flush can run while the seam's
writer is inside `send`, so a sink that is not thread-safe stays out of it, and a
close must end a pending flush.

Hold it to the contract with a `FlushFixture` arm in your `SeamConformanceSuite`
harness. `HoldableConnection` wraps any `Connection` and stops a send where the
transport would, which is what lets the suite prove a flush waits.

`steppedConnectionPair` joins two ends whose room comes back half at a time, as a TCP
socket's does. Use it to test a peer that reads slowly: `connectionPair` frees room for one
frame at a time, so a slow reader there always looks alive.

### Cutting a link whose peer has stopped reading

A mesh cuts each frame into pieces of up to 64 KiB, and the far end reports the ones its app has taken. When
nothing has come back for 10 seconds, the mesh calls your `Connection`'s `abort()`, and the peer leaves. `abort()` may be `close()` only when
that neither flushes, nor blocks, nor waits for the peer. A socket's does, so there
close the socket under the stream instead, so that a write stuck on another thread fails.
`tcpConnection` is the example. A wrapper written by hand has to pass `abort()` on.

The peer may dial again at once, since a phone that froze is healthy when it wakes. One that stops reading again within two
minutes is refused for 10 seconds, and each further time doubles that, up to two minutes. A peer that came back and kept up for 10 seconds
starts again from the beginning: it read on, or was sent nothing. Whoever dials for a mesh should leave out the peers in `Mesh.refused`.
A dial that is made all the same is answered with `AddedLink.Refused`.

**Say when your path is out, if you can** (`LinkTraits.path`). While it is, the mesh does not blame the peer. Without that, an outage of 10 seconds
with data on its way counts as a peer that stopped reading, at both ends.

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

`send` has to suspend, not block the caller's thread, or one full socket holds up the links
after it. Run a blocking write on an IO dispatcher.

### A real TCP cluster, end-to-end

`TcpClusterExampleTest` stands up a three-peer cluster over real loopback
sockets, proving the whole path — mesh handshake, dynamic join, broadcast, and
per-sender attribution:

- It opens one real loopback connection per spoke and adapts each end to a `Connection`
  via `tcpConnection`
  (`kuilt-tcp/src/jvmTest/kotlin/us/tractat/kuilt/tcp/TcpClusterExampleTest.kt`,
  `tcpConnectionPair`).
- A hub peer A weaves `peerMesh(a, listOf(connectionToB), Dispatchers.IO)`; B weaves its
  own single-link `peerMesh` to A. Both run concurrently so the greetings cross.
- A late joiner C dials in and A admits it with `hub.addLink(connectionToC)`
  (`TcpClusterExampleTest.kt`); C weaves its own `peerMesh` to A.
- A `broadcast` from the hub reaches both B and C, each attributing the frame to
  A
  (`TcpClusterExampleTest.kt`,
  `threePeerTcpClusterFormsViaMeshSeamAndAddLink`).

Because sockets cannot be driven by a virtual clock, the example is a real-IO
test (`runBlocking`, real dispatchers) with a `withTimeout` guard — the same
shape as `TcpConformanceTest` and `ProprietaryRpcExampleTest`.

---

## Summary

The transport-specific code for a stream fabric totals ~30 lines across three
focused files:

| File | Lines | What it does |
|------|-------|--------------|
| `TcpConnection.kt` | ~15 | Bridge socket channels → `Source`/`Sink` → `framed()` |
| `TcpAddress.kt` | ~7 | Discovery handle (`Tag` implementation) |
| `TcpLoom.weave` | ~10 | Dial or accept, build `Connection`, call `greeted()` |

Everything else is `kuilt-core` and `:kuilt-stream` — plug in your transport's
connect/accept and you inherit a `Seam` that Raft, CRDTs, fair dealing, and
sessions all run on unchanged.

See also: [Architecture](architecture.md) for the full `Connection`↔`Seam` type
table and the contract's load-bearing invariants.
