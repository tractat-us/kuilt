@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.MuxSeam
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.raft.ClusterConfig
import us.tractat.kuilt.raft.LeadershipLostException
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.NotLeaderException
import us.tractat.kuilt.raft.RaftNode
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.raft.test.FakeRaftNode
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

private const val PRESENCE_TAG: Byte = 2

/** Long enough for an in-memory frame and the host's reaction to it, and well inside the window. */
private val FRAME_TIME = 1.milliseconds

/** Past every detector's timeout and reconnect window, whichever the host started last. */
private val PAST_THE_WINDOW =
    fastLivenessConfig().timeout + fastLivenessConfig().reconnectWindow + fastLivenessConfig().interval * 4

/**
 * A scope for [gameHost] that stands alone, so a crash can be read back instead of failing the test
 * through `backgroundScope`'s reporter. It keeps `backgroundScope`'s dispatcher and takes a parentless
 * [Job], which is what a consumer's own session scope looks like.
 */
private class HostScope(testScope: TestScope) {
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

private fun TestScope.advance(duration: Duration) {
    advanceTimeBy(duration)
    runCurrent()
}

private fun TestScope.clock(): () -> Instant = { Instant.fromEpochMilliseconds(testScheduler.currentTime) }

private fun TestScope.monotonic() = MonotonicMillis { testScheduler.currentTime }

/** Every coroutine under this job, at any depth. */
private fun Job.descendantCount(): Int = children.sumOf { 1 + it.descendantCount() }

/** The host's liveness monitor is asked for [voter]'s seat, as [voter]'s own detector would ask. */
private fun GameSession.lose(voter: NodeId) {
    val monitor = assertNotNull(livenessMonitor, "rig: the host monitors its voters")
    val detector = assertNotNull(monitor.detectorJobForTest(voter), "rig: a detector watches ${voter.value}")
    monitor.requestEvictionForTest(EvictionRequest.Lost(voter, detector))
}

// ── Over real consensus ─────────────────────────────────────────────────────────────────────────

/** A real node, with its membership changes recorded so a test can say the rig fired. */
private class WatchedNode(private val delegate: RaftNode) : RaftNode by delegate {
    val attempts = mutableListOf<ClusterConfig>()
    val leadershipFailures = mutableListOf<Exception>()
    var beforeChange: suspend () -> Unit = {}
    var inFlight = 0
        private set

    override suspend fun changeMembership(target: ClusterConfig): ClusterConfig {
        attempts += target
        inFlight++
        try {
            beforeChange()
            return delegate.changeMembership(target)
        } catch (e: LeadershipLostException) {
            leadershipFailures += e
            throw e
        } catch (e: NotLeaderException) {
            leadershipFailures += e
            throw e
        } finally {
            inFlight--
        }
    }
}

private class RealTable(
    val hostScope: HostScope,
    val host: GameSession,
    val node: WatchedNode,
    val joiners: List<GameSession>,
)

private suspend fun TestScope.realTable(seatCount: Int): RealTable {
    val rawSeats = seats(InMemoryLoom(), seatCount)
    val hostScope = HostScope(this)
    var watched: WatchedNode? = null
    val placement = object : ConsensusPlacement {
        override val seating = ConsensusPlacement.SessionOwned.seating

        override fun node(scope: CoroutineScope, binding: ConsensusBinding): RaftNode =
            WatchedNode(ConsensusPlacement.SessionOwned.node(scope, binding)).also { watched = it }
    }
    val hostDeferred = async {
        hostScope.scope.gameHost(
            rawSeats.first(),
            peerCount = seatCount,
            raftConfig = fastRaftConfig(seed = 1L),
            livenessConfig = fastLivenessConfig(),
            clock = clock(),
            placement = placement,
            presenceClock = monotonic(),
            presenceRandom = Random(1L),
        )
    }
    val joinerDeferreds = rawSeats.drop(1).mapIndexed { i, raw ->
        async {
            backgroundScope.gameJoin(
                raw,
                raftConfig = fastRaftConfig(seed = 2L + i),
                presenceClock = monotonic(),
                presenceRandom = Random(2L + i),
            )
        }
    }
    val host = hostDeferred.await()
    val joiners = joinerDeferreds.map { it.await() }
    runCurrent()
    val node = assertNotNull(watched, "rig: the placement built a node")
    assertEquals(seatCount, node.membership.value.voters.size, "rig: every seat is taken")
    node.attempts.clear()
    return RealTable(hostScope, host, node, joiners)
}

// ── Over a rigged node ──────────────────────────────────────────────────────────────────────────

/** A leader whose membership changes do what the test says: they land at once unless [onChange] fails them. */
private class RiggedNode(private val fake: FakeRaftNode) : RaftNode by fake {
    val attempts = mutableListOf<ClusterConfig>()
    var onChange: suspend (ClusterConfig) -> Unit = {}
    var onClose: () -> Unit = {}

