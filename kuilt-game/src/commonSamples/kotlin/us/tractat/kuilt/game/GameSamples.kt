@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.serializer
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.Rga
import us.tractat.kuilt.crdt.RgaId
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.Quilter
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.quilter.freshReplicaId
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftConfig
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.raft.test.FakeRaftNode
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.fabric.InMemoryRoomFabric
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Samples for the game facade API used by `@sample` KDoc tags.
 *
 * Every function here is compiled as part of commonTest so a typo or API
 * change will break the build, not silently produce stale documentation.
 */

// ── gameHost / gameJoin ───────────────────────────────────────────────────────

/**
 * [gameHost] and [gameJoin] over an [InMemoryLoom]: appoint-the-host bootstrap path.
 *
 * Exactly one peer calls [gameHost]; the rest call [gameJoin]. Both suspend until the
 * cluster reaches [gameHost]'s requested [peerCount] voters, then return a [GameSession].
 * Pass a plain [us.tractat.kuilt.core.Seam] in both cases — muxing (Raft channel tag 1,
 * presence channel tag 2, app-envelope channel tag 3) is internal.
 *
 * After the calls return, drive the game through [TurnSequencer] over [GameSession.node]: any
 * node may [TurnSequencer.propose]; commits are delivered in order on every node via
 * [TurnSequencer.events]. Ride extra application traffic (chat, cursors, …) over
 * [GameSession.appChannel]; tear the session down with [GameSession.close].
 *
 * **Do not collect `seam.incoming` after calling [gameHost] or [gameJoin].** Each wraps
 * the seam in a [us.tractat.kuilt.core.MuxSeam] that becomes the sole consumer of
 * `seam.incoming` (ADR-034 single-collection). A second collector races the Raft engine.
 */
@Suppress("unused")
internal fun sampleGameHostJoin() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
    val loom = InMemoryLoom()
    val hostSeam = loom.host(Pattern("tic-tac-toe"))
    val joinSeam = loom.join(InMemoryTag("player-2"))

    // Launch concurrently: gameHost suspends while admitting joiners;
    // gameJoin suspends until the host promotes it to voter.
    val hostDeferred = async {
        backgroundScope.gameHost(
            hostSeam,
            peerCount = 2,
            raftConfig = RaftConfig(expectVirtualTime = true),
            // clock is the time of day, required with no default. Heartbeat liveness reads it, and so
            // does presence, so that a restarted host replaces its old entry. Production passes
            // { Clock.System.now() }; a test never reads the real clock, so it passes a fixed or virtual
            // instant.
            clock = { Instant.fromEpochMilliseconds(0) },
            // Presence times eviction on a monotonic clock and draws its anti-entropy peer from a
            // random. Production leaves both defaults. Under runTest gameHost throws while either
            // is still the default, naming the parameter, so a test passes virtual time and a seeded
            // random. Never pass a wall clock as presenceClock.
            presenceClock = MonotonicMillis { testScheduler.currentTime },
            presenceRandom = Random(seed = 1),
        )
    }
    val joinDeferred = async {
        backgroundScope.gameJoin(
            joinSeam,
            raftConfig = RaftConfig(expectVirtualTime = true),
            presenceClock = MonotonicMillis { testScheduler.currentTime },
            presenceRandom = Random(seed = 2),
            presenceWallClock = object : Clock {
                override fun now() = Instant.fromEpochMilliseconds(testScheduler.currentTime)
            },
        )
    }

    val host = hostDeferred.await()
    val joiner = joinDeferred.await()

    // Both nodes are voters. propose() may be called on any node —
    // followers forward to the leader transparently.
    val hostGame = TurnSequencer(host.node, Int.serializer())
    val joinerGame = TurnSequencer(joiner.node, Int.serializer())

    val move = hostGame.propose(1)
    assertEquals(1, move.action)

    // Any node may propose; the joiner's call is forwarded to the host (leader).
    val joinerMove = joinerGame.propose(2)
    assertEquals(2, joinerMove.action)

    // Ride an application channel (chat, cursors, …) over the same fabric as consensus.
    // Create the receiving channel before broadcasting: an existing view buffers frames,
    // but frames for an unopened name are not replayed. runCurrent() lets async create it.
    val incoming = async { joiner.appChannel("chat").incoming.first() }
    runCurrent()
    host.appChannel("chat").broadcast(byteArrayOf(0x68, 0x69)) // "hi"
    assertEquals(2, incoming.await().payloadSize)

    // Collect committed turns on any node in the game loop:
    // scope.launch {
    //     joinerGame.events.collect { event ->
    //         when (event) {
    //             is TurnEvent.Committed -> applyMove(event.indexed.index, event.indexed.action)
    //             is TurnEvent.Reset -> resetStateMachine(event.snapshot)
    //         }
    //     }
    // }

    // Tear the session down when done (stops the node, then closes the fabric).
    host.close()
    joiner.close()
}

