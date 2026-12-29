package us.tractat.kuilt.otel

import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.store.DurableStore

/**
 * An exporter whose records carry exactly [replica], and not an id made from it.
 *
 * For a test that asks which ids, floors or seqs are the exporter's own. With the public constructor
 * such a test would look for `A`, find only `A~3f9c…`, and pass over an empty list.
 */
internal fun logExporterWritingAs(
    replica: ReplicaId,
    store: DurableStore,
    maxRecords: Int = DEFAULT_MAX_LOG_RECORDS,
    bufferPolicy: BufferPolicy = BufferPolicy.DROP_OLDEST,
    segmentOps: Int = DEFAULT_LOG_SEGMENT_OPS,
    appliedOps: AppliedOpSink = AppliedOpSink.Discarding,
): WarpLogRecordExporter = WarpLogRecordExporter(
    replica,
    store,
    maxRecords,
    bufferPolicy,
    segmentOps,
    appliedOps,
    MINT_LEASE,
    beforeMaterialise = {},
    newAuthor = { it },
)