    fun setMembership(config: ClusterConfig) = fake.setMembership(config)

    fun setRole(role: RaftRole) = fake.setRole(role)

    override suspend fun changeMembership(target: ClusterConfig): ClusterConfig {
        attempts += target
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

    override suspend fun close() {
        onClose()
        fake.close()
    }
}

private class RiggedTable(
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
private fun TestScope.silentPeer(seam: Seam, seed: Long): NodeId {
    GamePresence(
        MuxSeam(seam, backgroundScope).channel(PRESENCE_TAG),
        backgroundScope,
        expectVirtualTime = true,
        clock = monotonic(),
        random = Random(seed),
    ).declarePresent()
    return NodeId(seam.selfId.value)
}

private suspend fun TestScope.riggedTable(seatCount: Int): RiggedTable {
    val loom = InMemoryLoom()
    val rawSeats = seats(loom, seatCount)
    val hostId = NodeId(rawSeats.first().selfId.value)
    val node = RiggedNode(
        FakeRaftNode(hostId, initialRole = RaftRole.Leader, initialMembership = ClusterConfig.ofVoters(setOf(hostId))),
    )
    val hostScope = HostScope(this)
    val peers = rawSeats.drop(1).mapIndexed { i, raw -> silentPeer(raw, seed = 2L + i) }
    val session = hostScope.scope.gameHost(
        rawSeats.first(),
        peerCount = seatCount,
        raftConfig = fastRaftConfig(seed = 1L),
        livenessConfig = fastLivenessConfig(),
        clock = clock(),
        hostDeclarationTimeout = FRAME_TIME,
        placement = ConsensusPlacement.preBuilt(node),
        presenceClock = monotonic(),
        presenceRandom = Random(1L),
    )
    runCurrent()
    assertEquals(seatCount, node.membership.value.voters.size, "rig: every seat is taken")
    node.attempts.clear()
    return RiggedTable(loom, hostScope, session, node, hostId, peers)
}

/**
 * Freeing a seat is a membership change, and that change can fail with nothing wrong with the host:
 * the voters it needs may be going too. The host loses its leadership, and must not lose its whole
 * scope with it. These tests also hold the monitor to what it does next (#3027).
 */
class FailedEvictionTest {

    // ── Real consensus: the failure reached on its own ──────────────────────────────────────────

    /**
     * Two of three devices die, the second at the moment the host gives up on the first. The host still
     * leads, so it tries the eviction, and the change needs an answer from the second, which has gone.
     */
    @Test
    fun `the host survives an eviction that loses its quorum`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = realTable(seatCount = 3)
            val (first, second) = table.joiners

            table.node.beforeChange = { second.close() }
            first.close()
            advance(PAST_THE_WINDOW)

            assertAll(
                { assertEquals(1, table.node.attempts.size, "rig: the host tried one eviction: ${table.node.attempts}") },
                { assertEquals(1, table.node.leadershipFailures.size, "rig: and it failed: ${table.node.leadershipFailures}") },
                { table.hostScope.assertSurvived() },
            )
        }

    /** The host closes with an eviction in flight, and closing fails that change under the monitor. */
    @Test
    fun `the host survives closing in the middle of an eviction`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = realTable(seatCount = 2)
            val hostId = NodeId(assertNotNull(table.host.lobbyPresence, "rig: the host has a lobby presence").replica.value)

            table.joiners.single().close()
            table.host.lose(table.node.membership.value.voters.single { it != hostId })
            runCurrent()
            assertEquals(1, table.node.inFlight, "rig: the eviction is in flight as the host closes")

            table.host.close()
            advance(PAST_THE_WINDOW)

            assertAll(
                { assertEquals(0, table.node.inFlight, "the change ended") },
                { table.hostScope.assertSurvived() },
            )
        }

    // ── A rigged node: exact failures, and what the monitor does after them ─────────────────────

    private fun survives(failure: Exception) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = riggedTable(seatCount = 3)
            table.node.failNextChange(failure)

            table.session.lose(table.peers.first())
            advance(FRAME_TIME)

