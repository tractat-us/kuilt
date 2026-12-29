@file:OptIn(
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package us.tractat.kuilt.game

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.raft.Committed
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftNode
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.test.Direction
import us.tractat.kuilt.test.FaultySeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Acceptance tests for freed-seat voter replacement after a permanent departure (#594).
 *
 * All tests use [StandardTestDispatcher] + 5 s virtual-time bound. Nodes run on
 * [backgroundScope]; time advances with bounded [advanceTimeBy] + [runCurrent] calls —
 * never [advanceUntilIdle].
 *
 * [fastLivenessConfig] sets: interval = 5 ms, timeout = 10 ms, reconnectWindow = 50 ms.
 * The whole loss window traverses in < 100 ms of virtual time.
 */
class GameReplacementTest {

    /**
     * A 3-voter game where one voter goes permanently silent (its outbound link is partitioned and it stays on the roster).
     *
     * Virtual time is advanced past the [HeartbeatConfig.reconnectWindow]. The leader must:
     * 1. Detect [PeerLost] and evict the dead voter (roster 3 → 2).
     * 2. Re-open the admission loop so a fresh [gameJoin] is admitted (roster 2 → 3).
     * 3. The replacement replays the committed log.
     */
    @Test
    fun lostVoterSeatFreedAndReplacedByNewJoin() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val (hostRaw, j1Raw, deadRaw) = seats(loom, 3)

        val livenessConfig = fastLivenessConfig()
        var nowMs = 0L
        val clock = { Instant.fromEpochMilliseconds(nowMs) }

        val hostDeferred = async {
            backgroundScope.gameHost(
                hostRaw,
                peerCount = 3,
                raftConfig = fastRaftConfig(seed = 1L),
                livenessConfig = livenessConfig,
                clock = clock,
                presenceClock = MonotonicMillis { testScheduler.currentTime },
                presenceRandom = Random(1L),
            )
        }
        val j1Deferred = async { backgroundScope.gameJoin(j1Raw, raftConfig = fastRaftConfig(seed = 2L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(2L), presenceWallClock = virtualWallClock()) }
        val dead = FaultySeam(deadRaw, backgroundScope)
        val deadDeferred = async { backgroundScope.gameJoin(dead, raftConfig = fastRaftConfig(seed = 3L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(3L), presenceWallClock = virtualWallClock()) }

        val host = hostDeferred.await()
        j1Deferred.await()
        deadDeferred.await()

        // Commit an action at full quorum before the peer departs.
        TurnSequencer(host.node, Int.serializer()).propose(1)

        // Simulate permanent departure: the peer stays on the roster and sends nothing, so the
        // HeartbeatPartitionDetector observes silence >= timeout + reconnectWindow and emits PeerLost.
        dead.partition(Direction.Outbound)
        val windowMs = livenessConfig.timeout.inWholeMilliseconds +
            livenessConfig.reconnectWindow.inWholeMilliseconds +
            livenessConfig.interval.inWholeMilliseconds * 4
        nowMs = windowMs
        advanceTimeBy(windowMs)
        runCurrent()

        // Wait for the leader to commit the membership shrink (3 → 2 voters).
        awaitVoterCount(host.node, expectedCount = 2)

        // A new peer connects and takes the freed seat.
        val replacementRaw = loom.join(InMemoryTag("replacement"))
        val replacement = backgroundScope.gameJoin(replacementRaw, raftConfig = fastRaftConfig(seed = 4L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(4L), presenceWallClock = virtualWallClock())

        // The replacement can replay the full committed log.
        val replAction = replacement.node.committedFrom(1)
            .mapNotNull { decodeAppInt(it) }
            .first()
        assertEquals(1, replAction, "replacement must replay the committed action from before departure")
    }

    /**
     * Evicting a lost voter and admitting its replacement must keep an admitted spectator (#3135).
     *
     * The eviction and the replacement's promotion are both membership changes; neither may drop
     * the spectator from the learner set, or it stops receiving the log.
     */
    @Test
    fun replacingALostVoterKeepsTheSpectator() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val (hostRaw, j1Raw, deadRaw) = seats(loom, 3)
        val spectateRaw = loom.join(InMemoryTag("spectator"))
        val spectatorId = NodeId(spectateRaw.selfId.value)

        val livenessConfig = fastLivenessConfig()
        var nowMs = 0L
        val clock = { Instant.fromEpochMilliseconds(nowMs) }

        val hostDeferred = async {
            backgroundScope.gameHost(
                hostRaw,
                peerCount = 3,
                allowSpectators = true,
                maxSpectators = 1,
                raftConfig = fastRaftConfig(seed = 1L),
                livenessConfig = livenessConfig,
                clock = clock,
                presenceClock = MonotonicMillis { testScheduler.currentTime },
                presenceRandom = Random(1L),
            )
        }
        val j1Deferred = async { backgroundScope.gameJoin(j1Raw, raftConfig = fastRaftConfig(seed = 2L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(2L), presenceWallClock = virtualWallClock()) }
        val dead = FaultySeam(deadRaw, backgroundScope)
        val deadDeferred = async { backgroundScope.gameJoin(dead, raftConfig = fastRaftConfig(seed = 3L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(3L), presenceWallClock = virtualWallClock()) }
        val spectateDeferred = async {
            backgroundScope.gameSpectate(spectateRaw, raftConfig = fastRaftConfig(seed = 5L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(5L), presenceWallClock = virtualWallClock())
        }

        val host = hostDeferred.await()
        j1Deferred.await()
        deadDeferred.await()
        val spectator = spectateDeferred.await()
        assertEquals(setOf(spectatorId), host.node.membership.value.learners, "spectator must be a learner before the loss")

        dead.partition(Direction.Outbound)
        val windowMs = livenessConfig.timeout.inWholeMilliseconds +
            livenessConfig.reconnectWindow.inWholeMilliseconds +
            livenessConfig.interval.inWholeMilliseconds * 4
        nowMs = windowMs
        advanceTimeBy(windowMs)
        runCurrent()
        awaitVoterCount(host.node, expectedCount = 2)

        val replacementRaw = loom.join(InMemoryTag("replacement"))
        backgroundScope.gameJoin(replacementRaw, raftConfig = fastRaftConfig(seed = 4L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(4L), presenceWallClock = virtualWallClock())
        awaitVoterCount(host.node, expectedCount = 3)

        TurnSequencer(host.node, Int.serializer()).propose(7)
        val spectatorSaw = withTimeoutOrNull(5.seconds) {
            spectator.node.committedFrom(1).mapNotNull { decodeAppInt(it) }.first { it == 7 }
        }
        val after = host.node.membership.value

        assertAll(
            { assertTrue(NodeId(replacementRaw.selfId.value) in after.voters, "replacement must be a voter: $after") },
            { assertEquals(setOf(spectatorId), after.learners, "spectator evicted from learners: $after") },
            { assertEquals(7, spectatorSaw, "spectator must keep receiving entries committed after the replacement") },
        )
    }

    /**
     * Graceful leave: [GameSession.leave] publishes a vacate signal on the presence channel.
     *
     * The leader evicts the leaving voter WITHOUT waiting the full reconnect window — the vacate
     * signal bypasses the dead-man's-switch timeout. The seat is freed, a replacement joins.
     */
    @Test
    fun gracefulLeaveFreedSeatWithoutWaitingReconnectWindow() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val (hostRaw, j1Raw, leavingRaw) = seats(loom, 3)

        val livenessConfig = fastLivenessConfig()
        var nowMs = 0L
        val clock = { Instant.fromEpochMilliseconds(nowMs) }

        val hostDeferred = async {
            backgroundScope.gameHost(
                hostRaw,
                peerCount = 3,
                raftConfig = fastRaftConfig(seed = 1L),
                livenessConfig = livenessConfig,
                clock = clock,
                presenceClock = MonotonicMillis { testScheduler.currentTime },
                presenceRandom = Random(1L),
            )
        }
        val j1Deferred = async { backgroundScope.gameJoin(j1Raw, raftConfig = fastRaftConfig(seed = 2L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(2L), presenceWallClock = virtualWallClock()) }
        val leavingDeferred = async { backgroundScope.gameJoin(leavingRaw, raftConfig = fastRaftConfig(seed = 3L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(3L), presenceWallClock = virtualWallClock()) }

        val host = hostDeferred.await()
        j1Deferred.await()
        val leaving = leavingDeferred.await()

        // Graceful leave — must free the seat without waiting the full reconnect window.
        leaving.leave()
        runCurrent()

        // Advance only a small amount — just enough for Raft heartbeats to propagate the
        // changeMembership commit. The vacate signal bypasses the reconnect window entirely.
        val halfWindowMs = livenessConfig.reconnectWindow.inWholeMilliseconds / 2
        nowMs = halfWindowMs
        advanceTimeBy(halfWindowMs)
        runCurrent()

        // Cluster shrinks to 2 voters within half the reconnect window.
        awaitVoterCount(host.node, expectedCount = 2)

        // Wait for the host's admissionClosed to reset to null — confirms declareAdmissionOpen()
        // has been called and broadcast. Without this gate a race exists between the host's
        // HOST_DECLARED broadcast reaching j1 and the replacement's Quilter receiving j1's
        // FullState: j1's stale FullState with admission-closed:... would cause RosterFullException.
        host.lobbyPresence!!.admissionClosed.first { it == null }

        // A replacement can immediately take the freed seat.
        val replacementRaw = loom.join(InMemoryTag("replacement"))
        val replacement = backgroundScope.gameJoin(replacementRaw, raftConfig = fastRaftConfig(seed = 4L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(4L), presenceWallClock = virtualWallClock())
        awaitVoterCount(host.node, expectedCount = 3)
        assertIs<RaftRole.Follower>(replacement.node.role.value)
    }

    /**
     * #3689: an eviction must not reopen the spectator gallery's door by accident.
     *
     * Spectators are disabled, so the first spectator is refused and the host publishes `:sc` once.
     * Then a voter leaves, and the eviction reopens admission and closes it again around the
     * replacement. A spectator arriving after that must be refused, not left to time out: the
     * spectator manager has exited, so the host never writes the mark a second time.
     *
     * The late spectator connects only once admission has closed again. Connected while the seat is
     * open, it could be taken for the replacement voter before its spectate declaration lands,
     * which is a separate race and not this test's subject.
     */
    @Test
    fun spectatorsStayClosedAcrossAnEviction() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val (hostRaw, j1Raw, leavingRaw) = seats(loom, 3)

        val livenessConfig = fastLivenessConfig()
        var nowMs = 0L
        val clock = { Instant.fromEpochMilliseconds(nowMs) }

        val hostDeferred = async {
            backgroundScope.gameHost(
                hostRaw,
                peerCount = 3,
                raftConfig = fastRaftConfig(seed = 1L),
                livenessConfig = livenessConfig,
                clock = clock,
                presenceClock = MonotonicMillis { testScheduler.currentTime },
                presenceRandom = Random(1L),
            )
        }
        val j1Deferred = async { backgroundScope.gameJoin(j1Raw, raftConfig = fastRaftConfig(seed = 2L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(2L), presenceWallClock = virtualWallClock()) }
        val leavingDeferred = async { backgroundScope.gameJoin(leavingRaw, raftConfig = fastRaftConfig(seed = 3L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(3L), presenceWallClock = virtualWallClock()) }

        val host = hostDeferred.await()
        j1Deferred.await()
        val leaving = leavingDeferred.await()
        val hostPresence = host.lobbyPresence!!

        // The gallery is closed: the first spectator is refused, which is what publishes `:sc`.
        val firstSpectator = loom.join(InMemoryTag("first-spectator"))
        assertFailsWith<SpectatorsClosedException> {
            backgroundScope.gameSpectate(
                firstSpectator,
                raftConfig = fastRaftConfig(seed = 5L),
                spectateAdmissionTimeout = 200.milliseconds,
                presenceClock = MonotonicMillis { testScheduler.currentTime },
                presenceRandom = Random(5L),
                presenceWallClock = virtualWallClock(),
            )
        }
        val slotBeforeEviction = hostPresence.selfSlot()?.value

        // Evict through a graceful leave, and wait for the reopen to land.
        leaving.leave()
        runCurrent()
        val halfWindowMs = livenessConfig.reconnectWindow.inWholeMilliseconds / 2
        nowMs = halfWindowMs
        advanceTimeBy(halfWindowMs)
        runCurrent()
        awaitVoterCount(host.node, expectedCount = 2)
        hostPresence.admissionClosed.first { it == null }

        // The replacement takes the seat, and the eviction closes admission again.
        val replacementRaw = loom.join(InMemoryTag("replacement"))
        backgroundScope.gameJoin(replacementRaw, raftConfig = fastRaftConfig(seed = 4L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(4L), presenceWallClock = virtualWallClock())
        awaitVoterCount(host.node, expectedCount = 3)
        hostPresence.admissionClosed.first { it != null }

        val lateSpectator = loom.join(InMemoryTag("late-spectator"))
        val outcome = assertFails {
            backgroundScope.gameSpectate(
                lateSpectator,
                raftConfig = fastRaftConfig(seed = 6L),
                spectateAdmissionTimeout = 200.milliseconds,
                presenceClock = MonotonicMillis { testScheduler.currentTime },
                presenceRandom = Random(6L),
                presenceWallClock = virtualWallClock(),
            )
        }

        assertAll(
            {
                assertTrue(
                    slotBeforeEviction?.endsWith(":sc") == true,
                    "precondition: the host slot must carry :sc before the eviction, was $slotBeforeEviction",
                )
            },
            { assertIs<SpectatorsClosedException>(outcome, "a spectator after the eviction must be refused, got $outcome") },
        )
    }

    /**
     * Transient blip: a voter that goes quiet past its timeout and comes back inside the reconnect
     * window must NOT be evicted.
     *
     * The blip is a partition of the voter's outbound frames, on a clock that follows the scheduler.
     * Once it heals, time runs on past where the window would have ended: an eviction is not reverted
     * by anything here, so three voters at the end means there never was one.
     */
    @Test
    fun transientBlipDoesNotEvict() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val (hostRaw, j1Raw, blipRaw) = seats(loom, 3)

        val livenessConfig = fastLivenessConfig()
        val clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) }

        val hostDeferred = async {
            backgroundScope.gameHost(
                hostRaw,
                peerCount = 3,
                raftConfig = fastRaftConfig(seed = 1L),
                livenessConfig = livenessConfig,
                clock = clock,
                presenceClock = MonotonicMillis { testScheduler.currentTime },
                presenceRandom = Random(1L),
            )
        }
        val j1Deferred = async { backgroundScope.gameJoin(j1Raw, raftConfig = fastRaftConfig(seed = 2L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(2L), presenceWallClock = virtualWallClock()) }
        val blip = FaultySeam(blipRaw, backgroundScope)
        val blipDeferred = async { backgroundScope.gameJoin(blip, raftConfig = fastRaftConfig(seed = 3L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(3L), presenceWallClock = virtualWallClock()) }

        val host = hostDeferred.await()
        j1Deferred.await()
        blipDeferred.await()

        // Quiet past the timeout, so PeerUnresponsive fires, but heard again inside the window.
        val insideWindowMs = livenessConfig.reconnectWindow.inWholeMilliseconds / 2
        check(insideWindowMs > livenessConfig.timeout.inWholeMilliseconds) {
            "insideWindowMs must be past timeout so PeerUnresponsive fired but PeerLost has not"
        }
        blip.partition(Direction.Outbound)
        advanceTimeBy(insideWindowMs)
        runCurrent()
        val droppedDuringBlip = blip.framesDropped
        blip.heal()

        val pastTheWindowMs = (livenessConfig.timeout + livenessConfig.reconnectWindow).inWholeMilliseconds * 2
        advanceTimeBy(pastTheWindowMs)
        runCurrent()

        assertAll(
            { assertTrue(droppedDuringBlip > 0, "precondition: the blip must have cost the voter some frames") },
            { assertEquals(3, host.node.membership.value.voters.size, "a voter back inside its window keeps its seat") },
        )
    }

    /**
     * Regression for #587/#593: [gameJoin] on a full roster still throws [RosterFullException]
     * when liveness monitoring is enabled — the liveness wiring must not interfere with the
     * existing admission-closed signal.
     */
    @Test
    fun rosterFullExceptionStillThrownWithLivenessEnabled() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val (hostRaw, j1Raw) = seats(loom, 2)

        val livenessConfig = fastLivenessConfig()
        val clock = { Instant.fromEpochMilliseconds(0L) }

        val hostDeferred = async {
            backgroundScope.gameHost(
                hostRaw,
                peerCount = 2,
                returnAt = ReturnPolicy.Quorum,
                raftConfig = fastRaftConfig(seed = 1L),
                livenessConfig = livenessConfig,
                clock = clock,
                presenceClock = MonotonicMillis { testScheduler.currentTime },
                presenceRandom = Random(1L),
            )
        }
        val j1Deferred = async { backgroundScope.gameJoin(j1Raw, raftConfig = fastRaftConfig(seed = 2L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(2L), presenceWallClock = virtualWallClock()) }
        hostDeferred.await()
        j1Deferred.await()

        // A third peer on a full 2-voter roster must throw [RosterFullException] immediately.
        val lateSeam = loom.join(InMemoryTag("late"))
        assertFailsWith<RosterFullException> {
            backgroundScope.gameJoin(lateSeam, raftConfig = fastRaftConfig(seed = 3L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(3L), presenceWallClock = virtualWallClock())
        }
    }

    /**
     * Spectators must never be evicted or promoted to voters by the replacement machinery.
     * Liveness monitoring only covers voter seats.
     */
    @Test
    fun spectatorNeverCountsAsVoterAfterReplacement() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val (hostRaw, j1Raw, spectateRaw) = seats(loom, 3)

        val livenessConfig = fastLivenessConfig()
        val clock = { Instant.fromEpochMilliseconds(0L) }

        val hostDeferred = async {
            backgroundScope.gameHost(
                hostRaw,
                peerCount = 2,
                allowSpectators = true,
                maxSpectators = 1,
                raftConfig = fastRaftConfig(seed = 1L),
                livenessConfig = livenessConfig,
                clock = clock,
                presenceClock = MonotonicMillis { testScheduler.currentTime },
                presenceRandom = Random(1L),
            )
        }
        val j1Deferred = async { backgroundScope.gameJoin(j1Raw, raftConfig = fastRaftConfig(seed = 2L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(2L), presenceWallClock = virtualWallClock()) }
        val spectateDeferred = async {
            backgroundScope.gameSpectate(spectateRaw, raftConfig = fastRaftConfig(seed = 3L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(3L), presenceWallClock = virtualWallClock())
        }

        val host = hostDeferred.await()
        j1Deferred.await()
        val spectator = spectateDeferred.await()
        val spectatorId = NodeId(spectateRaw.selfId.value)

        // On return from gameSpectate the role is already Learner — the arrival property.
        assertIs<RaftRole.Learner>(spectator.node.role.value)

        // "Never takes a seat" is a claim about the whole remaining trajectory, so it is asserted
        // on a membership that has STOPPED MOVING — not on the first instant the count equals 2.
        // The old tail was `awaitVoterCount(host.node, expectedCount = 2)`, which returned on the
        // instant j1 was admitted, before the spectator had even declared: every later promotion
        // was behind the point where the await had already resolved. Mutating
        // launchSpectatorManagement to promote the spectator to a voter left that version green
        // (#1949).
        val settled = settledMembership(host.node)

        assertAll(
            // Precondition, so the two "never a voter" assertions below cannot pass merely because
            // the spectator never joined at all.
            {
                assertTrue(
                    spectatorId in settled.learners,
                    "the spectator must be seated as a learner — settled config was $settled",
                )
            },
            {
                assertFalse(
                    spectatorId in settled.voters,
                    "the spectator must never hold a voter seat — settled config was $settled",
                )
            },
            {
                assertEquals(
                    2,
                    settled.voters.size,
                    "voter seats must settle at exactly host + j1 — settled config was $settled",
                )
            },
            {
                assertIs<RaftRole.Learner>(
                    spectator.node.role.value,
                    "the spectator's role must still be Learner once the cluster has settled",
                )
            },
        )
    }
}

// ── Helpers ───────────────────────────────────────────────────────────────────

/**
 * A tight [HeartbeatConfig] for virtual-time tests.
 *
 * interval = 5 ms, timeout = 10 ms, reconnectWindow = 50 ms — the loss window
 * traverses in < 100 virtual milliseconds.
 */
internal fun fastLivenessConfig(): HeartbeatConfig = HeartbeatConfig(
    interval = 5.milliseconds,
    timeout = 10.milliseconds,
    reconnectWindow = 50.milliseconds,
)

/**
 * Waits until [node]'s effective membership has exactly [expectedCount] voters. Learners are not
 * counted.
 *
 * [RaftNode.membership] is the membership surface: §6 configs are adopted on append, and this flow
 * carries the effective `ClusterConfig` (the target C_new while a joint transition is in flight).
 *
 * This helper used to scan `committedFrom(1)` for a `Committed.Entry` carrying a Simple config
 * payload, which worked only because config entries leaked into the application stream on the
 * replay path — they are raft bookkeeping, and #1718 replaced that leak with a payload-free
 * [us.tractat.kuilt.raft.Committed.Internal] marker. The membership flow is what a consumer was
 * always supposed to read; the difference is that this resolves on adoption rather than on the
 * Simple entry's commit, which only makes the wait shorter — every assertion after it still blocks
 * on the real post-condition (a replacement being admitted, the log replaying).
 *
 * **This answers "did the cluster reach [expectedCount] voters", never "did it settle there."** It
 * returns on the first instant the count matches, which is the right question for its three
 * remaining callers — each is about an *arrival* ("the leader evicts the dead voter", "the
 * replacement takes the freed seat") and each is followed by the real post-condition. It is the wrong question for any
 * claim phrased as *never* or *ends up*, because everything after the matching instant is behind the
 * point where this already returned: #1949 was exactly that, a tail `awaitVoterCount(host, 2)`
 * commented as proving a spectator never took a seat, which stayed green when the spectator was
 * mutated into a voter 2 virtual-ms later. Use [settledMembership] for those.
 */
private suspend fun awaitVoterCount(node: RaftNode, expectedCount: Int) {
    node.membership.first { it.voters.size == expectedCount }
}

/** Decodes an application [Int] from a committed entry, returning null for no-ops and configs. */
private fun decodeAppInt(committed: Committed): Int? {
    if (committed !is Committed.Entry) return null
    val e = committed.entry
    if (e.isNoOp || e.config != null) return null
    return Cbor.decodeFromByteArray(Int.serializer(), e.command)
}