// ── gameHost with ReturnPolicy.Quorum ─────────────────────────────────────────

/**
 * [gameHost] with [ReturnPolicy.Quorum]: start the game once a majority has joined.
 *
 * The host asks for three players and returns as soon as two are seated (itself and one joiner)
 * instead of waiting for the third. Under [ReturnPolicy.FullMembership] this sample would never
 * return, since only two peers ever connect. Admission carries on in the background on the
 * caller's scope, so a latecomer is seated whenever it connects.
 */
@Suppress("unused")
internal fun sampleGameHostQuorum() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
    val loom = InMemoryLoom()
    val hostSeam = loom.host(Pattern("three-player"))
    val joinSeam = loom.join(InMemoryTag("player-2"))

    // Start with a majority (peerCount / 2 + 1 = 2 of 3); latecomers join in the background.
    val hostDeferred = async {
        backgroundScope.gameHost(
            hostSeam,
            peerCount = 3,
            returnAt = ReturnPolicy.Quorum,
            raftConfig = RaftConfig(expectVirtualTime = true),
            clock = { Instant.fromEpochMilliseconds(0) },
            presenceClock = MonotonicMillis { testScheduler.currentTime },
            presenceRandom = Random(seed = 1),
        )
    }
    val joinDeferred = async {
        backgroundScope.gameJoin(
            joinSeam,
            raftConfig = RaftConfig(expectVirtualTime = true),
            presenceClock = MonotonicMillis { testScheduler.currentTime },
            presenceRandom = Random(seed = 2),
            presenceWallClock = object : Clock {
                override fun now() = Instant.fromEpochMilliseconds(testScheduler.currentTime)
            },
        )
    }

    val host = hostDeferred.await()
    val joiner = joinDeferred.await()

    // Both peers hold seats; the third stays open for a latecomer.
    assertEquals(2, host.node.membership.value.voters.size)

    host.close()
    joiner.close()
}

// ── gameNode ──────────────────────────────────────────────────────────────────

/**
 * [gameNode] over an [InMemoryLoom]: roster-given bootstrap path.
 *
 * Every peer builds the same [NodeId] set and calls [gameNode]; Raft's own election
 * picks the leader symmetrically — no pre-Raft coordination step required.
 * Returns a [GameSession] immediately (no waiting for other peers).
 *
 * Use this path when all participating peers' identities are known before the
 * session starts (e.g. from matchmaking). For the appoint-the-host path (dynamic
 * join without a fixed roster) see [sampleGameHostJoin].
 */
@Suppress("unused")
internal fun sampleGameNode() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
    val loom = InMemoryLoom()
    val seam1 = loom.host(Pattern("my-game"))
    val seam2 = loom.join(InMemoryTag("player-2"))

    val id1 = NodeId(seam1.selfId.value)
    val id2 = NodeId(seam2.selfId.value)
    val voterIds = setOf(id1, id2)

    // Both peers call gameNode with the same voter set. Raft elects one leader.
    val session1 = backgroundScope.gameNode(seam1, voterIds, raftConfig = RaftConfig(expectVirtualTime = true))
    val session2 = backgroundScope.gameNode(seam2, voterIds, raftConfig = RaftConfig(expectVirtualTime = true))

    // Both sessions are live. Drive the game through TurnSequencer over either node:
    // propose() is forwarded to the leader transparently by Raft.
    // For a concrete propose + committed example see sampleGameHostJoin.
    TurnSequencer(session1.node, Int.serializer())
    TurnSequencer(session2.node, Int.serializer())

    // Ride named application channels (chat, cursors, …) over the same fabric.
    //
    // Create the receiving channel BEFORE broadcasting. Its view buffers frames even before
    // incoming is collected, but frames for an unopened name are not replayed. Under
    // StandardTestDispatcher the async below is queued; runCurrent() lets it create the view.
    val chatIncoming = async { session2.appChannel("chat").incoming.first() }
    runCurrent()
    session1.appChannel("chat").broadcast(byteArrayOf(0x68, 0x69)) // "hi"
    assertEquals(2, chatIncoming.await().payloadSize)

    session1.close()
    session2.close()
}

