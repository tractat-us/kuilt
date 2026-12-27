package us.tractat.kuilt.otel

import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.ByteString
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.Rga
import us.tractat.kuilt.crdt.RgaId
import us.tractat.kuilt.crdt.RgaOp
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.store.StoreKey
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * An export goes after the last visible record. When that anchor later leaves the log with no
 * position kept, the exported record re-roots to the head of the list, where its higher lamport
 * sorts it ahead of older records, and DROP_OLDEST evicts it first (#3540).
 *
 * Three ways the anchor leaves: this replica's own window pass floors it,
 * its author's floor arrives by merge, or a third replica's `Compact` does.
 */
class WarpLogRecordExporterFlooredAnchorTest {

    private val local = ReplicaId("local")
    private val peer = ReplicaId("author")
    private val third = ReplicaId("third")

    private fun record(id: Int) = LogRecord(
        recordId = ByteString(ByteArray(8) { i -> (id.toLong() shr (8 * i)).toByte() }),
        body = "body-$id",
        observedEpochNanos = 1_700_000_000_000_000_000L,
    )

    private fun exporterFor(store: DurableStore, maxRecords: Int) = WarpLogRecordExporter(
        replica = local,
        store = store,
        maxRecords = maxRecords,
        bufferPolicy = BufferPolicy.DROP_OLDEST,
        segmentOps = 8,
    )

    private fun WarpLogRecordExporter.bodies() = snapshot().toList().map { it.body }

    /**
     * The #3447 shape: a sealed segment is refused at one start and read at the next, so its records
     * come back sorted after newer ones, and the last visible record is an old one of ours. Every
     * export after that anchors on it, until the window pass drops it as older than one it cuts.
     */
    @Test
    fun anOwnVisibleAnchorTheWindowPassFloorsKeepsTheNextExportsLast() = runTest {
        val backing = InMemoryDurableStore()
        val writer = exporterFor(backing, maxRecords = 10)
        repeat(16) { writer.export(record(it)) }
        val refusing = ReadRefusingStore(backing, StoreKey(segmentKeyForTest(1L)))
        val degraded = exporterFor(refusing, maxRecords = 10)
        degraded.recover()
        repeat(BETWEEN) { degraded.export(record(100 + it)) }

        val healed = exporterFor(backing, maxRecords = 10)
        healed.recover()
        val anchor = healed.snapshot().entries().last().first
        val loaded = healed.bodies()
        val newestOwn = healed.snapshot().sequence.maxOf { it.seq }

        // The first export after which the anchor is gone is the pass this test is about.
        var anchorGoneAt = -1
        val misplaced = mutableListOf<String>()
        val lostEarly = mutableListOf<String>()
        repeat(40) { i ->
            healed.export(record(1_000 + i))
            val log = healed.snapshot()
            if (anchorGoneAt < 0 && anchor !in log.sequence) anchorGoneAt = i
            val visible = healed.bodies()
            // From the pass on, seq order is arrival order and every record here is ours.
            val seqs = log.entries().map { (id, _) -> id.seq }
            if (anchorGoneAt >= 0 && seqs != seqs.sorted()) misplaced += "after export $i: $visible"
            // The record exported beside the pass is newer than every one the healed start loaded.
            val newest = record(1_000 + anchorGoneAt).body
            if (anchorGoneAt >= 0 && newest !in visible && visible.any { it in loaded }) lostEarly += "after export $i: $visible"
        }
        assertAll(
            { assertTrue(refusing.refusals >= 1, "the rig: segment 1 was never refused") },
            { assertEquals(local, anchor.replicaId, "the rig: the anchor must be our own") },
            { assertTrue(anchor.seq < newestOwn, "the rig: the anchor must be older than another own record") },
            { assertTrue(anchorGoneAt >= 0, "the rig: no pass ever took the anchor") },
            { assertEquals(emptyList(), misplaced, "an export left its place; the anchor went at export $anchorGoneAt") },
            { assertEquals(emptyList(), lostEarly, "DROP_OLDEST evicted a newer record ahead of an older one") },
        )
    }

    /** Our log holds 1 and 2, then the peer's visible 201 trails it; we export 3 after 201. */
    private suspend fun exportedAfterForeign(peerLog: (Rga<LogRecord>) -> Rga<LogRecord>): Pair<WarpLogRecordExporter, Rga<LogRecord>> {
        val exporter = exporterFor(InMemoryDurableStore(), maxRecords = 4)
        exporter.export(record(1))
        exporter.export(record(2))
        val fromPeer = peerLog(exporter.snapshot())
        exporter.merge(fromPeer)
        exporter.export(record(3))
        val log = exporter.snapshot()
        val anchor = log.entries().single { (_, r) -> r.body == "body-201" }.first
        val insert = log.operations().filterIsInstance<RgaOp.Insert<LogRecord>>().single { it.value.body == "body-3" }
        assertAll(
            { assertEquals(listOf("body-1", "body-2", "body-201", "body-3"), exporter.bodies(), "the rig: arrival order") },
            { assertEquals(peer, anchor.replicaId) },
            { assertEquals(anchor, insert.after, "the rig: our export must be anchored on the peer's record") },
        )
        return exporter to fromPeer
    }

    private fun appendedByPeer(ours: Rga<LogRecord>) = ours.insertAllAfter(peer, ours.sequence.last(), listOf(record(201))).first

    /** The peer never held our records: its log starts at the head, on an older clock. */
    private fun writtenApart() = Rga.empty<LogRecord>().insertAllAfter(peer, RgaId.HEAD, listOf(record(201))).first

    private fun Rga<LogRecord>.peerIds() = sequence.filter { it.replicaId == peer }.toSet()

    private suspend fun assertKeepsArrivalOrder(exporter: WarpLogRecordExporter, removal: Rga<LogRecord>) {
        assertEquals(ExportResult.Success, exporter.merge(removal))
        val merged = exporter.snapshot()
        val afterMerge = exporter.bodies()
        exporter.export(record(4))
        exporter.export(record(5))
        assertAll(
            { assertTrue(merged.peerIds().isEmpty(), "the rig: the merge must take the peer's record away") },
            { assertEquals(listOf("body-1", "body-2", "body-3"), afterMerge, "the merge moved our newest record") },
            { assertEquals(listOf("body-2", "body-3", "body-4", "body-5"), exporter.bodies(), "DROP_OLDEST must evict 1, the oldest") },
        )
    }

    @Test
    fun aForeignVisibleAnchorItsAuthorFloorsKeepsTheExportLast() = runTest {
        val (exporter, peerLog) = exportedAfterForeign(::appendedByPeer)
        assertKeepsArrivalOrder(exporter, assertNotNull(peerLog.dropWindow(peer, peerLog.peerIds())).first)
    }

    @Test
    fun aForeignVisibleAnchorWrittenApartThatItsAuthorFloorsKeepsTheExportLast() = runTest {
        val (exporter, peerLog) = exportedAfterForeign { writtenApart() }
        assertKeepsArrivalOrder(exporter, assertNotNull(peerLog.dropWindow(peer, peerLog.peerIds())).first)
    }

    @Test
    fun aForeignVisibleAnchorAThirdReplicaCompactsKeepsTheExportLast() = runTest {
        val (exporter, peerLog) = exportedAfterForeign { writtenApart() }
        assertKeepsArrivalOrder(exporter, assertNotNull(peerLog.dropWindow(third, peerLog.peerIds())).first)
    }

    private companion object {
        /** Exports between the refused start and the clean one: fewer than the window holds. */
        const val BETWEEN = 5
    }
}
