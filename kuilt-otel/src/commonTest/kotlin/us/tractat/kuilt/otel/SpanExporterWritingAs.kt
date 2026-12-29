package us.tractat.kuilt.otel

import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.store.DurableStore

/**
 * An exporter that adds its spans under exactly [replica], and not under an id made from it.
 *
 * For a test that asks which dots are the exporter's own. With the public constructor such a test would look for `a`,
 * find only `a~3f9c…`, and pass over an empty list. See [logExporterWritingAs].
 */
internal fun spanExporterWritingAs(
    replica: ReplicaId,
    store: DurableStore,
    maxSpans: Int = DEFAULT_MAX_SPANS,
    bufferPolicy: BufferPolicy = BufferPolicy.DROP_OLDEST,
    causalClock: WarpCausalClock? = null,
): WarpSpanExporter = WarpSpanExporter(replica, store, maxSpans, bufferPolicy, causalClock, newAuthor = { it })

/** A clock that mints under exactly [replica]; see [spanExporterWritingAs]. */
internal fun clockWritingAs(replica: ReplicaId): WarpCausalClock = WarpCausalClock(replica, newAuthor = { it })

/** The span half of a [WarpTelemetry], recovered in the same order, with both halves counting under exactly [replica]. */
internal class SpansWritingAs(
    replica: ReplicaId,
    private val store: DurableStore,
    maxSpans: Int = DEFAULT_MAX_SPANS,
    bufferPolicy: BufferPolicy = BufferPolicy.DROP_OLDEST,
) {
    private val clock = clockWritingAs(replica)
    val spans: WarpSpanExporter = spanExporterWritingAs(replica, store, maxSpans, bufferPolicy, clock)

    suspend fun recover() {
        spans.clockRecovered(clock.recover(store))
        spans.recover()
    }
}
