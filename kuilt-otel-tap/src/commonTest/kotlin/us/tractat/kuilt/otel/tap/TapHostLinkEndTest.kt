@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.otel.tap

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.ByteString
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.otel.LogRecord
import us.tractat.kuilt.otel.MetricKey
import us.tractat.kuilt.otel.MetricKind
import us.tractat.kuilt.otel.WarpLogRecordExporter
import us.tractat.kuilt.otel.WarpMetricExporter
import us.tractat.kuilt.otel.tap.admit.LogTapJoinToken
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.store.InMemoryDurableStore
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * A tap host outlives its link: the app keeps logging and measuring after the puller has gone.
 *
 * The replicator closes itself when the link ends, and refuses a write from then on. The host's
 * timer and its public `sync()` must both take that quietly, because an exception in the timer
 * reaches the app's uncaught handler, which ends the process on Android and iOS.
 */
class TapHostLinkEndTest {
    private val clock = object : Clock {
        override fun now(): Instant = Instant.fromEpochSeconds(1_700_000_000)
    }
    private val quilterConfig = QuilterConfig(expectVirtualTime = true)

    private fun verify() = LogTapAdmission.Verify(LogTapJoinToken.issue(Random(1), clock), clock, Random(7))

    @Test
    fun anOpenLogHostStopsOfferingWhenItsLinkTears() = runTest { logHostSurvivesATear(LogTapAdmission.Open) }

    @Test
    fun aGatedLogHostStopsOfferingWhenItsLinkTears() = runTest { logHostSurvivesATear(verify()) }

    @Test
    fun anOpenMetricHostStopsOfferingWhenItsLinkTears() = runTest { metricHostSurvivesATear(LogTapAdmission.Open) }

    @Test
    fun aGatedMetricHostStopsOfferingWhenItsLinkTears() = runTest { metricHostSurvivesATear(verify()) }

    /** With nothing new to offer the replicator is never asked, so the timer has to notice the tear itself. */
    @Test
    fun anIdleHostStopsItsTimerWhenItsLinkTears() = runTest {
        for (admission in listOf(LogTapAdmission.Open, verify())) {
            val logs = Rig(this, InMemoryLoom().host(Pattern("idle")))
            val logHost = logs.logHost(logExporter(), admission)
            logs.tear()
            logs.assertQuiet(admission) { logHost.sync() }

            val metrics = Rig(this, InMemoryLoom().host(Pattern("idle")))
            val metricHost = metrics.metricHost(metricExporter(), admission)
            metrics.tear()
            metrics.assertQuiet(admission) { metricHost.sync() }
        }
    }

    /**
     * The window a check of the link cannot cover: the replicator has closed, and the link does not
     * say so yet. [EndedButWoven] holds that window open.
     */
    @Test
    fun aHostWhoseReplicatorClosedBeforeTheLinkSaysSoDoesNotThrow() = runTest {
        for (admission in listOf(LogTapAdmission.Open, verify())) {
            val logs = Rig(this, EndedButWoven(InMemoryLoom().host(Pattern("window"))))
            val logExporter = logExporter()
            val logHost = logs.logHost(logExporter, admission)
            val metrics = Rig(this, EndedButWoven(InMemoryLoom().host(Pattern("window"))))
            val metricExporter = metricExporter()
            val metricHost = metrics.metricHost(metricExporter, admission)
            runCurrent()

            logExporter.export(record(1))
            metricExporter.incrementSum(FRAMES, by = 1)
            advanceTimeBy(1.minutes)
            logHost.sync()
            metricHost.sync()

            assertEquals(SeamState.Woven, logs.link.state.value, "the rig must keep the link woven")
            assertEquals(emptyList(), logs.uncaught + metrics.uncaught, "$admission")
        }
    }

    private suspend fun TestScope.logHostSurvivesATear(admission: LogTapAdmission) {
        val exporter = logExporter()
        val rig = Rig(this, InMemoryLoom().host(Pattern("tear")))
        val host = rig.logHost(exporter, admission)
        rig.tear()
        exporter.export(record(1))
        rig.assertQuiet(admission) { host.sync() }
    }

    private suspend fun TestScope.metricHostSurvivesATear(admission: LogTapAdmission) {
        val exporter = metricExporter()
        val rig = Rig(this, InMemoryLoom().host(Pattern("tear")))
        val host = rig.metricHost(exporter, admission)
        rig.tear()
        exporter.incrementSum(FRAMES, by = 1)
        rig.assertQuiet(admission) { host.sync() }
    }

    private suspend fun logExporter() = WarpLogRecordExporter(ReplicaId("device"), InMemoryDurableStore())

    private suspend fun metricExporter() = WarpMetricExporter(ReplicaId("device"), InMemoryDurableStore())

    private fun record(id: Byte) = LogRecord(recordId = ByteString(ByteArray(8) { id }), body = "after the link ended")

    /** One host on [link], in a scope of its own that records whatever nothing caught. */
    private inner class Rig(private val test: TestScope, val link: Seam) {
        val uncaught = mutableListOf<String>()
        private val parent = Job(test.backgroundScope.coroutineContext[Job])
        private val scope = CoroutineScope(
            test.backgroundScope.coroutineContext + parent + CoroutineExceptionHandler { _, e -> uncaught += e.toString() },
        )
        private val virtual = MonotonicMillis { test.testScheduler.currentTime }

        fun logHost(exporter: WarpLogRecordExporter, admission: LogTapAdmission) =
            LogTapHost(link, exporter, scope, LogTapConfig(quilterConfig = quilterConfig), admission, virtual, Random(2))

        fun metricHost(exporter: WarpMetricExporter, admission: LogTapAdmission) =
            MetricTapHost(link, exporter, scope, MetricTapConfig(quilterConfig = quilterConfig), admission, virtual, Random(2))

        suspend fun tear() {
            test.runCurrent()
            link.close()
            test.runCurrent()
            assertIs<SeamState.Torn>(link.state.value)
        }

        /** Nothing uncaught, [sync] returns, and the timer is gone; the gate's roster watcher may remain. */
        fun assertQuiet(admission: LogTapAdmission, sync: () -> Unit) {
            test.advanceTimeBy(1.minutes)
            assertEquals(emptyList(), uncaught, "the timer after the link tore")
            sync()
            val running = parent.children.single().children.count()
            assertEquals(if (admission is LogTapAdmission.Open) 0 else 1, running, "coroutines the host still runs")
        }
    }

    /** Its frames have ended, and its [state] still reads woven. */
    private class EndedButWoven(inner: Seam) : Seam by inner {
        override val incoming: Flow<Swatch> = emptyFlow()
    }

    private companion object {
        val FRAMES = MetricKey("frames", MetricKind.SUM)
    }
}
