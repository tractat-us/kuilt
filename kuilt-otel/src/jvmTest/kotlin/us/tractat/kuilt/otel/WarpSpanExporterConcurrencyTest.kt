package us.tractat.kuilt.otel

import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.newFixedThreadPoolContext // ALLOW-realDispatcher: `WarpSpanExporter` advertises correctness under a real multi-threaded dispatcher, and #1053 is two concurrent `export()`s whose durable-write sections interleave so an older clock snapshot lands last (re-minted dot on recover) or a stale encoded spans snapshot drops a span. Both are properties OF overlapping calls; serialise them onto one thread and the ordering `Mutex` this pins becomes unobservable.
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.io.bytestring.ByteString
import us.tractat.kuilt.crdt.ORSet
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.piece
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.store.StoreKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Concurrency regression for #1053. `WarpSpanExporter` advertises correctness under a
 * real multi-threaded dispatcher, and [WarpSpanExporter.export] asserts the crash-window
 * invariant *durable clock seq ≥ every durable span dot* unconditionally. Before the
 * durable-write section was serialized by an ordering `Mutex`, that invariant held only
 * for serial calls: two concurrent `export()`s could interleave so an older clock
 * snapshot's store-write landed last (clock < a durable span's dot → re-mint on recover),
 * and a stale encoded spans snapshot could drop a concurrently-added span.
 *
 * This stress loop drives many concurrent `export()`s on a fixed real thread pool, then
 * recovers from the durable store as a fresh process would and asserts (a) no re-minted
 * dot and (b) no dropped span. It fails reliably without the `Mutex` and passes with it.
 */
class WarpSpanExporterConcurrencyTest {

    private val replicaA = ReplicaId("A")
    private fun traceId(i: Int) = ByteString(ByteArray(16) { i.toByte() })
    private fun spanId(i: Int) = ByteString(ByteArray(8) { i.toByte() })
    private fun span(i: Int) = SpanRecord(
        traceId = traceId(i),
        spanId = spanId(i),
        parentSpanId = null,
        name = "op",
        kind = SpanKind.INTERNAL,
        startEpochNanos = 1_000L,
        endEpochNanos = 2_000L,
        causalStamp = null,
    )

    /**
     * A store whose `write` suspends a **variable** number of times before committing,
     * modelling a real WAL/IndexedDB where durable-write latency varies per call. The
     * variable suspension decouples write-completion order from export start order — the
     * interleaving that lets a stale snapshot (or an older clock seq) commit last. A
     * never-suspending [InMemoryDurableStore] hides this; a fixed single yield mostly
     * preserves start-order and hides it too. Seeded for reproducibility.
     */
    private class VariableLatencyStore(seed: Int) : DurableStore {
        private val backing = InMemoryDurableStore()
        private val rng = kotlin.random.Random(seed)
        override suspend fun read(key: StoreKey): ByteArray? = backing.read(key)
        override suspend fun write(key: StoreKey, bytes: ByteArray) {
            repeat(rng.nextInt(MAX_YIELDS)) { yield() }
            backing.write(key, bytes)
        }
        override suspend fun delete(key: StoreKey) = backing.delete(key)

        private companion object {
            private const val MAX_YIELDS = 6
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    @Test
    fun concurrentExportsNeverRemintDotNorDropSpan() {
        val dispatcher = newFixedThreadPoolContext(THREADS, "otel-export-stress")
        try {
            runBlocking {
                repeat(REPEATS) { iter ->
                    val store = VariableLatencyStore(seed = iter)
                    val clock = clockWritingAs(replicaA)
                    val exp = spanExporterWritingAs(replicaA, store, causalClock = clock)

                    (0 until CONCURRENT).map { i ->
                        launch(dispatcher) { exp.export(span(i)) }
                    }.joinAll()

                    // Recover from the durable store exactly as a restarted process would.
                    val clock2 = clockWritingAs(replicaA)
                    clock2.recover(store)
                    val exp2 = spanExporterWritingAs(replicaA, store, causalClock = clock2)
                    exp2.recover()

                    val durable = exp2.snapshot().elements
                    val maxDurableDotSeq = durable
                        .mapNotNull { it.causalStamp?.dot?.seq }
                        .maxOrNull() ?: 0L
                    val nextSeq = clock2.mint().dot.seq

                    assertTrue(
                        nextSeq > maxDurableDotSeq,
                        "iter $iter: re-minted dot — next tick seq=$nextSeq is not > " +
                            "max durable span dot seq=$maxDurableDotSeq",
                    )
                    assertEquals(
                        CONCURRENT,
                        durable.size,
                        "iter $iter: lost update — ${durable.size} of $CONCURRENT spans survived",
                    )
                }
            }
        } finally {
            dispatcher.close()
        }
    }

    /**
     * Exports and merges interleaved on a real pool (#3517). An export publishes its span only once its
     * writes return, by joining its candidate into whatever the set holds then, so a merge that joined
     * a remote set between the export's build and its publish must survive it, in memory and in the
     * store: the last write in the section's order encodes everything.
     */
    @OptIn(DelicateCoroutinesApi::class)
    @Test
    fun concurrentExportsAndMergesKeepEverySpan() {
        val dispatcher = newFixedThreadPoolContext(THREADS, "otel-export-merge-stress")
        var iterations = 0
        try {
            runBlocking {
                repeat(REPEATS) { iter ->
                    val store = VariableLatencyStore(seed = iter)
                    val clock = clockWritingAs(replicaA)
                    val exp = spanExporterWritingAs(replicaA, store, causalClock = clock)
                    val remotes = (0 until CONCURRENT).map { i ->
                        // One peer per remote: two adds from one peer's empty set would share its first dot.
                        ORSet.empty<SpanRecord>().piece { it.add(ReplicaId("peer-$i"), span(CONCURRENT + i)) }
                    }

                    val results = (0 until CONCURRENT).flatMap { i ->
                        listOf(
                            async(dispatcher) { exp.export(span(i)) },
                            async(dispatcher) { exp.merge(remotes[i]) },
                        )
                    }.awaitAll()

                    val expected = (0 until 2 * CONCURRENT).map { spanId(it) }.toSet()
                    val live = exp.snapshot().elements.map { it.spanId }.toSet()
                    val durable = spanExporterWritingAs(replicaA, store).also { it.recover() }.snapshot().elements.map { it.spanId }.toSet()
                    assertTrue(results.all { it == ExportResult.Success }, "iter $iter: a call failed: $results")
                    assertEquals(expected, live, "iter $iter: memory lost a span")
                    assertEquals(expected, durable, "iter $iter: the store lost a span")
                    iterations++
                }
            }
        } finally {
            dispatcher.close()
        }
        assertEquals(REPEATS, iterations, "the stress loop did not run every iteration")
    }

    private companion object {
        private const val THREADS = 4
        private const val REPEATS = 200
        private const val CONCURRENT = 32
    }
}
