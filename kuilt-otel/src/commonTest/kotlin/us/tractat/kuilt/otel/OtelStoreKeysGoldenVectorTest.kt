package us.tractat.kuilt.otel

import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.ByteString
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.store.StoreKey
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The keys that a device keeps its telemetry under (#4572).
 *
 * ## Changing a vector
 *
 * Don't, once a release holds it. An updated app finds no log under a new key, and loses what it had not sent yet.
 */
class OtelStoreKeysGoldenVectorTest {
    private val store = Recording(InMemoryDurableStore())
    private val device = ReplicaId("device")

    // wire vectors: the names of what telemetry keeps
    @Test
    fun aLogsKeys() = runTest {
        val logs = WarpLogRecordExporter(device, store)
        logs.recover()
        assertEquals(
            ExportResult.Success,
            logs.export(LogRecord(recordId = ByteString(ByteArray(8)), body = "b", observedEpochNanos = 1)),
        )
        assertEquals(setOf("otel.logs", "otel.logs.idx", "otel.logs.author", "otel.logs.seg.0"), store.read + store.written)
    }

    @Test
    fun theSpansKeys() = runTest {
        val spans = WarpSpanExporter(device, store)
        spans.recover()
        assertEquals(ExportResult.Success, spans.export(span))
        assertEquals(setOf("otel.spans", "otel.spans.author"), store.read + store.written)
    }

    @Test
    fun theMetricsKeys() = assertEquals(
        listOf("otel.metrics.sums", "otel.metrics.sums.double", "otel.metrics.gauges", "otel.metrics.cardinalities", "otel.metrics.histograms"),
        StoredKind.entries.map { it.storeKey.name },
    )

    @Test
    fun theClocksKey() = assertEquals("otel.causal.clock", WarpCausalClock.STORE_KEY.name)
    // end of wire vectors

    private val span = SpanRecord(
        traceId = ByteString(ByteArray(16)),
        spanId = ByteString(ByteArray(8)),
        parentSpanId = null,
        name = "s",
        kind = SpanKind.INTERNAL,
        startEpochNanos = 1,
        endEpochNanos = 2,
    )

    private class Recording(private val inner: DurableStore) : DurableStore by inner {
        val read = mutableSetOf<String>()
        val written = mutableSetOf<String>()

        override suspend fun read(key: StoreKey): ByteArray? = inner.read(key).also { read += key.name }

        override suspend fun write(key: StoreKey, bytes: ByteArray) = inner.write(key, bytes).also { written += key.name }
    }
}
