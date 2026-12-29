@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.otel.tap

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.otel.MetricKey
import us.tractat.kuilt.otel.MetricKind
import us.tractat.kuilt.otel.WarpMetricExporter
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** What the device has captured can be more than the link carries (#3144). That must not end the app, nor the tap. */
class TapTooLargeSnapshotTest {
    private val config = QuilterConfig(expectVirtualTime = true)

    @Test
    fun aHostWithMoreThanTheLinkCarriesGoesOnAndOffersAgainWhenItFits() = runTest {
        val uncaught = mutableListOf<Throwable>()
        val scope = CoroutineScope(backgroundScope.coroutineContext + CoroutineExceptionHandler { _, e -> uncaught += e })
        val link = Limited(InMemoryLoom().host(Pattern("tap")))
        val exporter = exporter()
        val host = MetricTapHost(link, exporter, scope, MetricTapConfig(quilterConfig = config), LogTapAdmission.Open, virtual(), Random(2))
        exporter.incrementSum(MetricKey("x".repeat(LIMIT), MetricKind.SUM), by = 1)
        advanceTimeBy(1.minutes)
        host.sync()
        val sentWhileTooLarge = link.largest
        link.maxPayloadBytes = 4 * LIMIT
        advanceTimeBy(1.minutes)

        assertAll(
            { assertEquals(emptyList(), uncaught) },
            { assertTrue(sentWhileTooLarge <= LIMIT, "sent $sentWhileTooLarge") },
            { assertTrue(link.largest > LIMIT, "it offers again: ${link.largest}") },
        )
        host.close()
    }

    private fun TestScope.virtual() = MonotonicMillis { testScheduler.currentTime }

    private suspend fun exporter() = WarpMetricExporter(ReplicaId("device"), InMemoryDurableStore())

    private class Limited(private val inner: Seam) : Seam by inner {
        override var maxPayloadBytes: Int? = LIMIT
        var largest = 0

        override suspend fun broadcast(payload: ByteArray) {
            largest = maxOf(largest, payload.size)
            inner.broadcast(payload)
        }
    }

    private companion object {
        const val LIMIT = 1_000
    }
}
