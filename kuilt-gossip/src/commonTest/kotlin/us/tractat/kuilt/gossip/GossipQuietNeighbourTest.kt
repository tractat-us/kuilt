package us.tractat.kuilt.gossip

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A neighbour that goes quiet while its link stays up is not sent to, and is sent to again once it
 * is heard (#3685). A phone that slept for 20 s is the ordinary case: its links never dropped, so
 * nothing in the roster says it is back.
 *
 * Every test runs real [GossipSeam]s over [InMemoryGossipNetwork] at the default heartbeat timings
 * (ping every 5 s, quiet after 15 s, a 60 s window), in virtual time. Each asserts that its
 * neighbour really was given up on, so none can pass by never having lost it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GossipQuietNeighbourTest {
    private val config = HeartbeatConfig()

    // A ping goes out within one interval of the wake, and the answer is acted on one interval later.
    private val recovery = config.interval * 2 + 1.seconds

    @Test
    fun aNeighbourThatWasQuietIsSentBroadcastsAgain() =
        gossipTest {
            val sim = pair()
            val (a, b) = sim.nodeIds
            sim.network.muted = setOf(b)
            run(20.seconds)
            val whileQuiet = sim.activeOf(a)
            val sleeperStillSends = sim.activeOf(b)

            sim.network.muted = emptySet()
            run(recovery)
            val got = sim.deliveredBroadcast(a, b)

            assertAll(
                { assertEquals(emptySet(), whileQuiet, "rig: A gave up on the quiet B") },
                { assertEquals(setOf(a), sleeperStillSends, "rig: B heard A all along, so only A gave up") },
                { assertEquals(setOf(b), sim.activeOf(a), "B is A's neighbour again") },
                { assertTrue(got, "and A's broadcast reaches it") },
            )
        }

    @Test
    fun twoNeighboursThatGaveUpOnEachOtherBothRecover() =
        gossipTest {
            val sim = pair()
            val nodes = sim.nodeIds.toSet()
            sim.network.muted = nodes
            run(20.seconds)
            assertBothRecover(sim, wake = { sim.network.muted = emptySet() })
        }

    /**
     * With no frame lost, only one side gives up. A's heartbeat runs first and finds 20 s of
     * silence; the ping it has just sent is what B then hears, so B never gives up on A.
     */
    @Test
    fun aNeighbourGivenUpOnAfterBothWereSuspendedRecovers() =
        gossipTest {
            val sim = pair()
            val (a, b) = sim.nodeIds
            sim.suspendAll(20.seconds)
            run(config.interval)
            val afterWaking = sim.activeOf(a) to sim.activeOf(b)

            run(recovery)
            val got = sim.deliveredBroadcast(a, b)

            assertAll(
                { assertEquals(emptySet<PeerId>() to setOf(a), afterWaking, "rig: A gave up on B, and not B on A") },
                { assertTrue(got, "A's broadcast reaches B") },
            )
        }

    @Test
    fun aNeighbourQuietForLongerThanTheReconnectWindowRecovers() =
        gossipTest {
            val sim = pair()
            sim.network.muted = sim.nodeIds.toSet()
            run((config.timeout + config.reconnectWindow) * 4)
            assertBothRecover(sim, wake = { sim.network.muted = emptySet() })
        }

    private suspend fun TestScope.assertBothRecover(
        sim: GossipSimulation,
        wake: () -> Unit,
    ) {
        val (a, b) = sim.nodeIds
        val asleep = sim.activeOf(a) to sim.activeOf(b)
        wake()
        run(recovery)
        val aToB = sim.deliveredBroadcast(a, b)
        val bToA = sim.deliveredBroadcast(b, a)
        assertAll(
            { assertEquals(emptySet<PeerId>() to emptySet(), asleep, "rig: each gave up on the other") },
            { assertTrue(aToB, "A's broadcast reaches B") },
            { assertTrue(bToA, "B's broadcast reaches A") },
        )
    }

    /**
     * B's link drops and is back before A acts on the drop. How many turns that takes is an
     * accident of dispatch, so this tries every gap, and asserts that some of them hit the window.
     */
    @Test
    fun aCloseHandledAfterTheNeighbourIsBackDoesNotLeaveItExcluded() =
        gossipTest {
            var hits = 0
            for (turns in 1..12) {
                val sim = pair()
                val (a, b) = sim.nodeIds
                sim.network.online.update { it - b }
                repeat(turns) { yield() }
                sim.network.online.update { it + b }
                sim.settle()
                if (b !in sim.activeOf(a)) hits++

                run(recovery)
                assertEquals(setOf(b), sim.activeOf(a), "B is A's neighbour again, back after $turns turns")
            }
            assertTrue(hits > 0, "rig: some gap had A handle the close with B already back")
        }

    @Test
    fun aDeadNeighbourGetsOnePingAnIntervalAndNoBroadcast() =
        gossipTest {
            val sim = pair()
            val (a, b) = sim.nodeIds
            sim.network.muted = setOf(b)
            run(20.seconds)

            sim.network.attempts.clear()
            val rounds = 120
            repeat(rounds) {
                sim.broadcastFrom(a, byteArrayOf(1))
                run(config.interval)
            }
            val sent = sim.network.attempts.filter { it.from == a && it.to == b }

            sim.network.disconnect(b)
            sim.settle()
            sim.network.attempts.clear()
            run(10.minutes)
            val afterLeaving = sim.network.attempts.count { it.from == a }

            assertAll(
                { assertEquals(emptySet(), sim.activeOf(a), "B is never a neighbour again") },
                { assertEquals(0, sent.count { it.isRelay }, "no broadcast is sent to a dead neighbour") },
                { assertEquals(rounds, sent.size, "one ping an interval, and nothing else") },
                { assertEquals(0, afterLeaving, "the probe ends when B leaves the roster") },
            )
        }

    @Test
    fun theProbeEndsWhenTheSeamCloses() =
        gossipTest {
            val sim = pair()
            val (a, b) = sim.nodeIds
            sim.network.muted = setOf(b)
            run(20.seconds)
            sim.network.attempts.clear()
            run(1.minutes)
            val probing = sim.network.attempts.count { it.from == a }

            sim.seam(a).close()
            runCurrent()
            sim.network.attempts.clear()
            run(10.minutes)

            assertAll(
                { assertTrue(probing > 0, "rig: A was probing B") },
                { assertEquals(0, sim.network.attempts.count { it.from == a }, "a closed seam sends nothing") },
            )
        }

    /**
     * Seven devices, so each samples four neighbours of its six and keeps the other two spare. The
     * recovered one must be usable again without pushing out the neighbour that replaced it.
     */
    @Test
    fun aRecoveredNeighbourIsEligibleAgainAndTheSampledViewDoesNotFlap() =
        gossipTest {
            val sim = simulation(n = 7, topology = ::RandomKRegular)
            val a = sim.nodeIds.first()
            val before = sim.activeOf(a)
            val victim = before.first()
            sim.network.muted = setOf(victim)
            run(20.seconds)
            val healed = sim.activeOf(a)
            val sparesWhileQuiet = sim.seam(a).spares.value

            val views = mutableListOf<Set<PeerId>>()
            val watching = backgroundScope.launch { sim.seam(a).activePeers.toList(views) }
            sim.network.muted = emptySet()
            run(5.minutes)
            watching.cancel()
            val sparesAfter = sim.seam(a).spares.value

            // Two of its four neighbours go quiet, and only two spares are left: both must be used.
            val lost = healed.take(2).toSet()
            sim.network.muted = lost
            run(20.seconds)

            assertAll(
                { assertEquals(4, before.size, "rig: a sample, not every link") },
                { assertFalse(victim in healed, "rig: A gave up on the quiet neighbour") },
                { assertEquals(4, healed.size, "rig: and a spare took its place") },
                { assertFalse(victim in sparesWhileQuiet, "a quiet neighbour is no spare either") },
                { assertEquals(listOf(healed), views, "the view does not change when it recovers") },
                { assertTrue(victim in sparesAfter, "the recovered neighbour is a spare") },
                { assertTrue(victim in sim.activeOf(a), "and is a neighbour again when a place is free") },
            )
        }

    private fun gossipTest(body: suspend TestScope.() -> Unit) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { body() }

    private suspend fun TestScope.pair(): GossipSimulation = simulation(n = 2, topology = { FullFanout })

    private suspend fun TestScope.simulation(
        n: Int,
        topology: (Random) -> TopologyPolicy,
    ): GossipSimulation {
        val sim = GossipSimulation(n, this, backgroundScope, testScheduler, config = config, topology = topology)
        sim.settle()
        return sim
    }

    private fun GossipSimulation.activeOf(id: PeerId): Set<PeerId> = seam(id).activePeers.value

    /** Broadcast from [from] and say whether [to] was given it, allowing for the reorder hold. */
    private suspend fun GossipSimulation.deliveredBroadcast(
        from: PeerId,
        to: PeerId,
    ): Boolean {
        val payload = "from ${from.value}".encodeToByteArray()
        broadcastFrom(from, payload)
        repeat(20) { settle() }
        return allReceived(payload, origin = from, among = setOf(to))
    }

    private fun TestScope.run(duration: Duration) {
        advanceTimeBy(duration)
        runCurrent()
    }
}
