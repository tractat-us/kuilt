@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.MuxSeam
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.raft.ClusterConfig
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.NotLeaderException
import us.tractat.kuilt.raft.RaftNode
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.raft.test.FakeRaftNode
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

private const val PRESENCE_TAG: Byte = 2

/** Long enough for an in-memory frame and the host's reaction to it, and well inside the window. */
internal val FRAME_TIME = 1.milliseconds

/** Past every detector's timeout and reconnect window, whichever the host started last. */
internal val PAST_THE_WINDOW =
    fastLivenessConfig().timeout + fastLivenessConfig().reconnectWindow + fastLivenessConfig().interval * 4

/**
 * A scope for [gameHost] that stands alone, so a crash can be read back instead of failing the test
 * through `backgroundScope`'s reporter. It keeps `backgroundScope`'s dispatcher and takes a parentless
 * [Job], which is what a consumer's own session scope looks like.
 */
internal class HostScope(testScope: TestScope) {
    val crashes = mutableListOf<Throwable>()
    val scope = CoroutineScope(
        testScope.backgroundScope.coroutineContext + Job() + CoroutineExceptionHandler { _, e -> crashes += e },
    )

    init {
        // Parentless, so nothing else ends it, and one re-arming timer left here would spin `runTest`'s
        // cleanup for ever. Tied to the background scope, that holds on every path out of a test.
        testScope.backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                scope.cancel()
            }
        }
    }

    fun assertSurvived() {
        assertAll(
            { assertEquals(emptyList(), crashes, "nothing escaped into the host's scope") },
            { assertTrue(scope.isActive, "the host's scope is still active") },
        )
    }
}

internal fun TestScope.advance(duration: Duration) {
    advanceTimeBy(duration)
    runCurrent()
}

internal fun TestScope.clock(): () -> Instant = { Instant.fromEpochMilliseconds(testScheduler.currentTime) }

/** [clock] as the wall clock of a presence board. */
internal fun TestScope.virtualWallClock(): Clock = clock().asClock()

/** A wall clock that stands at 0, so that a count on a presence board goes up by random steps alone. */
internal val STOPPED_WALL_CLOCK: Clock = { Instant.fromEpochMilliseconds(0) }.asClock()

/**
 * Runs [body] once for each of [rounds], each in a scope of its own that ends with it. The loop has to be inside `runTest`:
 * on wasm `runTest` only returns a promise, so a loop around it waits for none of them, and their failures are lost.
 */
internal suspend fun TestScope.inEachOf(rounds: IntRange, body: suspend (round: Int, scope: CoroutineScope) -> Unit) {
    for (round in rounds) {
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
        body(round, scope)
        scope.cancel()
        runCurrent()
    }
}

internal fun TestScope.monotonic() = MonotonicMillis { testScheduler.currentTime }

/** Every coroutine under this job, at any depth. */
internal fun Job.descendantCount(): Int = children.sumOf { 1 + it.descendantCount() }

/** The host's liveness monitor is asked for [voter]'s seat, as [voter]'s own detector would ask. */
internal fun GameSession.lose(voter: NodeId) {
    val monitor = assertNotNull(livenessMonitor, "rig: the host monitors its voters")
    val detector = assertNotNull(monitor.detectorJobForTest(voter), "rig: a detector watches ${voter.value}")
    monitor.requestEvictionForTest(EvictionRequest.Lost(voter, detector))
}

// ── Over a rigged node ──────────────────────────────────────────────────────────────────────────

/**
 * A leader whose membership changes do what the test says: they land at once unless [onChange] fails
 * them. While it is not leading it refuses them, as a real node does.
 */
internal class RiggedNode(private val fake: FakeRaftNode) : RaftNode by fake {
    val attempts = mutableListOf<ClusterConfig>()
    var onChange: suspend (ClusterConfig) -> Unit = {}
    var onClose: suspend () -> Unit = {}

    fun setMembership(config: ClusterConfig) = fake.setMembership(config)

    fun setRole(role: RaftRole) = fake.setRole(role)

    override suspend fun changeMembership(target: ClusterConfig): ClusterConfig {
        attempts += target
        if (fake.role.value !is RaftRole.Leader) throw NotLeaderException()
        onChange(target)
        fake.setMembership(target)
        return target
    }

    /** The next change throws [failure], first landing if [landing], and every one after it lands. */
    fun failNextChange(failure: Exception, landing: Boolean = false) {
        onChange = { target ->
            onChange = {}
            if (landing) fake.setMembership(target)
            throw failure
        }
    }

