package us.tractat.kuilt.otel.sdk

import io.github.oshai.kotlinlogging.KotlinLogging
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.data.StatusData
import io.opentelemetry.sdk.trace.export.SpanExporter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.io.bytestring.ByteString
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.otel.ExportResult
import us.tractat.kuilt.otel.SpanKind
import us.tractat.kuilt.otel.SpanRecord
import us.tractat.kuilt.otel.SpanStatus
import us.tractat.kuilt.otel.WarpSpanExporter
import java.util.concurrent.ConcurrentHashMap
import io.opentelemetry.api.trace.SpanKind as OtelSpanKind

private val logger = KotlinLogging.logger("us.tractat.kuilt.otel.sdk.KuiltSpanExporter")

/**
 * An OpenTelemetry SDK [SpanExporter] that funnels finished spans into kuilt's durable
 * [WarpSpanExporter] buffer: the span twin of [KuiltLogRecordExporter] and [KuiltMetricExporter].
 *
 * For apps **already** running the OTel SDK: register this on a span processor of its own and
 * every sampled span also lands in kuilt's offline-first buffer. Purely additive; the SDK's other
 * exporters are untouched.
 *
 * ## Non-blocking bridge
 *
 * [export] enqueues the batch on an unbounded [Channel] and returns at once; it never waits and
 * never refuses for want of room. One drain coroutine on the given scope maps each span to a
 * [SpanRecord], awaits [WarpSpanExporter.export] for it, then completes the batch's
 * [CompletableResultCode]: success once every span it could map is durably written, failure if
 * any write failed. A span that fails does not stop the ones after it.
 *
 * Every code completes. If the scope is cancelled, the batch being written and every batch still
 * queued fail, and so does each later [export], [flush] and [shutdown].
 *
 * [WarpSpanExporter] rewrites its whole stored set for each span, so a batch costs one durable
 * write per span. Size its `maxSpans` for that on a busy process.
 *
 * ## Mapping
 *
 * Kept: trace id, span id, parent span id, name, kind, start and end times, status (with its
 * description when it is an error), and attributes.
 *
 * Each attribute value is kept as text, as [SpanRecord.attributes] holds strings: `5L` becomes
 * `"5"` and a list becomes `"[a, b]"`. Two attributes with one name and different types become one.
 *
 * ## Dropped
 *
 * [SpanRecord] has no field for the following, so the span lands without them. For the first
 * three, the first span to lose one logs a WARN and later ones log at DEBUG, since each would
 * otherwise add a line to a captured log for every span:
 *
 * - **events**, with their names, times and attributes, which includes the stack trace that
 *   `Span.recordException` adds;
 * - **links** to other spans, with their attributes;
 * - **trace state**, the vendor entries carried beside the trace id.
 *
 * These are dropped with no log line, because every span has them:
 *
 * - the **resource** and the **instrumentation scope**;
 * - the **trace flags**, and whether the parent was in another process;
 * - the SDK's **totals** of attributes, events and links, which say how many its own limits cut.
 *
 * A whole span is dropped, with a WARN each time, when its trace or span id is invalid or when
 * reading it throws. That does not fail the batch: sending it again could not help.
 *
 * @param exporter the durable kuilt buffer spans are written into.
 * @param scope the drain coroutine's scope (required, never a real-dispatcher default). Keep it
 *   alive until [shutdown] completes, or the spans still queued are lost.
 * @sample us.tractat.kuilt.otel.sdk.sampleKuiltSpanExporter
 */
