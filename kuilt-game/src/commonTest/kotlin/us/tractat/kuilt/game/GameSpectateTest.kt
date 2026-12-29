@file:OptIn(
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package us.tractat.kuilt.game

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.raft.Committed
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftNode
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Acceptance tests for [gameSpectate] — the permanent, non-voting learner entry point.
 *
 * Each test drives a virtual-time cluster using [StandardTestDispatcher] with a 5 s bound.
 * Nodes run on [backgroundScope] so their infinite Raft loops cancel cleanly at test end.
 */
class GameSpectateTest {

    /**
     * A spectator peer that connects to a 2-voter game follows the committed log exactly like a
     * voter but never contributes to quorum and never transitions out of [RaftRole.Learner].
     *
     * - The 2 voters alone can commit (quorum = 2 of 2), so the spectator does not block progress.
     * - The spectator's [GameSession.node] replays every committed application entry via
     *   [RaftNode.committedFrom].
     * - The spectator's [RaftRole] stays [RaftRole.Learner] for the entire session.
     */
    @Test
    fun spectatorFollowsLiveGameButNeverVotes() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val (hostSeam, j1Seam, spectateSeam) = seats(loom, 3)

        val hostDeferred = async {
            backgroundScope.gameHost(
                hostSeam,
                peerCount = 2,
                allowSpectators = true,
                maxSpectators = 1,
                raftConfig = fastRaftConfig(seed = 1L),
                clock = inertTestClock,
                presenceClock = MonotonicMillis { testScheduler.currentTime },
                presenceRandom = Random(1L),
            )
        }
        val j1Deferred = async { backgroundScope.gameJoin(j1Seam, raftConfig = fastRaftConfig(seed = 2L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(2L), presenceWallClock = virtualWallClock()) }
        val spectateDeferred = async {
            backgroundScope.gameSpectate(spectateSeam, raftConfig = fastRaftConfig(seed = 3L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(3L), presenceWallClock = virtualWallClock())
        }

        val host = hostDeferred.await()
        j1Deferred.await()
        val spectator = spectateDeferred.await()

        // The 2 voters alone form quorum — propose and commit an action.
        TurnSequencer(host.node, Int.serializer()).propose(77)

        // Collect suspend values before assertAll (lambdas are non-suspend).
        val spectatorAction = appEntries(spectator.node).first()
        val spectatorRole = spectator.node.role.value

        assertAll(
            { assertEquals(77, spectatorAction, "spectator must replay the committed action") },
            { assertIs<RaftRole.Learner>(spectatorRole, "spectator must stay Learner, never become a voter") },
        )
    }

    /**
     * A voter admitted after a spectator must not evict the spectator (#3135).
     *
     * In [ReturnPolicy.Quorum] mode the host returns at a majority and keeps admitting voters in
     * the background, so a spectator can be admitted before the last voter arrives. Admitting
     * that voter changes membership twice; neither change may drop the spectator from the
     * learner set, or it stops receiving the log.
     */
    @Test
    fun voterAdmittedAfterSpectatorKeepsTheSpectator() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val (hostSeam, j1Seam, spectateSeam) = seats(loom, 3)
        val spectatorId = NodeId(spectateSeam.selfId.value)

        val hostDeferred = async {
            backgroundScope.gameHost(
                hostSeam,
                peerCount = 3,
                returnAt = ReturnPolicy.Quorum,
                allowSpectators = true,
                maxSpectators = 1,
                raftConfig = fastRaftConfig(seed = 1L),
                clock = inertTestClock,
                presenceClock = MonotonicMillis { testScheduler.currentTime },
                presenceRandom = Random(1L),
            )
        }
        val j1Deferred = async { backgroundScope.gameJoin(j1Seam, raftConfig = fastRaftConfig(seed = 2L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(2L), presenceWallClock = virtualWallClock()) }
        val spectateDeferred = async {
            backgroundScope.gameSpectate(spectateSeam, raftConfig = fastRaftConfig(seed = 3L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(3L), presenceWallClock = virtualWallClock())
        }
        val host = hostDeferred.await()
        j1Deferred.await()
        val spectator = spectateDeferred.await()

        // Precondition: the spectator is a learner and there are two voters, so the third voter
        // below really is admitted after the spectator.
        val before = host.node.membership.value
        assertAll(
            { assertEquals(setOf(spectatorId), before.learners, "spectator must be a learner before the late voter") },
            { assertEquals(2, before.voters.size, "two voters before the late voter, was ${before.voters}") },
        )

        val j2Seam = loom.join(InMemoryTag("late-voter"))
        val j2 = backgroundScope.gameJoin(j2Seam, raftConfig = fastRaftConfig(seed = 4L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(4L), presenceWallClock = virtualWallClock())
        val j2Id = NodeId(j2Seam.selfId.value)
        host.node.membership.first { j2Id in it.voters }

        TurnSequencer(host.node, Int.serializer()).propose(99)
        val spectatorSaw = withTimeoutOrNull(5.seconds) { appEntries(spectator.node).first { it == 99 } }
        val after = host.node.membership.value

        assertAll(
            { assertIs<RaftRole.Follower>(j2.node.role.value, "late joiner must be a voter") },
            { assertEquals(setOf(spectatorId), after.learners, "spectator evicted from learners: $after") },
            { assertEquals(99, spectatorSaw, "spectator must keep receiving entries committed after the late voter") },
        )
    }

    /**
     * A spectator and a voter admitted at the same time must both end up in the config, and the
     * voter must stay a voter (#3135).
     *
     * Once the host returns at quorum, the background voter loop and the spectator loop run
     * concurrently. Each change must build on the other's, so the spectator's learner-only change
     * cannot drop the half-admitted voter, and the voter's promotion cannot drop the spectator.
     *
     * This pins [HostMembership]'s lock, not the original defect: it passes on the code before the
     * fix, whose spectator retry happened to read the live voter set, and it reds when the lock is
     * removed from the fix, which demotes the late voter. It relies on this schedule to make the two
     * admissions overlap; [HostMembershipTest] forces and witnesses that overlap directly.
     */
    @Test
    fun spectatorAndVoterAdmittedConcurrentlyBothStay() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val (hostSeam, j1Seam, j2Seam, spectateSeam) = seats(loom, 4)
        val spectatorId = NodeId(spectateSeam.selfId.value)
        val voterIds = listOf(hostSeam, j1Seam, j2Seam).map { NodeId(it.selfId.value) }.toSet()

        val hostDeferred = async {
            backgroundScope.gameHost(
                hostSeam,
                peerCount = 3,
                returnAt = ReturnPolicy.Quorum,
                allowSpectators = true,
                maxSpectators = 1,
                raftConfig = fastRaftConfig(seed = 1L),
                clock = inertTestClock,
                presenceClock = MonotonicMillis { testScheduler.currentTime },
                presenceRandom = Random(1L),
            )
        }
        val j1Deferred = async { backgroundScope.gameJoin(j1Seam, raftConfig = fastRaftConfig(seed = 2L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(2L), presenceWallClock = virtualWallClock()) }
        val j2Deferred = async { backgroundScope.gameJoin(j2Seam, raftConfig = fastRaftConfig(seed = 4L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(4L), presenceWallClock = virtualWallClock()) }
        val spectateDeferred = async {
            backgroundScope.gameSpectate(spectateSeam, raftConfig = fastRaftConfig(seed = 3L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(3L), presenceWallClock = virtualWallClock())
        }
        val host = hostDeferred.await()
        j1Deferred.await()
        j2Deferred.await()
        val spectator = spectateDeferred.await()

        TurnSequencer(host.node, Int.serializer()).propose(42)
        val spectatorSaw = withTimeoutOrNull(5.seconds) { appEntries(spectator.node).first { it == 42 } }
        val after = host.node.membership.value

        assertAll(
            { assertEquals(voterIds, after.voters, "every voter must stay a voter: $after") },
            { assertEquals(setOf(spectatorId), after.learners, "the spectator must stay a learner: $after") },
            { assertEquals(42, spectatorSaw, "spectator must keep receiving committed entries") },
        )
    }

    /**
     * A [gameJoin] call (voter intent) on a full roster must still throw [RosterFullException]
     * even when a spectator is present on the session.
     *
     * A spectator announces via [GamePresence.declareSpectate] and is admitted as learner-only —
     * it MUST NOT consume a voter seat. The voter admission loop skips spectator NodeIds.
     */
    @Test
    fun joinAfterRosterFullWithSpectatorStillThrowsRosterFullException() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val (hostSeam, j1Seam, spectateSeam) = seats(loom, 3)

        // Fill both voter seats and admit the spectator.
        val hostDeferred = async {
            backgroundScope.gameHost(
                hostSeam,
                peerCount = 2,
                returnAt = ReturnPolicy.Quorum,
                allowSpectators = true,
                maxSpectators = 1,
                raftConfig = fastRaftConfig(seed = 1L),
                clock = inertTestClock,
                presenceClock = MonotonicMillis { testScheduler.currentTime },
                presenceRandom = Random(1L),
            )
        }
        val j1Deferred = async { backgroundScope.gameJoin(j1Seam, raftConfig = fastRaftConfig(seed = 2L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(2L), presenceWallClock = virtualWallClock()) }
        val spectateDeferred = async {
            backgroundScope.gameSpectate(spectateSeam, raftConfig = fastRaftConfig(seed = 3L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(3L), presenceWallClock = virtualWallClock())
        }

        hostDeferred.await()
        j1Deferred.await()
        spectateDeferred.await()

        // A fourth peer tries to join as a voter — roster is full (2 voters filled), must throw.
        val lateVoterSeam = loom.join(InMemoryTag("seat-3"))
        assertFailsWith<RosterFullException> {
            backgroundScope.gameJoin(lateVoterSeam, raftConfig = fastRaftConfig(seed = 4L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(4L), presenceWallClock = virtualWallClock())
        }
    }

    /**
     * When spectators are disabled (the default), a [gameSpectate] call must throw
     * [SpectatorsClosedException] immediately — not hang indefinitely.
     *
     * Default [gameHost] has `allowSpectators = false`; the host publishes the
     * spectators-closed signal promptly, and [gameSpectate] observes it loud and fast.
     */
    @Test
    fun spectateWithSpectatorsDisabledThrowsSpectatorsClosedException() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val (hostSeam, spectateSeam) = seats(loom, 2)

        // Host with default settings — spectators disabled.
        val hostDeferred = async {
            backgroundScope.gameHost(
                hostSeam,
                peerCount = 1,
                raftConfig = fastRaftConfig(seed = 1L),
                clock = inertTestClock,
                presenceClock = MonotonicMillis { testScheduler.currentTime },
                presenceRandom = Random(1L),
            )
        }
        hostDeferred.await()

        assertFailsWith<SpectatorsClosedException> {
            backgroundScope.gameSpectate(
                spectateSeam,
                raftConfig = fastRaftConfig(seed = 2L),
                spectateAdmissionTimeout = 200.milliseconds,
                presenceClock = MonotonicMillis { testScheduler.currentTime },
                presenceRandom = Random(2L),
                presenceWallClock = virtualWallClock(),
            )
        }
    }

    /**
     * When the spectator cap is reached, an additional [gameSpectate] call must throw
     * [SpectatorsClosedException] rather than hanging.
     *
     * The host allows `maxSpectators = 1`; the first spectator is admitted; the second
     * spectator throws.
     */
    @Test
    fun spectateOverCapThrowsSpectatorsClosedException() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val (hostSeam, j1Seam, s1Seam, s2Seam) = seats(loom, 4)

        val hostDeferred = async {
            backgroundScope.gameHost(
                hostSeam,
                peerCount = 2,
                allowSpectators = true,
                maxSpectators = 1,
                raftConfig = fastRaftConfig(seed = 1L),
                clock = inertTestClock,
                presenceClock = MonotonicMillis { testScheduler.currentTime },
                presenceRandom = Random(1L),
            )
        }
        val j1Deferred = async { backgroundScope.gameJoin(j1Seam, raftConfig = fastRaftConfig(seed = 2L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(2L), presenceWallClock = virtualWallClock()) }
        val s1Deferred = async {
            backgroundScope.gameSpectate(s1Seam, raftConfig = fastRaftConfig(seed = 3L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(3L), presenceWallClock = virtualWallClock())
        }

        hostDeferred.await()
        j1Deferred.await()
        s1Deferred.await() // First spectator admitted successfully.

        // Second spectator — cap is 1, already full. Must throw loud, not hang.
        supervisorScope {
            assertFailsWith<SpectatorsClosedException> {
                backgroundScope.gameSpectate(
                    s2Seam,
                    raftConfig = fastRaftConfig(seed = 4L),
                    spectateAdmissionTimeout = 200.milliseconds,
                    presenceClock = MonotonicMillis { testScheduler.currentTime },
                    presenceRandom = Random(4L),
                    presenceWallClock = virtualWallClock(),
                )
            }
        }
    }

    /**
     * A [gameSpectate] with no host present must throw [SpectateTimeoutException] (not hang)
     * once the backstop expires — distinct from [SpectatorsClosedException] so callers can
     * diagnose "host gone / crashed" from "spectators are disabled / full".
     */
    @Test
    fun spectateWithNoHostThrowsSpectateTimeoutException() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val spectateSeam = loom.host(Pattern("game-bootstrap"))

        assertFailsWith<SpectateTimeoutException> {
            backgroundScope.gameSpectate(
                spectateSeam,
                raftConfig = fastRaftConfig(seed = 1L),
                spectateAdmissionTimeout = 20.milliseconds,
                presenceClock = MonotonicMillis { testScheduler.currentTime },
                presenceRandom = Random(1L),
                presenceWallClock = virtualWallClock(),
            )
        }
    }
}

/** Decodes application [Int] entries from the committed log, skipping no-ops and config entries. */
private fun appEntries(node: RaftNode) =
    node.committedFrom(1).mapNotNull { committed ->
        if (committed !is Committed.Entry) return@mapNotNull null
        val logEntry = committed.entry
        if (logEntry.isNoOp || logEntry.config != null) return@mapNotNull null
        Cbor.decodeFromByteArray(Int.serializer(), logEntry.command)
    }

/** Destructuring for 4-element lists in tests. */
private operator fun <T> List<T>.component4(): T = this[3]