            assertAll(
                { assertEquals(1, table.node.attempts.size, "rig: the eviction was tried, and failed") },
                { table.hostScope.assertSurvived() },
            )
        }

    @Test
    fun `the host survives losing its leadership in an eviction`() = survives(LeadershipLostException())

    @Test
    fun `the host survives an eviction refused because it no longer leads`() = survives(NotLeaderException())

    /** The control on how much is caught: a failure that says nothing about leadership is not hidden. */
    @Test
    fun `any other eviction failure still fails the scope`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = riggedTable(seatCount = 3)
            table.node.failNextChange(IllegalStateException("a stuck cluster"))

            table.session.lose(table.peers.first())
            advance(FRAME_TIME)

            assertEquals(listOf<String?>("a stuck cluster"), table.hostScope.crashes.map { it.message })
        }

    /** The change never landed, so the voter still holds its seat, and must not hold it for ever. */
    @Test
    fun `a voter whose eviction failed is watched again and freed at the window`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = riggedTable(seatCount = 2)
            table.node.failNextChange(LeadershipLostException())

            table.session.lose(table.peers.single())
            advance(FRAME_TIME)
            assertEquals(1, table.node.attempts.size, "rig: the first eviction was tried")
            assertEquals(2, table.node.membership.value.voters.size, "rig: and did not land")

            advance(PAST_THE_WINDOW)

            assertAll(
                { assertEquals(setOf(table.hostId), table.node.membership.value.voters, "the seat came free") },
                { table.hostScope.assertSurvived() },
            )
        }

    /**
     * The other half of an unknown outcome: the change landed and the call still failed. The seat is
     * free in the config, and somebody has to be let into it, so the host opens admission once it
     * loses the voter again.
     */
    @Test
    fun `an eviction that landed and still failed opens the seat at the window`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = riggedTable(seatCount = 2)
            val presence = assertNotNull(table.session.lobbyPresence, "rig: the host has a lobby presence")
            table.node.failNextChange(LeadershipLostException(), landing = true)

            table.session.lose(table.peers.single())
            advance(FRAME_TIME)
            assertEquals(setOf(table.hostId), table.node.membership.value.voters, "rig: the change landed")
            assertNotNull(presence.admissionClosed.value, "rig: and admission is still closed")

            advance(PAST_THE_WINDOW)
            assertNull(presence.admissionClosed.value, "admission is open for a replacement")

            val replacement = silentPeer(table.loom.join(InMemoryTag("replacement")), seed = 9L)
            advance(FRAME_TIME)
            assertAll(
                { assertTrue(replacement in table.node.membership.value.voters, "who takes the seat") },
                { table.hostScope.assertSurvived() },
            )
        }

    /**
     * The eviction lands, and the failure comes while the replacement is promoted. The promotion landed
     * too, so the replacement is a voter the host never recorded. It has to be watched like any other.
     */
    @Test
    fun `a replacement whose promotion landed and still failed is watched`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = riggedTable(seatCount = 2)
            table.session.lose(table.peers.single())
            advance(FRAME_TIME)
            assertEquals(setOf(table.hostId), table.node.membership.value.voters, "rig: the seat is free")

            // A promotion is two changes, learner then voter. Fail the second.
            table.node.onChange = { table.node.failNextChange(LeadershipLostException(), landing = true) }
            val replacement = silentPeer(table.loom.join(InMemoryTag("replacement")), seed = 9L)
            advance(FRAME_TIME)
            assertTrue(replacement in table.node.membership.value.voters, "rig: the promotion landed")

            advance(PAST_THE_WINDOW)

            assertAll(
                { assertEquals(setOf(table.hostId), table.node.membership.value.voters, "its seat came free at the window") },
                { table.hostScope.assertSurvived() },
            )
        }

    /**
     * Another voter's detector was stopped, as the vacate watcher stops one, and is still registered.
     * A stopped detector watches nobody, so the failure replaces it, and leaves a running one alone.
     */
    @Test
    fun `a failed eviction replaces a stopped detector and leaves a running one`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = riggedTable(seatCount = 4)
            val monitor = assertNotNull(table.session.livenessMonitor)
            val (failing, stopped, running) = table.peers
            val stoppedDetector = assertNotNull(monitor.detectorJobForTest(stopped))
            val runningDetector = assertNotNull(monitor.detectorJobForTest(running))
            stoppedDetector.cancel()
            table.node.failNextChange(LeadershipLostException())

            table.session.lose(failing)
            advance(FRAME_TIME)

            assertAll(
                { assertEquals(1, table.node.attempts.size, "rig: the eviction was tried, and failed") },
                { assertNotSame(stoppedDetector, monitor.detectorJobForTest(stopped), "the stopped one is replaced") },
                { assertTrue(monitor.detectorJobForTest(stopped)?.isActive == true, "by one that is running") },
                { assertTrue(monitor.detectorJobForTest(running) === runningDetector, "the running one is kept") },
                { assertTrue(runningDetector.isActive, "and still runs") },
            )
        }

    /**
     * Three voters die at once. The first eviction costs the host its leadership, so it is not leading
     * when it reads the other two losses, and their detectors have finished. It leads again soon after,
     * and by then nothing but a new detector can report either of them (#3027).
     */
    @Test
    fun `voters lost while the host was not leading come free once it leads again`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = riggedTable(seatCount = 4)
            table.node.onChange = {
                table.node.onChange = {}
                table.node.setRole(RaftRole.Follower)
                throw LeadershipLostException()
            }
            advance(PAST_THE_WINDOW)
            assertEquals(1, table.node.attempts.size, "rig: one eviction was tried, and failed")
            assertEquals(4, table.node.membership.value.voters.size, "rig: every seat is still taken")

            table.node.setRole(RaftRole.Leader)
            // Each eviction waits for its replacement, so there is one for every seat.
            val replacements = (1..3).map { i ->
                silentPeer(table.loom.join(InMemoryTag("replacement-$i")), seed = 9L + i)
            }
            advance(PAST_THE_WINDOW)

            assertAll(
                {
                    assertEquals(
                        emptySet(),
                        table.node.membership.value.voters intersect table.peers.toSet(),
                        "every dead voter's seat came free",
                    )
                },
                { assertEquals(3, replacements.count { r -> table.node.attempts.any { r in it.voters } }, "and was refilled") },
                { table.hostScope.assertSurvived() },
            )
        }

    /** A host that never leads again goes on watching its dead voters, with one detector each. */
    @Test
    fun `a host that never leads again keeps one detector for each dead voter`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = riggedTable(seatCount = 4)
            val monitor = assertNotNull(table.session.livenessMonitor)
            fun detectors() = table.peers.map { assertNotNull(monitor.detectorJobForTest(it)) }
            val hostJob = assertNotNull(table.hostScope.scope.coroutineContext[Job])
            table.node.setRole(RaftRole.Follower)
            val coroutinesAtFirst = hostJob.descendantCount()
            val coroutines = mutableListOf<Int>()
            val seen = detectors().toMutableSet()

            repeat(10) {
                advance(PAST_THE_WINDOW)
                seen += detectors()
                coroutines += hostJob.descendantCount()
            }

            assertAll(
                { assertTrue(seen.size > 2 * table.peers.size, "rig: detectors were replaced: ${seen.size}") },
                { assertEquals(detectors().toSet(), seen.filter { it.isActive }.toSet(), "only the current ones run") },
                { assertTrue(coroutines.all { it <= coroutinesAtFirst }, "nothing is left behind: $coroutinesAtFirst, then $coroutines") },
                { assertEquals(emptyList(), table.node.attempts, "it changed no membership") },
                { table.hostScope.assertSurvived() },
            )
        }

    // ── Closing the host stops the monitor ──────────────────────────────────────────────────────

    /** The control for the test below: left open, this table evicts at the window. */
    @Test
    fun `an open host evicts at the window`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = riggedTable(seatCount = 2)

            advance(PAST_THE_WINDOW)

            assertEquals(setOf(table.hostId), table.node.membership.value.voters, "the monitor evicted")
        }

    /** The session's scope is the caller's, and closing does not end it, so nothing else would stop this. */
    @Test
    fun `closing the host stops its monitor before its node`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = riggedTable(seatCount = 2)
            val detector = assertNotNull(table.session.livenessMonitor?.detectorJobForTest(table.peers.single()))
            var stoppedAtNodeClose: Boolean? = null
            table.node.onClose = { stoppedAtNodeClose = detector.isCancelled }

            table.session.close()
            advance(PAST_THE_WINDOW)

            assertAll(
                { assertEquals(true, stoppedAtNodeClose, "the monitor stopped before the node closed") },
                { assertEquals(emptyList(), table.node.attempts, "and evicted nobody afterwards") },
                { table.hostScope.assertSurvived() },
            )
        }
}
