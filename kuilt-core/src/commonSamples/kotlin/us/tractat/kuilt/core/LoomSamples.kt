package us.tractat.kuilt.core

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals

/**
 * Samples for [Loom] and [Seam] used by `@sample` KDoc tags.
 *
 * Every function here is compiled as part of commonTest so a typo or API
 * change will break the build, not silently produce stale documentation.
 */

/** Host a session and join it; exchange one frame. */
@Suppress("unused")
internal fun sampleHostAndJoin() = runTest {
    val loom = InMemoryLoom()

    val host = loom.host(Pattern("Alice"))
    val joiner = loom.join(InMemoryTag("Bob"))

    // collect one frame from the host's incoming flow
    val receivedByHost = async {
        host.incoming.first()
    }

    joiner.broadcast("hello".encodeToByteArray())
    val frame = receivedByHost.await()

    check(frame.decodeToString() == "hello")
    check(frame.sender == joiner.selfId)

    host.close()
    joiner.close()
}

/** Collect the single-collection rule — wrap with shareIn for fan-out. */
@Suppress("unused")
internal fun sampleIncomingFanout() = runTest {
    val loom = InMemoryLoom()
    val host = loom.host(Pattern("Alice"))
    val joiner = loom.join(InMemoryTag("Bob"))

    // Collect three frames then stop; proves the flow is cold and single-shot.
    val collected = launch { host.incoming.take(3).toList() }

    repeat(3) { joiner.broadcast("frame-$it".encodeToByteArray()) }
    collected.join()

    host.close()
    joiner.close()
}

/** Check FabricAvailability before weaving on a conditional fabric. */
@Suppress("unused")
internal fun sampleFabricAvailability() {
    val loom = InMemoryLoom()
    when (val avail = loom.availability()) {
        is FabricAvailability.Available -> { /* ready to weave */ }
        is FabricAvailability.Unavailable -> error("Fabric not usable: ${avail.reason}")
        is FabricAvailability.Unknown -> { /* best-effort: attempt anyway, surface avail.reason */ }
    }
}

// ── MuxSeam ───────────────────────────────────────────────────────────────────

/**
 * Split one [Seam] into N independent logical channels via [MuxSeam].
 *
 * [Seam.incoming] is single-collection per the kuilt contract. [MuxSeam] takes
 * sole ownership of that collection and fans the stream out to per-channel views,
 * each prefixed with a 1-byte tag. Use this whenever two independent consumers
 * (e.g. a [us.tractat.kuilt.quilter.Quilter] and a Raft transport) must share
 * one underlying seam.
 */
@Suppress("unused")
internal fun sampleMuxSeamChannels() = runTest {
    val loom = InMemoryLoom()
    val seam = loom.host(Pattern("mux-demo"))

    val mux = MuxSeam(seam, backgroundScope)

    // Each channel gets a typed Seam view that strips the tag on reads and
    // prepends it on writes — the rest of your code sees a plain Seam.
    val replicatorSeam: Seam = mux.channel(0x00.toByte())
    val coordinatorSeam: Seam = mux.channel(0x01.toByte())

    // channel() is idempotent — calling it again with the same tag returns the same Seam.
    check(mux.channel(0x00.toByte()) === replicatorSeam)
    check(replicatorSeam !== coordinatorSeam)
}

// ── NamedMux ──────────────────────────────────────────────────────────────────

/**
 * Split one [Seam] into string-keyed logical channels via [NamedMux].
 *
 * [NamedMux] is the unbounded-namespace sibling of [MuxSeam]: frames carry a
 * UTF-8 name prefix (1–255 bytes). Use it for application namespaces where the
 * fixed 256-slot ceiling of a byte tag is too small. The two compose by nesting:
 * a [MuxSeam] byte-tag can carry a whole [NamedMux] subtree.
 *
 * [NamedMux.channel] is idempotent — the same name always returns the same [Seam]
 * instance — and thread-safe.
 */