// ── ConsensusPlacement: server-core ───────────────────────────────────────────

/**
 * [ConsensusPlacement.serverCore] over [gameNode]: the all-servers-vote authority placement.
 *
 * Three "server" peers form the voter core — all of them vote in this game — and a player
 * rides as a learner, admitted into the replicated config by the core leader. Every peer,
 * server and player alike, bootstraps through the same [gameNode] call; only the injected
 * placement decides where quorum lives. The consuming layer ([TurnSequencer],
 * [GameSession.appChannel]) is identical to the phone-host placement.
 */
@Suppress("unused")
internal fun sampleServerCorePlacement() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
    val loom = InMemoryLoom()
    val server1 = loom.host(Pattern("hosted-game"))
    val server2 = loom.join(InMemoryTag("server-2"))
    val server3 = loom.join(InMemoryTag("server-3"))
    val playerSeam = loom.join(InMemoryTag("player"))

    val core = setOf(
        NodeId(server1.selfId.value),
        NodeId(server2.selfId.value),
        NodeId(server3.selfId.value),
    )
    val placement = ConsensusPlacement.serverCore(core)

    // Seeded per-node RNG breaks election-timeout symmetry deterministically under virtual time.
    fun config(seed: Long) = RaftConfig(expectVirtualTime = true, random = Random(seed))

    backgroundScope.gameNode(server1, core, raftConfig = config(1), placement = placement)
    backgroundScope.gameNode(server2, core, raftConfig = config(2), placement = placement)
    backgroundScope.gameNode(server3, core, raftConfig = config(3), placement = placement)
    val player = backgroundScope.gameNode(playerSeam, core, raftConfig = config(4), placement = placement)

    // The core elects among the servers; the player is admitted as a learner and proposes via
    // learner→leader forwarding — the same TurnSequencer code as every other placement.
    val game = TurnSequencer(player.node, Int.serializer())
    val move = game.propose(1)
    assertEquals(1, move.action)
}

// ── SpeculativeSequencer ──────────────────────────────────────────────────────

/**
 * [SpeculativeSequencer] for a simple counter game.
 *
 * Optimistically applies local moves before the Raft quorum commits them, then
 * rolls back and replays if the committed order differs from what was predicted.
 * The [SpeculativeGame] implementation must be **pure and deterministic** — replay
 * correctness depends on it.
 *
 * [speculativeState][SpeculativeSequencer.speculativeState] is always current (with
 * optimistically applied local moves on top); the UI can observe it directly.
 *
 * Runs on an [UnconfinedTestDispatcher] so `async` starts its body eagerly, the way a
 * real UI dispatcher would: that is what lets the assertion below observe the optimistic
 * apply. Under `runTest`'s default `StandardTestDispatcher` the `async` is merely
 * *queued*, so `propose` has not begun and the state still reads empty — a property of
 * the test scheduler, not of [SpeculativeSequencer] (#2289).
 */
