package us.tractat.kuilt.otel

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import us.tractat.kuilt.crdt.ReplicaId

/**
 * The directory of [WarpLogRecordExporter]'s persisted op-log segments.
 *
 * The exporter no longer keeps its whole op-log under one key. It keeps it in
 * segments — `otel.logs.seg.<n>` — and this index, under `otel.logs.idx`, names
 * which of them are live. It is small and is rewritten when the set of segments
 * changes (a roll, a reclamation, a merge), and when the mint claim it carries runs
 * low ([seqHighWater]): once per half-lease of records, not once per record.
 *
 * The index is also the **commit point** of the one-time migration off the legacy
 * single-blob `otel.logs` key: its presence means the migration finished, so a
 * legacy key that outlives it is a crashed delete rather than data.
 *
 * @property sealedSegments Numbers of the full segments, ascending. Never written to again.
 * @property active Number of the segment currently being appended to. Written before
 *   any content lands in it, so a crash can leave it naming a segment the store lacks
 *   — recovery treats that as empty.
 * @property next The next segment number to hand out. Monotonic; numbers are never reused.
 * @property retired Segments whose records are all superseded and whose keys are being deleted
 *   — the **sweep ledger**.
 *
 *   There is no key-enumeration API, so a segment the index simply forgets is unreachable and
 *   unsweepable forever.
 *
 *   That constraint is why `WarpLogRecordExporter.clear` is index-driven rather than a
 *   directory sweep, and it still binds a **consumer**: holding a `DurableStore` is not
 *   enough to discover the segment numbers. The exporter's own index is sufficient for the
 *   exporter's own reset, and that is the whole of what #2208 closes.
 *
 *   Moving a number here is the **commit point** of a retirement: a crash
 *   between that write and the delete leaves the number named, and the next start re-attempts
 *   the delete idempotently. Numbers leave this list only on an index write that follows a
 *   confirmed delete.
 *
 *   **A number reaches this list only after a write carrying its covering state was confirmed
 *   durable.** That is the whole warrant for the next start deleting these keys unconditionally,
 *   before it reads anything — the sweep re-checks nothing, so the guarantee has to have been
 *   established when the number was written here. The exporter upholds it by never moving a
 *   number onto its in-memory mirror of this list until the write that publishes it has returned;
 *   see `WarpLogRecordExporter`'s `StoreAction.CommitRetirement`.
 *
 *   Defaulted so an index written by a build that predates retirement still decodes.
 * @property lamportHighWater The log's Lamport clock when this index was written: at least the
 *   lamport of every id in every segment it names as sealed. With [seqHighWater], where minting
 *   stands, so recovery mints past the ids of a sealed segment it could not read (#3410).
 *
 *   The **commit point** of a seal is an index write, and each one claims the ids of what it
 *   seals, so the write that first names a segment sealed already covers them. A segment's own
 *   write lands earlier, while the index on disk still names it active, and a refused read of the
 *   active segment fails recovery closed rather than minting from what was read. So both fields
 *   may lag only the active segment, which recovery always reads.
 *
 *   Lamports are not dense, so this one may run ahead: it is the clock as the write was built,
 *   ids not yet on disk included, and claiming a lamport no id carries costs nothing.
 * @property seqHighWater This replica's seq high-water, on the same terms, and only this replica's:
 *   another author's seq is never minted here.
 *
 *   **It runs ahead of the keys, by the exporter's mint claim.** It must reach every seq in a
 *   segment the index names sealed, and every seq the exporter has minted at all: a turn publishes
 *   its records and shows them in `snapshot()` before its write, so a record whose write never
 *   lands can already be held by a peer or a sink, and a restart that minted from the keys would
 *   hand its dot out again (#3452). So before a turn mints, a claim write puts a seq here a lease
 *   past every id the turn can mint. A merge's adopt claims what the adopted log carries as well,
 *   since its index names its segment before writing it.
 *
 *   **The raise leaves a hole whenever it passes seqs the loaded log lacks**: a sealed segment
 *   that was not read (the case it exists for), records [WarpLogRecordExporter] could not install,
 *   an active segment that does not decode. The window's intent is to drop this replica's records
 *   in **arrival** order, and a hole's records arrived before every record minted since. List
 *   order does not keep that promise after a restart: the hole's records, read back, sort after
 *   the records minted since. So each window pass drops every own record that arrived before one
 *   it drops, and drops through [us.tractat.kuilt.crdt.Rga.dropWindowPastUnheld], whose floor
 *   crosses the hole. The hole's records are then dropped with the newer ones, whether they are
 *   still unread or already back, and this replica's drops keep folding into the floor (#3447).
 *   Before that, [us.tractat.kuilt.crdt.Rga.dropWindow]'s walk stopped at the hole, and on #3410's
 *   repro (one unread segment, 300 exports at eight ops a segment) left 35 segment keys where 3 is
 *   normal, 30 of them pinned by an `RgaOp.Compact`, for good. Crossing the hole alone was not
 *   enough: read back within fewer exports than the window holds, the records sorted behind newer
 *   ones and blocked the floor the same way. A clear drops no seq above a hole past every held one,
 *   so it raises the floor to this high-water instead ([us.tractat.kuilt.crdt.Rga.dropAllOwn],
 *   #3513).
 *
 *   Both default to `0`, which is what an index written before them meant: mint from what was read.
 * @property author The id this log's own records are written under, if it is not the exporter's
 *   `replica` itself. Both high-waters count under it. An index has none when a build before
 *   #4768 began the log, since that build wrote under the plain `replica`, and such a log goes on so.
 *
 *   It is here and not derived from the exporter because it must be lost when the log is: a
 *   run that cannot read this index does not know which ids are taken, and has to use others.
 */
