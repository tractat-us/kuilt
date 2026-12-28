package us.tractat.kuilt.otel

import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.ByteString
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.StoreKey
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pins the recovery that reads every segment and then cannot build its records (#2181). It keeps
 * the index's segment numbers and none of the records, so it knows nothing about what any of those
 * segments holds, and must neither write over one nor retire it.
 *
 * What the exporter knows about a segment is private, and each way of getting it wrong shows from
 * outside. A sealed number with **no** entry fails the next turn whose window pass moved something,
 * since retirement checks that the entries match the numbers. A number whose entry can be retired
 * loses its key in that same turn, because the floor has by then passed every id it holds. So the
 * second test runs the window over and asserts both that every export succeeded and that the
 * segments are still there.
 */
class WarpLogRecordExporterAdoptNumberingOnlyTest {

    private companion object {
        const val MAX_RECORDS = 20
        const val SEGMENT_OPS = 8
        const val MINT_LEASE_FOR_TEST = 64L

        /** Fills two segments and leaves two records in a third, the active one. */
        const val WRITTEN_BEFORE = 18
    }

    private val replica = ReplicaId("A")

    /** Segments 0 and 1 are sealed on disk; 2 is the one the first run was still writing. */
    private val segmentsBefore = listOf(0L, 1L, 2L)

    private fun record(id: Int) = LogRecord(
        recordId = ByteString(ByteArray(8) { i -> (id.toLong() shr (8 * i)).toByte() }),
        body = "body-$id",
        observedEpochNanos = 1_700_000_000_000_000_000L,
    )

    private fun bodies(ids: IntRange): List<String?> = ids.map { "body-$it" }

    private fun exporterFor(store: DurableStore, beforeMaterialise: () -> Unit = {}) = WarpLogRecordExporter(
        replica = replica,
        store = store,
        maxRecords = MAX_RECORDS,
        bufferPolicy = BufferPolicy.DROP_OLDEST,
        segmentOps = SEGMENT_OPS,
        appliedOps = AppliedOpSink.Discarding,
        mintLease = MINT_LEASE_FOR_TEST,
        beforeMaterialise = beforeMaterialise,
        newAuthor = { it },
    )

    private suspend fun indexOf(store: RecordingStore): LogSegmentIndex =
        decodeIndexForTest(requireNotNull(store.read(INDEX_KEY_FOR_TEST)) { "no index written" })

    private suspend fun segmentBytes(store: RecordingStore, number: Long): ByteArray? =
        store.read(StoreKey(segmentKeyForTest(number)))

    private fun deletedKeys(operations: List<StoreOperation>): List<String> =
        operations.filter { it.kind == StoreOpKind.DELETE }.map { it.key.name }

    /**
     * A store holding [WRITTEN_BEFORE] records, and an exporter over it whose recovery threw while
     * building them. [rig] is what both tests start from; without it either could pass having
     * reached nothing.
     */
    private class FailedBuild(
        val store: RecordingStore,
        val exporter: WarpLogRecordExporter,
        val before: Map<Long, ByteArray?>,
        val rig: Array<() -> Unit>,
    )

    private suspend fun recoverWithAFailedBuild(): FailedBuild {
        val store = RecordingStore()
        val writer = exporterFor(store)
        writer.recover()
        repeat(WRITTEN_BEFORE) { assertEquals(ExportResult.Success, writer.export(record(it)), "the rig: export $it") }
        val indexBefore = indexOf(store)
        val before = segmentsBefore.associateWith { segmentBytes(store, it) }

        var throws = 0
        val exporter = exporterFor(store) {
            throws++
            throw IllegalStateException("simulated failure while building the recovered records")
        }
        exporter.recover()
        val visible = exporter.snapshot().toList()
        val recoveryFailed = exporter.health.value.recoveryFailed
        val rig = arrayOf<() -> Unit>(
            { assertEquals(segmentsBefore, indexBefore.sealedSegments + indexBefore.active, "the rig: segments on disk") },
            { assertTrue(before.values.all { it != null }, "the rig: a segment has no key") },
            { assertEquals(1, throws, "the rig: the build step threw once") },
            { assertTrue(recoveryFailed, "the failed build is not reported") },
            { assertEquals(emptyList(), visible, "the rig: records were installed") },
        )
        return FailedBuild(store, exporter, before, rig)
    }

    @Test
    fun aHealthyRecoveryAfterAFailedBuildReadsEveryRecordAndDeletesNothing() = runTest {
        val failed = recoverWithAFailedBuild()
        val store = failed.store
        val start = store.operations().size
        val exported = failed.exporter.export(record(WRITTEN_BEFORE))

        val healthy = exporterFor(store)
        healthy.recover()
        val recovered = healthy.snapshot().toList().map { it.body }
        val exportedAfter = healthy.export(record(WRITTEN_BEFORE + 1))
        val deleted = deletedKeys(store.operations().drop(start)).filter { it.startsWith(SEGMENT_KEY_PREFIX_FOR_TEST) }
        val sealed = indexOf(store).sealedSegments

        assertAll(
            *failed.rig,
            { assertEquals(ExportResult.Success, exported, "the export after the failed build") },
            // Compared without order: the returned records are older siblings of the one minted since.
            { assertEquals(bodies(0..WRITTEN_BEFORE).toSet(), recovered.toSet(), "records read back") },
            { assertEquals(WRITTEN_BEFORE + 1, recovered.size, "how many records were read back") },
            { assertEquals(ExportResult.Success, exportedAfter, "the export after the healthy recovery") },
            { assertTrue(sealed.containsAll(segmentsBefore), "the index names $sealed") },
            { assertEquals(emptyList(), deleted, "segment keys deleted") },
        )
    }

    @Test
    fun noSegmentKeptByNumberAloneIsRetiredWhenTheFloorPassesIt() = runTest {
        val failed = recoverWithAFailedBuild()
        val store = failed.store
        val start = store.operations().size
        val exports = List(5 * MAX_RECORDS) { failed.exporter.export(record(100 + it)) }
        val live = failed.exporter.snapshot()
        val index = indexOf(store)
        val deletedInRun = deletedKeys(store.operations().drop(start))
        val after = segmentsBefore.associateWith { segmentBytes(store, it) }

        val keysBeforeRecovery = store.keys()
        val recoveryStart = store.operations().size
        val healthy = exporterFor(store)
        healthy.recover()
        val recoveryOperations = store.operations().drop(recoveryStart)
        val readBack = recoveryOperations.filter { it.kind == StoreOpKind.READ }.map { it.key.name }
        // Only keys that were still there: recovery finishes the ledger by deleting its keys again.
        val deletedInRecovery = deletedKeys(recoveryOperations).filter { it in keysBeforeRecovery }
        val recovered = healthy.snapshot().toList()

        assertAll(
            *failed.rig,
            // The rig: retirement ran in this run, and the floor passed every id the kept
            // segments hold, so only not knowing their content keeps them.
            { assertTrue(deletedInRun.any { it.startsWith(SEGMENT_KEY_PREFIX_FOR_TEST) }, "nothing was retired") },
            { assertTrue(live.compactedBelow[replica] >= WRITTEN_BEFORE, "the floor is ${live.compactedBelow[replica]}") },
            // Every number has an entry: a missing one fails the turn that looks for it.
            { assertEquals(0, exports.count { it != ExportResult.Success }, "exports failed") },
            // No entry can be retired.
            { assertTrue(index.sealedSegments.containsAll(segmentsBefore), "the index names ${index.sealedSegments}") },
            { assertEquals(emptyList(), index.retired.filter { it in segmentsBefore }, "segments on the ledger") },
            *segmentsBefore.map { number ->
                { assertContentEquals(failed.before[number], after[number], "segment $number") }
            }.toTypedArray(),
            // The healthy recovery reads them and deletes nothing.
            { assertTrue(readBack.containsAll(segmentsBefore.map { segmentKeyForTest(it) }), "keys read: $readBack") },
            { assertEquals(emptyList(), deletedInRecovery, "keys the recovery deleted") },
            { assertEquals(live.toList(), recovered, "the recovery reads back other records") },
        )
    }
}
