@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.otel.tap

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.ByteString
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.otel.LogRecord
import us.tractat.kuilt.otel.MetricKey
import us.tractat.kuilt.otel.MetricKind
import us.tractat.kuilt.otel.WarpLogRecordExporter
import us.tractat.kuilt.otel.WarpMetricExporter
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every tap entry point hands the clock and the random it was given to the replicator it
 * builds (#3623). The convergence tests cannot see this: their whole run stays well inside
 * every clock-gated threshold the replicator has, so a wrapper that dropped its `clock` and
 * fell back to the machine's would still pass them. Here each replica gets its own counting
 * clock and counting random, and the test asserts each one was read.
 *
 * The clock is read as soon as frames flow (a peer's last-seen time). The random is drawn
 * only on an anti-entropy round, so each test first pulls, then waits two
 * [QuilterConfig.antiEntropyInterval]s of virtual time for those rounds to run.
 */
class TapReplicatorClockTest {
    private val quilterConfig = QuilterConfig(expectVirtualTime = true)
    private val logConfig = LogTapConfig(quilterConfig = quilterConfig)
    private val metricConfig = MetricTapConfig(quilterConfig = quilterConfig)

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

    private suspend fun logExporter(): WarpLogRecordExporter =
        WarpLogRecordExporter(replica = ReplicaId("device"), store = InMemoryDurableStore()).also { e ->
            (1..2).forEach { i -> e.export(LogRecord(recordId = ByteString(ByteArray(8) { i.toByte() }), body = "log $i")) }
        }

    private suspend fun metricExporter(): WarpMetricExporter =
        WarpMetricExporter(replica = ReplicaId("device"), store = InMemoryDurableStore()).also {
            it.incrementSum(MetricKey("req", MetricKind.SUM), by = 3L)
        }

    private fun assertBothReplicasUsedTheirOwn(
        hostClock: CountingClock,
        hostRandom: CountingRandom,
        clientClock: CountingClock,
        clientRandom: CountingRandom,
    ) = assertAll(
        { assertTrue(hostClock.reads > 0, "the host's replicator never read the clock it was given") },
        { assertTrue(clientClock.reads > 0, "the client's replicator never read the clock it was given") },
        { assertTrue(hostRandom.draws > 0, "the host's replicator never drew from the random it was given") },
        { assertTrue(clientRandom.draws > 0, "the client's replicator never drew from the random it was given") },
    )

    @Test
    fun installLogTapAndLogTapClientUseTheClockAndRandomTheyAreGiven() = runTest(UnconfinedTestDispatcher()) {
        val hostClock = CountingClock(testScheduler)
        val clientClock = CountingClock(testScheduler)
        val hostRandom = CountingRandom(1)
        val clientRandom = CountingRandom(2)
        val loom = InMemoryLoom()
        val host = installLogTap(loom, logExporter(), backgroundScope, logConfig, clock = hostClock, random = hostRandom)
        val client = LogTapClient(
            loom.join(InMemoryTag("puller")), backgroundScope, logConfig, clock = clientClock, random = clientRandom,
        )

        assertEquals(listOf("log 1", "log 2"), client.pull().map { it.body })
        delay(quilterConfig.antiEntropyInterval * 2)

        assertBothReplicasUsedTheirOwn(hostClock, hostRandom, clientClock, clientRandom)
        client.close()
        host.close()
    }

    @Test
    fun installLogTapJoiningUsesTheClockAndRandomItIsGiven() = runTest(UnconfinedTestDispatcher()) {
        val hostClock = CountingClock(testScheduler)
        val clientClock = CountingClock(testScheduler)
        val hostRandom = CountingRandom(1)
        val clientRandom = CountingRandom(2)
        val loom = InMemoryLoom()
        val client = LogTapClient(
            loom.host(Pattern("inverted")), backgroundScope, logConfig, clock = clientClock, random = clientRandom,
        )
        val host = installLogTapJoining(
            loom, logExporter(), backgroundScope, InMemoryTag("inverted"), logConfig,
            clock = hostClock, random = hostRandom,
        )

        assertEquals(listOf("log 1", "log 2"), client.pull().map { it.body })
        delay(quilterConfig.antiEntropyInterval * 2)

        assertBothReplicasUsedTheirOwn(hostClock, hostRandom, clientClock, clientRandom)
        client.close()
        host.close()
    }

    @Test
    fun installMetricTapAndMetricTapClientUseTheClockAndRandomTheyAreGiven() = runTest(UnconfinedTestDispatcher()) {
        val hostClock = CountingClock(testScheduler)
        val clientClock = CountingClock(testScheduler)
        val hostRandom = CountingRandom(1)
        val clientRandom = CountingRandom(2)
        val loom = InMemoryLoom()
        val host = installMetricTap(loom, metricExporter(), backgroundScope, metricConfig, clock = hostClock, random = hostRandom)
        val client = MetricTapClient(
            loom.join(InMemoryTag("puller")), backgroundScope, metricConfig, clock = clientClock, random = clientRandom,
        )

        assertEquals(3L, client.pull().sums.getValue(MetricKey("req", MetricKind.SUM)))
        delay(quilterConfig.antiEntropyInterval * 2)

        assertBothReplicasUsedTheirOwn(hostClock, hostRandom, clientClock, clientRandom)
        client.close()
        host.close()
    }

    @Test
    fun installMetricTapJoiningUsesTheClockAndRandomItIsGiven() = runTest(UnconfinedTestDispatcher()) {
        val hostClock = CountingClock(testScheduler)
        val clientClock = CountingClock(testScheduler)
        val hostRandom = CountingRandom(1)
        val clientRandom = CountingRandom(2)
        val loom = InMemoryLoom()
        val client = MetricTapClient(
            loom.host(Pattern("inverted")), backgroundScope, metricConfig, clock = clientClock, random = clientRandom,
        )
        val host = installMetricTapJoining(
            loom, metricExporter(), backgroundScope, InMemoryTag("inverted"), metricConfig,
            clock = hostClock, random = hostRandom,
        )

        assertEquals(3L, client.pull().sums.getValue(MetricKey("req", MetricKind.SUM)))
        delay(quilterConfig.antiEntropyInterval * 2)

        assertBothReplicasUsedTheirOwn(hostClock, hostRandom, clientClock, clientRandom)
        client.close()
        host.close()
    }
}
