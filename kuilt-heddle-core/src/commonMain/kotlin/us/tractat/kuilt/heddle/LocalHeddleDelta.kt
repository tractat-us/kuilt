package us.tractat.kuilt.heddle

import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.CompositeEncoder
import us.tractat.kuilt.crdt.CanonicalMapSerializer
import us.tractat.kuilt.crdt.CanonicalSetSerializer
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.math.Int128

/**
 * What changed in a [LocalHeddle] since a full copy of it: the value [LocalHeddle.persistSince]
 * returns, to encode and store beside the [LocalHeddleSnapshot] it was taken against. A host that
 * records the state each decision was made on writes a full copy now and then, and one of these
 * for each decision in between.
 *
 * ## The contract
 *
 * For an engine `h` and a snapshot `full`, under the caller's scheduling lock:
 *
 * ```
 * h.persistSince(full).applyTo(full) == h.persist()
 * ```
 *
 * with [LocalHeddleSnapshot]'s own equality, so every part of it: the ledger, the allocator's wake
 * memory, the open leases with their ids, paths, reservations and start times, the capacity
 * ([LocalHeddleSnapshot.totalSlots]), the epoch, and the topology last applied. The result is the
 * snapshot [LocalHeddle.persist] would have returned at that moment, so [LocalHeddle.restore]
 * accepts it and the engine it starts makes the picks that one would.
 *
 * It holds for every `full`, not only one taken from `h`: a delta is the difference between two
 * values, not a record of the calls in between. Encoding keeps it: a delta decoded from what it
 * encoded to is equal to it, and [LocalHeddle.decodeDelta] of those bytes against `full` is
 * [RestoreResult.Restored] with `h.persist()`.
 *
 * ## Against the full copy, never chained
 *
 * Take each delta against the latest full copy, and replay one by applying it to that full copy.
 * Nothing here folds one delta into another, so a replay reads two values, the full copy and the
 * one delta, however many deltas came between. A delta grows with what has changed since its full
 * copy, so a host that writes a fresh full copy when the deltas get large keeps both small.
 *
 * ## What it holds
 *
 * Every part of the snapshot, the parts that are not CRDTs included. For each of the ledger's maps,
 * each of the wake memory's, and the open leases by id: the entries that are new or changed, each
 * whole, and the keys that are gone. The ledger's forgotten fold, and the topology last applied,
 * whole when either changed. The epoch and the capacity, always. So a call that touches one path
 * costs about that path's entries, not the tree's.
 *
 * It is not a join of the ledger's patches, and could not be one: [LocalHeddle]'s forgetting removes
 * a retired edge's slots from the ledger, which no join expresses, and the wake memory, the leases
 * and the topology are not lattices at all. A delta overwrites and removes. It never merges.
 *
 * ## Applied to another full copy
 *
 * [applyTo] refuses, with an [IllegalArgumentException], a full copy this delta cannot have been
 * taken against: one that lacks a key the delta removes, or already holds a value the delta puts,
 * since a delta taken against its own full copy does neither. It also refuses a result that breaks
 * a bound every snapshot keeps (see [LocalHeddleSnapshot]). Any other mismatch is not seen: the
 * result is then a consistent state the engine may never have held. Keep each delta with the full
 * copy it was taken against.
 *
 * ## The encoded form
 *
 * The same envelope as a snapshot's: a two-element sequence, `[formatVersion, state]`, a JSON
 * array or a CBOR array, with the version read first, so a format this release does not read is
 * refused by name ([RestoreResult.UnsupportedVersion]) rather than half-read. Its version line is
 * its own: [FORMAT_VERSION] is 1, the only format this release reads ([SUPPORTED_FORMAT_VERSIONS]).
 * The values inside it, the records, counters, gauges, wake-memory entries, leases and topology,
 * are written as [LocalHeddleSnapshot] format 1 writes them, so a new snapshot format means a new
 * delta format too. Each part is left out when nothing in it changed. Equal deltas encode to equal
 * bytes: every map and set inside goes through a canonical serializer, and the leases are in id
 * order.
 *
 * @sample us.tractat.kuilt.heddle.sampleLocalDeltas
 */
@Serializable(with = LocalHeddleDeltaSerializer::class)
public class LocalHeddleDelta internal constructor(internal val state: DeltaFormat1) {

