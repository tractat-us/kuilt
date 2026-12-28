@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.otel.sdk

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.TraceFlags
import io.opentelemetry.api.trace.TraceState
import io.opentelemetry.sdk.testing.time.TestClock
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.slf4j.LoggerFactory
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.otel.WarpSpanExporter
import us.tractat.kuilt.store.InMemoryDurableStore
import kotlin.test.Test
import kotlin.test.assertEquals

/** What [KuiltSpanExporter] says about the parts it drops. JVM only: it reads Logback's events. */
class KuiltSpanExporterWarningTest {
    @Test
    fun aPartTheRecordCannotHoldIsReportedAtWarnOnceAndThenAtDebug() = runTest {
        val log = LoggerFactory.getLogger("us.tractat.kuilt.otel.sdk.KuiltSpanExporter") as Logger
        val level = log.level
        val lines = ListAppender<ILoggingEvent>().apply { start() }
        log.level = Level.DEBUG
        log.addAppender(lines)
        try {
            val warp = WarpSpanExporter(ReplicaId("p"), InMemoryDurableStore())
            val tracer = SdkTracerProvider.builder().setClock(TestClock.create())
                .addSpanProcessor(SimpleSpanProcessor.create(KuiltSpanExporter(warp, backgroundScope)))
                .build().get("test")
            val other = SpanContext.create(
                "0102030405060708090a0b0c0d0e0f10", "1112131415161718", TraceFlags.getSampled(), TraceState.getDefault(),
            )
            tracer.spanBuilder("plain").startSpan().end()
            tracer.spanBuilder("one").startSpan().addEvent("e").end()
            tracer.spanBuilder("two").addLink(other).startSpan().addEvent("e").end()
            runCurrent()

            assertEquals(3, warp.snapshot().elements.size)
            assertEquals(
                listOf(
                    Level.WARN to "KuiltSpanExporter: span 'one' is stored without its events; a SpanRecord cannot hold them",
                    Level.DEBUG to "KuiltSpanExporter: span 'two' is stored without its events; a SpanRecord cannot hold them",
                    Level.WARN to "KuiltSpanExporter: span 'two' is stored without its links; a SpanRecord cannot hold them",
                ),
                lines.list.map { it.level to it.formattedMessage },
            )
        } finally {
            log.detachAppender(lines)
            log.level = level
        }
    }
}
