@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.raft.ClusterConfig
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftNode
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.raft.test.FakeRaftNode
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A host outlives a membership change its transport cannot carry (#2721).
 *
 * The engine refuses such a change with [PayloadTooLarge]. The host changes membership from three
 * background loops on the caller's own scope, so a refusal that escaped one of them would end the
 * whole game over one player who does not fit. Each loop keeps the game running and tries again.
 */
class OverBudgetMembershipTest {

    @Test
    fun aRefusedLatecomerLeavesTheHostRunningAndIsSeatedOnceItFits() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val rig = Rig(this, seats(InMemoryLoom(), 3))
            rig.node.refuses = { it.voters.size > 2 }
            rig.host(peerCount = 3, returnAt = ReturnPolicy.Quorum)
            val outcome = rig.refusedThenLifted()

            assertAll(
                { outcome.assertHostSurvived() },
                { assertEquals(2, outcome.whileRefused.voters.size, "the latecomer is not seated: ${outcome.whileRefused}") },
                { assertEquals(3, outcome.afterwards.voters.size, "and is once it fits: ${outcome.afterwards}") },
            )
        }

    @Test
    fun aRefusedSpectatorLeavesTheHostRunningAndIsAdmittedOnceItFits() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seats = seats(InMemoryLoom(), 2)
            val rig = Rig(this, seats)
            rig.node.refuses = { it.learners.isNotEmpty() }
            rig.host(peerCount = 1, maxSpectators = 1)
            backgroundScope.launch {
                gameSpectate(
                    seats[1],
                    raftConfig = fastRaftConfig(seed = 2L),
                    spectateAdmissionTimeout = RUN * 4, // outlasts the test: giving up is not the subject
                    presenceClock = MonotonicMillis { testScheduler.currentTime },
                    presenceRandom = Random(2L),
                    presenceWallClock = virtualWallClock(),
                )
            }
            val outcome = rig.refusedThenLifted()

            assertAll(
                { outcome.assertHostSurvived() },
                { assertEquals(emptySet(), outcome.whileRefused.learners, "the spectator is not admitted") },
                { assertEquals(setOf(NodeId(seats[1].selfId.value)), outcome.afterwards.learners, "and is once it fits") },
            )
        }

    /** The joiner never answers a ping, so the host loses it and tries to evict it. */
    @Test
    fun aRefusedEvictionLeavesTheHostRunningAndIsTriedAgain() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seats = seats(InMemoryLoom(), 2)
            val rig = Rig(this, seats)
            rig.node.refuses = { it.voters.size < rig.node.membership.value.voters.size }
            rig.host(peerCount = 2, livenessConfig = fastLivenessConfig())
            val outcome = rig.refusedThenLifted()

            assertAll(
                { outcome.assertHostSurvived() },
                { assertEquals(2, outcome.whileRefused.voters.size, "the lost voter keeps its seat") },
                { assertEquals(setOf(rig.self), outcome.afterwards.voters, "and loses it once the change fits") },
            )
        }

    /** Before the host returns there is a caller to tell, so the refusal reaches it. */
    @Test
    fun aRefusalWhileTheHostIsStillStartingReachesItsCaller() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val rig = Rig(this, seats(InMemoryLoom(), 2))
            rig.node.refuses = { it.voters.size > 1 }
            assertFailsWith<PayloadTooLarge> { rig.host(peerCount = 2) }
        }

    private class Rig(private val test: TestScope, private val seats: List<Seam>) {
        val self = NodeId(seats.first().selfId.value)
        val node = RefusingNode(self)
        private var escaped: Throwable? = null

        /** The caller's scope, on a plain [Job]: one uncaught failure ends it, as it would a game's. */
        private val hostScope = CoroutineScope(
            test.backgroundScope.coroutineContext + Job(test.backgroundScope.coroutineContext.job) +
                CoroutineExceptionHandler { _, failure -> escaped = failure },
        )

        suspend fun host(
            peerCount: Int,
            returnAt: ReturnPolicy = ReturnPolicy.FullMembership,
            maxSpectators: Int = 0,
            livenessConfig: HeartbeatConfig? = null,
        ): GameSession = hostScope.gameHost(
            seats.first(),
            peerCount = peerCount,
            returnAt = returnAt,
            allowSpectators = maxSpectators > 0,
            maxSpectators = maxSpectators,
            raftConfig = fastRaftConfig(seed = 1L),
            livenessConfig = livenessConfig,
            clock = { Instant.fromEpochMilliseconds(test.testScheduler.currentTime) },
            placement = ConsensusPlacement.preBuilt(node),
            presenceClock = MonotonicMillis { test.testScheduler.currentTime },
            presenceRandom = Random(1L),
        )

        /** Runs long enough for several refusals, then lets every change through and runs as long again. */
        fun refusedThenLifted(): Outcome {
            run()
            val whileRefused = node.membership.value
            val refusals = node.refusals
            node.refuses = { false }
            run()
            return Outcome(escaped, hostScope.coroutineContext.job.isActive, refusals, whileRefused, node.membership.value)
        }

        private fun run() {
            test.advanceTimeBy(RUN)
            test.runCurrent()
        }
    }

    private class Outcome(
        val escaped: Throwable?,
        val hostActive: Boolean,
        val refusals: Int,
        val whileRefused: ClusterConfig,
        val afterwards: ClusterConfig,
    ) {
        fun assertHostSurvived() = assertAll(
            { assertNull(escaped, "nothing escapes to the host's scope") },
            { assertTrue(hostActive, "the host's scope is still running") },
            { assertTrue(refusals >= 2, "rig: the change was refused, and tried again: $refusals") },
        )
    }

    /** A leader that commits every change at once, except those [refuses] picks. */
    private class RefusingNode(self: NodeId) : RaftNode by FakeRaftNode(selfId = self, initialRole = RaftRole.Leader) {
        private val _membership = MutableStateFlow(ClusterConfig.ofVoters(setOf(self)))
        override val membership: StateFlow<ClusterConfig> = _membership.asStateFlow()
        var refuses: (ClusterConfig) -> Boolean = { false }
        var refusals = 0
            private set

        override suspend fun changeMembership(target: ClusterConfig): ClusterConfig {
            if (refuses(target)) {
                refusals++
                throw PayloadTooLarge(payloadBytes = 2, budgetBytes = 1, reservedBytes = 0)
            }
            _membership.value = target
            return target
        }
    }

    private companion object {
        val RUN = 30.seconds
    }
}