    /**
     * The snapshot this delta was taken from, rebuilt from [full], the snapshot it was taken
     * against: equal to the [LocalHeddle.persist] of the engine at the moment it was taken (see
     * "The contract").
     *
     * @throws IllegalArgumentException when [full] is not a snapshot this delta can have been taken
     *   against, or the result breaks a bound every snapshot keeps (see "Applied to another full
     *   copy"). [LocalHeddle.decodeDelta] answers both as [RestoreResult.Corrupt].
     * @sample us.tractat.kuilt.heddle.sampleLocalDeltas
     */
    public fun applyTo(full: LocalHeddleSnapshot): LocalHeddleSnapshot =
        state.applyTo(SnapshotFormat1.of(full)).toSnapshot()

    override fun equals(other: Any?): Boolean = other is LocalHeddleDelta && state == other.state

    override fun hashCode(): Int = state.hashCode()

    override fun toString(): String = "LocalHeddleDelta(epoch=${state.epoch}, totalSlots=${state.totalSlots}, " +
        "leasesPut=${state.leases.put.size}, leasesRemoved=${state.leases.remove.size}, " +
        "lastApplied=${if (state.lastApplied == null) "unchanged" else "changed"})"

    public companion object {
        /**
         * The format this release writes: 1, the first. A version line of its own, apart from
         * [LocalHeddleSnapshot.FORMAT_VERSION]. Once it ships, no later release changes what format
         * 1's bytes mean without shipping a reader for them.
         */
        public const val FORMAT_VERSION: Int = 1

        /** Every format this release reads, oldest first: only its own. */
        public val SUPPORTED_FORMAT_VERSIONS: List<Int> = listOf(FORMAT_VERSION)

        /** What changed from [full] to [current]: see "The contract". */
        internal fun between(full: LocalHeddleSnapshot, current: LocalHeddleSnapshot): LocalHeddleDelta =
            LocalHeddleDelta(DeltaFormat1.between(SnapshotFormat1.of(full), SnapshotFormat1.of(current)))
    }
}

/**
 * The delta's envelope, `[formatVersion, state]` ([FormatEnvelopeSerializer]), with `state` in
 * [DeltaFormat1], the one format this release writes and reads.
 */
internal object LocalHeddleDeltaSerializer : FormatEnvelopeSerializer<LocalHeddleDelta>(
    serialName = "us.tractat.kuilt.heddle.LocalHeddleDelta",
    what = "delta",
    supported = LocalHeddleDelta.SUPPORTED_FORMAT_VERSIONS,
    writtenState = DeltaFormat1.serializer().descriptor,
) {
    override fun versionOf(value: LocalHeddleDelta): Int = LocalHeddleDelta.FORMAT_VERSION

    override fun encodeState(encoder: CompositeEncoder, descriptor: SerialDescriptor, index: Int, value: LocalHeddleDelta) {
        encoder.encodeSerializableElement(descriptor, index, DeltaFormat1.serializer(), value.state)
    }

    override fun decodeState(decoder: CompositeDecoder, descriptor: SerialDescriptor, index: Int, version: Int): LocalHeddleDelta =
        when (version) {
            1 -> LocalHeddleDelta(decoder.decodeSerializableElement(descriptor, index, DeltaFormat1.serializer()))
            else -> throw UnsupportedFormat("delta", version, LocalHeddleDelta.SUPPORTED_FORMAT_VERSIONS)
        }
}

/**
 * Delta format 1, field for field and in wire order: the difference between two [SnapshotFormat1]s.
 * [epoch] and [totalSlots] are always written; each other part is left out when nothing in it
 * changed, [lastApplied] by being `null`.
 *
 * Like [SnapshotFormat1], it nests values through their live serializers (the ledger's records,
 * counters and gauges, the wake memory's entries, [Topology]), so the rules in [SnapshotFormat1]'s
 * KDoc for changing those types hold here too. A later format adds a surrogate beside this one
 * rather than editing it.
 */