@Suppress("unused")
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun sampleNamedMuxChannels() = runTest(UnconfinedTestDispatcher()) {
    val loom = InMemoryLoom()
    val rawA = loom.host(Pattern("named-mux-demo"))
    val rawB = loom.join(InMemoryTag("b"))

    val muxA = NamedMux(rawA, backgroundScope)
    val muxB = NamedMux(rawB, backgroundScope)

    val chatA: Seam = muxA.channel("chat")
    val chatB: Seam = muxB.channel("chat")
    val cursorA: Seam = muxA.channel("cursors")

    // channel() is idempotent — same name returns the same Seam instance.
    check(muxA.channel("chat") === chatA)
    check(chatA !== cursorA)

    // Frames sent on "chat" arrive only on the matching channel view.
    val received = async { chatB.incoming.first() }
    chatA.broadcast("hello".encodeToByteArray())
    check(received.await().decodeToString() == "hello")
}

/**
 * Host and join a table's session on a channel of a seam each device wove once, through
 * [NamedMux.loom]. The lobby rides another channel of the same seam, and nothing weaves twice.
 */
@Suppress("unused")
internal fun sampleNamedMuxLoom() = runTest(UnconfinedTestDispatcher()) {
    val mesh = InMemoryLoom()
    val muxA = NamedMux(mesh.host(Pattern("lobby")), backgroundScope)
    val muxB = NamedMux(mesh.join(InMemoryTag("lobby")), backgroundScope)

    // Each session lands on the channel its name picks.
    val tableOf: (Rendezvous) -> String = { rendezvous ->
        when (rendezvous) {
            is Rendezvous.New -> "table/${rendezvous.pattern.sessionName}"
            is Rendezvous.Existing -> "table/${rendezvous.tag.sessionName}"
        }
    }
    val hosted = muxA.loom(tableOf).host(Pattern("7"))
    val joined = muxB.loom(tableOf).join(InMemoryTag("7"))

    // The table's seam is the mux's channel, so weaving it again is the same seam.
    check(hosted === muxA.channel("table/7"))
    check(muxB.loom(tableOf).join(InMemoryTag("7")) === joined)

    val received = async { joined.incoming.first() }
    hosted.broadcast("deal".encodeToByteArray())
    check(received.await().decodeToString() == "deal")
}

// ── MuxClientLoom ─────────────────────────────────────────────────────────────

/**
 * Join two logical sessions over **one** base socket via [MuxClientLoom].
 *
 * A naive client opens a fresh connection per [Loom.join]; [MuxClientLoom] weaves the
 * base fabric once and serves each join as a named channel over a single [NamedMux].
 * `nameOf` maps each [Rendezvous] to a channel name, so `host` and `join` for the same
 * logical session land on the same channel.
 */
@Suppress("unused")
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun sampleMuxClientLoom() = runTest(UnconfinedTestDispatcher()) {
    val client = MuxClientLoom(
        base = InMemoryLoom(),
        baseRendezvous = Rendezvous.New(Pattern("base")),
        scope = backgroundScope,
        nameOf = { rendezvous ->
            when (rendezvous) {
                is Rendezvous.New -> rendezvous.pattern.sessionName
                is Rendezvous.Existing -> rendezvous.tag.sessionName
            }
        },
    )

    val lobby: Seam = client.join(InMemoryTag("lobby"))
    val table: Seam = client.join(InMemoryTag("table-7"))

    // Both channels ride one base socket; the same name is idempotent.
    check(lobby !== table)
    check(client.join(InMemoryTag("lobby")) === lobby)
}

// ── Weft ────────────────────────────────────────────────────────────────────────

/**
 * Recompute a per-dial value fresh on every attempt with a [Weft].
 *
 * A [Weft] is just `suspend () -> C` — a fabric [Loom] implementation invokes it inside its own
 * `weave()`, so the value is minted anew on the first dial and on every reconnect, never cached.
 * The motivating case is a single-use credential that must survive kuilt's transparent reconnect:
 * a ticket baked into a fixed URL is already spent by the first redial, but a `Weft` mints a fresh
 * one each time. This core-level sample shows only the idiom — a `Weft<String>` that returns a new
 * value on every call; the WebSocket/WebRTC fabrics consume one to decorate each dial.
 */
