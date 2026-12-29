package us.tractat.kuilt.crdt

import kotlinx.serialization.KSerializer
import kotlinx.serialization.modules.SerializersModule
import us.tractat.kuilt.crdt.internal.sortedByCanonicalKey

/**
 * How one operation is classified, independent of the concrete op-log CRDT.
 *
 * Both [RgaOp] and [FugueOp] map onto these three shapes: an [Insert] mints a new
 * id (and thus one causal [Dot]); a [Remove] tombstones an existing id and mints no
 * dot (it reuses its target insert's id); a [Compact] records the ids it garbage-
 * collected so the delivered frontier survives the trim.
 *
 * This is what [OpLogCrdt.classify] returns, and the distinction a *write-only archive*
 * turns on: content ops ([Insert], [Remove]) are what an archive keeps, and [Compact] —
 * a record of forgetting, not of content — is what it discards, so an archive can outlive
 * the forgetting of the replica that fed it.
 *
 * The per-variant dot rules above are the ones [Quilted.causalDots] points at rather than
 * restating; its KDoc had them inverted for `Remove` and `Compact` for months (#2176)
 * because it carried its own copy. Change the rule here and that reference follows.
 */
public sealed interface LogOp<out Id> {
    /** An insert that mints [id] — contributes exactly one causal [Dot]. */
    public data class Insert<Id>(val id: Id) : LogOp<Id>

    /** A tombstone of [id]. Contributes no dot (it reuses the insert's id). */
    public data class Remove<Id>(val id: Id) : LogOp<Id>

    /** A compaction record carrying the [compactedIds] it garbage-collected. */
    public data class Compact<Id>(val compactedIds: Set<Id>) : LogOp<Id>
}

/**
 * The shared op-log + causal-stability core behind the op-log CRDTs [Rga] and
 * [Fugue] (see `docs/op-log-crdt-compaction.md`). Both carry a near-identical
 * engine: an op-log whose Insert/Remove/Compact ops are trimmed by a
 * causal-stability barrier, plus a dense per-author delivery counter that must
 * survive garbage collection. This class captures the parts of that engine that
 * are pure functions of the op-log — free of any concrete-type or derived-cache
 * construction — parameterized over the id ([Id]) and op ([Op]) types.
 *
 * The concrete CRDT supplies two adapters:
 * - [view] classifies one [Op] as an [LogOp] (Insert / Remove / Compact).
 * - [dotOf] projects an [Id] to its causal [Dot] `(replica, seq)`.
 *
 * Everything the engine exposes — [compacted], [causalDots],
 * [maxSeqByReplica], [foldMaxSeq] — is defined in terms of those two adapters, so the two
 * CRDTs share one implementation of the delivery-frontier and dense-seq logic (including
 * the GC-survives-a-self-compaction subtlety, #639) rather than duplicating it.
 *
 * The pairing to keep whole is [maxSeqByReplica] and [foldMaxSeq]: a whole-log recompute and
 * the incremental fold a derived cache threads forward. Both route through [deliveredDots], so
 * they cannot disagree; a caller that hand-writes the incremental half instead re-opens #2173.
 *
 * @param Id the element-identity type (`RgaId` / `FugueId`).
 * @param Op the op type (`RgaOp<V>` / `FugueOp<V>`).
 */