@Serializable
internal data class DeltaFormat1(
    val epoch: Long,
    val totalSlots: Long,
    val ledger: LedgerDeltaFormat1 = LedgerDeltaFormat1(),
    val allocatorMemory: MemoryDeltaFormat1 = MemoryDeltaFormat1(),
    val leases: LeasesDeltaFormat1 = LeasesDeltaFormat1(),
    val lastApplied: Topology? = null,
) {
    /** [base] with this delta applied. Throws [IllegalArgumentException] where [base] cannot be this delta's full copy. */
    fun applyTo(base: SnapshotFormat1): SnapshotFormat1 = SnapshotFormat1(
        epoch = epoch,
        totalSlots = totalSlots,
        ledger = ledger.applyTo(base.ledger),
        allocatorMemory = allocatorMemory.applyTo(base.allocatorMemory),
        leases = leases.applyTo(base.leases),
        lastApplied = lastApplied.replacing(base.lastApplied, "the topology last applied"),
    )

    companion object {
        fun between(full: SnapshotFormat1, current: SnapshotFormat1): DeltaFormat1 = DeltaFormat1(
            epoch = current.epoch,
            totalSlots = current.totalSlots,
            ledger = LedgerDeltaFormat1.between(full.ledger, current.ledger),
            allocatorMemory = MemoryDeltaFormat1.between(full.allocatorMemory, current.allocatorMemory),
            leases = LeasesDeltaFormat1.between(full.leases, current.leases),
            lastApplied = current.lastApplied.takeUnless { it == full.lastApplied },
        )
    }
}

/**
 * [replacement] in place of [base], or [base] when there is none. A replacement equal to [base] is
 * one no delta taken against [base] writes, so it is refused: [base] is not this delta's full copy.
 */
private fun <T : Any> T?.replacing(base: T, what: String): T {
    if (this == null) return base
    require(this != base) { "the delta replaces $what with the value its full copy already holds" }
    return this
}

/**
 * One map's change: the entries [put], new or changed, each whole, and the keys [remove]d. Never
 * both for one key. Applied, it gives exactly the map it was taken to: see [between].
 */
@Serializable
internal data class MapDelta<K, V>(
    @Serializable(with = CanonicalMapSerializer::class)
    val put: Map<K, V> = emptyMap(),
    @Serializable(with = CanonicalSetSerializer::class)
    val remove: Set<K> = emptySet(),
) {
    init {
        require(put.keys.none { it in remove }) { "a delta both puts and removes ${put.keys.filter { it in remove }}" }
    }

    /**
     * [base] with [remove] taken out and [put] written over it. Throws [IllegalArgumentException]
     * when [base] lacks a key [remove] names, or already holds a value [put] writes: neither happens
     * against the map [between] was taken from, so [base] is not it.
     */
    fun applyTo(base: Map<K, V>, what: String): Map<K, V> {
        if (put.isEmpty() && remove.isEmpty()) return base
        for (key in remove) require(key in base) { "the delta removes $key from $what, which its full copy does not hold" }
        for ((key, value) in put) require(base[key] != value) { "the delta puts $key in $what at the value its full copy already holds" }
        return HashMap(base).apply {
            keys.removeAll(remove)
            putAll(put)
        }
    }

    companion object {
        /** What changed from [full] to [current]: `between(full, current).applyTo(full) == current`. */
        fun <K, V> between(full: Map<K, V>, current: Map<K, V>): MapDelta<K, V> {
            if (full === current) return MapDelta()
            val put = current.filter { (key, value) -> key !in full || full[key] != value }
            val remove = full.keys.filterTo(HashSet()) { it !in current }
            return MapDelta(put, remove)
        }
    }
}

/**
 * The change to a [LedgerFormat1]: one [MapDelta] per map, in its wire order, and its [forgotten]
 * fold whole when that changed. `parents` has none: a ledger writes it empty ([LedgerFormat1]).
 */
