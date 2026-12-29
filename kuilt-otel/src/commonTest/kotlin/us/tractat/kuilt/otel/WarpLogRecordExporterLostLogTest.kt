@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class, kotlin.uuid.ExperimentalUuidApi::class)

package us.tractat.kuilt.otel

import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.Rga
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.StoreKey
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * A device that starts without its earlier log must not give its records the ids that log used (#4768).
 *
 * Its counters start from zero again. A server that merged the earlier records then holds two
 * records of one id, and shows one of them or neither.
 */
class WarpLogRecordExporterLostLogTest {

    private val device = ReplicaId("device")
    private val indexKey = StoreKey("otel.logs.idx")
    private val authorKey = StoreKey("otel.logs.author")
    private val cbor = Cbor { alwaysUseByteString = true }

    private fun record(id: Int) = LogRecord(
        recordId = ByteString(ByteArray(8) { i -> (id.toLong() shr (8 * i)).toByte() }),
        body = "body-$id",
        observedEpochNanos = 1_700_000_000_000_000_000L,
    )

    private fun bodies(ids: Iterable<Int>): List<String> = ids.map { "body-$it" }

    /** The id a log of [replica]'s gets that begins [minute] minutes into the test, with [random] for its random part. */
    private fun author(replica: ReplicaId, minute: Int, random: Uuid = uuid(minute)): ReplicaId =
        freshAuthor(replica, Instant.parse("2027-01-01T00:00:00Z") + minute.minutes, random)

    private fun uuid(seed: Int): Uuid = Random(seed).let { Uuid.fromLongs(it.nextLong(), it.nextLong()) }

    private fun exporter(
        store: DurableStore,
        minute: Int,
        replica: ReplicaId = device,
        maxRecords: Int = 100,
        newAuthor: (ReplicaId) -> ReplicaId = { author(it, minute) },
    ) = WarpLogRecordExporter(
        replica,
        store,
        maxRecords,
        BufferPolicy.DROP_OLDEST,
        segmentOps = 8,
        appliedOps = AppliedOpSink.Discarding,
        mintLease = MINT_LEASE,
        beforeMaterialise = {},
        newAuthor = newAuthor,
    )

    private suspend fun WarpLogRecordExporter.write(ids: IntRange): Rga<LogRecord> {
        recover()
        return writeOn(ids)
    }

    /** As [write], in a run that goes on: a second [WarpLogRecordExporter.recover] would skip lamports. */
    private suspend fun WarpLogRecordExporter.writeOn(ids: IntRange): Rga<LogRecord> {
        for (id in ids) assertEquals(ExportResult.Success, export(record(id)), "the rig: export $id")
        return snapshot()
    }

    /** What a server shows that merges [logs] in turn, each with an id of its own to hold [maxRecords]. */
    private suspend fun server(vararg logs: Rga<LogRecord>, maxRecords: Int = 1_000): List<String> {
        val server = logExporterWritingAs(ReplicaId("server"), RecordingStore(), maxRecords = maxRecords)
        for (log in logs) assertEquals(ExportResult.Success, server.merge(log), "the rig: merge")
        return server.snapshot().toList().map { requireNotNull(it.body) }
    }

    private fun authorsOf(log: Rga<LogRecord>): Set<ReplicaId> = log.entries().map { it.first.replicaId }.toSet()

    /** Whether [log]'s 40 records have rising seqs. A restart may leave a gap, as it skips what was claimed ahead. */
    private fun countsOn(log: Rga<LogRecord>): Boolean =
        log.size == 40 && log.entries().map { it.first.seq }.zipWithNext().all { (a, b) -> a < b }

    // ── A log that is lost ───────────────────────────────────────────────────

    @Test
    fun aRestartWithAnEmptyStoreKeepsBothRunsOnAServer() = runTest {
        val first = exporter(RecordingStore(), minute = 1).write(1..20)
        val second = exporter(RecordingStore(), minute = 2).write(21..40)
        val oldFirst = server(first, second)
        val newFirst = server(second, first)
        assertAll(
            { assertEquals(bodies(1..40), oldFirst) },
            { assertEquals(bodies(1..40), newFirst) },
        )
    }

    @Test
    fun anIndexThatDoesNotDecodeKeepsBothRunsOnAServer() = runTest {
        val store = RecordingStore()
        val first = exporter(store, minute = 1).write(1..20)
        store.putRaw(indexKey, byteArrayOf(0x7F))
        val second = exporter(store, minute = 2).write(21..40)
        assertEquals(bodies(1..40), server(first, second))
    }

    /** The first run dropped its oldest records, so the server refuses every id up to the newest one dropped. */
    @Test
    fun whatTheFirstRunDroppedDoesNotDropTheSecondRun() = runTest {
        val first = exporter(RecordingStore(), minute = 1, maxRecords = 10).write(1..100)
        val second = exporter(RecordingStore(), minute = 2, maxRecords = 10).write(101..110)
        val shown = server(first, second)
        assertAll(
            { assertTrue(first.entries().minOf { it.first.seq } > 10, "the rig: the first run dropped nothing") },
            { assertEquals(bodies(91..110), shown) },
        )
    }

    /** A clock that was reset costs the order of the two runs, and no record. */
    @Test
    fun aClockThatWentBackKeepsBothRunsOnAServer() = runTest {
        val first = exporter(RecordingStore(), minute = 2).write(1..20)
        val second = exporter(RecordingStore(), minute = 1).write(21..40)
        val sameInstant = exporter(RecordingStore(), minute = 1, newAuthor = { author(it, minute = 1, random = uuid(9)) }).write(41..60)
        assertEquals(bodies(1..60).toSet(), server(first, second, sameInstant).toSet())
    }

    // ── A server that is full ────────────────────────────────────────────────

    /** Both runs start at the front of the list, so what follows the `~` decides which is read first. */
    @Test
    fun aFullServerKeepsTheNewestRunWhateverTheRandomDigits() = runTest {
        val low = Uuid.fromLongs(0L, 0L)
        val high = Uuid.fromLongs(78_364_164_095L, 0L)
        val shown = listOf(low to high, high to low).map { (firstDigits, secondDigits) ->
            val first = exporter(RecordingStore(), minute = 1, newAuthor = { author(it, 1, firstDigits) }).write(1..20)
            val second = exporter(RecordingStore(), minute = 2, newAuthor = { author(it, 2, secondDigits) }).write(21..120)
            server(first, second, maxRecords = 20)
        }
        assertEquals(List(2) { bodies(101..120) }, shown)
    }

    /**
     * The second run dropped its oldest records, so the rest stand at the front of the list, ahead of the first run.
     * List order alone would keep the first run for good. The first may come from a build that wrote under the plain id.
     */
    @Test
    fun aFullServerKeepsTheNewestRunWhenThatRunDroppedRecords() = runTest {
        val second = exporter(RecordingStore(), minute = 2, maxRecords = 50).write(21..220)
        val shown = listOf<(ReplicaId) -> ReplicaId>({ author(it, 1) }, { it }).map { firstAuthor ->
            val first = exporter(RecordingStore(), minute = 1, newAuthor = firstAuthor).write(1..20)
            server(first, second, maxRecords = 20)
        }
        assertEquals(List(2) { bodies(201..220) }, shown)
    }

    /** As a tap does it: the server merges every few records, while the device goes on dropping its oldest. */
    @Test
    fun aFullServerFollowsTheNewestRunAsItGrows() = runTest {
        val first = exporter(RecordingStore(), minute = 1).write(1..20)
        val device = exporter(RecordingStore(), minute = 2, maxRecords = 50)
        val server = logExporterWritingAs(ReplicaId("server"), RecordingStore(), maxRecords = 20)
        server.merge(first)
        val shown = (21..220 step 10).map { from ->
            server.merge(device.write(from..from + 9))
            from to server.snapshot().toList().map { it.body }
        }
        val newest = (21..220 step 10).map { it to bodies(it - 10..it + 9) }
        assertEquals(newest, shown)
    }

    /**
     * The server's own lines hang on lines of the device's first run. The merge of the second run cuts that first run
     * from the middle of the list. What it cuts keeps its place (#4750), so the server's lines stay where they are.
     */
    @Test
    fun aServersOwnLinesStayInOrderWhenAnOlderRunIsCut() = runTest {
        val server = logExporterWritingAs(ReplicaId("server"), RecordingStore(), maxRecords = 30)
        val first = exporter(RecordingStore(), minute = 1)
        server.merge(first.writeOn(1..5))
        server.writeOn(1001..1005)
        server.merge(first.writeOn(6..10))
        server.writeOn(1006..1010)
        val before = server.snapshot().toList().map { it.body }.filter { it in bodies(1001..1010) }
        server.merge(exporter(RecordingStore(), minute = 2, maxRecords = 20).write(101..150))
        val shown = server.snapshot().toList().map { it.body }
        assertAll(
            { assertEquals(bodies(1001..1010), before, "the rig: the server's lines began out of order") },
            { assertEquals((bodies(1001..1010) + bodies(131..150)).toSet(), shown.toSet()) },
            { assertEquals(bodies(1001..1010), shown.filter { it in bodies(1001..1010) }) },
        )
    }

    // ── A log that loads ─────────────────────────────────────────────────────

    @Test
    fun aLogThatLoadsGoesOnUnderItsOwnId() = runTest {
        val store = RecordingStore()
        val before = exporter(store, minute = 1).write(1..20)
        val after = exporter(store, minute = 2).write(21..40)
        assertAll(
            { assertEquals(setOf(author(device, 1)), authorsOf(before)) },
            { assertEquals(setOf(author(device, 1)), authorsOf(after)) },
            { assertTrue(countsOn(after), "the count started again") },
        )
    }

    @Test
    fun aLogClearedBeforeARestartGoesOnUnderItsOwnId() = runTest {
        val store = RecordingStore()
        val first = exporter(store, minute = 1)
        first.write(1..20)
        assertEquals(ExportResult.Success, first.clear(), "the rig: clear")
        val after = exporter(store, minute = 2).write(21..40)
        assertAll(
            { assertEquals(setOf(author(device, 1)), authorsOf(after)) },
            { assertTrue(after.entries().all { it.first.seq > 20 }, "a cleared record's id was used again") },
        )
    }

    /** The store of one device is copied to another, and both go on. The plain id of the second may hold a `~` itself. */
    @Test
    fun aCopiedStoreGoesOnUnderTheIdOfTheDeviceItIsOn() = runTest {
        for (other in listOf(ReplicaId("phoneB"), ReplicaId(author(device, 1).value.dropLast(1) + "~"), author(device, 1))) {
            val store = RecordingStore()
            exporter(store, minute = 1).write(1..20)
            val copy = RecordingStore()
            for (key in store.keys().map(::StoreKey)) copy.putRaw(key, requireNotNull(store.read(key)))

            val first = exporter(store, minute = 2).write(21..40)
            val second = exporter(copy, minute = 3, replica = other).write(41..60)
            val again = exporter(copy, minute = 4, replica = other).write(61..80)
            val shown = server(first, second, again)
            assertAll(
                { assertEquals(bodies(1..80).toSet(), shown.toSet(), "a store copied to $other") },
                { assertEquals(setOf(author(device, 1), author(other, 3)), authorsOf(again)) },
            )
        }
    }

    // ── Builds before #4768 ──────────────────────────────────────────────────

    /** Such a build wrote under the plain replica, and left no author in the store. */
    @Test
    fun aLogFromAnOlderBuildGoesOnUnderThePlainReplica() = runTest {
        val store = RecordingStore()
        exporter(store, minute = 1, newAuthor = { it }).write(1..20)
        val stored = store.read(authorKey)
        val after = exporter(store, minute = 2).write(21..40)
        assertAll(
            { assertEquals(null, stored, "the rig: an older build stores no author") },
            { assertEquals(setOf(device), authorsOf(after)) },
            { assertTrue(countsOn(after), "the count started again") },
        )
    }

    /** An older build knows nothing of the author's key. It reads the rest, and writes under the plain replica. */
    @Test
    fun goingBackToAnOlderBuildAndForwardAgainKeepsEveryRecord() = runTest {
        val store = RecordingStore()
        val first = exporter(store, minute = 1).write(1..20)
        val key = requireNotNull(store.read(authorKey))
        store.delete(authorKey)
        val older = exporter(store, minute = 2, newAuthor = { it }).write(21..40)
        store.putRaw(authorKey, key)
        val newer = exporter(store, minute = 3).write(41..60)
        val shown = server(first, older, newer)
        assertAll(
            { assertEquals(bodies(1..40), older.toList().map { it.body }, "the older build lost stored records") },
            { assertEquals(bodies(1..60), newer.toList().map { it.body }) },
            { assertEquals(bodies(1..60), shown) },
        )
    }

    /** The older build lost the index and began a log of its own. The key it left behind is not that log's. */
    @Test
    fun anAuthorWhoseLogAnOlderBuildLostIsNotUsedAgain() = runTest {
        val store = RecordingStore()
        val first = exporter(store, minute = 1).write(1..20)
        val key = requireNotNull(store.read(authorKey))
        store.delete(authorKey)
        store.putRaw(indexKey, byteArrayOf(0x7F))
        val older = exporter(store, minute = 2, newAuthor = { it }).write(21..40)
        store.putRaw(authorKey, key)
        val newer = exporter(store, minute = 3).write(41..60)
        assertAll(
            { assertEquals(setOf(device, author(device, 3)), authorsOf(newer)) },
            { assertEquals(setOf(device), authorsOf(older), "the rig") },
        )
        assertEquals(bodies(1..60).toSet(), server(first, older, newer).toSet())
    }

    /** The blob is all there is of its log, unless an index was there and did not decode: then newer segments are lost. */
    @Test
    fun aBlobKeepsItsAuthorOnlyWhenNoIndexWasLost() = runTest {
        val written = exporter(RecordingStore(), minute = 1, newAuthor = { it }).write(1..20)
        val blob = cbor.encodeToByteArray(Rga.wireSerializer(LogRecord.serializer()), written)
        val blobKey = StoreKey("otel.logs")
        val whole = exporter(RecordingStore().apply { putRaw(blobKey, blob) }, minute = 2).write(21..40)
        val store = RecordingStore().apply {
            putRaw(blobKey, blob)
            putRaw(indexKey, byteArrayOf(0x7F))
        }
        // Migrated and not written to yet, so the next start has only the store to go by.
        exporter(store, minute = 2).recover()
        val indexLost = exporter(store, minute = 3).write(21..40)
        assertAll(
            { assertEquals(bodies(1..40), whole.toList().map { it.body }) },
            { assertEquals(setOf(device), authorsOf(whole)) },
            { assertEquals(bodies(1..40), indexLost.toList().map { it.body }) },
            { assertEquals(setOf(device, author(device, 3)), authorsOf(indexLost)) },
        )
    }

    // ── The author's own key ─────────────────────────────────────────────────

    @Test
    fun aRefusedAuthorWriteLeavesNoIndexBehind() = runTest {
        val store = RecordingStore()
        val refusing = object : DurableStore by store {
            override suspend fun write(key: StoreKey, bytes: ByteArray) {
                if (key == authorKey) error("disk full")
                store.write(key, bytes)
            }
        }
        val first = exporter(refusing, minute = 1)
        first.recover()
        val result = first.export(record(1))
        val second = exporter(store, minute = 2).write(2..20)
        assertAll(
            { assertTrue(result is ExportResult.Failure, "the export was reported written") },
            { assertEquals(setOf(author(device, 2)), authorsOf(second)) },
        )
    }

    /** What the key names is unknown for now, so nothing may be written, as with a refused index. */
    @Test
    fun aRefusedAuthorReadFailsTheTurnUntilItLands() = runTest {
        val store = RecordingStore()
        exporter(store, minute = 1).write(1..20)
        var refuse = true
        val flaky = object : DurableStore by store {
            override suspend fun read(key: StoreKey): ByteArray? {
                if (refuse && key == authorKey) error("locked")
                return store.read(key)
            }
        }
        val restarted = exporter(flaky, minute = 2)
        restarted.recover()
        // The refusal opens a window of one turn, and the second turn reads again.
        val refused = List(2) { restarted.export(record(21)) }
        refuse = false
        while (restarted.export(record(21)) !is ExportResult.Success) Unit
        assertAll(
            { assertTrue(refused.all { it is ExportResult.Failure }, "a turn wrote without knowing the author") },
            { assertEquals(setOf(author(device, 1)), authorsOf(restarted.snapshot())) },
            { assertEquals(bodies(1..21), restarted.snapshot().toList().map { it.body }) },
        )
    }

    @Test
    fun anAuthorThatDoesNotDecodeIsReplaced() = runTest {
        val store = RecordingStore()
        exporter(store, minute = 1).write(1..20)
        store.putRaw(authorKey, byteArrayOf(0x7F))
        val second = exporter(store, minute = 2).write(21..40)
        val third = exporter(store, minute = 3).write(41..60)
        assertAll(
            { assertEquals(setOf(author(device, 1), author(device, 2)), authorsOf(second)) },
            { assertEquals(authorsOf(second), authorsOf(third)) },
            { assertEquals(bodies(1..60), third.toList().map { it.body }) },
        )
    }

    /** The bytes are fixed: a server compares the ids of old logs with new ones. */
    @Test
    fun anIdHasSixteenDigitsAndALaterOneIsLower() {
        val at = Instant.parse("2027-01-01T00:00:00Z")
        val none = Uuid.fromLongs(0L, 0L)
        val ids = listOf(at, at + 1.minutes, Instant.DISTANT_FUTURE).map { freshAuthor(device, it, none) }
        assertAll(
            { assertEquals(GOLDEN, ids.first().value) },
            { assertTrue(ids.all { it.value.length == "device~".length + 16 }, "$ids") },
            { assertEquals(ids.sortedDescending(), ids) },
            { assertNotEquals(ids.first(), freshAuthor(device, at, uuid(1))) },
            { assertEquals("device~zzzzzzzzz0000000", freshAuthor(device, Instant.DISTANT_PAST, none).value) },
        )
    }

    /** The first half of a UUID holds four fixed bits, and two of them would fix these bits of the seven digits. */
    @Test
    fun noBitOfTheRandomDigitsIsFixed() {
        val at = Instant.parse("2027-01-01T00:00:00Z")
        val random = Random(1)
        val drawn = List(1_000) { freshAuthor(device, at, Uuid.fromByteArray(random.nextBytes(16)).asVersion4()) }
        val digits = drawn.map { it.value.takeLast(7).toLong(36) }
        assertEquals(setOf(0L, 1L, 2L, 3L), digits.map { (it shr 12) and 3L }.toSet())
    }

    /** The fixed bits that [Uuid.random] sets, on seeded ones. */
    private fun Uuid.asVersion4(): Uuid = toLongs { high, low ->
        Uuid.fromLongs((high and 0xF000L.inv()) or 0x4000L, (low and Long.MAX_VALUE) or Long.MIN_VALUE)
    }

    private companion object {
        const val GOLDEN = "device~zd1nrsanz0000000"
    }
}
