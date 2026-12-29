package us.tractat.kuilt.game

import kotlinx.atomicfu.AtomicInt
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * The presence replicator times eviction and its stale-digest skip on the clock it is handed,
 * not on wall time (#3623). Each arm counts reads of a virtual clock: a presence that fell back
 * to `MonotonicMillis.System` would leave its count at zero, since every declaration is a local
 * write and a local write reads the clock.
 */
class PresenceClockForwardingTest {

    private fun TestScope.countingClock(reads: AtomicInt): MonotonicMillis =
        MonotonicMillis {
            reads.incrementAndGet()
            testScheduler.currentTime
        }

    @Test
    fun gamePresenceReadsTheClockItIsGiven() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val reads = atomic(0)
        val presence = GamePresence(seats(InMemoryLoom(), 1).single(), backgroundScope, clock = countingClock(reads), random = Random(1), wallClock = virtualWallClock())

        presence.declareHost()

        assertTrue(reads.value > 0, "declareHost never read the injected clock")
    }

    @Test
    fun everyBootstrapHandsItsPresenceTheClockItIsGiven() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val (hostSeam, joinSeam, spectateSeam) = seats(InMemoryLoom(), 3)
        val hostReads = atomic(0)
        val joinReads = atomic(0)
        val spectateReads = atomic(0)

        val host = async {
            backgroundScope.gameHost(
                hostSeam,
                peerCount = 2,
                raftConfig = fastRaftConfig(seed = 1L),
                clock = inertTestClock,
                presenceClock = countingClock(hostReads),
                presenceRandom = Random(1L),
            )
        }
        val join = async {
            backgroundScope.gameJoin(joinSeam, raftConfig = fastRaftConfig(seed = 2L), presenceClock = countingClock(joinReads), presenceRandom = Random(2L), presenceWallClock = virtualWallClock())
        }
        host.await()
        join.await()
        // Spectators are off by default, so this is refused; it has declared itself by then.
        assertFailsWith<SpectatorsClosedException> {
            backgroundScope.gameSpectate(
                spectateSeam,
                raftConfig = fastRaftConfig(seed = 3L),
                spectateAdmissionTimeout = 200.milliseconds,
                presenceClock = countingClock(spectateReads),
                presenceRandom = Random(3L),
                presenceWallClock = virtualWallClock(),
            )
        }

        assertAll(
            { assertTrue(hostReads.value > 0, "gameHost's presence never read presenceClock") },
            { assertTrue(joinReads.value > 0, "gameJoin's presence never read presenceClock") },
            { assertTrue(spectateReads.value > 0, "gameSpectate's presence never read presenceClock") },
        )
    }
}