@Serializable
internal data class LedgerDeltaFormat1(
    val records: MapDelta<AttachmentId, @Serializable(with = CanonicalSetSerializer::class) Set<AttachmentRecord>> = MapDelta(),
    val minted: MapDelta<MintId, MintRecord> = MapDelta(),
    val issued: MapDelta<AttachmentId, GCounter> = MapDelta(),
    val returned: MapDelta<AttachmentId, GCounter> = MapDelta(),
    val leafSpent: MapDelta<AttachmentId, GCounter> = MapDelta(),
    val rollupSpent: MapDelta<AttachmentId, GCounter> = MapDelta(),
    val transfers: MapDelta<PathKey, @Serializable(with = CanonicalMapSerializer::class) Map<ReplicaId, GCounter>> = MapDelta(),
    val lifecycle: MapDelta<AttachmentId, Lifecycle> = MapDelta(),
    val issuedRelocIn: MapDelta<AttachmentId, GCounter> = MapDelta(),
    val leafRelocIn: MapDelta<AttachmentId, GCounter> = MapDelta(),
    val leafRelocOut: MapDelta<AttachmentId, GCounter> = MapDelta(),
    val rollupRelocIn: MapDelta<AttachmentId, GCounter> = MapDelta(),
    val rollupRelocOut: MapDelta<AttachmentId, GCounter> = MapDelta(),
    val gauges: MapDelta<AttachmentId, Gauge> = MapDelta(),
    val transferRelocIn: MapDelta<PathKey, @Serializable(with = CanonicalMapSerializer::class) Map<ReplicaId, GCounter>> = MapDelta(),
    val transferRelocOut: MapDelta<PathKey, @Serializable(with = CanonicalMapSerializer::class) Map<ReplicaId, GCounter>> = MapDelta(),
    val forgotten: ForgottenEdges? = null,
) {
    fun applyTo(base: LedgerFormat1): LedgerFormat1 = LedgerFormat1(
        records = records.applyTo(base.records, "records"),
        minted = minted.applyTo(base.minted, "minted"),
        issued = issued.applyTo(base.issued, "issued"),
        returned = returned.applyTo(base.returned, "returned"),
        leafSpent = leafSpent.applyTo(base.leafSpent, "leafSpent"),
        rollupSpent = rollupSpent.applyTo(base.rollupSpent, "rollupSpent"),
        transfers = transfers.applyTo(base.transfers, "transfers"),
        lifecycle = lifecycle.applyTo(base.lifecycle, "lifecycle"),
        issuedRelocIn = issuedRelocIn.applyTo(base.issuedRelocIn, "issuedRelocIn"),
        leafRelocIn = leafRelocIn.applyTo(base.leafRelocIn, "leafRelocIn"),
        leafRelocOut = leafRelocOut.applyTo(base.leafRelocOut, "leafRelocOut"),
        rollupRelocIn = rollupRelocIn.applyTo(base.rollupRelocIn, "rollupRelocIn"),
        rollupRelocOut = rollupRelocOut.applyTo(base.rollupRelocOut, "rollupRelocOut"),
        gauges = gauges.applyTo(base.gauges, "gauges"),
        transferRelocIn = transferRelocIn.applyTo(base.transferRelocIn, "transferRelocIn"),
        transferRelocOut = transferRelocOut.applyTo(base.transferRelocOut, "transferRelocOut"),
        parents = base.parents,
        forgotten = forgotten.replacing(base.forgotten, "the forgotten fold"),
    )

    companion object {
        fun between(full: LedgerFormat1, current: LedgerFormat1): LedgerDeltaFormat1 = LedgerDeltaFormat1(
            records = MapDelta.between(full.records, current.records),
            minted = MapDelta.between(full.minted, current.minted),
            issued = MapDelta.between(full.issued, current.issued),
            returned = MapDelta.between(full.returned, current.returned),
            leafSpent = MapDelta.between(full.leafSpent, current.leafSpent),
            rollupSpent = MapDelta.between(full.rollupSpent, current.rollupSpent),
            transfers = MapDelta.between(full.transfers, current.transfers),
            lifecycle = MapDelta.between(full.lifecycle, current.lifecycle),
            issuedRelocIn = MapDelta.between(full.issuedRelocIn, current.issuedRelocIn),
            leafRelocIn = MapDelta.between(full.leafRelocIn, current.leafRelocIn),
            leafRelocOut = MapDelta.between(full.leafRelocOut, current.leafRelocOut),
            rollupRelocIn = MapDelta.between(full.rollupRelocIn, current.rollupRelocIn),
            rollupRelocOut = MapDelta.between(full.rollupRelocOut, current.rollupRelocOut),
            gauges = MapDelta.between(full.gauges, current.gauges),
            transferRelocIn = MapDelta.between(full.transferRelocIn, current.transferRelocIn),
            transferRelocOut = MapDelta.between(full.transferRelocOut, current.transferRelocOut),
            forgotten = current.forgotten.takeUnless { it == full.forgotten },
        )
    }
}

