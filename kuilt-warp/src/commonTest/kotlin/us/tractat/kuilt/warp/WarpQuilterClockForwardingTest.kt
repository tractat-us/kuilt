/**
 * Every replicator [WarpNode] and [BobbinExchange] build reads the monotonic clock their caller
 * passed, never [MonotonicMillis.System] (#3623).
 *
 * A [us.tractat.kuilt.quilter.Quilter] reads its clock exactly once per anti-entropy round, to
 * age out stale peers, and a peer alone on its seam has no traffic to read it anywhere else. So a
 * lone node's reads over `n` rounds are `n` times the number of replicators that hold the
 * injected clock. Counting them exactly, rather than asserting "read at least once", is what
 * makes each forward visible on its own: a node that forwards to three of its four replicators
 * reads `3n`, not zero.
 */
@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.warp

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

private val CLOCK_QUILTER_CONFIG = QuilterConfig(
    antiEntropyInterval = 100.milliseconds,
    fullStateRetryInterval = 150.milliseconds,
    expectVirtualTime = true,
)

private const val ROUNDS = 5

/** The four replicators every [WarpNode] builds: queue, results, intent, coordinated queue. */
private const val NODE_REPLICATORS = 4

/** A [WasmRuntime] the lone node never reaches — nothing is enqueued. */
private val unusedRuntime = object : WasmRuntime {
    override fun load(bytes: ByteArray): Op = error("no op is ever fetched in this test")
}

/** A virtual-time [MonotonicMillis] that counts its reads. */
private class CountingClock(private val scope: TestScope) : MonotonicMillis {
    private val count = atomic(0)
    val reads: Int get() = count.value

    override fun now(): Long {
        count.incrementAndGet()
        return scope.testScheduler.currentTime
    }
}

/**
 * Runs [ROUNDS] anti-entropy rounds and returns how many times [clock] was read during them.
 * The reads made while starting up are excluded, so only the per-round reads are counted.
 */
private fun TestScope.readsOverRounds(clock: CountingClock): Int {
    testScheduler.runCurrent()
    val before = clock.reads
    testScheduler.advanceTimeBy(CLOCK_QUILTER_CONFIG.antiEntropyInterval * ROUNDS + 1.milliseconds)
    return clock.reads - before
}

class WarpQuilterClockForwardingTest {

    private suspend fun TestScope.loneNode(clock: CountingClock, lazyFetch: WarpLazyFetch?): WarpNode {
        val seam = InMemoryLoom().host(Pattern("warp-quilter-clock"))
        return WarpNode(
            selfId = seam.selfId,
            seam = seam,
            rosterFlow = MutableStateFlow<Set<PeerId>>(setOf(seam.selfId)),
            scope = backgroundScope,
            quilterConfig = CLOCK_QUILTER_CONFIG,
            clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) },
            registry = OpRegistry(),
            lazyFetch = lazyFetch,
            epoch = 0L,
            quilterClock = clock,
        )
    }

    @Test
    fun everyNodeReplicatorReadsTheInjectedClock() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val clock = CountingClock(this)
            loneNode(clock, lazyFetch = null)

            assertEquals(NODE_REPLICATORS * ROUNDS, readsOverRounds(clock))
        }

    @Test
    fun theBobbinManifestReadsTheNodesClockToo() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val clock = CountingClock(this)
            loneNode(clock, lazyFetch = WarpLazyFetch(Creel(), unusedRuntime, opToBobbin = { null }))

            assertEquals((NODE_REPLICATORS + 1) * ROUNDS, readsOverRounds(clock))
        }

    @Test
    fun bobbinExchangeReadsTheInjectedClock() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val clock = CountingClock(this)
            val seam = InMemoryLoom().host(Pattern("bobbin-clock"))
            BobbinExchange(seam, Creel(), backgroundScope, CLOCK_QUILTER_CONFIG, clock)

            assertEquals(ROUNDS, readsOverRounds(clock))
        }
}
