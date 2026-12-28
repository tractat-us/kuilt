package us.tractat.kuilt.otel

import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.ByteString
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.Rga
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.StoreKey
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A device that starts without its earlier log must not give its records the ids that log used.
 *
 * Its counters start from zero again. A server that merged the earlier records then holds two
 * records of one id, and shows one of them or neither.
 */
class WarpLogRecordExporterLostLogTest {

    private val device = ReplicaId("device")

    private fun record(id: Int) = LogRecord(
        recordId = ByteString(ByteArray(8) { i -> (id.toLong() shr (8 * i)).toByte() }),
        body = "body-$id",
        observedEpochNanos = 1_700_000_000_000_000_000L,
    )

    private fun bodies(ids: IntRange): List<String> = ids.map { "body-$it" }

    private suspend fun run(store: DurableStore, ids: IntRange, maxRecords: Int = 100): Rga<LogRecord> {
        val exporter = WarpLogRecordExporter(device, store, maxRecords = maxRecords, segmentOps = 8)
        exporter.recover()
        for (id in ids) assertEquals(ExportResult.Success, exporter.export(record(id)), "the rig: export $id")
        return exporter.snapshot()
    }

    private suspend fun server(vararg logs: Rga<LogRecord>): List<String> {
        val server = WarpLogRecordExporter(ReplicaId("server"), RecordingStore(), maxRecords = 1_000)
        for (log in logs) assertEquals(ExportResult.Success, server.merge(log), "the rig: merge")
        return server.snapshot().toList().map { requireNotNull(it.body) }.sorted()
    }

    @Test
    fun aRestartWithAnEmptyStoreKeepsBothRunsOnAServer() = runTest {
        val first = run(RecordingStore(), 1..20)
        val second = run(RecordingStore(), 21..40)
        val oldFirst = server(first, second)
        val newFirst = server(second, first)
        assertAll(
            { assertEquals(bodies(1..40).sorted(), oldFirst) },
            { assertEquals(bodies(1..40).sorted(), newFirst) },
        )
    }

    @Test
    fun anIndexThatDoesNotDecodeKeepsBothRunsOnAServer() = runTest {
        val store = RecordingStore()
        val first = run(store, 1..20)
        store.putRaw(StoreKey("otel.logs.idx"), byteArrayOf(0x7F))
        val second = run(store, 21..40)
        assertEquals(bodies(1..40).sorted(), server(first, second))
    }

    /** The first run dropped its oldest records, so the server refuses every id up to the newest one dropped. */
    @Test
    fun whatTheFirstRunDroppedDoesNotDropTheSecondRun() = runTest {
        val first = run(RecordingStore(), 1..100, maxRecords = 10)
        val second = run(RecordingStore(), 101..110, maxRecords = 10)
        val shown = server(first, second)
        assertAll(
            { assertTrue(first.entries().map { it.first }.minOf { it.seq } > 10, "the rig: the first run dropped nothing") },
            { assertEquals(bodies(101..110), shown.filter { it in bodies(101..110) }) },
        )
    }
}