public class KuiltSpanExporter(
    private val exporter: WarpSpanExporter,
    scope: CoroutineScope,
) : SpanExporter {

    private class Batch(val spans: List<SpanData>, val code: CompletableResultCode)

    /** The parts of a span a [SpanRecord] cannot hold and not every span has. */
    private enum class Part(val label: String) { EVENTS("events"), LINKS("links"), TRACE_STATE("trace state") }

    // A batch the drain never gets to is handed to `onUndeliveredElement` when the queue is
    // cancelled, so no code is left pending for an SDK caller that is joining it.
    private val queue = Channel<Batch>(Channel.UNLIMITED, onUndeliveredElement = { it.code.fail() })

    /** The parts already reported at WARN. */
    private val reported: MutableSet<Part> = ConcurrentHashMap.newKeySet()

    private val drain: Job

    // Last, so the drain starts with every property above it assigned.
    init {
        drain = scope.launch { for (batch in queue) drainBatch(batch) }
        // Runs even when the scope was cancelled before the drain's first dispatch, which a
        // `finally` inside it would miss. On a normal finish the queue is already closed and empty.
        drain.invokeOnCompletion { queue.cancel() }
    }

    override fun export(spans: Collection<SpanData>): CompletableResultCode = enqueue(spans.toList())

    /** Complete once everything queued before this call has drained (FIFO marker). */
    override fun flush(): CompletableResultCode = enqueue(emptyList())

    /**
     * Stop accepting, drain what is queued, then complete. Fails if the scope was cancelled before
     * the drain finished, since spans may have been lost.
     */
    override fun shutdown(): CompletableResultCode {
        val code = CompletableResultCode()
        queue.close()
        drain.invokeOnCompletion { cause -> if (cause == null) code.succeed() else code.fail() }
        return code
    }

    private fun enqueue(spans: List<SpanData>): CompletableResultCode {
        val code = CompletableResultCode()
        // Fails only once the queue is closed, by shutdown() or by the drain's end.
        if (queue.trySend(Batch(spans, code)).isFailure) code.fail()
        return code
    }

    private suspend fun drainBatch(batch: Batch) {
        var stored = false
        try {
            // `map`, not a short-circuiting `all`: a span that fails must not stop the next.
            stored = batch.spans.mapNotNull(::toRecordOrNull).map { store(it) }.all { it }
        } finally {
            // Reached with `stored` false when the scope is cancelled mid-batch.
            if (stored) batch.code.succeed() else batch.code.fail()
        }
    }

    private suspend fun store(record: SpanRecord): Boolean =
        runCatchingCancellable { exporter.export(record) is ExportResult.Success }
            // Unexpected, unlike a refused write, which WarpSpanExporter returns and logs itself.
            .onFailure { logger.warn(it) { "KuiltSpanExporter: storing span '${record.name}' failed" } }
            .getOrDefault(false)

    private fun toRecordOrNull(span: SpanData): SpanRecord? =
        try {
            span.toSpanRecord().also { reportLostParts(span) }
        } catch (unmappable: Exception) {
            // Nothing here suspends, so a CancellationException could only be the SpanData's own.
            logger.warn(unmappable) { "KuiltSpanExporter: dropping a span that cannot be mapped" }
            null
        }

    private fun reportLostParts(span: SpanData) {
        if (span.events.isNotEmpty()) reportLost(Part.EVENTS, span)
        if (span.links.isNotEmpty()) reportLost(Part.LINKS, span)
        if (!span.spanContext.traceState.isEmpty) reportLost(Part.TRACE_STATE, span)
    }

    private fun reportLost(part: Part, span: SpanData) {
        val line = { "KuiltSpanExporter: span '${span.name}' is stored without its ${part.label}; a SpanRecord cannot hold them" }
        if (reported.add(part)) logger.warn(line) else logger.debug(line)
    }
}

private fun SpanData.toSpanRecord(): SpanRecord {
    require(spanContext.isValid) { "span '$name' has an invalid trace or span id: $spanContext" }
    return SpanRecord(
        traceId = ByteString(spanContext.traceIdBytes),
        spanId = spanContext.spanIdBytesString(),
        parentSpanId = parentSpanContext.takeIf { it.isValid }?.spanIdBytesString(),
        name = name,
        kind = kind.toKuilt(),
        startEpochNanos = startEpochNanos,
        endEpochNanos = endEpochNanos,
        attributes = buildMap { attributes.forEach { key, value -> put(key.key, value.toString()) } },
        status = status.toKuilt(),
    )
}

private fun SpanContext.spanIdBytesString(): ByteString = ByteString(spanIdBytes)

private fun OtelSpanKind.toKuilt(): SpanKind = when (this) {
    OtelSpanKind.INTERNAL -> SpanKind.INTERNAL
    OtelSpanKind.SERVER -> SpanKind.SERVER
    OtelSpanKind.CLIENT -> SpanKind.CLIENT
    OtelSpanKind.PRODUCER -> SpanKind.PRODUCER
    OtelSpanKind.CONSUMER -> SpanKind.CONSUMER
}

private fun StatusData.toKuilt(): SpanStatus = when (statusCode) {
    StatusCode.UNSET -> SpanStatus.Unset
    StatusCode.OK -> SpanStatus.Ok
    StatusCode.ERROR -> SpanStatus.Error(description)
}