internal class OpLogEngine<Id : Any, Op : Any>(
    private val view: (Op) -> LogOp<Id>,
    private val dotOf: (Id) -> Dot,
) {
    /**
     * [ops] without the Insert and Remove ops of [compactedIds], and with [compaction] as its one Compact op. The
     * record stays in the log, so it applies again on a merge with a peer that has not compacted yet.
     */
    fun compacted(ops: Set<Op>, compactedIds: Set<Id>, compaction: Op): Set<Op> {
        val left = ops.filterTo(mutableSetOf()) { op ->
            when (val v = view(op)) {
                is LogOp.Insert -> v.id !in compactedIds
                is LogOp.Remove -> v.id !in compactedIds
                is LogOp.Compact -> false
            }
        }
        left += compaction
        return left
    }

    /**
     * The causal [Dot]s this op-log has delivered: every `Insert`'s own dot plus
     * every dot recorded in a `Compact` op. A `Remove` contributes nothing (it
     * reuses its target insert's id and mints no dot). Re-emitting the compacted
     * dots keeps the contiguous delivered frontier gap-free across GC.
     */
    fun causalDots(ops: Set<Op>): Set<Dot> =
        ops.asSequence().flatMap { deliveredDots(it) }.toSet()

    /**
     * Highest dense per-author `seq` seen in [ops], folding in **compacted** ids as
     * well as live inserts. A self-compaction purges a replica's own `Insert` from
     * the log, so scanning only surviving inserts would regress the per-author
     * high-water and let a minted seq be reused (#639); the compacted ids survive in
     * the retained `Compact` op's recorded dots, so the true high-water is recoverable.
     */
    fun maxSeqByReplica(ops: Set<Op>): Map<ReplicaId, Long> {
        val result = mutableMapOf<ReplicaId, Long>()
        for (op in ops) {
            for (dot in deliveredDots(op)) {
                val current = result[dot.replica]
                if (current == null || dot.seq > current) result[dot.replica] = dot.seq
            }
        }
        return result
    }

    /**
     * [base] raised to dominate every dot [op] delivers — the **incremental** counterpart of
     * [maxSeqByReplica], over one op instead of a whole log. Returns [base] itself when nothing
     * rises, so an op that delivers no dot costs no allocation.
     *
     * It exists so the two halves cannot drift. A derived cache threaded forward across a
     * mutation and a map recomputed from the op-log have to report the same high-water, and the
     * only way to *guarantee* that is for both to fold through the same [deliveredDots]; a cache
     * site that hand-writes the fold agrees only for as long as someone keeps the two in step.
     *
     * That is #2173 exactly, and it landed at the one arm where [deliveredDots] is non-trivial:
     * a [LogOp.Compact] delivers **its recorded ids'** dots rather than one dot of its own, and
     * both op-log CRDTs' compact-apply passed the map through untouched. A `Compact` whose dots
     * sat above the local high-water then left the threaded cache low while a recompute — which
     * every wire decode performs — read it high, so two states that compare **equal** disagreed
     * about the next seq to mint (the #639 re-mint class, through the cache rather than the
     * floor). The Insert and Remove arms were right by luck: one dot, and none.
     */
    fun foldMaxSeq(base: Map<ReplicaId, Long>, op: Op): Map<ReplicaId, Long> {
        var result = base
        for (dot in deliveredDots(op)) {
            val current = result[dot.replica]
            if (current == null || dot.seq > current) result = result + (dot.replica to dot.seq)
        }
        return result
    }

    /** The causal dots one op contributes to the delivered frontier and the seq high-water. */
    private fun deliveredDots(op: Op): Sequence<Dot> =
        when (val v = view(op)) {
            is LogOp.Insert -> sequenceOf(dotOf(v.id))
            is LogOp.Compact -> v.compactedIds.asSequence().map(dotOf)
            is LogOp.Remove -> emptySequence()
        }
}

/**
 * Refuse an op that places [id] by [predecessor] when [predecessor] is not older (#4722). A new id takes
 * a Lamport time above everything its author has seen, so no honest op does. One from a peer could
 * otherwise tie the elements into a loop that hangs from nothing.
 */
internal fun <Id : Comparable<Id>> requireOlder(id: Id, predecessor: Id) {
    require(predecessor < id) { "an element's predecessor must have a lower id than the element: $predecessor is not below $id" }
}

/**
 * The inserts of an op-log, one for each id, and the ids whose inserts carry different values (#4743).
 *
 * An honest author mints an id once. A faulty peer can send two inserts of one id, and every replica has to
 * settle that alone, from the ops and not from the order they came in. So [placed] holds the insert that
 * places the element, the highest by the caller's order. The values have no order: neither [Rga] nor [Fugue]
 * asks its element type for one or holds a serializer to make one. Any choice between them would follow
 * arrival, and replicas would part. So an id in [contested] shows none.
 *
 * It stays so. Nothing here removes a contested id, since `removeAt` reaches visible elements only and
 * `compact` collects removed ones. Only a window drop of an [Rga] forgets it.
 *
 * [plus] is associative, commutative and idempotent in both parts, up to the value of a contested insert.
 */
