@file:OptIn(
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.ElementGoneException
import us.tractat.kuilt.crdt.ElementId
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.JsonContent
import us.tractat.kuilt.crdt.JsonCrdt
import us.tractat.kuilt.crdt.JsonEditor
import us.tractat.kuilt.crdt.JsonPath
import us.tractat.kuilt.crdt.LWWMap
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.PNCounter
import us.tractat.kuilt.crdt.Rga
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.RgaId
import us.tractat.kuilt.crdt.piece
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.freshPeerId
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.serializer
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Samples for the quilter (replicator) API used by `@sample` KDoc tags.
 *
 * Every function here is compiled as part of commonTest so a typo or API
 * change will break the build, not silently produce stale documentation.
 */

// ── Quilter convenience API ───────────────────────────────────────────────────

/**
 * Convenience [Quilter] factory + [Quilter.mutate]:
 * pass the serializer of the state.
 * Replica id defaults to `ReplicaId(seam.selfId.value)`.
 */
@Suppress("unused")
internal fun sampleQuilterConvenience() = runTest(
    StandardTestDispatcher(),
    timeout = TEST_WEDGE_BACKSTOP,
) {
    val loom = InMemoryLoom()
    val seamAlice = loom.host(Pattern("vote-tally"))
    val seamBob = loom.join(InMemoryTag("bob"))

    // No manual QuiltCodec(...) wrapping needed.
    // Under runTest, read the test's clock and a seeded random, never the real ones.
    val cfg = QuilterConfig(expectVirtualTime = true)
    val virtualTime = MonotonicMillis { testScheduler.currentTime }
    val aliceTally = Quilter(
        seamAlice, PNCounter.ZERO, PNCounter.serializer(), backgroundScope,
        config = cfg, clock = virtualTime, random = Random(seed = 1),
    )
    val bobTally = Quilter(
        seamBob, PNCounter.ZERO, PNCounter.serializer(), backgroundScope,
        config = cfg, clock = virtualTime, random = Random(seed = 2),
    )

    kotlinx.coroutines.delay(1)

    // mutate removes the state.value repetition at every call site.
    aliceTally.mutate { it.increment(aliceTally.replica, 3L) }
    bobTally.mutate { it.decrement(bobTally.replica, 1L) }

    kotlinx.coroutines.delay(10)

    assertEquals(2L, aliceTally.state.value.value)
    assertEquals(aliceTally.state.value.value, bobTally.state.value.value)
}

// ── Quilter conditional write ─────────────────────────────────────────────────

/**
 * [Quilter.mutateOrSkip]: read the shared state, decide, and *maybe* write — atomically.
 *
 * Returning `null` from the transform means "write nothing". The decision is made against the
 * state the patch would have landed on, and a refusal publishes no frame at all — unlike a
 * hand-rolled identity patch, which costs a sequence number and an empty delta to every peer.
 */
@Suppress("unused")
internal fun sampleQuilterMutateOrSkip() = runTest(
    StandardTestDispatcher(),
    timeout = TEST_WEDGE_BACKSTOP,
) {
    val loom = InMemoryLoom()
    val seam = loom.host(Pattern("seat-claims"))

    val seats = Quilter(
        seam,
        LWWMap.empty<String, String>(),
        LWWMap.serializer(serializer<String>(), serializer<String>()),
        backgroundScope,
        config = QuilterConfig(expectVirtualTime = true),
        clock = MonotonicMillis { testScheduler.currentTime },
        random = Random(seed = 1),
    )

    // Claim a seat only if it is still free. Read and write are one atomic step, so no other
    // writer can take the seat between the check and the publish.
    fun claim(seat: String, player: String, at: Long): Boolean =
        seats.mutateOrSkip { board ->
            if (board[seat] != null) null else board.set(seats.replica, at, seat, player)
        }

    assertEquals(true, claim("north", "alice", 1L), "the seat was free — published")
    assertEquals(false, claim("north", "bob", 2L), "already taken — nothing published, no frame sent")
    assertEquals("alice", seats.state.value["north"])
}

// ── Quilter shared document ───────────────────────────────────────────────────

/**
 * A [JsonCrdt] that two phones share: add an element and keep its id, make two writes as one change, and
 * handle a tap on an element that somebody else has just removed.
 */
@Suppress("unused")
internal fun sampleQuilterSharedDocument() = runTest(
    StandardTestDispatcher(),
    timeout = TEST_WEDGE_BACKSTOP,
) {
    val loom = InMemoryLoom()
    val seamAnn = loom.host(Pattern("dinner"))
    val seamBob = loom.join(InMemoryTag("bob"))

    val cfg = QuilterConfig(expectVirtualTime = true)
    val virtualTime = MonotonicMillis { testScheduler.currentTime }

    // At each start of the app: the document that was stored, if there is one, and a new id to write under.
    fun share(seam: Seam, stored: JsonCrdt = JsonCrdt.empty()) = Quilter(
        seam = seam,
        initial = stored,
        valueSerializer = JsonCrdt.serializer(),
        scope = backgroundScope,
        replica = ReplicaId(freshPeerId().value),
        config = cfg, clock = virtualTime, random = Random(seed = 1), // an app leaves these three out
    )
    val ann = share(seamAnn)
    val bob = share(seamBob)
    kotlinx.coroutines.delay(1)

    val venues = JsonPath("venues")

    // Ann adds a venue at the end of the list, and keeps its id to find it again.
    fun addVenue(name: String): ElementId {
        lateinit var added: ElementId
        ann.mutate { doc ->
            doc.edit(ann.replica) {
                added = insert(venues, after = elements(venues).lastOrNull(), JsonContent.Object("name" to JsonContent.Value(name)))
            }
        }
        return added
    }
    val cafe = venues / addVenue("Café")
    addVenue("Park")
    kotlinx.coroutines.delay(10)

    // Bob writes a new name and a price as one change, so nobody sees one without the other.
    bob.mutate { doc ->
        doc.edit(bob.replica) {
            set(cafe / "name", JsonContent.Value("Café Rosa"))
            set(cafe / "price", JsonContent.Value(20))
        }
    }
    kotlinx.coroutines.delay(10)
    val rosa = JsonContent.Object("name" to JsonContent.Value("Café Rosa"), "price" to JsonContent.Value(20))
    assertEquals<JsonContent?>(rosa, ann.state.value[cafe])

    // Bob taps a new price. Says whether the café was still there. Nothing is changed or sent if not.
    fun tapPrice(price: Int): Boolean =
        try {
            bob.mutate { doc -> doc.edit(bob.replica) { set(cafe / "price", JsonContent.Value(price)) } }
            true
        } catch (gone: ElementGoneException) {
            false // tell Bob that somebody removed the café
        }
    assertTrue(tapPrice(18))
    kotlinx.coroutines.delay(10)

    // Ann has seen that price and removes the café. That reaches Bob, and he taps once more.
    ann.mutate { doc -> doc.edit(ann.replica) { remove(cafe) } }
    kotlinx.coroutines.delay(10)
    assertEquals(false, tapPrice(16))
    assertEquals(ann.state.value, bob.state.value)
}

/**
 * A [JsonCrdt] that outlives the app, written under **a new id at each start**. Then it may be stored at any time.
 */
@Suppress("unused")
internal fun sampleQuilterStoredDocument() = runTest(
    StandardTestDispatcher(),
    timeout = TEST_WEDGE_BACKSTOP,
) {
    val loom = InMemoryLoom()
    val seamBob = loom.host(Pattern("list"))
    val cfg = QuilterConfig(expectVirtualTime = true)
    val virtualTime = MonotonicMillis { testScheduler.currentTime }
    var file: ByteArray? = null

    fun start(seam: Seam, scope: CoroutineScope): Quilter<JsonCrdt> {
        val stored = file?.let { Cbor.decodeFromByteArray(JsonCrdt.serializer(), it) } ?: JsonCrdt.empty()
        val list = Quilter(
            seam = seam,
            initial = stored,
            valueSerializer = JsonCrdt.serializer(),
            scope = scope,
            replica = ReplicaId(freshPeerId().value),
            config = cfg, clock = virtualTime, random = Random(seed = 1), // an app leaves these three out
        )
        // Store the document each time it changes, whoever changed it.
        scope.launch { list.state.collect { doc -> file = Cbor.encodeToByteArray(JsonCrdt.serializer(), doc) } }
        return list
    }

    val bob = Quilter(
        seamBob, JsonCrdt.empty(), JsonCrdt.serializer(), backgroundScope,
        config = cfg, clock = virtualTime, random = Random(seed = 2),
    )
    val firstRun = CoroutineScope(backgroundScope.coroutineContext + Job())
    val before = start(loom.join(InMemoryTag("ann")), firstRun)
    before.mutate { doc -> doc.edit(before.replica) { set(JsonPath("milk"), JsonContent.Value(true)) } }
    kotlinx.coroutines.delay(10)
    firstRun.cancel()

    val after = start(loom.join(InMemoryTag("ann again")), backgroundScope)
    assertEquals(setOf("milk"), after.state.value.keys, "it was in the file")
    after.mutate { doc -> doc.edit(after.replica) { set(JsonPath("eggs"), JsonContent.Value(true)) } }
    kotlinx.coroutines.delay(10)
    assertEquals(setOf("eggs", "milk"), bob.state.value.keys)
}

/**
 * A [JsonCrdt] written under **the same id at each start**. Then each write has to be stored before it is sent. The app is killed
 * here right after it has stored one, and nothing is lost.
 */
@Suppress("unused")
internal fun sampleQuilterStoreThenSend() = runTest(
    StandardTestDispatcher(),
    timeout = TEST_WEDGE_BACKSTOP,
) {
    val loom = InMemoryLoom()
    val seamBob = loom.host(Pattern("list"))
    val cfg = QuilterConfig(expectVirtualTime = true)
    val virtualTime = MonotonicMillis { testScheduler.currentTime }
    fun open(seam: Seam, stored: JsonCrdt, scope: CoroutineScope) = Quilter(
        seam, stored, JsonCrdt.serializer(), scope, replica = ReplicaId(freshPeerId().value),
        config = cfg, clock = virtualTime, random = Random(seed = 1),
    )

    var file = JsonCrdt.empty()
    var killed = false
    suspend fun save(doc: JsonCrdt) {
        file = doc
        if (killed) kotlinx.coroutines.awaitCancellation()
    }
    val me = ReplicaId("Ann's phone")
    val oneAtATime = Mutex()

    // Make the change, store the document with it, and only then send it. One write at a time.
    suspend fun Quilter<JsonCrdt>.storeThenSend(write: JsonEditor.() -> Unit) = oneAtATime.withLock {
        val change = state.value.edit(me, write)
        save(state.value.piece(change))
        apply(change)
    }

    val bob = open(seamBob, JsonCrdt.empty(), backgroundScope)
    val firstRun = CoroutineScope(backgroundScope.coroutineContext + Job())
    val before = open(loom.join(InMemoryTag("ann")), file, firstRun)
    before.storeThenSend { set(JsonPath("milk"), JsonContent.Value(true)) }
    kotlinx.coroutines.delay(10)
    killed = true
    firstRun.launch { before.storeThenSend { set(JsonPath("bread"), JsonContent.Value(true)) } }
    kotlinx.coroutines.delay(10)
    firstRun.cancel()
    kotlinx.coroutines.delay(10)
    assertEquals(setOf("milk"), bob.state.value.keys, "the bread is stored and was never sent")

    killed = false
    val after = open(loom.join(InMemoryTag("ann again")), file, backgroundScope)
    after.storeThenSend { set(JsonPath("eggs"), JsonContent.Value(true)) }
    kotlinx.coroutines.delay(10)
    assertEquals(setOf("bread", "eggs", "milk"), bob.state.value.keys)
}

// ── A peer on a newer build ──────────────────────────────────────────────────

/**
 * [Quilter.peersAhead]: tell the user to update when somebody in the room runs a kuilt too new for
 * this one to follow.
 *
 * The newer peer is made up here: it sends a state that says it needs a newer reader. Nothing of it
 * is applied, and local writes go on.
 */
@Suppress("unused")
internal fun sampleQuilterPeersAhead() = runTest(
    StandardTestDispatcher(),
    timeout = TEST_WEDGE_BACKSTOP,
) {
    val me = PeerId("alice")
    val newerPeer = PeerId("bob")
    val seam = FakeSeam(selfId = me, initialPeers = setOf(me, newerPeer))
    val tally = Quilter(
        seam, PNCounter.ZERO, PNCounter.serializer(), backgroundScope,
        config = QuilterConfig(expectVirtualTime = true),
        clock = MonotonicMillis { testScheduler.currentTime },
        random = Random(seed = 1),
    )

    val notices = mutableListOf<String>()
    backgroundScope.launch {
        tally.peersAhead.collect { ahead ->
            if (ahead.isNotEmpty()) notices += "Update this app to see what ${ahead.size} player(s) add"
        }
    }

    val fromANewerBuild = QuiltMessage.FullState(ReplicaId(newerPeer.value), state = byteArrayOf(), needs = Int.MAX_VALUE)
    seam.deliver(newerPeer, Cbor.encodeToByteArray(QuiltMessage.serializer(), fromANewerBuild))
    kotlinx.coroutines.delay(1)

    assertEquals(setOf(newerPeer), tally.peersAhead.value)
    assertEquals(listOf("Update this app to see what 1 player(s) add"), notices)
}

// ── Quilter teardown ──────────────────────────────────────────────────────────

/**
 * [Quilter.drainAndClose]: publish a last write, then leave, without the close cancelling it.
 *
 * `apply` and `mutate` return with the frame still queued on the replica's own scope, and a plain
 * `close()` cancels that scope. Here Alice's goodbye reaches Bob because she drains first; the
 * timeout is hers to choose, since a seam can hold a send for as long as it likes.
 */
@Suppress("unused")
internal fun sampleQuilterDrainAndClose() = runTest(
    StandardTestDispatcher(),
    timeout = TEST_WEDGE_BACKSTOP,
) {
    val loom = InMemoryLoom()
    val seamAlice = loom.host(Pattern("table"))
    val seamBob = loom.join(InMemoryTag("bob"))

    val serializer = LWWMap.serializer(serializer<String>(), serializer<String>())
    val cfg = QuilterConfig(expectVirtualTime = true)
    val virtualTime = MonotonicMillis { testScheduler.currentTime }
    val alice = Quilter(
        seamAlice, LWWMap.empty<String, String>(), serializer, backgroundScope,
        config = cfg, clock = virtualTime, random = Random(seed = 1),
    )
    val bob = Quilter(
        seamBob, LWWMap.empty<String, String>(), serializer, backgroundScope,
        config = cfg, clock = virtualTime, random = Random(seed = 2),
    )
    kotlinx.coroutines.delay(1)

    // Publish the goodbye, then wait for it to reach the seam before closing.
    alice.mutate { it.set(alice.replica, 1L, "alice", "left") }
    kotlinx.coroutines.withTimeout(5.seconds) { alice.drainAndClose() }

    kotlinx.coroutines.delay(1)
    assertEquals("left", bob.state.value["alice"])
}

// ── Quilter basic setup ───────────────────────────────────────────────────────

/**
 * Basic [Quilter] setup over a [us.tractat.kuilt.core.Seam].
 *
 * Host a session, build a replicator, apply a mutation, and read the live
 * converged state via `state`. The mutation is broadcast to all current peers
 * automatically; every peer's `state` flow reflects the merge.
 */
@Suppress("unused")
internal fun sampleQuilterSetup() = runTest(
    StandardTestDispatcher(),
    timeout = TEST_WEDGE_BACKSTOP,
) {
    val loom = InMemoryLoom()
    val seam = loom.host(Pattern("my-session"))

    val cfg = QuilterConfig(expectVirtualTime = true)
    val replicator = Quilter(
        replica = ReplicaId(seam.selfId.value),
        seam = seam,
        initial = GCounter.ZERO,
        stateSerializer = GCounter.serializer(),
        scope = backgroundScope,
        config = cfg,
        // Under runTest, read the test's clock and a seeded random, never the real ones.
        clock = MonotonicMillis { testScheduler.currentTime },
        random = Random(seed = 1),
    )

    // Apply a mutation — the delta is broadcast to all current peers automatically.
    replicator.apply(replicator.state.value.inc(replicator.replica, 1L))

    // state is a StateFlow — always the current converged value.
    assertEquals(1L, replicator.state.value.value)
}

// ── Quilter session-metadata ──────────────────────────────────────────────────

/**
 * [Quilter] + [LWWMap] for live-converging session metadata (display names).
 *
 * `LWWMap<PeerId, String>` gives each key per-entry last-writer-wins semantics.
 * Backed by a `room.channel("member-metadata")` in production; shown here over
 * a plain seam for brevity.
 */
@Suppress("unused")
internal fun sampleQuilterSessionMetadata() = runTest(
    StandardTestDispatcher(),
    timeout = TEST_WEDGE_BACKSTOP,
) {
    val loom = InMemoryLoom()
    val seamAlice = loom.host(Pattern("session"))
    val seamBob = loom.join(InMemoryTag("bob"))

    val cfg = QuilterConfig(expectVirtualTime = true)
    val virtualTime = MonotonicMillis { testScheduler.currentTime }
    val msgSer = QuiltCodec(LWWMap.serializer(PeerId.serializer(), serializer<String>()))

    val aliceRep = Quilter(
        replica = ReplicaId(seamAlice.selfId.value),
        seam = seamAlice,
        initial = LWWMap.empty<PeerId, String>(),
        stateSerializer = msgSer.stateSerializer,
        scope = backgroundScope,
        config = cfg,
        clock = virtualTime,
        random = Random(seed = 1),
    )
    val bobRep = Quilter(
        replica = ReplicaId(seamBob.selfId.value),
        seam = seamBob,
        initial = LWWMap.empty<PeerId, String>(),
        stateSerializer = msgSer.stateSerializer,
        scope = backgroundScope,
        config = cfg,
        clock = virtualTime,
        random = Random(seed = 2),
    )

    kotlinx.coroutines.delay(1)

    // Each peer writes its own display name. LWWMap gives per-key last-writer-wins.
    // LWWMap.set returns a Patch — the one cell it wrote — and mutate broadcasts exactly
    // that, so the frame is the same size whatever the map already holds.
    aliceRep.mutate { it.set(aliceRep.replica, timestamp = 1L, key = seamAlice.selfId, value = "Alice") }
    bobRep.mutate { it.set(bobRep.replica, timestamp = 1L, key = seamBob.selfId, value = "Bob") }

    kotlinx.coroutines.delay(10)

    // rep.state is the live-converging display-name map — both peers converge.
    assertEquals("Alice", aliceRep.state.value[seamAlice.selfId])
    assertEquals("Alice", bobRep.state.value[seamAlice.selfId])
}

// ── Rga chat replicator ───────────────────────────────────────────────────────

/**
 * Rga-backed live chat over a [us.tractat.kuilt.core.Seam] via [Quilter].
 *
 * [us.tractat.kuilt.crdt.Rga] gives a total order for concurrent inserts, so
 * every peer sees the same message list. Append a message by inserting after
 * the last element; collect `state` to render the live chat log.
 */
@Suppress("unused")
internal fun sampleRgaChatReplicator() = runTest(
    StandardTestDispatcher(),
    timeout = TEST_WEDGE_BACKSTOP,
) {
    val loom = InMemoryLoom()
    val seamAlice = loom.host(Pattern("chat"))
    val seamBob = loom.join(InMemoryTag("bob"))

    val cfg = QuilterConfig(expectVirtualTime = true)
    val virtualTime = MonotonicMillis { testScheduler.currentTime }
    val msgSer = QuiltCodec(Rga.wireSerializer(serializer<String>()))

    val alice = ReplicaId(seamAlice.selfId.value)
    val bob = ReplicaId(seamBob.selfId.value)

    val aliceChat = Quilter(
        replica = alice,
        seam = seamAlice,
        initial = Rga.empty<String>(),
        stateSerializer = msgSer.stateSerializer,
        scope = backgroundScope,
        config = cfg,
        clock = virtualTime,
        random = Random(seed = 1),
    )
    val bobChat = Quilter(
        replica = bob,
        seam = seamBob,
        initial = Rga.empty<String>(),
        stateSerializer = msgSer.stateSerializer,
        scope = backgroundScope,
        config = cfg,
        clock = virtualTime,
        random = Random(seed = 2),
    )

    kotlinx.coroutines.delay(1)

    // Send a message — appended to the shared list, propagated to all peers.
    fun sendMessage(rep: Quilter<Rga<String>>, replicaId: ReplicaId, text: String) {
        val current = rep.state.value
        val (_, op) = current.insertAfter(replicaId, RgaId.HEAD, text)
        rep.apply(Patch(Rga.empty<String>().apply(op)))
    }

    sendMessage(aliceChat, alice, "hello from alice")
    sendMessage(bobChat, bob, "hello from bob")

    kotlinx.coroutines.delay(10)

    // Render the live chat log — both peers converge to the same sequence.
    assertEquals(aliceChat.state.value.toList(), bobChat.state.value.toList())
    assertEquals(2, aliceChat.state.value.toList().size)
}

// ── Sparse delta-target set (Phase-1 gossip mesh) ────────────────────────────

/**
 * [Quilter] with a sparse [deltaTargets] selector and a seeded [random].
 *
 * In a partial-mesh topology each peer only pushes deltas to its handful of
 * active neighbours. Pass a `deltaTargets` lambda that returns that subset so
 * the GC watermark tracks only those neighbours' acks — not the whole room.
 * Peers left out of the target set still converge via the periodic anti-entropy
 * full-state reconcile; they just don't participate in ack-based GC.
 *
 * Inject a seeded [Random] in tests so anti-entropy's peer selection is
 * reproducible under virtual time.
 */
@Suppress("unused")
internal fun sampleQuilterSparseDeltaTargets() = runTest(
    StandardTestDispatcher(),
    timeout = TEST_WEDGE_BACKSTOP,
) {
    val loom = InMemoryLoom()
    val seamA = loom.host(Pattern("sparse-mesh"))
    val seamB = loom.join(InMemoryTag("b"))

    // In a real GossipSeam this would be the active-neighbour view (~k peers).
    // Here we restrict A's delta targets to B only — C (a hypothetical third peer)
    // would converge via anti-entropy rather than blocking GC.
    val activeNeighbours: Set<PeerId> = setOf(seamB.selfId)

    val cfg = QuilterConfig(expectVirtualTime = true)
    val virtualTime = MonotonicMillis { testScheduler.currentTime }
    val repA = Quilter(
        seam = seamA,
        initial = GCounter.ZERO,
        valueSerializer = GCounter.serializer(),
        scope = backgroundScope,
        config = cfg,
        clock = virtualTime,
        deltaTargets = { _ -> activeNeighbours },  // GC against neighbours only
        random = Random(seed = 42),                // reproducible anti-entropy order
    )
    val repB = Quilter(
        seam = seamB,
        initial = GCounter.ZERO,
        valueSerializer = GCounter.serializer(),
        scope = backgroundScope,
        config = cfg,
        clock = virtualTime,
        random = Random(seed = 43),
    )

    kotlinx.coroutines.delay(1)
    repA.mutate { it.inc(repA.replica, 5L) }
    kotlinx.coroutines.delay(10)

    // B converges via the normal delta path (it is in activeNeighbours).
    assertEquals(5L, repA.state.value.value)
    assertEquals(repA.state.value.value, repB.state.value.value)
}

/**
 * A type wrapping a [Quilter] takes a clock, defaults it to [MonotonicMillis.System], and passes it
 * on, and does the same with its random and [Random.Default]. Production gets kuilt's own objects;
 * a test under virtual time injects `MonotonicMillis { testScheduler.currentTime }` and a seeded
 * [Random].
 */
@Suppress("unused")
internal fun sampleForwardDefaultClock() = runTest(
    StandardTestDispatcher(),
    timeout = TEST_WEDGE_BACKSTOP,
) {
    class Scoreboard(
        seam: us.tractat.kuilt.core.Seam,
        scope: kotlinx.coroutines.CoroutineScope,
        clock: MonotonicMillis = MonotonicMillis.System, // forward kuilt's default, don't rebuild it
        random: Random = Random.Default,                 // the same holds for the random
    ) {
        val points = Quilter(
            seam, GCounter.ZERO, GCounter.serializer(), scope,
            config = QuilterConfig(expectVirtualTime = true),
            clock = clock,
            random = random,
        )
    }

    val loom = InMemoryLoom()
    var reads = 0
    val virtualTime = MonotonicMillis { reads++; testScheduler.currentTime }
    val alice = Scoreboard(loom.host(Pattern("scores")), backgroundScope, virtualTime, Random(seed = 1))
    val bob = Scoreboard(loom.join(InMemoryTag("bob")), backgroundScope, virtualTime, Random(seed = 2))

    kotlinx.coroutines.delay(1)
    alice.points.mutate { it.inc(alice.points.replica, 2L) }
    kotlinx.coroutines.delay(10)

    assertEquals(2L, bob.points.state.value.value)
    assertTrue(reads > 0, "the wrapper never forwarded its clock: reads=$reads")
}

// ── Doc-alias samples (camelCase mirrors of backtick-named test fns) ──────────

/**
 * Live vote tally over two peers using [PNCounter] + [Quilter].
 *
 * Each peer owns its own [ReplicaId] slot: increments record upvotes, decrements
 * record downvotes. [Quilter] broadcasts deltas automatically; both replicas
 * converge to the same net count regardless of which peer applied which vote.
 *
 * Alias for the `upvotes and downvotes from two peers converge to the correct net tally`
 * test in `VoteTallyTest` — the backtick name can't be an `include-symbol` target.
 */
@Suppress("unused")
internal fun sampleVoteTally() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
    val loom = InMemoryLoom()
    val seamAlice = loom.host(Pattern("vote-tally"))
    val seamBob = loom.join(InMemoryTag("bob"))

    val cfg = QuilterConfig(expectVirtualTime = true)
    val virtualTime = MonotonicMillis { testScheduler.currentTime }
    val aliceTally = Quilter(
        seamAlice, PNCounter.ZERO, PNCounter.serializer(), backgroundScope,
        config = cfg, clock = virtualTime, random = Random(seed = 1),
    )
    val bobTally = Quilter(
        seamBob, PNCounter.ZERO, PNCounter.serializer(), backgroundScope,
        config = cfg, clock = virtualTime, random = Random(seed = 2),
    )

    kotlinx.coroutines.delay(1) // let collectors subscribe under StandardTestDispatcher

    // Alice casts 3 upvotes for the post.
    aliceTally.mutate { it.increment(aliceTally.replica, 3L) }

    // Bob casts 1 upvote and then 1 downvote (changed his mind).
    bobTally.mutate { it.increment(bobTally.replica, 1L) }
    bobTally.mutate { it.decrement(bobTally.replica, 1L) }

    // Alice adds another upvote concurrently.
    aliceTally.mutate { it.increment(aliceTally.replica, 2L) }

    kotlinx.coroutines.delay(10) // advance virtual time so all delta broadcasts deliver

    // Both replicas converge to the same net tally: alice +3+2=5, bob +1−1=0 → total 5.
    assertEquals(5L, aliceTally.state.value.value)
    assertEquals(aliceTally.state.value.value, bobTally.state.value.value)
}

