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
 * Everything the engine exposes — [purge], [purgeAndRecord], [causalDots],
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
     * Drop every Insert and Remove op whose id is in [gcIds]; keep every Compact op
     * intact. This is the log-trim step shared by `piece`, `compact`, and the
     * remote `Compact`-apply path.
     */
    fun purge(ops: Set<Op>, gcIds: Set<Id>): Set<Op> =
        ops.filterTo(mutableSetOf()) { op ->
            when (val v = view(op)) {
                is LogOp.Insert -> v.id !in gcIds
                is LogOp.Remove -> v.id !in gcIds
                is LogOp.Compact -> true
            }
        }

    /**
     * [purge] the Insert/Remove ops for [gcIds], then add [compactOp] to the log so
     * the compaction is retained and re-applies on a later merge with a peer that
     * hasn't compacted yet.
     */
    fun purgeAndRecord(ops: Set<Op>, gcIds: Set<Id>, compactOp: Op): Set<Op> =
        purge(ops, gcIds) + compactOp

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
 * Order two compaction records by the **full sorted key-list** of their position maps, compared
 * lexicographically and then by length. Shared by `RgaSerializer` and `FugueSerializer`, which both
 * need a deterministic order between several `Compact` ops in one log.
 *
 * A `Compact` op carries no element id of its own, so it cannot be ordered by the id that orders
 * `Insert` and `Remove`. Surviving `Compact` ops on a well-formed replica have **disjoint** key
 * sets — each id is compacted into at most one op — so `keys.minOrNull()` would already be
 * tie-free. Walking the whole sorted key-list instead guards a malformed remote that violates the
 * disjointness invariant, where `minOrNull()` could tie and fall back to set-iteration order: the
 * exact nondeterminism #713 fixed. O(N) in the compacted-id count, and `Compact` ops are rare and
 * small.
 *
 * Reads only `keys.sorted()`, never the maps' iteration order, so it composes with — rather than
 * duplicates — the `CanonicalMapSerializer` that canonicalises the order *within* each map (#1978).
 *
 * **Residual tie.** Two `Compact` ops with equal key-lists but different values compare equal, and
 * [withTiesByEncoding] orders them. That needs a malformed remote — a given id's recorded
 * position is fixed when its `Insert` is created, so two well-formed replicas always agree on it.
 */
internal fun <Id : Comparable<Id>> compareCompactPositions(a: Map<Id, Id>, b: Map<Id, Id>): Int {
    val keysA = a.keys.sorted()
    val keysB = b.keys.sorted()
    val minLen = minOf(keysA.size, keysB.size)
    for (i in 0 until minLen) {
        val cmp = keysA[i].compareTo(keysB[i])
        if (cmp != 0) return cmp
    }
    return keysA.size - keysB.size
}

/**
 * Refuse an op that places [id] by [predecessor] when [predecessor] is not older (#4722). A new id takes
 * a Lamport time above everything its author has seen, so no honest op does. One from a peer could
 * otherwise tie the walk of [nearestPresentAncestor] into a loop.
 */
internal fun <Id : Comparable<Id>> requireOlder(id: Id, predecessor: Id) {
    require(predecessor < id) { "an element's predecessor must have a lower id than the element: $predecessor is not below $id" }
}

/**
 * Chain-walk [positions] from [start] to the nearest ancestor that is still
 * [present] — or the [head] sentinel. This is the positional-reroot resolution
 * shared by [Rga]'s `computeSequence` and [Fugue]'s `buildTree`: when an insert's
 * predecessor/parent has been garbage-collected, its successor reattaches to the
 * GC'd element's own surviving ancestor rather than floating to [head], preserving
 * the relative order of surviving elements across compaction (Rga #293, Fugue #714).
 *
 * [positions] is the union of every [LogOp.Compact] op's recorded position map
 * (`compactPositions`); [present] is the set of live (non-compacted) ids.
 *
 * The walk ends because each step goes to a lower id: a [LogOp.Compact] op cannot be built
 * otherwise ([requireOlder], #4722). It reaches [head] or a present id within O(compacted depth)
 * steps.
 *
 * Pure `Id`-and-`Map<Id, Id>` logic — it needs neither the op-view nor dot adapters,
 * so it lives as a free function beside [OpLogEngine] rather than as a method on it.
 */
internal fun <Id> nearestPresentAncestor(
    start: Id,
    head: Id,
    present: Set<Id>,
    positions: Map<Id, Id>,
): Id {
    var cur = start
    while (cur != head && cur !in present) cur = positions[cur] ?: head
    return cur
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
 * Two records of where compacted elements stood. When they disagree about one id the higher predecessor
 * wins, whichever came first (#4743). Honest records never disagree: an insert's predecessor is fixed.
 */
internal fun <Id : Comparable<Id>> Map<Id, Id>.mergePositions(other: Map<Id, Id>): Map<Id, Id> = mergeMax(other)

/** [mergePositions] over all of [records], in one pass. */
internal fun <Id : Comparable<Id>> highestPositions(records: List<Map<Id, Id>>): Map<Id, Id> {
    val merged = HashMap<Id, Id>()
    for (record in records) {
        for ((id, position) in record) {
            val known = merged[id]
            if (known == null || position > known) merged[id] = position
        }
    }
    return merged
}

/**
 * [this], sorted by [comparator], with every run that [comparator] cannot tell apart sorted by encoding.
 *
 * Two inserts of one id tie, and so do two compaction records of the same ids (#4743). Left in arrival
 * order, they gave equal states different bytes.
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