@Suppress("unused")
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun sampleSpeculativeSequencer() = runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
    // A trivially pure game: state is a list of committed integers.
    val counterGame = object : SpeculativeGame<List<Int>, Int> {
        override fun apply(state: List<Int>, action: Int): List<Int> = state + action
        override fun snapshot(state: List<Int>): List<Int> = state.toList()
        override fun restore(snapshot: List<Int>): List<Int> = snapshot.toList()
    }

    val node = FakeRaftNode()
    node.setRole(RaftRole.Leader)
    val sequencer = TurnSequencer(node, Int.serializer())

    // Hold the quorum open, so the in-flight window this sequencer exists to fill is
    // actually observable. A real Raft round-trip suspends inside propose; the default
    // FakeRaftNode commits without ever suspending, which would collapse the window to
    // nothing and make the optimistic state indistinguishable from the committed state.
    val quorum = CompletableDeferred<Unit>()
    val commit = node.proposeBehavior
    node.proposeBehavior = { command -> quorum.await(); commit(command) }

    val speculative = SpeculativeSequencer(
        sequencer = sequencer,
        game = counterGame,
        initialState = emptyList(),
        scope = backgroundScope,
    )

    // Optimistic apply: speculativeState reflects 42 immediately, while the proposal is
    // still in flight — no quorum has committed anything yet.
    val proposed = async { speculative.propose(42) }
    assertEquals(listOf(42), speculative.speculativeState.value)
    assertEquals(1, speculative.pendingCount)

    // Once quorum confirms, pending count drops to 0 and the same state is authoritative.
    quorum.complete(Unit)
    val indexed = proposed.await()
    assertEquals(42, indexed.action)
    speculative.awaitConfirmedCount(1)
    assertEquals(0, speculative.pendingCount)
    assertEquals(listOf(42), speculative.speculativeState.value)
}

// ── TurnSequencer ─────────────────────────────────────────────────────────────

/**
 * [TurnSequencer] for a tic-tac-toe game.
 *
 * Hides all Raft machinery — [propose] submits a typed action and suspends
 * until a quorum commits it; [TurnSequencer.events] delivers every committed
 * action ([TurnEvent.Committed]) in order on all nodes (leader and followers alike).
 *
 * In production, replace [FakeRaftNode] with a real `raftNode(...)` connected
 * to peers over a [us.tractat.kuilt.core.Seam].
 */
@Suppress("unused")
internal fun sampleTurnSequencer() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
    @Serializable data class Move(val row: Int, val col: Int)

    val node = FakeRaftNode()
    node.setRole(RaftRole.Leader)
    val game = TurnSequencer(node, serializer<Move>())

    // On every node — collect the committed turn stream.
    // scope.launch { game.committed.collect { (index, move) -> applyMove(index, move) } }

    // On any node — propose the local player's move (forwarded to the leader if needed).
    game.propose(Move(row = 0, col = 0))  // X top-left
    game.propose(Move(row = 1, col = 1))  // O centre
    game.propose(Move(row = 0, col = 1))  // X top-centre

    val committed = game.events
        .filterIsInstance<TurnEvent.Committed<Move>>()
        .map { it.indexed.action }
        .take(3)
        .toList()
    assertEquals(listOf(Move(0, 0), Move(1, 1), Move(0, 1)), committed)
}

/**
 * [TurnSequencer.eventsFrom]: rebuild a game from the log, then keep following it.
 *
 * The three moves below commit before anything collects, so [TurnSequencer.events] would never
 * deliver them. A real consumer keeps collecting for as long as the game lives; `take(3)` ends the
 * sample.
 */
@Suppress("unused")
internal fun sampleRestoreFromLog() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
    val node = FakeRaftNode()
    node.setRole(RaftRole.Leader)
    val game = TurnSequencer(node, Int.serializer())
    listOf(5, 7, 1).forEach { game.propose(it) }

    val scores = mutableListOf<Int>()
    game.eventsFrom(1L).take(3).collect { event ->
        when (event) {
            is TurnEvent.Committed -> scores += event.indexed.action
            // The log below the snapshot is gone: start again from the snapshot, then carry on.
            is TurnEvent.Reset -> {
                scores.clear()
                scores += event.snapshot.state.map { it.toInt() }
            }
        }
    }
    assertEquals(listOf(5, 7, 1), scores)
}

// ── chat over appChannel ──────────────────────────────────────────────────────

/**
 * Convergent CRDT chat log over [GameSession.appChannel], sharing the consensus fabric.
 *
 * Two peers each build a [Quilter]`<`[Rga]`<String>>` on `appChannel("chat")`. Because
 * [appChannel] is a named view within the mux already owned by the session, chat frames
 * travel over the same [us.tractat.kuilt.core.Seam] as Raft — no second connection. The
 * application owns the entire name namespace; there are no reserved names.
 *
 * Creating the channel subscribes its view; arriving deltas wait in its spool until collected.
 * Deltas arriving before the peer creates the named channel are not replayed (`replay = 0`).
 * Quilter heals those gaps through state exchange.
 */