    /** [failNextChange], and the node stops leading as it fails. */
    fun loseTheLeadOnNextChange(failure: Exception, landing: Boolean = false) {
        onChange = { target ->
            onChange = {}
            if (landing) fake.setMembership(target)
            fake.setRole(RaftRole.Follower)
            throw failure
        }
    }

    override suspend fun close() {
        onClose()
        fake.close()
    }
}

internal class RiggedTable(
    val loom: InMemoryLoom,
    val hostScope: HostScope,
    val session: GameSession,
    val node: RiggedNode,
    val hostId: NodeId,
    val peers: List<NodeId>,
)

/**
 * A peer that is only a seat and a presence board. It answers no heartbeat, so the host loses it one
 * window after it starts watching it.
 */
internal fun TestScope.silentPeer(seam: Seam, seed: Long): NodeId {
    boardPeer(MuxSeam(seam, backgroundScope), seed).declarePresent()
    return NodeId(seam.selfId.value)
}

/** [silentPeer], but one that answers heartbeats, so the host never loses it while its seam is open. */
internal fun TestScope.livePeer(seam: Seam, seed: Long): NodeId {
    liveBoard(seam, seed)
    return NodeId(seam.selfId.value)
}

/** [livePeer], for a test that goes on writing to its presence board. */
internal fun TestScope.liveBoard(seam: Seam, seed: Long): GamePresence {
    val mux = MuxSeam(seam, backgroundScope)
    val presence = boardPeer(mux, seed)
    backgroundScope.answerHeartbeatPings(mux.channel(HEARTBEAT_CHANNEL), presence)
    presence.declarePresent()
    return presence
}

/** A peer that asks for a place in the gallery, not a seat. */
internal fun TestScope.spectatingPeer(seam: Seam, seed: Long): NodeId {
    boardPeer(MuxSeam(seam, backgroundScope), seed).declareSpectate()
    return NodeId(seam.selfId.value)
}

private fun TestScope.boardPeer(mux: MuxSeam, seed: Long) = GamePresence(
    mux.channel(PRESENCE_TAG),
    backgroundScope,
    expectVirtualTime = true,
    clock = monotonic(),
    random = Random(seed),
    wallClock = virtualWallClock(),
)

/** A table with all [seatCount] seats taken by silent peers. */
internal suspend fun TestScope.riggedTable(seatCount: Int): RiggedTable =
    riggedTable(seatCount, seated = seatCount, returnAt = ReturnPolicy.FullMembership) { raw, seed -> silentPeer(raw, seed) }

/**
 * A table of [seatCount] seats with [seated] of them taken, host included, each by a [peer], as the
 * host returns. Under [ReturnPolicy.Quorum] with fewer seated, the latecomer loop is waiting to fill the rest.
 * With no [livenessConfig] nobody evicts anybody.
 */
internal suspend fun TestScope.riggedTable(
    seatCount: Int,
    seated: Int,
    returnAt: ReturnPolicy,
    maxSpectators: Int = 0,
    livenessConfig: HeartbeatConfig? = fastLivenessConfig(),
    peer: TestScope.(Seam, Long) -> NodeId,
): RiggedTable {
    val loom = InMemoryLoom()
    val rawSeats = seats(loom, seated)
    val hostId = NodeId(rawSeats.first().selfId.value)
    val node = RiggedNode(
        FakeRaftNode(hostId, initialRole = RaftRole.Leader, initialMembership = ClusterConfig.ofVoters(setOf(hostId))),
    )
    val hostScope = HostScope(this)
    val peers = rawSeats.drop(1).mapIndexed { i, raw -> peer(raw, 2L + i) }
    val session = hostScope.scope.gameHost(
        rawSeats.first(),
        peerCount = seatCount,
        returnAt = returnAt,
        allowSpectators = maxSpectators > 0,
        maxSpectators = maxSpectators,
        raftConfig = fastRaftConfig(seed = 1L),
        livenessConfig = livenessConfig,
        clock = clock(),
        hostDeclarationTimeout = FRAME_TIME,
        placement = ConsensusPlacement.preBuilt(node),
        presenceClock = monotonic(),
        presenceRandom = Random(1L),
    )
    runCurrent()
    assertEquals(seated, node.membership.value.voters.size, "rig: every early seat is taken")
    node.attempts.clear()
    return RiggedTable(loom, hostScope, session, node, hostId, peers)
}