/** The change to an [AllocatorMemory]: one [MapDelta] per map, in its wire order, each value written as the memory writes it. */
@Serializable
internal data class MemoryDeltaFormat1(
    val wakeOffsets: MapDelta<AttachmentId, @Serializable(with = WideTicksSerializer::class) Int128> = MapDelta(),
    val demandingObserved: MapDelta<AttachmentId, Boolean> = MapDelta(),
    val clocks: MapDelta<GroupId, @Serializable(with = SignedWideTicksSerializer::class) Int128> = MapDelta(),
    val served: MapDelta<AttachmentId, Long> = MapDelta(),
    val departures: MapDelta<AttachmentId, @Serializable(with = SignedWideTicksSerializer::class) Int128> = MapDelta(),
    val shiftRemainders: MapDelta<AttachmentId, ShiftRemainder> = MapDelta(),
) {
    fun applyTo(base: AllocatorMemory): AllocatorMemory = AllocatorMemory(
        wakeOffsets = wakeOffsets.applyTo(base.wakeOffsets, "wakeOffsets"),
        demandingObserved = demandingObserved.applyTo(base.demandingObserved, "demandingObserved"),
        clocks = clocks.applyTo(base.clocks, "clocks"),
        served = served.applyTo(base.served, "served"),
        departures = departures.applyTo(base.departures, "departures"),
        shiftRemainders = shiftRemainders.applyTo(base.shiftRemainders, "shiftRemainders"),
    )

    companion object {
        fun between(full: AllocatorMemory, current: AllocatorMemory): MemoryDeltaFormat1 = MemoryDeltaFormat1(
            wakeOffsets = MapDelta.between(full.wakeOffsets, current.wakeOffsets),
            demandingObserved = MapDelta.between(full.demandingObserved, current.demandingObserved),
            clocks = MapDelta.between(full.clocks, current.clocks),
            served = MapDelta.between(full.served, current.served),
            departures = MapDelta.between(full.departures, current.departures),
            shiftRemainders = MapDelta.between(full.shiftRemainders, current.shiftRemainders),
        )
    }
}

/** A lease's id in a delta: what [LeasesDeltaFormat1.remove] names a closed lease by. */
@Serializable
internal data class LeaseKeyFormat1(val epoch: Long, val seq: Long) {
    val id: LeaseId get() = LeaseId(epoch, seq)
}

/**
 * The change to the open leases, keyed by id: each lease [put], new or changed (an [LocalHeddle.extend]
 * or a reweight's move), whole, and each closed lease's id in [remove], both in id order. A list and
 * not a map, since a lease's key is two numbers and a JSON object's key is one string.
 */
@Serializable
internal data class LeasesDeltaFormat1(
    val put: List<LeaseFormat1> = emptyList(),
    val remove: List<LeaseKeyFormat1> = emptyList(),
) {
    init {
        requireIdOrder(put.map { LeaseId(it.epoch, it.seq) }, "put")
        requireIdOrder(remove.map { it.id }, "removed")
    }

    fun applyTo(base: List<LeaseFormat1>): List<LeaseFormat1> {
        if (put.isEmpty() && remove.isEmpty()) return base
        val byId = base.associateBy { LeaseId(it.epoch, it.seq) }
        val changed = MapDelta(put.associateBy { LeaseId(it.epoch, it.seq) }, remove.mapTo(HashSet()) { it.id }).applyTo(byId, "leases")
        return changed.entries.sortedBy { it.key }.map { it.value }
    }

    companion object {
        fun between(full: List<LeaseFormat1>, current: List<LeaseFormat1>): LeasesDeltaFormat1 {
            val change = MapDelta.between(full.associateBy { LeaseId(it.epoch, it.seq) }, current.associateBy { LeaseId(it.epoch, it.seq) })
            return LeasesDeltaFormat1(
                put = change.put.entries.sortedBy { it.key }.map { it.value },
                remove = change.remove.sorted().map { LeaseKeyFormat1(it.epoch, it.seq) },
            )
        }

        private fun requireIdOrder(ids: List<LeaseId>, what: String) = ids.zipWithNext { earlier, later ->
            require(earlier < later) { "the leases $what must be in strictly increasing id order, but $later follows $earlier" }
        }
    }
}
