package us.tractat.kuilt.otel.sdk

import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.logs.data.LogRecordData
import io.opentelemetry.sdk.logs.export.LogRecordExporter
import kotlinx.coroutines.CoroutineScope
import kotlinx.io.bytestring.ByteString
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.otel.ExportResult
import us.tractat.kuilt.otel.LogRecord
import us.tractat.kuilt.otel.WarpLogRecordExporter
import kotlin.random.Random

/**
 * An OpenTelemetry SDK [LogRecordExporter] that funnels records into kuilt's
 * durable [WarpLogRecordExporter] buffer.
 *
 * For apps **already** running the OTel SDK: register this as a log exporter and
 * every record also lands in kuilt's offline-first buffer, extractable through the
 * same tap — without using kuilt's own capture edge. It never replaces the SDK's
 * other exporters; it is purely additive.
 *
 * ## Non-blocking bridge
 *
 * The SDK SPI is already non-blocking — `export`/`flush`/`shutdown` each return a
 * [CompletableResultCode], OTel's async completion handle. This bridge honours
 * that: [export] enqueues the raw [LogRecordData] batch on an unbounded queue
 * with a fresh result code and returns immediately. A single scope-bound drain
 * coroutine maps each record to a [LogRecord] (so the seeded [random] is only ever
 * touched from that one coroutine) and runs the `suspend`
 * [WarpLogRecordExporter.export] per record, then completes the batch's code —
 * `succeed()` only if every record's [ExportResult] is a success, `fail()`
 * otherwise. No thread ever blocks, and the SDK still gets real completion
 * signalling.
 *
 * Every code completes. If the scope is cancelled, the batch being written and every batch still
 * queued fail, and so does each later [export], [flush] and [shutdown].
 *
 * @param exporter the durable kuilt buffer records are written into.
 * @param random source of the per-record 8-byte id (required — never unseeded).
 * @param scope the drain coroutine's scope (required — never a real-dispatcher
 *   default). Keep it alive until [shutdown] completes, or the records still queued are lost.
 */
public class KuiltLogRecordExporter(
    private val exporter: WarpLogRecordExporter,
    private val random: Random,
    scope: CoroutineScope,
) : LogRecordExporter {

    private val queue = ExportQueue(scope, ::storeAll)

    override fun export(logs: Collection<LogRecordData>): CompletableResultCode = queue.export(logs)

    /** Complete once everything queued before this call has drained (FIFO marker). */
    override fun flush(): CompletableResultCode = queue.flush()

    /**
     * Stop accepting, drain what is queued, then complete. Fails if the scope was cancelled before
     * the drain finished, since records may have been lost.
     */
    override fun shutdown(): CompletableResultCode = queue.shutdown()

    // Best-effort: a capture failure must never propagate to the SDK's logging path.
    // runCatchingCancellable still rethrows cancellation.
    // `map` (not a short-circuiting `all`) so every record is exported even when an earlier one
    // fails, then succeed only if all succeeded.
    // toLogRecord() runs here, inside the queue's single drain coroutine, so the non-thread-safe
    // seeded `random` is never touched concurrently.
    private suspend fun storeAll(logs: List<LogRecordData>): Boolean =
        runCatchingCancellable {
            logs.map { exporter.export(it.toLogRecord()) }.all { it is ExportResult.Success }
        }.getOrDefault(false)

    private fun LogRecordData.toLogRecord(): LogRecord {
        val ctx = spanContext
        val traced = ctx.isValid
        return LogRecord(
            recordId = ByteString(random.nextBytes(RECORD_ID_BYTES)),
            severityNumber = severity.severityNumber.takeIf { it != 0 },
            severityText = severityText,
            body = bodyValue?.asString(),
            attributes = buildMap { attributes.forEach { key, value -> put(key.key, value.toString()) } },
            timestampEpochNanos = timestampEpochNanos.takeIf { it != 0L },
            observedEpochNanos = observedTimestampEpochNanos.takeIf { it != 0L },
            traceId = if (traced) ByteString(*ctx.traceIdBytes) else null,
            spanId = if (traced) ByteString(*ctx.spanIdBytes) else null,
        )
    }

    private companion object {
        private const val RECORD_ID_BYTES = 8
    }
}