@Suppress("unused")
internal fun sampleGameChat() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
    val loom = InMemoryLoom()
    val seamAlice = loom.host(Pattern("my-game"))
    val seamBob = loom.join(InMemoryTag("bob"))

    val id1 = NodeId(seamAlice.selfId.value)
    val id2 = NodeId(seamBob.selfId.value)
    val voterIds = setOf(id1, id2)

    val alice = backgroundScope.gameNode(seamAlice, voterIds, raftConfig = RaftConfig(expectVirtualTime = true))
    val bob = backgroundScope.gameNode(seamBob, voterIds, raftConfig = RaftConfig(expectVirtualTime = true))

    // Both peers attach a Quilter<Rga<String>> to the "chat" app channel. A test hands each one
    // virtual time and a seeded random; production leaves both defaults.
    val chatSerializer = Rga.wireSerializer(serializer<String>())
    val aliceChat = Quilter(
        replica = freshReplicaId(seamAlice.selfId),
        seam = alice.appChannel("chat"),
        initial = Rga.empty(),
        stateSerializer = chatSerializer,
        scope = backgroundScope,
        config = QuilterConfig(expectVirtualTime = true),
        clock = MonotonicMillis { testScheduler.currentTime },
        random = Random(seed = 1),
    )
    val bobChat = Quilter(
        replica = freshReplicaId(seamBob.selfId),
        seam = bob.appChannel("chat"),
        initial = Rga.empty(),
        stateSerializer = chatSerializer,
        scope = backgroundScope,
        config = QuilterConfig(expectVirtualTime = true),
        clock = MonotonicMillis { testScheduler.currentTime },
        random = Random(seed = 2),
    )

    // Each peer appends a message to its local RGA replica, then broadcasts the delta.
    fun Quilter<Rga<String>>.chat(msg: String) {
        val (_, op) = state.value.insertAfter(replica, RgaId.HEAD, msg)
        apply(Patch(Rga.empty<String>().apply(op)))
    }
    aliceChat.chat("alice: hello")
    bobChat.chat("bob: hello")
    delay(10) // advance virtual time so delta broadcasts deliver to both peers

    // Both RGAs converge to the same ordered log of two messages.
    assertEquals(aliceChat.state.value.toList(), bobChat.state.value.toList())
    assertEquals(2, aliceChat.state.value.toList().size)

    alice.close()
    bob.close()
}

// ── Game-per-room: many games over one connection set ────────────────────────

/**
 * [gameHostedRoom] / [gameJoinRoom] / [gameNodeRoom] over one session-mux fabric: **two
 * concurrent games on one server, one connection per client, each game with its own
 * [ConsensusPlacement]**.
 *
 * The server weaves a single `MuxServerLoom` (here via the packaged
 * [InMemoryRoomFabric][us.tractat.kuilt.test.fabric.InMemoryRoomFabric] double); each game
 * lives in its own named room. Room `"casual"` is an appoint-the-host game — the server hosts
 * and the player is promoted to voter. Room `"ranked"` is a server-core game — quorum stays on
 * the server and the player rides as a learner. Both run at the same time over the same
 * connection set, structurally isolated: a peer that never sent a frame on a room's channel is
 * absent from that room's fanout and membership.
 */
