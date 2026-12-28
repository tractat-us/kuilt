package us.tractat.kuilt.otel

import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.ByteString
import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.crdt.ORSet
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.StoreKey
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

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

    private suspend fun run(store: DurableStore, ids: IntRange, minute: Int, replica: ReplicaId = device): ORSet<SpanRecord> {
        val clock = WarpCausalClock(replica)
        clock.recover(store)
        val exporter = WarpSpanExporter(replica, store, causalClock = clock)
        exporter.recover()
        for (id in ids) assertEquals(ExportResult.Success, exporter.export(span(id)), "the rig: export $id")
        return exporter.snapshot()
    }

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
}
