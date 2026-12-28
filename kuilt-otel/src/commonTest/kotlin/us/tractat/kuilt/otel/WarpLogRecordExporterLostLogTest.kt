@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.otel

import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.cbor.Cbor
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

    private val indexKey = StoreKey("otel.logs.idx")

    private suspend fun indexIn(store: DurableStore): LogSegmentIndex =
        Cbor.decodeFromByteArray(LogSegmentIndex.serializer(), requireNotNull(store.read(indexKey)))

    private fun authorsOf(log: Rga<LogRecord>): Set<ReplicaId> = log.entries().map { it.first.replicaId }.toSet()

    /** Whether [log]'s 40 records have rising seqs. A restart may leave a gap, as it skips what was claimed ahead. */
    private fun countsOn(log: Rga<LogRecord>): Boolean =
        log.size == 40 && log.entries().map { it.first.seq }.zipWithNext().all { (a, b) -> a < b }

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
        store.putRaw(indexKey, byteArrayOf(0x7F))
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

    @Test
    fun aLogThatLoadsGoesOnUnderItsOwnId() = runTest {
        val store = RecordingStore()
        val before = run(store, 1..20)
        val stored = indexIn(store).author
        val after = run(store, 21..40)
        assertAll(
            { assertEquals(1, authorsOf(before).size, "the first run wrote under one id") },
            { assertEquals(authorsOf(before), authorsOf(after)) },
            { assertEquals(authorsOf(before).single(), stored, "the index names it") },
            { assertTrue(requireNotNull(stored).value.startsWith("device~"), "$stored does not name the device") },
            { assertTrue(countsOn(after), "the count started again") },
        )
    }

    @Test
    fun aLogClearedBeforeARestartGoesOnUnderItsOwnId() = runTest {
        val store = RecordingStore()
        val exporter = WarpLogRecordExporter(device, store)
        for (id in 1..20) assertEquals(ExportResult.Success, exporter.export(record(id)), "the rig: export $id")
        val before = exporter.snapshot()
        assertEquals(ExportResult.Success, exporter.clear(), "the rig: clear")
        val after = run(store, 21..40)
        assertAll(
            { assertEquals(authorsOf(before), authorsOf(after)) },
            { assertTrue(after.entries().all { it.first.seq > 20 }, "a cleared record's id was used again") },
        )
    }

    /** A build before #4768 wrote under the plain replica, and its index does not say so. */
    @Test
    fun aLogFromAnOlderBuildGoesOnUnderThePlainReplica() = runTest {
        val store = RecordingStore()
        val older = logExporterWritingAs(device, store, maxRecords = 100, segmentOps = 8)
        for (id in 1..20) assertEquals(ExportResult.Success, older.export(record(id)), "the rig: export $id")
        val stored = indexIn(store).author
        val after = run(store, 21..40)
        val storedAfter = indexIn(store).author
        assertAll(
            { assertEquals(null, stored, "the rig: an older index has no author") },
            { assertEquals(setOf(device), authorsOf(after)) },
            { assertTrue(countsOn(after), "the count started again") },
            { assertEquals(null, storedAfter, "an older build can still read the index") },
        )
    }

    /** The blob is all there is of its log, unless an index was there and did not decode: then newer segments are lost. */
    @Test
    fun aBlobKeepsItsAuthorOnlyWhenNoIndexWasLost() = runTest {
        val blob = logExporterWritingAs(device, RecordingStore()).let { older ->
            for (id in 1..20) assertEquals(ExportResult.Success, older.export(record(id)), "the rig: export $id")
            Cbor { alwaysUseByteString = true }.encodeToByteArray(Rga.wireSerializer(LogRecord.serializer()), older.snapshot())
        }
        val blobKey = StoreKey("otel.logs")
        val whole = run(RecordingStore().apply { putRaw(blobKey, blob) }, 21..40)
        val indexLost = run(
            RecordingStore().apply {
                putRaw(blobKey, blob)
                putRaw(indexKey, byteArrayOf(0x7F))
            },
            21..40,
        )
        assertAll(
            { assertEquals(bodies(1..40), whole.toList().map { it.body }) },
            { assertEquals(setOf(device), authorsOf(whole)) },
            { assertEquals(bodies(1..40), indexLost.toList().map { it.body }) },
            { assertEquals(setOf(device) + indexLost.entries().last().first.replicaId, authorsOf(indexLost)) },
            { assertEquals(2, authorsOf(indexLost).size, "the new records went under the blob's id") },
        )
    }

    @Test
    fun twoNewLogsOfOneDeviceHaveDifferentIds() = runTest {
        val authors = List(50) { authorsOf(run(RecordingStore(), 1..1)).single() }
        assertEquals(50, authors.toSet().size)
    }
}