internal class InsertsById<Id, Op>(val placed: Map<Id, Op>, val contested: Set<Id>) {

    /** Both logs' inserts. [placement] orders two inserts of one id by everything but their value. */
    inline fun plus(
        other: Map<Id, Op>,
        otherContested: Set<Id>,
        placement: Comparator<in Op>,
        sameValue: (Op, Op) -> Boolean,
    ): InsertsById<Id, Op> {
        if (other.isEmpty()) return this
        val merged = LinkedHashMap(placed)
        val split = LinkedHashSet<Id>()
        for ((id, theirs) in other) {
            val mine = merged[id]
            if (mine == null) {
                merged[id] = theirs
            } else if (mine !== theirs) {
                if (!sameValue(mine, theirs)) split += id
                if (placement.compare(theirs, mine) > 0) merged[id] = theirs
            }
        }
        val known = if (otherContested.isEmpty()) contested else contested + otherContested
        return InsertsById(merged, if (split.isEmpty()) known else known + split)
    }
}

/** [InsertsById] of one log's [inserts]. */
internal inline fun <Id, Op> insertsById(
    inserts: List<Op>,
    idOf: (Op) -> Id,
    placement: Comparator<in Op>,
    sameValue: (Op, Op) -> Boolean,
): InsertsById<Id, Op> {
    val placed = LinkedHashMap<Id, Op>()
    val contested = LinkedHashSet<Id>()
    for (op in inserts) {
        val id = idOf(op)
        val mine = placed[id]
        if (mine != null && !sameValue(mine, op)) contested += id
        if (mine == null || placement.compare(op, mine) > 0) placed[id] = op
    }
    return InsertsById(placed, contested)
}

/** [this] with nothing of [ids] in it. */
internal fun <Id> Set<Id>.without(ids: Set<Id>): Set<Id> =
    if (ids.isEmpty() || isEmpty()) this else filterTo(mutableSetOf()) { it !in ids }

/**
 * [records] of where compacted elements stand, as one. When two disagree about an id, the place that is higher by [order] wins,
 * whichever came first (#4743). Honest records never disagree: an insert's place is fixed.
 *
 * It takes time in proportion to what the records hold. A log from before 0.8 has one for each compaction.
 */
internal fun <Id, P> joinPlaces(records: List<Map<Id, P>>, order: Comparator<in P>): Map<Id, P> {
    val all = LinkedHashMap<Id, P>()
    for (record in records) {
        for ((id, place) in record) if (order.isHigher(place, all[id])) all[id] = place
    }
    return all
}

/** [joinPlaces] of two. Returns the one that has all of the other, if there is one. */
internal fun <Id, P> Map<Id, P>.joinPlaces(other: Map<Id, P>, order: Comparator<in P>): Map<Id, P> {
    val (large, small) = if (size >= other.size) this to other else other to this
    val changed = small.filter { (id, place) -> order.isHigher(place, large[id]) }
    return if (changed.isEmpty()) large else large + changed
}

private fun <P> Comparator<in P>.isHigher(place: P, held: P?): Boolean = held == null || compare(place, held) > 0

/**
 * [this], sorted by [comparator], with every run that [comparator] cannot tell apart sorted by encoding.
 *
 * Two inserts of one id tie (#4743). Left in arrival order, they gave equal states different bytes.
 */
internal fun <Op> List<Op>.withTiesByEncoding(
    comparator: Comparator<in Op>,
    serializer: KSerializer<Op>,
    module: SerializersModule,
): List<Op> {
    if ((1 until size).none { comparator.compare(this[it - 1], this[it]) == 0 }) return this
    val result = ArrayList<Op>(size)
    var start = 0
    while (start < size) {
        var end = start + 1
        while (end < size && comparator.compare(this[start], this[end]) == 0) end++
        val run = subList(start, end)
        result += if (run.size == 1) run else run.sortedByCanonicalKey(serializer, module)
        start = end
    }
    return result
}
