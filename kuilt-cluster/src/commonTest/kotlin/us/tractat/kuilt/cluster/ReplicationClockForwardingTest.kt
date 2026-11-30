@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.cluster

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [attachmentDirectory] and [overlayServer] hand the monotonic clock and the random they were
 * given to the directory's replicator (#3623). The convergence tests cannot see this: their runs
 * stay well inside every clock-gated threshold the replicator has, so an entry point that dropped
 * its `replicationClock` and fell back to the machine's would still pass them. Here each server
 * gets its own counting clock and counting random, and the test asserts each one was read.
 *
 * Only S2 writes. S2 reads its clock on that write, to stamp its last local write. S1 never
 * writes: it reads its clock when a frame arrives from S2, to stamp when it last saw that peer, and
 * on every anti-entropy tick, when it looks for stale peers. Both servers draw the random only on
 * an anti-entropy round with a known peer. So each test converges one attach, then waits two
 * [QuilterConfig.antiEntropyInterval]s of virtual time for those rounds to run.
 */
class ReplicationClockForwardingTest {
    private val cfg = QuilterConfig(expectVirtualTime = true)
    private val bob = PeerId("Bob")

    private class CountingClock(private val scheduler: TestCoroutineScheduler) : MonotonicMillis {
        var reads = 0
            private set

        override fun now(): Long {
            reads++
            return scheduler.currentTime
        }
    }

    private class CountingRandom(seed: Int) : Random() {
        private val inner = Random(seed)
        var draws = 0
            private set

        override fun nextBits(bitCount: Int): Int {
            draws++
            return inner.nextBits(bitCount)
        }
    }

    private fun assertBothServersUsedTheirOwn(
        s1Clock: CountingClock,
        s1Random: CountingRandom,
        s2Clock: CountingClock,
        s2Random: CountingRandom,
    ) = assertAll(
        { assertTrue(s1Clock.reads > 0, "S1's directory replicator never read the clock it was given") },
        { assertTrue(s2Clock.reads > 0, "S2's directory replicator never read the clock it was given") },
        { assertTrue(s1Random.draws > 0, "S1's directory replicator never drew from the random it was given") },
        { assertTrue(s2Random.draws > 0, "S2's directory replicator never drew from the random it was given") },
    )

    /** A strictly-increasing wall clock for write tags; never handed to the replicator. */
    private fun increasingClock(): () -> Long {
        var t = 0L
        return { ++t }
    }

    @Test
    fun attachmentDirectoryUsesTheClockAndRandomItIsGiven() = runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val s1Clock = CountingClock(testScheduler)
        val s2Clock = CountingClock(testScheduler)
        val s1Random = CountingRandom(1)
        val s2Random = CountingRandom(2)
        val loom = InMemoryLoom()
        val s1Seam = loom.host(Pattern("core"))
        val s2Seam = loom.join(InMemoryTag("s2"))
        val s1 = s1Seam.selfId
        val s2 = s2Seam.selfId
        val wall = increasingClock()
        val dir1 = attachmentDirectory(
            self = s1, interServerSeam = s1Seam, scope = backgroundScope, clock = wall, config = cfg,
            replicationClock = s1Clock, replicationRandom = s1Random,
        )
        val dir2 = attachmentDirectory(
            self = s2, interServerSeam = s2Seam, scope = backgroundScope, clock = wall, config = cfg,
            replicationClock = s2Clock, replicationRandom = s2Random,
        )

        dir2.attach(bob)
        delay(cfg.antiEntropyInterval * 2)

        assertEquals(s2, dir1.lookup(bob), "the attach must have replicated, or no round ran")
        assertBothServersUsedTheirOwn(s1Clock, s1Random, s2Clock, s2Random)
        dir1.close()
        dir2.close()
    }

    @Test
    fun overlayServerUsesTheClockAndRandomItIsGiven() = runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val s1Clock = CountingClock(testScheduler)
        val s2Clock = CountingClock(testScheduler)
        val s1Random = CountingRandom(1)
        val s2Random = CountingRandom(2)
        val coreLoom = InMemoryLoom()
        val s1Core = coreLoom.host(Pattern("core"))
        val s2Core = coreLoom.join(InMemoryTag("core"))
        val s1 = s1Core.selfId
        val s2 = s2Core.selfId
        val dirLoom = InMemoryLoom()
        val s1Dir = dirLoom.host(Pattern("dir"))
        val s2Dir = dirLoom.join(InMemoryTag("dir"))
        val wall = increasingClock()
        val overlay1 = overlayServer(
            self = s1, coreSeam = s1Core, directorySeam = s1Dir, scope = backgroundScope, clock = wall,
            directoryConfig = cfg, replicationClock = s1Clock, replicationRandom = s1Random,
        )
        val overlay2 = overlayServer(
            self = s2, coreSeam = s2Core, directorySeam = s2Dir, scope = backgroundScope, clock = wall,
            directoryConfig = cfg, replicationClock = s2Clock, replicationRandom = s2Random,
        )

        overlay2.attachDirectoryOnly(bob)
        delay(cfg.antiEntropyInterval * 2)

        assertEquals(s2, overlay1.lookup(bob), "the attach must have replicated, or no round ran")
        assertBothServersUsedTheirOwn(s1Clock, s1Random, s2Clock, s2Random)
        overlay1.close()
        overlay2.close()
    }
}