@Serializable(with = LogSegmentIndexSerializer::class)
internal data class LogSegmentIndex(
    val sealedSegments: List<Long>,
    val active: Long,
    val next: Long,
    val retired: List<Long> = emptyList(),
    val lamportHighWater: Long = 0L,
    val seqHighWater: Long = 0L,
    val author: ReplicaId? = null,
) {
    /**
     * A segment number names a key, so an index that could hand one out twice is an index that
     * overwrites a live segment. Three checks refuse the ways it could (#3317), at
     * construction so the exporter cannot **write** one: it builds every index it writes
     * through this constructor, and a refusal fails the turn, so the export reports
     * [ExportResult.Failure] instead of `Success` over an overwritten key.
     *
     * A [retired] number is deleted by the next start before anything else, so one that is also
     * live would delete a live segment (#3423).
     *
     * The check on [next] is also what stops a wrap. The number is a `Long`, so a wrap is out of
     * reach in practice, but if one ever happened the roll that wrapped would open a segment
     * whose `next` lies below it, and this refuses that roll.
     */
    init {
        require(sealedSegments.toSet().size == sealedSegments.size) {
            "otel.logs: index seals a segment twice: $sealedSegments"
        }
        require(active !in sealedSegments) { "otel.logs: index names segment $active as both active and sealed" }
        require(retired.none { it == active || it in sealedSegments }) {
            "otel.logs: index names a live segment as retired: $this"
        }
        require((sealedSegments + retired + active).all { it < next }) {
            "otel.logs: index would hand out $next again, but already names a segment at or past it: $this"
        }
        require(lamportHighWater >= 0L && seqHighWater >= 0L) { "otel.logs: index carries a negative high-water: $this" }
    }
}

/**
 * The index as stored. CBOR keys each field by its name, so the names must not change.
 *
 * Every build before #3317 wrote these fields as `Int`. CBOR stores an integer at whatever
 * width it needs, so those bytes decode into `Long` fields unchanged, and so do the segment
 * keys: `otel.logs.seg.<n>` prints the same digits for an `Int` and a `Long` of equal value.
 */
@Serializable
@SerialName("us.tractat.kuilt.otel.LogSegmentIndex")
private class StoredLogSegmentIndex(
    val sealedSegments: List<Long>,
    val active: Long,
    val next: Long,
    val retired: List<Long> = emptyList(),
    val lamportHighWater: Long = 0L,
    val seqHighWater: Long = 0L,
    val author: ReplicaId? = null,
)

/**
 * Writes a [LogSegmentIndex] as is. Reads one leniently, repairing the shapes a build before
 * #3317 could write.
 *
 * Refusing to read such an index would cost more than the bug did. `recover` would start fresh,
 * the next export would number from the start again, and every segment the old index named
 * would be lost: nothing else names them, and a store cannot list its keys. A wrapped index
 * looks like this one, measured: `next` is `Int.MIN_VALUE`, `Int.MAX_VALUE` is both active and
 * sealed several times, and the key under that number holds the latest active segment. The
 * repair keeps every number it names, so recovery still reads every key:
 *
 * - each sealed number once, and not the active one, since that key is read as the active segment;
 * - `next` raised past every number the index names, as `maxOf(next, active + 1)` in recovery
 *   used to do for `active` alone;
 * - a number both live and retired read as live only. Past the wrap a `clear` retired
 *   `Int.MAX_VALUE` while the exporter went on appending to it, and recovery deletes every retired
 *   key (#3423). Keeping a superseded key costs bytes; deleting a live one costs records;
 * - a negative high-water read as `0`, which mints from what was read, as every index before #3410
 *   did.
 */
internal object LogSegmentIndexSerializer : KSerializer<LogSegmentIndex> {
    override val descriptor: SerialDescriptor = StoredLogSegmentIndex.serializer().descriptor

    override fun serialize(encoder: Encoder, value: LogSegmentIndex) {
        encoder.encodeSerializableValue(
            StoredLogSegmentIndex.serializer(),
            StoredLogSegmentIndex(
                value.sealedSegments,
                value.active,
                value.next,
                value.retired,
                value.lamportHighWater,
                value.seqHighWater,
                value.author,
            ),
        )
    }

    override fun deserialize(decoder: Decoder): LogSegmentIndex {
        val stored = decoder.decodeSerializableValue(StoredLogSegmentIndex.serializer())
        val sealed = stored.sealedSegments.distinct().filter { it != stored.active }
        val retired = stored.retired.filter { it != stored.active && it !in sealed }
        val highest = (sealed + stored.retired + stored.active).max()
        return LogSegmentIndex(
            sealedSegments = sealed,
            active = stored.active,
            next = maxOf(stored.next, highest + 1),
            retired = retired,
            lamportHighWater = stored.lamportHighWater.coerceAtLeast(0L),
            seqHighWater = stored.seqHighWater.coerceAtLeast(0L),
            author = stored.author,
        )
    }
}
