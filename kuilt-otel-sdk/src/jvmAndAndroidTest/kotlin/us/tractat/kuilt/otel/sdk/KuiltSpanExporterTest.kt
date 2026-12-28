@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.otel.sdk

import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.TraceFlags
import io.opentelemetry.api.trace.TraceState
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.testing.time.TestClock
import io.opentelemetry.sdk.trace.IdGenerator
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.data.DelegatingSpanData
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.ByteString
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.otel.SpanKind
import us.tractat.kuilt.otel.SpanRecord
import us.tractat.kuilt.otel.SpanStatus
import us.tractat.kuilt.otel.WarpSpanExporter
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.store.StoreKey
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import io.opentelemetry.api.trace.SpanKind as OtelSpanKind

/** Spans come from a real `SdkTracerProvider`; only its clock and its ids are fixed. */
class KuiltSpanExporterTest {

    /** Ids 1, 2, 3, … so a test can name them, where the SDK's own are random. */
    private class CountingIds : IdGenerator {
        private var next = 1L
        override fun generateSpanId(): String = (next++).toString(16).padStart(16, '0')
        override fun generateTraceId(): String = (next++).toString(16).padStart(32, '0')
    }

    private val clock = TestClock.create()

    private fun tracing(exporter: SpanExporter): SdkTracerProvider = SdkTracerProvider.builder()
        .setClock(clock)
        .setIdGenerator(CountingIds())
        .addSpanProcessor(SimpleSpanProcessor.create(exporter))
        .build()

    private fun buffer(store: DurableStore = InMemoryDurableStore()) = WarpSpanExporter(ReplicaId("p"), store)

    private fun WarpSpanExporter.names(): Set<String> = snapshot().elements.map { it.name }.toSet()

    /** A finished span the SDK made, as the SDK hands it to an exporter. */
    private fun finished(name: String): SpanData {
        val made = InMemorySpanExporter.create()
        tracing(made).get("test").spanBuilder(name).startSpan().end()
        return made.finishedSpanItems.single()
    }

    /** Every write waits for [gate], so a test can act while one is in flight. */
    private class GatedStore(private val inner: DurableStore = InMemoryDurableStore()) : DurableStore by inner {
        val gate = CompletableDeferred<Unit>()
        var waiting = 0
        override suspend fun write(key: StoreKey, bytes: ByteArray) {
            waiting++
            gate.await()
            inner.write(key, bytes)
        }
    }

    /** Refuses the writes [refuse] picks, counting from 1. */
    private class RefusingStore(
        private val inner: DurableStore = InMemoryDurableStore(),
        private val refuse: (Int) -> Boolean,
    ) : DurableStore by inner {
        var writes = 0
        override suspend fun write(key: StoreKey, bytes: ByteArray) {
            if (refuse(++writes)) throw java.io.IOException("disk full")
            inner.write(key, bytes)
        }
    }