@Suppress("unused")
internal fun sampleGameRooms() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
    val dispatcher = requireNotNull(coroutineContext[kotlin.coroutines.ContinuationInterceptor])
    val fabric = InMemoryRoomFabric(backgroundScope, dispatcher, random = Random(0))
    val clock = { Instant.fromEpochMilliseconds(0) }
    fun config(seed: Long) = RaftConfig(expectVirtualTime = true, random = Random(seed))

    // Room "casual": appoint-the-host — the server hosts, alice takes a voter seat.
    val casualHost = async {
        backgroundScope.gameHostedRoom(
            fabric.serverLoom, "casual", peerCount = 2,
            raftConfig = config(1), random = Random(11), clock = clock,
            presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(31),
        )
    }
    val casualAlice = async {
        backgroundScope.gameJoinRoom(
            fabric.clientLoom(PeerId("alice"), Random(21)), "casual",
            raftConfig = config(2), random = Random(12), clock = clock,
            presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(32),
        )
    }

    // Room "ranked": server-core — every voter seat is the server's; bob rides as a learner.
    val core = setOf(NodeId("server"))
    val placement = ConsensusPlacement.serverCore(core)
    backgroundScope.gameNodeRoom(
        fabric.serverLoom, "ranked", voterIds = core,
        raftConfig = config(3), random = Random(13), clock = clock, placement = placement,
    )
    val rankedBob = backgroundScope.gameNodeRoom(
        fabric.clientLoom(PeerId("bob"), Random(22)), "ranked", voterIds = core,
        raftConfig = config(4), random = Random(14), clock = clock, placement = placement,
    )

    // Both games converge independently — same TurnSequencer code, different authority.
    val casualMove = TurnSequencer(casualAlice.await().node, Int.serializer()).propose(1)
    val rankedMove = TurnSequencer(rankedBob.node, Int.serializer()).propose(2)
    assertEquals(1, casualMove.action)
    assertEquals(2, rankedMove.action)
    casualHost.await().close()
}

// ── gameOverRoom: presence from a game ────────────────────────────────────────

/**
 * [gameOverRoom] over an already-formed [us.tractat.kuilt.session.Room]: the game surfaces the
 * room's presence directly.
 *
 * A game bootstrapped over a room **is** a [RoomGameSession] — so
 * [RoomGameSession.presence] is the backing room's `events` and [RoomGameSession.roster] is its
 * `roster`. There is no hand-wired `room.events` → presence adapter: "who dropped / who's back" is
 * answered with the same [us.tractat.kuilt.session.MembershipEvent] +
 * [us.tractat.kuilt.session.Member] vocabulary a plain [us.tractat.kuilt.session.Room] emits.
 *
 * Presence here is **link liveness** — a [us.tractat.kuilt.session.MembershipEvent.Resumed] a few
 * seconds after a drop can be a legitimate link heal, not a bug; layer human "seated / away" state
 * on top. A real app hands `gameOverRoom` a room adopted from an election lobby; this sample forms
 * one the plain host/join way. `gameOverRoom` takes ownership of the room — tear both down with
 * [RoomGameSession.close], never `room.leave()` directly.
 *
 * [newDevice] makes each peer's key store, one per device: a real app passes its platform store
 * (`DeviceKeyStore.platform(appId, …)`). The test running this sample passes fake stores, since
 * admission signs with the device key (#3211) and a real key on wasmJs is a WebCrypto promise, which
 * a virtual-time test cannot wait on. [personas] is the host's persona cache, which checks
 * signatures in the same scheme as the host's store: a real app keeps the default, and the test
 * passes a fake one beside its fake stores.
 */
@Suppress("unused")
internal fun sampleGameOverRoom(newDevice: () -> DeviceKeyStore, personas: PersonaCache = PersonaCache.inMemory(64)) = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
    val loom = InMemoryLoom()
    val clock = { Instant.fromEpochMilliseconds(0) }
    fun factory() = SeamRoomFactory(loom, backgroundScope, clock, newDevice(), actAs = { ActAs.Device }, deviceId = { "test-device" })

    // Two peers form one room; the host hands its room to gameOverRoom.
    val hostRoom = factory().host(Pattern("my-game"), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), personas))
    backgroundScope.launch { factory().join(InMemoryTag("my-game")) }
    hostRoom.roster.first { it.size == 1 }

    val game = backgroundScope.gameOverRoom(
        hostRoom,
        raftConfig = RaftConfig(expectVirtualTime = true, random = Random(1)),
    )

    // Render "who dropped / who's back" from the game's presence — the room's vocabulary, unchanged:
    // game.presence.collect { event ->
    //     when (event) {
    //         is MembershipEvent.Partitioned -> greyOut(event.peerId) // a link went silent
    //         is MembershipEvent.Resumed -> unGrey(event.peerId)      // …a legitimate link heal
    //         else -> Unit
    //     }
    // }
    assertEquals(1, game.roster.value.size) // the joiner is a live member of the game's roster

    game.close()
}
