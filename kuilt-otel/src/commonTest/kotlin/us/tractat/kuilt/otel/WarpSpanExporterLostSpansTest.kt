@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class, kotlin.uuid.ExperimentalUuidApi::class)

package us.tractat.kuilt.otel

import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.crdt.ORSet
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.StoreKey
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * A device that starts without its earlier spans must not give its spans the dots those had (#4769).
 *
 * Both its counters start from zero again: the one the set mints from, and the causal clock's. A server that
 * merged the earlier spans has seen the first kind and drops both runs. Of the second kind it holds two spans on
 * one dot, and a causal link to that dot names the wrong one.
 */
class WarpSpanExporterLostSpansTest {

    private val device = ReplicaId("device")
    private val spansKey = StoreKey("otel.spans")
    private val clockKey = StoreKey("otel.causal.clock")
    private val authorKey = StoreKey("otel.spans.author")
    private val cbor = Cbor { alwaysUseByteString = true }

    private fun span(id: Int) = SpanRecord(
        traceId = ByteString(ByteArray(16) { 1 }),
        spanId = ByteString(ByteArray(8) { i -> (id.toLong() shr (8 * i)).toByte() }),
        parentSpanId = null,
        name = "span-$id",
        kind = SpanKind.INTERNAL,
        startEpochNanos = 1_000L + id,
        endEpochNanos = 2_000L + id,
    )

    private fun names(ids: Iterable<Int>): Set<String> = ids.map { "span-$it" }.toSet()

    private fun namesIn(set: ORSet<SpanRecord>): Set<String> = set.elements.map { it.name }.toSet()

    private fun freshAt(minute: Int, seed: Int): (ReplicaId) -> ReplicaId = {
        val random = Random(seed)
        freshAuthor(it, Instant.parse("2027-01-01T00:00:00Z") + minute.minutes, Uuid.fromLongs(random.nextLong(), random.nextLong()))
    }

    /** The id that spans are added under in a store of [replica]'s that begins [minute] minutes into the test. */
    private fun author(replica: ReplicaId, minute: Int): ReplicaId = freshAt(minute, seed = minute)(replica)

    /** The id of the clock that begins with it. */
    private fun clockAuthor(replica: ReplicaId, minute: Int): ReplicaId = freshAt(minute, seed = -minute)(replica)

    private suspend fun exporter(store: DurableStore, minute: Int, replica: ReplicaId = device): WarpSpanExporter {
        val clock = WarpCausalClock(replica) { clockAuthor(it, minute) }
        clock.recover(store)
        return unread(store, minute, replica, clock).also { it.recover() }
    }

    /** As [exporter], for a process that called no `recover()`. */
    private fun unread(
        store: DurableStore,
        minute: Int,
        replica: ReplicaId = device,
        clock: WarpCausalClock = WarpCausalClock(replica) { clockAuthor(it, minute) },
    ) = WarpSpanExporter(replica, store, DEFAULT_MAX_SPANS, BufferPolicy.DROP_OLDEST, clock) { author(it, minute) }

    /** What a build before #4769 did: it counted under the plain replica, and knew nothing of [authorKey]. */
    private suspend fun olderBuild(store: RecordingStore, ids: IntRange): ORSet<SpanRecord> {
        val key = store.read(authorKey)
        store.delete(authorKey)
        val exporter = SpansWritingAs(device, store).also { it.recover() }.spans.write(ids)
        if (key != null) store.putRaw(authorKey, key)
        return exporter
    }

    private suspend fun WarpSpanExporter.write(ids: IntRange): ORSet<SpanRecord> {
        for (id in ids) assertEquals(ExportResult.Success, export(span(id)), "the rig: export $id")
        return snapshot()
    }

    private suspend fun run(store: DurableStore, ids: IntRange, minute: Int, replica: ReplicaId = device): ORSet<SpanRecord> =
        exporter(store, minute, replica).write(ids)

    private suspend fun authorIn(store: DurableStore): ReplicaId =
        cbor.decodeFromByteArray(StoredAuthor.serializer(), requireNotNull(store.read(authorKey)) { "no author stored" }).author

    /** Whether [author] added to [set]: its next add there is then not its first. The set shows no ids itself. */
    private fun hasAddOf(author: ReplicaId, set: ORSet<SpanRecord>): Boolean =
        set.add(author, span(-1)).delta != ORSet.empty<SpanRecord>().add(author, span(-1)).delta

    /** Who stamped the spans [ids] of [set]. */
    private fun stampedBy(set: ORSet<SpanRecord>, ids: IntRange): Set<ReplicaId?> =
        set.elements.filter { it.name in names(ids) }.map { it.causalStamp?.dot?.replica }.toSet()

    /** What a server holds that merges [sets] in turn. */
    private suspend fun server(vararg sets: ORSet<SpanRecord>): ORSet<SpanRecord> {
        val server = WarpSpanExporter(ReplicaId("server"), RecordingStore())
        for (set in sets) assertEquals(ExportResult.Success, server.merge(set), "the rig: merge")
        return server.snapshot()
    }

    /** The clock's dots that more than one span of [sets] carries. */
    private fun repeatedStamps(vararg sets: ORSet<SpanRecord>): Set<Dot> = sets.flatMap { it.elements }.toSet()
        .mapNotNull { it.causalStamp?.dot }.groupingBy { it }.eachCount().filterValues { it > 1 }.keys

    @Test
    fun aRestartWithAnEmptyStoreKeepsBothRunsOnAServer() = runTest {
        val first = run(RecordingStore(), 1..20, minute = 1)
        val second = run(RecordingStore(), 21..40, minute = 2)
        val oldFirst = server(first, second)
        val newFirst = server(second, first)
        assertAll(
            { assertEquals(names(1..40), namesIn(oldFirst)) },
            { assertEquals(names(1..40), namesIn(newFirst)) },
            { assertEquals(emptySet(), repeatedStamps(first, second)) },
        )
    }

    @Test
    fun entriesThatDoNotDecodeKeepBothRunsOnAServer() = runTest {
        val store = RecordingStore()
        val first = run(store, 1..20, minute = 1)
        store.putRaw(spansKey, byteArrayOf(0x7F))
        store.putRaw(clockKey, byteArrayOf(0x7F))
        val second = run(store, 21..40, minute = 2)
        val shown = namesIn(server(first, second))
        assertAll(
            { assertEquals(names(1..40), shown) },
            { assertEquals(emptySet(), repeatedStamps(first, second)) },
        )
    }

    /** The clock's entry survives and the spans do not, so only the set's dots can repeat. */
    @Test
    fun lostSpansBesideAClockThatLoadsKeepBothRunsOnAServer() = runTest {
        val store = RecordingStore()
        val first = run(store, 1..20, minute = 1)
        store.putRaw(spansKey, byteArrayOf(0x7F))
        val second = run(store, 21..40, minute = 2)
        val shown = namesIn(server(first, second))
        assertAll(
            { assertEquals(names(1..40), shown) },
            { assertEquals(emptySet(), repeatedStamps(first, second)) },
        )
    }

    /** The spans survive and the clock's entry does not. */
    @Test
    fun aLostClockBesideSpansThatLoadStampsUnderANewId() = runTest {
        val store = RecordingStore()
        val first = run(store, 1..20, minute = 1)
        store.putRaw(clockKey, byteArrayOf(0x7F))
        val second = run(store, 21..40, minute = 2)
        assertAll(
            { assertEquals(names(1..40), namesIn(second)) },
            { assertEquals(setOf<ReplicaId?>(clockAuthor(device, 1)), stampedBy(second, 1..20)) },
            { assertEquals(setOf<ReplicaId?>(clockAuthor(device, 2)), stampedBy(second, 21..40)) },
            { assertEquals(emptySet(), repeatedStamps(first, second)) },
        )
    }

    @Test
    fun spansThatLoadGoOnUnderTheirOwnIds() = runTest {
        val store = RecordingStore()
        val first = run(store, 1..20, minute = 1)
        val second = run(store, 21..40, minute = 2)
        val stored = authorIn(store)
        val shown = namesIn(server(first, second))
        assertAll(
            { assertEquals(author(device, 1), stored) },
            { assertTrue(hasAddOf(author(device, 1), second), "the rig: no add of the first run was found") },
            { assertFalse(hasAddOf(author(device, 2), second), "the second run added under an id that is not stored") },
            { assertEquals(setOf<ReplicaId?>(clockAuthor(device, 1)), stampedBy(second, 1..40)) },
            { assertEquals(names(1..40), shown) },
            { assertEquals(emptySet(), repeatedStamps(second)) },
        )
    }

    @Test
    fun spansClearedBeforeARestartGoOnUnderTheirOwnIds() = runTest {
        val store = RecordingStore()
        val first = exporter(store, minute = 1)
        val before = first.write(1..20)
        assertEquals(ExportResult.Success, first.clear(), "the rig: clear")
        val second = run(store, 21..40, minute = 2)
        val stored = authorIn(store)
        val shown = namesIn(server(before, second))
        assertAll(
            { assertEquals(author(device, 1), stored) },
            // The clear reaches the server, and the spans written since are not taken for the cleared ones.
            { assertEquals(names(21..40), shown) },
            { assertEquals(emptySet(), repeatedStamps(before, second)) },
        )
    }

    @Test
    fun aCopiedStoreGoesOnUnderIdsOfTheDeviceItIsOn() = runTest {
        val phoneB = ReplicaId("phoneB")
        val store = RecordingStore()
        run(store, 1..20, minute = 1)
        val copy = RecordingStore()
        for (key in store.keys().map(::StoreKey)) copy.putRaw(key, requireNotNull(store.read(key)))

        val first = run(store, 21..40, minute = 2)
        val second = run(copy, 41..60, minute = 3, replica = phoneB)
        val again = run(copy, 61..80, minute = 4, replica = phoneB)
        val stored = authorIn(copy)
        val shown = namesIn(server(first, second, again))
        assertAll(
            { assertEquals(names(1..80), shown) },
            { assertEquals(author(phoneB, 3), stored) },
            { assertEquals(setOf<ReplicaId?>(clockAuthor(phoneB, 3)), stampedBy(again, 41..80)) },
            { assertEquals(emptySet(), repeatedStamps(first, second, again)) },
        )
    }

    /** A store of [replica]'s put back from a backup after 20 spans, and what a peer holds: those, and 20 more. */
    private suspend fun backupBehindAPeer(replica: ReplicaId): Pair<RecordingStore, ORSet<SpanRecord>> {
        val store = RecordingStore()
        run(store, 1..20, minute = 1, replica)
        val backup = RecordingStore()
        for (key in store.keys().map(::StoreKey)) backup.putRaw(key, requireNotNull(store.read(key)))
        return backup to server(run(store, 21..40, minute = 2, replica))
    }

    /** That [restored], once it merged [held], stamped the spans 41..60 on dots of its own clock that nothing else is on. */
    private suspend fun assertCountsAbove(held: ORSet<SpanRecord>, restored: WarpSpanExporter, replica: ReplicaId) {
        val after = restored.write(41..60)
        val shown = namesIn(server(held, after))
        assertAll(
            { assertTrue(shown.containsAll(names(1..60)), "$replica: a span was lost: $shown") },
            { assertEquals(setOf<ReplicaId?>(clockAuthor(replica, 1)), stampedBy(after, 41..60), "$replica") },
            { assertEquals(emptySet(), repeatedStamps(held, after), "$replica") },
        )
    }

    /** One plain name, and one that has a `~` and could be read as an id of the first. */
    private val replicaNames = listOf(device, ReplicaId("device~2"), ReplicaId("device~0123456789abcdef"))

    @Test
    fun aNameWithATildeIsNotTakenForAnIdOfTheShorterName() {
        for (replica in replicaNames) {
            val own = listOf(replica, author(replica, 1))
            val counted = (replicaNames + replicaNames.map { author(it, 1) }).filter { mayCountFor(it, replica) }
            // The one name that has the form of an id is counted for the shorter name too, and only leaves a gap.
            val lookalike = replicaNames.last().takeIf { replica == device }
            assertEquals((own + listOfNotNull(lookalike)).toSet(), counted.toSet(), "ids counted for $replica")
        }
    }

    /** Both entries load and are behind what a peer holds. The merge that hands the spans back raises the clock. */
    @Test
    fun aStorePutBackFromABackupCountsAboveWhatAPeerHandsBack() = runTest {
        for (replica in replicaNames) {
            val (backup, held) = backupBehindAPeer(replica)
            val restored = exporter(backup, minute = 3, replica)
            assertEquals(ExportResult.Success, restored.merge(held), "the rig: merge")
            assertCountsAbove(held, restored, replica)
        }
    }

    /** The same, when the merge comes before the clock's entry could be read, so before its id is known. */
    @Test
    fun aMergeWhileTheClocksReadIsRefusedStillRaisesIt() = runTest {
        for (replica in replicaNames) {
            val (backup, held) = backupBehindAPeer(replica)
            val store = ReadRefusingStore(backup, clockKey)
            val restored = exporter(store, minute = 3, replica)
            assertEquals(1, store.refusals, "the rig: the clock's read was not refused")
            assertEquals(ExportResult.Success, restored.merge(held), "the rig: merge")
            store.heal()
            restored.skipClockWindow(1, span(99))
            assertCountsAbove(held, restored, replica)
        }
    }

    /** The same, in a process that never called `recover()`: the first export reads the clock, after the merge. */
    @Test
    fun aMergeBeforeAnyRecoveryStillRaisesTheClock() = runTest {
        for (replica in replicaNames) {
            val (backup, held) = backupBehindAPeer(replica)
            val restored = unread(backup, minute = 3, replica)
            assertEquals(ExportResult.Success, restored.merge(held), "the rig: merge")
            assertCountsAbove(held, restored, replica)
        }
    }

    // ── Builds before #4769 ──────────────────────────────────────────────────

    /** The clock's entry as those builds declare it. Their decoder refuses a field that it does not know. */
    @Serializable
    private data class OlderClock(val seq: Long, val frontier: Set<Dot>)

    @Test
    fun spansFromAnOlderBuildGoOnUnderThePlainReplica() = runTest {
        val store = RecordingStore()
        val first = olderBuild(store, 1..20)
        val second = run(store, 21..40, minute = 2)
        val stored = store.read(authorKey)
        val clock = cbor.decodeFromByteArray(OlderClock.serializer(), requireNotNull(store.read(clockKey)))
        val shown = namesIn(server(first, second))
        assertAll(
            { assertEquals(null, stored, "an author was stored for the plain replica") },
            { assertEquals(OlderClock(40L, setOf(Dot(device, 40L))), clock, "an older build cannot read the clock") },
            { assertEquals(setOf<ReplicaId?>(device), stampedBy(second, 1..40)) },
            { assertEquals(names(1..40), shown) },
        )
    }

    /** The older build cannot read this clock's entry. It keeps the spans, and starts its own clock above their floor. */
    @Test
    fun goingBackToAnOlderBuildAndForwardAgainKeepsEverySpan() = runTest {
        val store = RecordingStore()
        val first = run(store, 1..20, minute = 1)
        store.putRaw(clockKey, byteArrayOf(0x7F))
        val older = olderBuild(store, 21..40)
        val newer = run(store, 41..60, minute = 3)
        val shown = namesIn(server(first, older, newer))
        assertAll(
            { assertEquals(names(1..40), namesIn(older), "the older build lost stored spans") },
            { assertEquals(names(1..60), namesIn(newer)) },
            { assertEquals(names(1..60), shown) },
            { assertEquals(setOf<ReplicaId?>(device), stampedBy(newer, 21..60)) },
            { assertEquals(emptySet(), repeatedStamps(first, older, newer)) },
        )
    }

    /** The older build lost the spans and began again. The key it left behind is not that of the new ones. */
    @Test
    fun anAuthorWhoseSpansAnOlderBuildLostIsNotUsedAgain() = runTest {
        val store = RecordingStore()
        val first = run(store, 1..20, minute = 1)
        store.putRaw(spansKey, byteArrayOf(0x7F))
        store.putRaw(clockKey, byteArrayOf(0x7F))
        val older = olderBuild(store, 21..40)
        val newer = run(store, 41..60, minute = 3)
        val stored = authorIn(store)
        val shown = namesIn(server(first, older, newer))
        assertAll(
            { assertEquals(author(device, 3), stored) },
            { assertEquals(names(1..60), shown) },
            { assertEquals(emptySet(), repeatedStamps(first, older, newer)) },
        )
    }

    // ── The author's own key ─────────────────────────────────────────────────

    /** Spans without an author read as an older build's, whose ids a new device may have used and lost. */
    @Test
    fun aMergeBeforeAnyExportStoresTheAuthorToo() = runTest {
        val remote = SpansWritingAs(ReplicaId("peer"), RecordingStore()).also { it.recover() }.spans.write(1..5)
        val store = RecordingStore()
        assertEquals(ExportResult.Success, exporter(store, minute = 1).merge(remote), "the rig: merge")
        val stored = authorIn(store)
        run(store, 21..40, minute = 2)
        val afterExport = authorIn(store)
        assertAll(
            { assertEquals(author(device, 1), stored) },
            { assertEquals(author(device, 2), afterExport, "no span was added under the first") },
        )
    }

    @Test
    fun aRefusedAuthorWriteLeavesNoSpansBehind() = runTest {
        val store = RecordingStore()
        val refusing = object : DurableStore by store {
            override suspend fun write(key: StoreKey, bytes: ByteArray) {
                if (key == authorKey) error("disk full")
                store.write(key, bytes)
            }
        }
        val first = exporter(refusing, minute = 1)
        val exported = first.export(span(1))
        val merged = first.merge(ORSet.empty())
        val cleared = first.clear()
        val spans = store.read(spansKey)
        assertAll(
            { assertTrue(exported is ExportResult.Failure, "the export was reported written") },
            { assertTrue(merged is ExportResult.Failure, "the merge was reported written") },
            { assertTrue(cleared is ExportResult.Failure, "the clear was reported written") },
            { assertEquals(null, spans, "spans landed without their author") },
            { assertEquals(emptySet(), namesIn(first.snapshot())) },
        )
    }

    @Test
    fun aRefusedAuthorReadFailsTheTurnUntilItLands() = runTest {
        val backing = RecordingStore()
        run(backing, 1..20, minute = 1)
        val store = ReadRefusingStore(backing, authorKey)
        val restarted = exporter(store, minute = 2)
        restarted.skipReadWindow(1, span(99)) { store.refusals }
        val refused = restarted.export(span(21))
        store.heal()
        restarted.skipReadWindow(3, span(99)) { store.refusals }
        val landed = restarted.export(span(21))
        val stored = authorIn(backing)
        assertAll(
            { assertEquals(2, store.refusals, "the rig: recover and one turn were refused") },
            { assertTrue(refused is ExportResult.Failure, "a turn wrote without knowing the author") },
            { assertEquals(ExportResult.Success, landed) },
            { assertEquals(author(device, 1), stored) },
            { assertEquals(names(1..21), namesIn(restarted.snapshot())) },
        )
    }

    @Test
    fun anAuthorThatDoesNotDecodeIsReplaced() = runTest {
        val store = RecordingStore()
        run(store, 1..20, minute = 1)
        store.putRaw(authorKey, byteArrayOf(0x7F))
        val second = run(store, 21..40, minute = 2)
        val replaced = authorIn(store)
        val third = run(store, 41..60, minute = 3)
        val kept = authorIn(store)
        val shown = namesIn(server(second, third))
        assertAll(
            { assertEquals(author(device, 2), replaced) },
            { assertEquals(author(device, 2), kept) },
            { assertEquals(names(1..60), shown) },
        )
    }
}
