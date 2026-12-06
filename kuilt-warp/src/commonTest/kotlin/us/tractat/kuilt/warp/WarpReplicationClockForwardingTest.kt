/**
 * Every replicator [WarpNode] and [BobbinExchange] build reads the monotonic clock their caller
 * passed, never [MonotonicMillis.System] (#3623).
 *
 * A lone [Quilter], with no peers and no writes, reads its clock some fixed number of times per
 * anti-entropy round. Each test first measures that number, `r` over [ROUNDS] rounds, on a bare
 * [Quilter] built on the same config. A lone node holding the injected clock in all `k` of its
 * replicators then reads it exactly `k * r` times. Counting against a measured `r` keeps the
 * expectation out of `:kuilt-quilter`'s internals, which may change how often a lone replica reads
 * its clock. An exact count, rather than "read at least once", is what makes each forward visible on
 * its own: a node that forwards to three of its four replicators reads `3r`, not zero.
 */
@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.warp

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.crdt.GSet
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.Quilter
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

private val CLOCK_QUILTER_CONFIG = QuilterConfig(
    antiEntropyInterval = 100.milliseconds,
    fullStateRetryInterval = 150.milliseconds,
    expectVirtualTime = true,
)

private const val ROUNDS = 5

/** Seeds the calibration [Quilter]'s peer draw, so it runs the same way every time. */
private const val CALIBRATION_SEED = 3623L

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

/**
 * Reads of the clock by one bare, lone [Quilter] over [ROUNDS] rounds on [CLOCK_QUILTER_CONFIG]:
 * the unit every other count here is a multiple of. Asserted positive, since with no reads to
 * count every arm below would pass on zero.
 */
private suspend fun TestScope.loneQuilterReads(): Int {
    val clock = CountingClock(this)
    Quilter(
        seam = InMemoryLoom().host(Pattern("lone-quilter-calibration")),
        initial = GSet.empty<String>(),
        valueSerializer = GSet.serializer(String.serializer()),
        scope = backgroundScope,
        config = CLOCK_QUILTER_CONFIG,
        clock = clock,
        random = Random(CALIBRATION_SEED),
    )
    val reads = readsOverRounds(clock)
    assertTrue(
        reads > 0,
        "a lone Quilter read its clock 0 times over $ROUNDS anti-entropy rounds; this rig counts " +
            "per-round reads, so it now needs traffic (a peer or a write) to make the clock read",
    )
    return reads
}

class WarpReplicationClockForwardingTest {

    private suspend fun TestScope.loneNode(clock: CountingClock, lazyFetch: WarpLazyFetch?): WarpNode {
        val seam = InMemoryLoom().host(Pattern("warp-replication-clock"))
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
            replicationClock = clock,
        )
    }

    @Test
    fun everyNodeReplicatorReadsTheInjectedClock() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val perReplicator = loneQuilterReads()
            val clock = CountingClock(this)
            loneNode(clock, lazyFetch = null)

            assertEquals(NODE_REPLICATORS * perReplicator, readsOverRounds(clock))
        }

    @Test
    fun theBobbinManifestReadsTheNodesClockToo() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val perReplicator = loneQuilterReads()
            val clock = CountingClock(this)
            loneNode(clock, lazyFetch = WarpLazyFetch(Creel(), unusedRuntime, opToBobbin = { null }))

            assertEquals((NODE_REPLICATORS + 1) * perReplicator, readsOverRounds(clock))
        }

    @Test
    fun bobbinExchangeReadsTheInjectedClock() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val perReplicator = loneQuilterReads()
            val clock = CountingClock(this)
            val seam = InMemoryLoom().host(Pattern("bobbin-clock"))
            BobbinExchange(seam, Creel(), backgroundScope, CLOCK_QUILTER_CONFIG, clock)

            assertEquals(perReplicator, readsOverRounds(clock))
        }
}