    /** A scope the test can cancel, on the test's own scheduler. */
    private fun TestScope.ownScope() = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())

    @Test
    fun aSpanTheSdkMadeLandsWithEveryFieldTheRecordHolds() = runTest {
        val warp = buffer()
        val tracer = tracing(KuiltSpanExporter(warp, backgroundScope)).get("test")
        val start = clock.now()

        val parent = tracer.spanBuilder("request").setSpanKind(OtelSpanKind.SERVER).startSpan()
        val child = tracer.spanBuilder("query").setSpanKind(OtelSpanKind.CLIENT)
            .setParent(Context.root().with(parent))
            .setAttribute("db", "orders")
            .setAttribute("rows", 5L)
            .setAttribute(AttributeKey.stringArrayKey("tables"), listOf("a", "b"))
            .startSpan()
        clock.advance(7, TimeUnit.NANOSECONDS)
        child.setStatus(StatusCode.ERROR, "timed out")
        child.end()
        clock.advance(2, TimeUnit.NANOSECONDS)
        parent.end()
        runCurrent()

        fun Span.trace() = ByteString(spanContext.traceIdBytes)
        fun Span.id() = ByteString(spanContext.spanIdBytes)
        assertEquals(
            setOf(
                SpanRecord(
                    traceId = parent.trace(), spanId = parent.id(), parentSpanId = null,
                    name = "request", kind = SpanKind.SERVER,
                    startEpochNanos = start, endEpochNanos = start + 9,
                ),
                SpanRecord(
                    traceId = parent.trace(), spanId = child.id(), parentSpanId = parent.id(),
                    name = "query", kind = SpanKind.CLIENT,
                    startEpochNanos = start, endEpochNanos = start + 7,
                    attributes = mapOf("db" to "orders", "rows" to "5", "tables" to "[a, b]"),
                    status = SpanStatus.Error("timed out"),
                ),
            ),
            warp.snapshot().elements.toSet(),
        )
    }

    @Test
    fun everyKindAndStatusMaps() = runTest {
        val warp = buffer()
        val tracer = tracing(KuiltSpanExporter(warp, backgroundScope)).get("test")
        OtelSpanKind.entries.forEach { tracer.spanBuilder(it.name).setSpanKind(it).startSpan().end() }
        StatusCode.entries.forEach { tracer.spanBuilder(it.name).startSpan().setStatus(it).end() }
        runCurrent()

        val byName = warp.snapshot().elements.associateBy { it.name }
        assertEquals(OtelSpanKind.entries.map { it.name }, OtelSpanKind.entries.map { byName.getValue(it.name).kind.name })
        assertEquals(
            listOf(SpanStatus.Unset, SpanStatus.Ok, SpanStatus.Error("")),
            listOf("UNSET", "OK", "ERROR").map { byName.getValue(it).status },
        )
    }

    @Test
    fun aSpanWithEventsLinksAndTraceStateLandsWithoutThem() = runTest {
        val warp = buffer()
        val tracer = tracing(KuiltSpanExporter(warp, backgroundScope)).get("test")
        val remote = SpanContext.createFromRemoteParent(
            "0102030405060708090a0b0c0d0e0f10", "1112131415161718",
            TraceFlags.getSampled(), TraceState.builder().put("vendor", "x").build(),
        )
        val span = tracer.spanBuilder("rich").setParent(Context.root().with(Span.wrap(remote)))
            .addLink(remote, Attributes.empty()).startSpan()
        span.addEvent("cache miss")
        span.recordException(IllegalArgumentException("bad"))
        span.end()
        runCurrent()

        // The span really carried what the record cannot.
        val data = (span as ReadableSpan).toSpanData()
        assertEquals(listOf(2, 1, 1), listOf(data.events.size, data.links.size, data.spanContext.traceState.size()))
        val stored = warp.snapshot().elements.single()
        assertEquals("rich", stored.name)
        assertEquals(ByteString(remote.spanIdBytes), stored.parentSpanId)
        assertEquals(emptyMap(), stored.attributes)
    }

    @Test
    fun aSpanThatCannotBeMappedIsDroppedAndTheRestOfTheBatchLands() = runTest {
        val warp = buffer()
        val bridge = KuiltSpanExporter(warp, backgroundScope)
        val noIds = object : DelegatingSpanData(finished("no ids")) {
            override fun getSpanContext(): SpanContext = SpanContext.getInvalid()
        }
        val throws = object : DelegatingSpanData(finished("throws")) {
            override fun getAttributes(): Attributes = throw IllegalStateException("a broken wrapper")
        }
        val code = bridge.export(listOf(finished("first"), noIds, throws, finished("last")))
        runCurrent()

        assertTrue(code.isSuccess)
        assertEquals(setOf("first", "last"), warp.names())
    }

    @Test
    fun aFailedWriteFailsItsBatchAndNotTheSpansAfterIt() = runTest {
        val warp = buffer(RefusingStore { it == 1 })
        val bridge = KuiltSpanExporter(warp, backgroundScope)
        val refused = bridge.export(listOf(finished("a"), finished("b")))
        val next = bridge.export(listOf(finished("c")))
        runCurrent()

        assertTrue(refused.isDone)
        assertFalse(refused.isSuccess)
        assertTrue(next.isSuccess)
        assertEquals(setOf("b", "c"), warp.names())
    }

    @Test
    fun exportReturnsBeforeTheWriteAndFlushWaitsForIt() = runTest {
        val store = GatedStore()
        val warp = buffer(store)
        val bridge = KuiltSpanExporter(warp, backgroundScope)
        val export = bridge.export(listOf(finished("a")))
        val flush = bridge.flush()
        runCurrent()
        assertEquals(1, store.waiting)
        assertFalse(export.isDone)
        assertFalse(flush.isDone)

        store.gate.complete(Unit)
        runCurrent()
        assertTrue(export.isSuccess)
        assertTrue(flush.isSuccess)
        assertEquals(setOf("a"), warp.names())
    }

    @Test
    fun shutdownWaitsForTheQueuedSpansAndThenRefusesNewOnes() = runTest {
        val store = GatedStore()
        val warp = buffer(store)
        val bridge = KuiltSpanExporter(warp, backgroundScope)
        val provider = tracing(bridge)
        val tracer = provider.get("test")
        listOf("a", "b", "c").forEach { tracer.spanBuilder(it).startSpan().end() }
        val down = provider.shutdown()
        runCurrent()
        assertEquals(1, store.waiting)
        assertFalse(down.isDone)

        store.gate.complete(Unit)
        runCurrent()
        assertTrue(down.isSuccess)
        assertEquals(setOf("a", "b", "c"), warp.names())
        val late = listOf(bridge.export(listOf(finished("late"))), bridge.flush())
        assertEquals(listOf(true, true), late.map { it.isDone })
        assertEquals(listOf(false, false), late.map { it.isSuccess })
    }

    @Test
    fun aCancelledScopeFailsTheWriteInFlightTheQueueAndShutdown() = runTest {
        val scope = ownScope()
        val store = GatedStore()
        val bridge = KuiltSpanExporter(buffer(store), scope)
        val inFlight = bridge.export(listOf(finished("a")))
        val queued = bridge.export(listOf(finished("b")))
        val flush = bridge.flush()
        runCurrent()
        assertEquals(1, store.waiting)
        val down = bridge.shutdown()
        assertNull(listOf(inFlight, queued, flush, down).firstOrNull { it.isDone })

        scope.cancel()
        runCurrent()
        val codes = listOf(inFlight, queued, flush, down)
        assertEquals(List(4) { true }, codes.map { it.isDone })
        assertEquals(List(4) { false }, codes.map { it.isSuccess })
    }

    @Test
    fun aScopeCancelledBeforeTheDrainStartsStillCompletesEveryCode() = runTest {
        val scope = ownScope()
        val bridge = KuiltSpanExporter(buffer(), scope)
        val queued = bridge.export(listOf(finished("a")))
        scope.cancel()
        runCurrent()
        val codes = listOf(queued, bridge.export(listOf(finished("b"))), bridge.flush(), bridge.shutdown())
        assertEquals(List(4) { true }, codes.map { it.isDone })
        assertEquals(List(4) { false }, codes.map { it.isSuccess })
    }

    @Test
    fun theSampleRuns() {
        sampleKuiltSpanExporter()
    }
}
