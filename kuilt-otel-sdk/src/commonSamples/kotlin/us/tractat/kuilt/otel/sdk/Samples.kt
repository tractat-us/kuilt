@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.otel.sdk

import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.otel.WarpSpanExporter
import us.tractat.kuilt.store.InMemoryDurableStore

/** [KuiltSpanExporter]: keep the spans an app's OpenTelemetry SDK already makes. */
internal fun sampleKuiltSpanExporter() = runTest {
    val scope = backgroundScope // in an app: a scope that outlives the tracer provider
    val buffer = WarpSpanExporter(ReplicaId("device-uuid-abc123"), InMemoryDurableStore())
    buffer.recover()

    // Beside the processors the app already has, not in place of them.
    val tracing = SdkTracerProvider.builder()
        .addSpanProcessor(SimpleSpanProcessor.create(KuiltSpanExporter(buffer, scope)))
        .build()

    tracing.get("shop").spanBuilder("checkout").startSpan().end()

    val stopped = tracing.shutdown() // drains what is queued
    runCurrent() // virtual time, for this sample only
    check(stopped.isSuccess)
    check(buffer.snapshot().elements.single().name == "checkout")
}
