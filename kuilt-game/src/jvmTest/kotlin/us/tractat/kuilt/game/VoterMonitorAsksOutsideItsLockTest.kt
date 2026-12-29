@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.async
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import java.lang.management.ManagementFactory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * [VoterLivenessMonitor] starts its detectors with its own lock let go (#3620). A detector asks its seam what has arrived, and a mesh takes
 * its lock for that. It publishes `peers` under that one, and on an unconfined scope the admission loop then runs right there and takes the
 * monitor's. Asked under the monitor's lock, the two could wait for each other.
 *
 * The seam looks at which locks its caller's thread holds, so this needs no second thread. Only the JVM can tell.
 */
class VoterMonitorAsksOutsideItsLockTest {
    @Test
    fun `the detectors of the voters already seated ask with no lock held`() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val (hostRaw, aRaw, xRaw) = seats(InMemoryLoom(), 3)
        val asked = AskedSeam(hostRaw)
        val now = MonotonicMillis { testScheduler.currentTime }
        val host = async {
            (backgroundScope + UnconfinedTestDispatcher(testScheduler)).gameHost(
                asked,
                peerCount = 3,
                raftConfig = fastRaftConfig(seed = 1L),
                livenessConfig = fastLivenessConfig(),
                clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) },
                presenceClock = now,
                presenceRandom = Random(1L),
            )
        }
        val others = listOf(aRaw, xRaw).mapIndexed { n, seam ->
            async { backgroundScope.gameJoin(seam, raftConfig = fastRaftConfig(seed = 2L + n), presenceClock = now, presenceRandom = Random(2L + n), presenceWallClock = virtualWallClock()) }
        }
        host.await()
        others.forEach { it.await() }
        assertAll(
            { assertEquals(setOf(aRaw.selfId, xRaw.selfId), asked.about, "rig: a detector asked about each voter") },
            { assertTrue(asked.sawMonitorStart, "rig: asked from inside the monitor's start, on the caller's thread") },
            { assertEquals(emptyList(), asked.underALock) },
        )
    }

    private class AskedSeam(under: Seam) : Seam by under {
        val about = mutableSetOf<PeerId>()
        val underALock = mutableListOf<String>()
        var sawMonitorStart = false

        override fun arrivedFrom(peer: PeerId): Long? {
            about += peer
            if (Thread.currentThread().stackTrace.any { it.methodName == "matchDetectorsToVoters" }) sawMonitorStart = true
            val me = ManagementFactory.getThreadMXBean().getThreadInfo(longArrayOf(Thread.currentThread().threadId()), true, true).single()
            me.lockedSynchronizers.forEach { underALock += "$peer: $it" }
            return 0L
        }
    }
}