@Suppress("unused")
internal fun sampleWeft() = runTest {
    var minted = 0
    val ticket: Weft<String> = { "ticket-${minted++}" }

    // Each dial (here, each invocation) computes a fresh value — nothing is cached.
    assertEquals("ticket-0", ticket())
    assertEquals("ticket-1", ticket())
}

// ── Doc-alias samples (camelCase mirrors of backtick-named InMemoryLoomTest fns) ──

/**
 * The receiving [Seam] stamps `sender` from the sending peer's [PeerId].
 *
 * Alias for the `Swatch sender field on received broadcast equals sender PeerId`
 * test — the backtick name can't be an `include-symbol` target.
 */
@Suppress("unused")
internal fun sampleSwatchSenderField() = runTest {
    val factory = InMemoryLoom()
    val a = factory.host(Pattern("Alice"))
    val b = factory.join(InMemoryTag("Bob"))

    val deferred = async { b.incoming.first() }
    a.broadcast(byteArrayOf(0))
    val frame = deferred.await()

    assertEquals(a.selfId, frame.sender)
}

/**
 * [Seam.close] is idempotent — a second call must not throw.
 *
 * Alias for the `close is idempotent — calling twice does not throw` test.
 */
@Suppress("unused")
internal fun sampleCloseIsIdempotent() = runTest {
    val factory = InMemoryLoom()
    val link = factory.host(Pattern("Alice"))

    link.close()
    link.close() // must not throw
}

/**
 * Closing a peer removes it from every other peer's [Seam.peers] set.
 *
 * Alias for the `close removes the closing peer from every other peer's peers set` test.
 */
@Suppress("unused")
internal fun sampleCloseRemovesPeer() = runTest {
    val factory = InMemoryLoom()
    val a = factory.host(Pattern("Alice"))
    val b = factory.join(InMemoryTag("Bob"))
    val c = factory.join(InMemoryTag("Charlie"))

    b.close()

    val expected = setOf(a.selfId, c.selfId)
    assertEquals(expected, a.peers.value)
    assertEquals(expected, c.peers.value)
}

/**
 * The receiving [Seam] assigns sequence numbers starting at 1, increasing by 1.
 *
 * Alias for the `sequence on received frames is monotonically increasing starting from 1` test.
 */
@Suppress("unused")
internal fun sampleSequenceMonotonicallyIncreasing() = runTest {
    val factory = InMemoryLoom()
    val a = factory.host(Pattern("Alice"))
    val b = factory.join(InMemoryTag("Bob"))

    val frames = async { b.incoming.take(3).toList() }

    a.broadcast(byteArrayOf(1))
    a.broadcast(byteArrayOf(2))
    a.broadcast(byteArrayOf(3))

    val received = frames.await()
    assertEquals(1L, received[0].sequence)
    assertEquals(2L, received[1].sequence)
    assertEquals(3L, received[2].sequence)
}

/**
 * A broadcast from one peer is received by all other peers.
 *
 * Alias for the `broadcast from A causes B to receive the frame` test.
 */
@Suppress("unused")
internal fun sampleBroadcastReceived() = runTest {
    val factory = InMemoryLoom()
    val a = factory.host(Pattern("Alice"))
    val b = factory.join(InMemoryTag("Bob"))

    val receivedByB = async { b.incoming.first() }

    a.broadcast(byteArrayOf(1, 2, 3))

    val frame = receivedByB.await()
    assertEquals(Swatch(byteArrayOf(1, 2, 3), sender = a.selfId, sequence = 1L), frame)
}

/**
 * After host and join, both peers appear in each other's [Seam.peers] set.
 *
 * Alias for the `join after open causes both peers to appear in each other's peer set` test.
 */
@Suppress("unused")
internal fun sampleJoinPeerSet() = runTest {
    val factory = InMemoryLoom()
    val host = factory.host(Pattern("Alice"))
    val joiner = factory.join(InMemoryTag("Bob"))

    assertEquals(setOf(host.selfId, joiner.selfId), host.peers.value)
    assertEquals(setOf(host.selfId, joiner.selfId), joiner.peers.value)
}
