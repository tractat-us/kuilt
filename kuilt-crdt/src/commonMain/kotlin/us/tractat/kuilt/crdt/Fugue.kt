package us.tractat.kuilt.crdt

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A unique, totally-ordered identity for a single Fugue element.
 *
 * Carries two orthogonal counters:
 * - [lamport] — the total-order tiebreak used by the Fugue tree. Monotonic per
 *   author but **not dense** (the clock jumps to `max(seen) + 1`).
 * - [seq] — a **dense, contiguous per-author delivery counter** (1, 2, 3, …). This
 *   is the key into the causal-stability version vectors used by [Fugue.compact]
 *   (same pattern as [RgaId.seq] for [Rga]). [seq] orders nothing an honest author mints.
 *
 * Total order ([compareTo]): higher [lamport] wins; [replicaId] breaks ties
 * deterministically. [seq] tracks delivery and comes last. It decides only between two ids that
 * share both, which an honest author does not mint (#4743).
 *
 * The special sentinel [HEAD] is the virtual root of the Fugue tree;
 * it sorts before every real id. Its [seq] is `0` (never an author dot).
 *
 * **Wire-format note:** Adding [seq] is a breaking change relative to the pre-#714
 * format. This is intentional and cheap pre-1.0 per the design note
 * (`docs/op-log-crdt-compaction.md`).
 */
@Serializable
public data class FugueId(
    public val lamport: Long,
    public val replicaId: ReplicaId,
    /** Dense per-author delivery counter. Used by causal-stability GC; the last thing [compareTo] looks at. */
    public val seq: Long,
) : Comparable<FugueId> {
    override fun compareTo(other: FugueId): Int {
        val byLamport = lamport.compareTo(other.lamport)
        if (byLamport != 0) return byLamport
        val byReplica = replicaId.value.compareTo(other.replicaId.value)
        return if (byReplica != 0) byReplica else seq.compareTo(other.seq)
    }

    /** This id's causal [Dot] — `(replicaId, seq)`. The key into causal-stability VVs. */
    public val dot: Dot get() = Dot(replicaId, seq)

    public companion object {
        /**
         * Virtual root of the Fugue tree. Sorts before every real [FugueId].
         * Its [seq] is `0` — it is never an author dot.
         */
        public val HEAD: FugueId = FugueId(lamport = Long.MIN_VALUE, replicaId = ReplicaId.Bottom, seq = 0L)
    }
}

/**
 * The side a node occupies relative to its [FugueNode.parent] in the Fugue tree.
 *
 * - [Left] — left child: the node was inserted just after a descendant of [FugueNode.parent].
 *   Left children are traversed before the parent.
 * - [Right] — right child: the node claims the space immediately after [FugueNode.parent].
 *   Right children are traversed after the parent. Only right-side nodes carry a
 *   [FugueNode.rightOrigin].
 */
@Serializable
public enum class FugueSide { Left, Right }

/**
 * Where a [Fugue] element stands: what its [FugueOp.Insert] says about that. It is all that is left of a compacted element.
 *
 * Places are ordered, which decides between two records of one id that disagree (#4743). No honest peer sends those.
 */
public data class FuguePlace(
    /** The tree node this element is a child of. */
    public val parent: FugueId,
    /** The side of [parent] it is on. */
    public val side: FugueSide,
    /** The element that came next when this one was inserted, or `null` at the end of the list and on the left side. */
    public val rightOrigin: FugueId?,
) : Comparable<FuguePlace> {
    override fun compareTo(other: FuguePlace): Int {
        val byParent = parent.compareTo(other.parent)
        if (byParent != 0) return byParent
        val bySide = side.compareTo(other.side)
        return if (bySide != 0) bySide else compareValues(rightOrigin, other.rightOrigin)
    }
}

/**
 * An operation on a [Fugue] sequence.
 *
 * Every operation carries an [id] — the [FugueId] of the element it creates or
 * tombstones. This is the stable sort key used for canonical serialization.
 */
@Serializable
public sealed interface FugueOp<out V> {
    /** The [FugueId] of the element this operation creates or tombstones. */
    public val id: FugueId

    /**
     * Insert [value] with identity [id].
     *
     * The Fugue tree placement is specified by [parent] and [side]:
     * - [parent] is the tree node this element is a child of (not the sequence
     *   left-neighbour — the tree parent is computed from the sequence context
     *   at insert time).
     * - [side] = [FugueSide.Left]: left child of [parent] (inserted after a
     *   descendant of [parent]).
     * - [side] = [FugueSide.Right]: right child of [parent] (inserted into
     *   [parent]'s open right slot). [rightOrigin] records the next element in
     *   the traversal at insert time, used to sort right siblings.
     *
     * [parent] is always lower than [id], which was made once [parent] had been seen (#4722).
     *
     * No honest author mints two inserts with one [id]. If a peer sends them, the element stands where the one
     * with the highest [parent] puts it, then the right one, then the highest [rightOrigin]. If their values
     * differ it is not visible, on any replica, and stays so (#4743). [V] needs value equality for this.
     *
     * @throws IllegalArgumentException if [parent] is not lower than [id], or the [FugueId.seq] of [id]
     *   is below 1.
     */
    @Serializable
    public data class Insert<V>(
        override val id: FugueId,
        public val value: V,
        public val parent: FugueId,
        public val side: FugueSide,
        /** Non-null only when [side] == [FugueSide.Right]. */
        public val rightOrigin: FugueId?,
    ) : FugueOp<V> {
        init {
            requireDotSeq(id.seq)
            requireOlder(id, parent)
        }

        internal fun place(): FuguePlace = FuguePlace(parent, side, rightOrigin)
    }

    /**
     * Tombstone the element with [id].
     *
     * @throws IllegalArgumentException if the [FugueId.seq] of [id] is below 1, as [FugueId.HEAD]'s is.
     */
    @Serializable
    public data class Remove<V>(
        override val id: FugueId,
    ) : FugueOp<V> {
        init {
            requireDotSeq(id.seq)
        }
    }

    /**
     * Records that the elements in [positions] have been garbage-collected from the op-log.
     *
     * An element keeps its place and loses its value. The tree is still built from it, so no visible element
     * moves, whether it named the compacted one before the compaction or arrives after it (#4750).
     *
     * Applying a [Compact] removes every [Insert] and [Remove] op whose id is in
     * [positions].keys. Receiving the same [Compact] twice is idempotent. A [Fugue] keeps one [Compact], with all
     * the places of those it was given: joining is sound because an element's place is fixed when its [Insert] is
     * made.
     *
     * [id] is the sentinel [FugueId.HEAD] — a [Compact] carries no element id of its own
     * but must satisfy the [FugueOp] contract.
     *
     * Every parent is lower than the id it is recorded for, as in the [Insert] it came from. Two that named each
     * other would hang from nothing, and so would all that hangs from them (#4722).
     *
     * @throws IllegalArgumentException if a parent is not lower than its id, or an id's [FugueId.seq] is
     *   below 1.
     */
    @Serializable
    public data class Compact(
        /** Written packed, and sorted, so that equal records have equal bytes (#1978). */
        @Serializable(with = FuguePlacesSerializer::class)
        public val positions: Map<FugueId, FuguePlace>,
    ) : FugueOp<Nothing> {
        override val id: FugueId get() = FugueId.HEAD

        init {
            positions.forEach { (id, place) ->
                requireDotSeq(id.seq)
                requireOlder(id, place.parent)
            }
        }
    }
}

/**
 * In-memory tree node, used during sequence materialisation. Not serialized —
 * built from the op-log by `buildTree()` and thereafter maintained
 * incrementally across local edits via [FugueSeqState] (#1211).
 */
internal class FugueNode(
    val id: FugueId,
    val parent: FugueNode?,
    val side: FugueSide,
    val rightOrigin: FugueNode?,   // non-null only for Right-side nodes
) {
    val leftChildren: MutableList<FugueNode> = mutableListOf()
    val rightChildren: MutableList<FugueNode> = mutableListOf()

    /**
     * The node that follows this one in the depth-first traversal (the
     * materialized sequence), or `null` for the last node. On the HEAD
     * sentinel it points at the first element. Maintained by [FugueSeqState]:
     * a local insert splices the new node in immediately after its left
     * origin.
     */
    var next: FugueNode? = null
}

/**
 * A work item for the iterative (stack-based) sequence traversal in
 * [Fugue.traverseSubtree]. A plain node stack cannot express "emit self between
 * the left and right subtrees", so the traversal is driven by tagged steps.
 */
private sealed interface FugueTraversalStep {
    data class Traverse(val node: FugueNode, val emitSelf: Boolean) : FugueTraversalStep
    data class Emit(val id: FugueId) : FugueTraversalStep
}

/**
 * A Fugue sequence CRDT: an ordered list with a provable **maximal
 * non-interleaving** guarantee for concurrent insertions.
 *
 * **Vs. `Rga`.** `Rga` tracks only a left-origin per element; concurrent
 * runs inserted at the same position can interleave character-by-character.
 * Fugue builds an explicit tree where each element's [FugueOp.Insert.parent]
 * and [FugueOp.Insert.side] determine its tree placement. Depth-first traversal
 * of this tree produces the canonical sequence. Because consecutive inserts from
 * the same replica each become children of the previous element, they form a
 * contiguous chain that cannot interleave with concurrent inserts from other
 * replicas. This is the only sequence CRDT with a formal maximal-non-interleaving
 * proof (Weidner et al., "The Art of the Fugue", arXiv:2305.00583, 2023).
 *
 * **Tree structure.**
 * - The virtual root is [FugueId.HEAD].
 * - Every element N is either a **left child** or **right child** of its [FugueOp.Insert.parent].
 * - **Left children** are traversed before the parent; ordered by [FugueId] ascending
 *   (sender-id order).
 * - **Right children** are traversed after the parent; ordered in reverse [FugueNode.rightOrigin]
 *   sequence order (the right child whose rightOrigin appears later in the sequence
 *   comes first among right siblings — it claims the space closer to the parent).
 * - Traversal is depth-first: leftChildren..., parent, rightChildren...
 *
 * **Convergence.** The "state" is the set of [FugueOp]s. [piece] is idempotent
 * set-union — it satisfies the three lattice laws. Any two replicas that have
 * absorbed the same set of ops produce the same [toList] regardless of delivery
 * order.
 *
 * **Causal-stability GC.** [causalDots] exposes the delivered [Dot]s so the
 * [us.tractat.kuilt.quilter.Quilter] causal-stability machinery can drive
 * compaction. [compact] drops the values and the ops of causally-stable tombstones, and keeps
 * the place of each in a few bytes. So a compaction never moves a visible element (#4750). See
 * `docs/op-log-crdt-compaction.md`.
 *
 * **Performance.** Local [insertAt]/[removeAt] maintain the materialized tree and
 * sequence incrementally ([FugueSeqState], #1211): an append is O(1) tree work
 * instead of the pre-#1211 O(n log n) full tree rebuild per insert (quadratic
 * overall for append-heavy sequences). Remote [apply], [piece], [compact], and
 * deserialization don't thread the incremental state — the next local edit or
 * read rebuilds it once and resumes incremental maintenance.
 *
 * **Serialization.** Use [wireSerializer] rather than the compiler-generated
 * serializer to correctly thread the element-type serializer through the op-log.
 *
 * @param V the element type. Must be serializable for wire transport, and `equals` must compare content, so
 *   that a value equals its decoded copy. Two copies of one element with values that are not equal hide it
 *   (#4743). A `ByteArray` compares by identity and does not work: wrap it in a class that
 *   compares its bytes.
 *
 * @sample us.tractat.kuilt.crdt.sampleFugue
 */
@OptIn(ExperimentalAtomicApi::class)
public class Fugue<V> private constructor(
    internal val ops: Set<FugueOp<V>>,
    /** This replica's current Lamport timestamp (max seen + 1 after any op). */
    public val lamport: Long,
    /** Pre-computed derived caches to avoid rescanning the op-log on every call. */
    private val cache: FugueCache<V>?,
    /**
     * The incrementally-maintained tree + sequence threaded forward by local
     * [insertAt]/[removeAt] (#1211). `null` on the remote/merge/deserialization
     * paths — the next local edit or read rebuilds it once. See [FugueSeqState]
     * for the single-owner steal contract.
     */
    seqState: FugueSeqState? = null,
) : Quilted<Fugue<V>>, OpLogCrdt<FugueId, V, FugueOp<V>> {

    /**
     * Ownership slot for the mutable [FugueSeqState]. Mutating operations
     * *steal* the state (atomic [AtomicReference.exchange] with `null`) and
     * hand it to the instance they produce; reads steal, snapshot, and return
     * it. A caller that finds the slot empty rebuilds from the op-log, so the
     * state is never shared and never observed mid-mutation.
     */
    private val seqStateSlot: AtomicReference<FugueSeqState?> = AtomicReference(seqState)

    // ── Lazy caches ───────────────────────────────────────────────────────────

    /** Every id's insert. When two disagree it is the one that places the element (#4743). */
    private val insertsById: Map<FugueId, FugueOp.Insert<V>> by lazy {
        cache?.insertsById ?: computedInserts.placed
    }

    /** The ids that a [FugueOp.Remove] names, not yet compacted. */
    private val removed: Set<FugueId> by lazy { cache?.removed ?: computeRemoved() }

    /** The ids whose inserts carry different values, not yet compacted; see [InsertsById] (#4743). */
    private val contested: Set<FugueId> by lazy { cache?.contested ?: computedInserts.contested }

    private val computedInserts: InsertsById<FugueId, FugueOp.Insert<V>> by lazy { computeInserts() }

    /**
     * The ids that are not visible: [removed] or [contested].
     *
     * Private, unlike [Rga.tombstones], and deliberately so: that one is public for
     * `WindowPolicy.byCount` in `:kuilt-quilter`, and the windowing path is [Rga]-only — [Fugue]
     * has no `dropWindow` and no floor. See #2326 for the surface a [Fugue]-partitioning consumer
     * would need, of which this is one member.
     */
    private val tombstones: Set<FugueId> by lazy { if (contested.isEmpty()) removed else removed + contested }

    /**
     * All ids that have been garbage-collected by any [FugueOp.Compact] in this op-log.
     *
     * Public for the same reason as [Rga.compactedIds], and the two are deliberately kept at the
     * same visibility: a consumer that partitions the op-log across storage segments needs to know
     * which ids are **suppressed** — already forgotten, so a segment carrying only their ops holds
     * nothing a recovered log would miss. On [Fugue] this set is the whole suppression story rather
     * than half of it: there is no [Rga.compactedBelow] floor here, so every id this replica has
     * forgotten is named by a retained [FugueOp.Compact].
     *
     * **Suppression is not retirability — this set alone must never decide a delete.** A segment
     * may be dropped only if it *also* holds no [FugueOp.Compact] at all. A `Compact` is the only
     * carrier of the "once compacted, always compacted" guarantee for the ids it names, nothing
     * ever prunes one, and a peer that never received the compaction re-admits the purged elements
     * on the next [piece] — so dropping the storage that holds one silently revokes the guarantee.
     * A log keeps all its places in one [FugueOp.Compact], so this set is empty exactly when there is none.
     *
     * **Publishing it adds no information, only an accessor.** The same set is already reachable
     * through the [OpLogCrdt] contract — union the [LogOp.Compact.compactedIds] of every
     * classified op — so a determined consumer could always compute it, at O(ops) per call. This
     * is the cached O(1) form of that walk, which is why exposing it costs no new commitment.
     * For the same reason it stays *here* rather than moving onto [OpLogCrdt]: a second contract
     * member answering a question [OpLogCrdt.classify] already answers would only be a surface
     * the two routes could drift apart on.
     */
    public val compactedIds: Set<FugueId> get() = compactPositions.keys

    /**
     * The one [FugueOp.Compact] of this log, or `null` when nothing has been compacted. [ops] holds it too, and none
     * with no places in it.
     */
    private val compaction: FugueOp.Compact? by lazy { if (cache != null) cache.compaction else compactionOf(ops) }

    /** Where each compacted element stands. */
    private val compactPositions: Map<FugueId, FuguePlace> get() = compaction?.positions.orEmpty()

    /**
     * Ceiling of the [FugueId.seq] seen per [ReplicaId], maintained incrementally.
     * Used by [nextSeqFor] to avoid rescanning the op-log.
     */
    private val maxSeqByReplica: Map<ReplicaId, Long> by lazy {
        cache?.maxSeqByReplica ?: computeMaxSeqByReplica()
    }

    /**
     * Snapshot of the visible (non-tombstoned) [FugueId]s in sequence order,
     * memoized per instance. Steals the [FugueSeqState] (rebuilding it from the
     * op-log if absent), copies its visible list, and returns the state to the
     * slot so a later local edit can still thread it forward.
     */
    private val visibleIds: List<FugueId> by lazy {
        val state = stealOrRebuildSeqState()
        val snapshot = state.visible.toList()
        releaseSeqState(state)
        snapshot
    }

    /** Canonical sorted op list, cached across encodes. Used by [FugueSerializer]. */
    internal val sortedOps: List<FugueOp<V>> by lazy { ops.sortedWith(fugueOpComparator()) }

    // ── Public API ────────────────────────────────────────────────────────────

    /** The current visible (non-tombstoned) elements, in sequence order. */
    public fun toList(): List<V> = visibleIds.map { id -> insertsById.getValue(id).value }

    /** The number of visible elements. */
    public val size: Int get() = visibleIds.size

    /**
     * Insert [value] at visible position [index] (0 = prepend before first
     * visible element).
     *
     * Returns the new [Fugue] state and the [FugueOp.Insert] op to broadcast.
     *
     * Runs on the incremental [FugueSeqState] fast path (#1211): O(1) tree work
     * for an append (amortized — a state rebuild after a remote merge is O(n log n)
     * once), instead of the previous unconditional O(n log n) full tree rebuild
     * per insert. The op minted is bit-identical to the rebuild path's — see
     * [insertOpViaRebuildOracle] and its differential test.
     *
     * @throws IllegalArgumentException if [index] is outside `0..size`.
     * @throws ArithmeticException if the Lamport clock or [replica]'s seq is already at
     *   [Long.MAX_VALUE], as a decoded op-log or a peer's op can leave it (#3417). The next value
     *   would wrap to [Long.MIN_VALUE], the Lamport time of [FugueId.HEAD].
     */
    public fun insertAt(
        replica: ReplicaId,
        index: Int,
        value: V,
    ): Pair<Fugue<V>, FugueOp.Insert<V>> {
        // Both clocks advance before the sequence state is stolen, so a refusal has nothing to hand back.
        val newLamport = nextLamport()
        val id = FugueId(lamport = newLamport, replicaId = replica, seq = nextSeqFor(replica))
        val state = stealOrRebuildSeqState()
        if (index !in 0..state.visible.size) {
            val visibleSize = state.visible.size
            releaseSeqState(state)
            throw IllegalArgumentException("insertAt($index) out of range; visible size is $visibleSize")
        }
        val leftOrigin = state.nodes.getValue(if (index == 0) FugueId.HEAD else state.visible[index - 1])
        val op = buildInsertOpIncremental(id, value, leftOrigin)
        if (op.id in insertsById || op.id in compactedIds) {
            releaseSeqState(state)
            return this to op
        }
        state.applyLocalInsert(op, leftOrigin, index, removed = op.id in tombstones)
        val newCache = FugueCache(
            insertsById = insertsById + (op.id to op),
            removed = removed,
            contested = contested,
            compaction = compaction,
            maxSeqByReplica = maxSeqByReplica + (replica to id.seq),
        )
        return Fugue(ops + op, newLamport, newCache, state) to op
    }

    /**
     * Derive the [FugueOp.Insert] for a new element after [leftOrigin], reading
     * the incrementally-maintained tree instead of a fresh rebuild. Mirrors
     * [buildInsertOp] exactly (differentially pinned against it):
     * - No right children → RIGHT child of [leftOrigin]; its rightOrigin is the next node that does not
     *   descend from [leftOrigin]. With no right children nothing after it does, so that is the traversal
     *   successor [FugueNode.next], or `null` at the end of the list (#4752).
     * - Right children present → LEFT child of the leftmost descendant of the
     *   first right child, which **is** the traversal successor
     *   [FugueNode.next] of [leftOrigin] (the first node emitted after it).
     * - [leftOrigin] is HEAD and has left children ([hasLeftChildrenOfHead]) → LEFT child of [FugueNode.next]
     *   too: the first node of the whole list.
     */
    private fun buildInsertOpIncremental(id: FugueId, value: V, leftOrigin: FugueNode): FugueOp.Insert<V> =
        if (leftOrigin.rightChildren.isEmpty() && !hasLeftChildrenOfHead(leftOrigin)) {
            FugueOp.Insert(id = id, value = value, parent = leftOrigin.id, side = FugueSide.Right, rightOrigin = leftOrigin.next?.id)
        } else {
            val parent = checkNotNull(leftOrigin.next) {
                "Fugue incremental insert: ${leftOrigin.id} has children to insert before but no traversal successor"
            }
            FugueOp.Insert(id = id, value = value, parent = parent.id, side = FugueSide.Left, rightOrigin = null)
        }

    /**
     * Whether [leftOrigin] is HEAD, with left children. HEAD is the one left origin they come after: any other
     * node is read between its left children and its right ones. [insertAt] gives HEAD none, but a left child of an element that
     * has not arrived hangs there, and a new right child of HEAD would be read after it (#4742).
     */
    private fun hasLeftChildrenOfHead(leftOrigin: FugueNode): Boolean =
        leftOrigin.id == FugueId.HEAD && leftOrigin.leftChildren.isNotEmpty()

    private fun nextSeqFor(replica: ReplicaId): Long =
        (maxSeqByReplica[replica] ?: 0L).nextTick { "Fugue seq for $replica" }

    private fun nextLamport(): Long = lamport.nextTick { "Fugue Lamport clock" }

    /**
     * Remove the visible element at [index].
     *
     * Returns the new [Fugue] state and the [FugueOp.Remove] op to broadcast, or
     * `null` if [index] is out of bounds.
     */
    public fun removeAt(index: Int): Pair<Fugue<V>, FugueOp.Remove<V>>? {
        val state = stealOrRebuildSeqState()
        if (index !in state.visible.indices) {
            releaseSeqState(state)
            return null
        }
        // Tombstoning does not change the traversal — only the visible projection.
        val id = state.visible.removeAt(index)
        val op = FugueOp.Remove<V>(id = id)
        val newCache = FugueCache(
            insertsById = insertsById,
            removed = removed + id,
            contested = contested,
            compaction = compaction,
            maxSeqByReplica = maxSeqByReplica,
        )
        return Fugue(ops + op, lamport, newCache, state) to op
    }

    /**
     * Garbage-collect tombstoned elements that are **causally stable** under the
     * eviction-safe causal-stability barrier (same design as [Rga.compact],
     * `docs/op-log-crdt-compaction.md`).
     *
     * A tombstoned element with dot `(r, sᵢ)` is purged iff **all** hold:
     * 1. **Tombstoned, with its insert held** — a [FugueOp.Remove] may arrive before its insert, or
     *    name one that never comes, and there is nothing to purge for it.
     * 2. **Causally stable** — `sᵢ ≤ stableCut[r]`: every live peer has delivered it.
     * 3. **Frontier-complete** — `∀x: delivered[x] ≥ frontierMax[x]`: this replica has
     *    delivered every op below every known frontier.
     *
     * Others may still hang from the element. It keeps its place, so they do too, and so does an insert that names it
     * and is still on its way (#4750). The conditions are for its value: every live peer has had it.
     *
     * Returns the compacted [Fugue] and a [FugueOp.Compact] delta to broadcast to
     * peers, or `null` if no element qualifies (or condition 3 is not yet met).
     *
     * Peers that receive the [FugueOp.Compact] apply it via [apply] or absorb it
     * through [piece] — both paths strip the referenced ops from the log.
     *
     * @param stableCut `S` — elementwise **min** over all live peers' delivered VVs.
     * @param frontierMax `F` — elementwise **max** of the live frontier and any
     *   retained (evicted-peer) frontier; the set of dots known to *exist*.
     * @param delivered this replica's own contiguous delivered VV.
     */
    public fun compact(
        stableCut: VersionVector,
        frontierMax: VersionVector,
        delivered: VersionVector,
    ): Pair<Fugue<V>, FugueOp.Compact>? {
        if (!delivered.dominates(frontierMax)) return null  // condition 3 — frontier-complete
        val gcIds = removed.filter { id -> id in insertsById && stableCut.contains(id.dot) }  // (1) + (2)
        if (gcIds.isEmpty()) return null
        val compactOp = FugueOp.Compact(gcIds.associateWith { id -> insertsById.getValue(id).place() })
        return applyCompact(compactOp) to compactOp
    }

    /**
     * Apply an op received from a remote replica, advancing the Lamport clock. The clock counts the ids in a
     * [FugueOp.Compact] too, since a new element can name one of them.
     *
     * Duplicate delivery is safe — set-union is idempotent.
     */
    public fun apply(op: FugueOp<V>): Fugue<V> = when (op) {
        is FugueOp.Insert -> applyInsert(op, maxOf(lamport, op.id.lamport))
        is FugueOp.Remove -> applyRemove(op)
        is FugueOp.Compact -> applyCompact(op)
    }

    /**
     * The causal [Dot]s this op-log has delivered — one per [FugueOp.Insert] plus
     * one per id in every [FugueOp.Compact].
     *
     * [FugueOp.Remove] mints no dot (it reuses the target insert's id). Including it
     * would over-claim when a Remove arrives before its Insert, prematurely advancing
     * the stable cut (the #275-class hazard, per-Rga reasoning).
     *
     * [FugueOp.Compact] ids re-emit the compacted inserts' dots so the contiguous
     * frontier does not develop holes after GC.
     */
    override fun causalDots(): Set<Dot> = engine<V>().causalDots(ops)

    // ---- OpLogCrdt ----

    /**
     * The ops this replica currently holds — see [OpLogCrdt.operations].
     *
     * A `Sequence` view, deliberately: the concrete collection behind the op-log is not part of
     * the public contract, so it stays free to change.
     *
     * **Not a complete history**, but — unlike [Rga], which also carries an id-less
     * `compactedBelow` floor — every id [Fugue] forgets is named by a retained [FugueOp.Compact],
     * so what was dropped is always recoverable from the log itself.
     */
    override fun operations(): Sequence<FugueOp<V>> = ops.asSequence()

    /** Classify one [FugueOp] — see [OpLogCrdt.classify]. Delegates to the sole classifier. */
    override fun classify(op: FugueOp<V>): LogOp<FugueId> = classifyOp(op)

    /** The causal dot [id] belongs to — see [OpLogCrdt.dotOf]. */
    override fun dotOf(id: FugueId): Dot = id.dot

    /**
     * The canonical `FugueOpSerializer` — see [OpLogCrdt.opSerializer].
     *
     * The op-level counterpart of [wireSerializer], which serializes the whole state. That
     * serializer is `internal`, so this method is the **only** way to reach it: a consumer who
     * could not would reach for the compiler-generated sealed serializer and write bytes outside
     * the golden-vector guarantee.
     */
    override fun opSerializer(vSerializer: KSerializer<V>): KSerializer<FugueOp<V>> =
        Fugue.opSerializer(vSerializer)

    /**
     * Merge two replicas' op-logs. The result is idempotent set-union — both
     * replicas converge to the same [toList] after [piece].
     *
     * Satisfies the [Quilted] lattice laws:
     * - **Idempotent**: `a.piece(a)` converges to `a`
     * - **Commutative**: `a.piece(b)` == `b.piece(a)`
     * - **Associative**: `a.piece(b).piece(c)` == `a.piece(b.piece(c))`
     *
     * Any [FugueOp.Compact] ops in the union are applied eagerly so that Insert/Remove
     * ops already GC'd on one peer do not re-inflate the op-log on merge.
     */
    override fun piece(other: Fugue<V>): Fugue<V> {
        val mergedCompaction = compaction.join(other.compaction)
        val mergedCompactedIds = mergedCompaction?.positions?.keys.orEmpty()
        val mergedInserts = insertsWith(other.insertsById, other.contested)
        val mergedInsertsById = if (mergedCompactedIds.isEmpty()) mergedInserts.placed
            else mergedInserts.placed.filterKeys { it !in mergedCompactedIds }
        val mergedMaxSeq = maxSeqByReplica.mergeMax(other.maxSeqByReplica)
        val mergedLamport = maxOf(lamport, other.lamport)
        val rawUnion = ops + other.ops
        val mergedOps = if (mergedCompaction == null) rawUnion else engine<V>().compacted(rawUnion, mergedCompactedIds, mergedCompaction)
        val newCache = FugueCache(
            insertsById = mergedInsertsById,
            removed = (removed + other.removed).without(mergedCompactedIds),
            contested = mergedInserts.contested.without(mergedCompactedIds),
            compaction = mergedCompaction,
            maxSeqByReplica = mergedMaxSeq,
        )
        return Fugue(mergedOps, mergedLamport, newCache)
    }

    /**
     * Two [Fugue] instances are equal when their op-sets are equal — i.e. they
     * represent the same CRDT state. The [lamport] high-water mark is a clock
     * convenience, not part of the value: two converged replicas may differ in
     * [lamport] if one advanced its clock by observing a duplicate op, so including
     * it in equality would make `a.piece(a) != a` in that case.
     */
    override fun equals(other: Any?): Boolean =
        other is Fugue<*> && ops == other.ops

    override fun hashCode(): Int = ops.hashCode()

    override fun toString(): String = "Fugue(${toList()})"

    // ── Private helpers ───────────────────────────────────────────────────────

    /**
     * Take exclusive ownership of the incremental [FugueSeqState], rebuilding it
     * from the op-log (O(n log n), once) when this instance doesn't hold one —
     * e.g. after a remote [apply], [piece], [compact], or deserialization, or
     * when the state was already handed to a derived instance.
     */
    private fun stealOrRebuildSeqState(): FugueSeqState =
        seqStateSlot.exchange(null) ?: rebuildSeqState()

    /**
     * Return an **unmutated** state to this instance's slot after a read (or a
     * bailed-out mutation). If a concurrent caller already rebuilt and returned
     * one, this state is simply dropped.
     */
    private fun releaseSeqState(state: FugueSeqState) {
        seqStateSlot.compareAndSet(null, state)
    }

    private fun rebuildSeqState(): FugueSeqState {
        val nodes = buildTree()
        val traversal = mutableListOf<FugueId>()
        traverseSubtree(nodes.getValue(FugueId.HEAD), traversal, emitSelf = false)
        return FugueSeqState.from(nodes, traversal, ::isVisible)
    }

    /** Peek at the current [FugueSeqState] handle. Test-only: pins state threading (#1211). */
    internal fun seqStateForTest(): Any? = seqStateSlot.load()

    // ── Test-only differential oracle (#1211) ─────────────────────────────────

    /**
     * Test-only oracle: the rebuild-per-insert [insertAt] op derivation from before
     * #1211, with the case #4742 added. It builds the whole tree, materialises the visible
     * sequence from it, and derives the op via [buildInsertOp]. `internal` purely
     * so a differential test can assert the incremental fast path mints
     * bit-identical ops. Does not mutate or consume the incremental state.
     */
    internal fun insertOpViaRebuildOracle(replica: ReplicaId, index: Int, value: V): FugueOp.Insert<V> {
        val tree = buildTree()
        val visible = visibleSequenceFrom(tree)
        require(index in 0..visible.size) {
            "insertAt($index) out of range; visible size is ${visible.size}"
        }
        val id = FugueId(lamport = nextLamport(), replicaId = replica, seq = nextSeqFor(replica))
        return buildInsertOp(id, value, visible, index, tree)
    }

    private fun visibleSequenceFrom(tree: Map<FugueId, FugueNode>): List<FugueId> {
        val all = mutableListOf<FugueId>()
        tree[FugueId.HEAD]?.let { traverseSubtree(it, all, emitSelf = false) }
        return all.filter(::isVisible)
    }

    private fun isVisible(id: FugueId): Boolean = id in insertsById && id !in tombstones

    /**
     * Build the [FugueOp.Insert] for a new element at [index] in the visible sequence,
     * against a freshly-rebuilt tree. Since #1211 this is only reached through
     * [insertOpViaRebuildOracle] — production inserts use the equivalent (and
     * differentially-pinned) [buildInsertOpIncremental].
     *
     * Following the Fugue tree construction rule:
     * - Find `leftOrigin` = the node at `visible[index-1]` (or HEAD if index=0).
     * - If `leftOrigin` has **no right children** in the current tree: the new node
     *   is a RIGHT child of `leftOrigin`. Its rightOrigin = the next node after
     *   `leftOrigin` in the full (tombstone-inclusive) traversal.
     * - If `leftOrigin` HAS right children: the new node is a LEFT child of
     *   the leftmost descendant of `leftOrigin`'s first right child.
     * - If `leftOrigin` is HEAD and has left children, they come first: the new node is a LEFT
     *   child of HEAD's leftmost descendant.
     */
    private fun buildInsertOp(
        id: FugueId,
        value: V,
        visible: List<FugueId>,
        index: Int,
        tree: Map<FugueId, FugueNode>,
    ): FugueOp.Insert<V> {
        val leftOriginId = if (index == 0) FugueId.HEAD else visible[index - 1]
        val leftOriginNode = tree.getValue(leftOriginId)
        return if (hasLeftChildrenOfHead(leftOriginNode)) {
            FugueOp.Insert(id = id, value = value, parent = leftmostDescendant(leftOriginNode).id, side = FugueSide.Left, rightOrigin = null)
        } else if (leftOriginNode.rightChildren.isEmpty()) {
            val rightOriginId = nextNonDescendantId(leftOriginNode)
            FugueOp.Insert(id = id, value = value, parent = leftOriginId, side = FugueSide.Right, rightOrigin = rightOriginId)
        } else {
            val rightOriginNode = leftmostDescendant(leftOriginNode.rightChildren.first())
            FugueOp.Insert(id = id, value = value, parent = rightOriginNode.id, side = FugueSide.Left, rightOrigin = null)
        }
    }

    private fun applyInsert(op: FugueOp.Insert<V>, newLamport: Long): Fugue<V> {
        if (op.id in compactedIds || op in ops) return this
        val inserts = insertsWith(mapOf(op.id to op), emptySet())
        val newSeq = maxSeqByReplica[op.id.replicaId].let { cur ->
            if (cur == null || op.id.seq > cur) maxSeqByReplica + (op.id.replicaId to op.id.seq)
            else maxSeqByReplica
        }
        val newCache = FugueCache(
            insertsById = inserts.placed,
            removed = removed,
            contested = inserts.contested,
            compaction = compaction,
            maxSeqByReplica = newSeq,
        )
        return Fugue(ops + op, newLamport, newCache)
    }

    private fun applyRemove(op: FugueOp.Remove<V>): Fugue<V> {
        if (op.id in removed || op.id in compactedIds) return this
        val newCache = FugueCache(
            insertsById = insertsById,
            removed = removed + op.id,
            contested = contested,
            compaction = compaction,
            maxSeqByReplica = maxSeqByReplica,
        )
        return Fugue(ops + op, lamport, newCache)
    }

    private fun applyCompact(compactOp: FugueOp.Compact): Fugue<V> {
        val joined = compaction.join(compactOp)
        if (joined === compaction || joined == null) return this
        val gcIds = compactOp.positions.keys
        val newCache = FugueCache(
            insertsById = insertsById - gcIds,
            removed = removed - gcIds,
            contested = contested - gcIds,
            compaction = joined,
            // Folded through the engine, not passed through (#2173) — see [Rga.applyCompact]
            // for the argument. [computeMaxSeqByReplica] folds a `Compact`'s dots through the same
            // [OpLogEngine], so a `Compact` above the local high-water parted the two paths here
            // exactly as it did there; [Fugue] holds no floor, so this is its only such site.
            maxSeqByReplica = engine<V>().foldMaxSeq(maxSeqByReplica, compactOp),
        )
        return Fugue(
            ops = engine<V>().compacted(ops, gcIds, joined),
            lamport = maxOf(lamport, compactOp.positions.keys.maxOf { it.lamport }),
            cache = newCache,
        )
    }

    private fun computeInserts(): InsertsById<FugueId, FugueOp.Insert<V>> =
        insertsById(ops.filterIsInstance<FugueOp.Insert<V>>(), { it.id }, placementOrder) { a, b -> a.value == b.value }

    /** [insertsById] and [contested], with another log's. */
    private fun insertsWith(other: Map<FugueId, FugueOp.Insert<V>>, otherContested: Set<FugueId>): InsertsById<FugueId, FugueOp.Insert<V>> =
        InsertsById(insertsById, contested).plus(other, otherContested, placementOrder) { a, b -> a.value == b.value }

    private fun computeRemoved(): Set<FugueId> =
        ops.filterIsInstance<FugueOp.Remove<V>>()
            .mapTo(mutableSetOf()) { it.id }
            .apply { removeAll(compactedIds) }

    /**
     * Compute the maxSeqByReplica map from the op-log (fallback when no cache is provided).
     * Delegates to the shared [OpLogEngine], which folds in **compacted ids** as well as
     * live [FugueOp.Insert]s so a self-compaction can't regress the per-author high-water
     * and let [nextSeqFor] reuse a seq (same as [Rga] #639 fix).
     */
    private fun computeMaxSeqByReplica(): Map<ReplicaId, Long> = engine<V>().maxSeqByReplica(ops)

    /**
     * Build the in-memory Fugue tree from the current op-log.
     *
     * Returns a map from [FugueId] to [FugueNode], with [FugueId.HEAD] as the virtual root.
     *
     * After construction, each node's [FugueNode.leftChildren] and
     * [FugueNode.rightChildren] are sorted according to the Fugue ordering:
     * - Left children: ascending [FugueId].
     * - Right children: reverse rightOrigin sequence order, breaking ties by
     *   sender-id descending.
     */
    private fun buildTree(): MutableMap<FugueId, FugueNode> {
        val nodes = placeNodes()
        sortChildrenRecursive(nodes.getValue(FugueId.HEAD))
        return nodes
    }

    /**
     * The tree before its children are sorted.
     *
     * A compacted element is in it at the place it had, and [isVisible] leaves it out of the list (#4750). So the tree is the
     * one that there would be if nothing had been thrown away. An element whose parent is nowhere here hangs from HEAD.
     */
    private fun placeNodes(): MutableMap<FugueId, FugueNode> {
        val compacted = compactPositions
        val size = compacted.size + insertsById.size
        val placed = ArrayList<Pair<FugueId, FuguePlace>>(size)
        compacted.mapTo(placed) { (id, place) -> id to place }
        insertsById.values.mapTo(placed) { it.id to it.place() }

        val headNode = FugueNode(id = FugueId.HEAD, parent = null, side = FugueSide.Right, rightOrigin = null)
        val nodes = HashMap<FugueId, FugueNode>(size * 2)
        nodes[FugueId.HEAD] = headNode

        // Sort ascending by id — a parent is always lower than its children,
        // so ascending order guarantees topological order (parent before child).
        // Every sibling list starts out in this order, and ties in later sorts keep it.
        placed.sortBy { it.first }
        for ((id, place) in placed) {
            val parentNode = nodes[place.parent] ?: headNode
            // One that is here but higher than this element has no node yet, and counts as none.
            val rightOriginNode = place.rightOrigin?.let { nodes[it] ?: if (it in insertsById || it in compacted) null else headNode }
            val node = FugueNode(id = id, parent = parentNode, side = place.side, rightOrigin = rightOriginNode)
            nodes[id] = node
            when (place.side) {
                FugueSide.Left -> parentNode.leftChildren.add(node)
                FugueSide.Right -> parentNode.rightChildren.add(node)
            }
        }
        return nodes
    }

    /**
     * Sort each node's children list in-place:
     * - Left children: ascending [FugueId].
     * - Right children: by rightOrigin position in the traversal (ascending =
     *   rightOrigin comes LATER in traversal = reverse order of rightOrigin
     *   sequence position). When rightOriginPositions are equal (e.g., both null/HEAD),
     *   tiebreak by sender-id descending.
     *
     * Right-child ordering is determined by the [isLess] traversal order, mirroring
     * the reference implementation's `insertIntoSiblings` for right children.
     */
    private fun sortChildrenRecursive(node: FugueNode) {
        // Iterative (explicit LIFO stack) so a degenerate single-spine tree — a
        // long append-only chain — cannot overflow the native stack (#1207).
        //
        // The visiting order is part of the result, so do not change it. The right
        // comparator reads the child list where two right origins' branches meet,
        // which can be any list in the tree, sorted already or not. Every replica
        // must have it in the same state. We push rightChildren then leftChildren
        // (each reversed) so a node's left subtree is visited before its right,
        // matching the previous recursive order.
        val stack = ArrayDeque<FugueNode>()
        stack.addLast(node)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            // Left children: ascending FugueId.
            cur.leftChildren.sortWith(compareBy { it.id })
            // Right children: reverse rightOrigin order (later rightOrigin comes first),
            // tiebreak by sender-id descending.
            sortRightChildren(cur)

            for (i in cur.rightChildren.indices.reversed()) stack.addLast(cur.rightChildren[i])
            for (i in cur.leftChildren.indices.reversed()) stack.addLast(cur.leftChildren[i])
        }
    }

    /**
     * Sort [node]'s right children by [rightSiblingComparator], comparing against the unsorted list.
     *
     * The comparator walks the tree to see which of two right origins comes first. When both sit
     * under [node]'s own right children, it reads their places in the list being sorted. [insertAt]
     * never mints such an op, but a peer can send one (#4730). Sorted in place, the list changed under the
     * comparator: the JVM threw, or gave another order than Kotlin/Native. [sortedWith] sorts a
     * copy, so the comparator always sees them by ascending id, which every replica shares.
     */
    private fun sortRightChildren(node: FugueNode) {
        val sorted = node.rightChildren.sortedWith(rightSiblingComparator())
        node.rightChildren.clear()
        node.rightChildren.addAll(sorted)
    }

    /**
     * Comparator for right siblings: node whose rightOrigin comes LATER in the
     * sequence is placed FIRST (it claims space closer to the parent, i.e.,
     * it was inserted "more to the left" relative to its rightOrigin).
     *
     * This mirrors the reference implementation:
     * "Siblings are in order: reverse order of their rightOrigins, breaking ties
     * using lexicographic order on id.sender."
     */
    private fun rightSiblingComparator(): Comparator<FugueNode> = Comparator { a, b ->
        val roA = a.rightOrigin
        val roB = b.rightOrigin
        when {
            // a.ro < b.ro (a's rightOrigin comes earlier) → a comes LATER → b < a
            isRightOriginLess(roA, roB) -> 1
            // b.ro < a.ro → b comes LATER → a < b
            isRightOriginLess(roB, roA) -> -1
            // Same rightOrigin: tiebreak by sender-id descending
            else -> b.id.compareTo(a.id)
        }
    }

    /**
     * Returns true if `a`'s rightOrigin comes before `b`'s rightOrigin in
     * the traversal order.
     * - null rightOrigin means "end of list" = comes after everything.
     * - null < null = false.
     * - non-null < null = true.
     * - For two real nodes, use structural tree comparison (isLess).
     */
    private fun isRightOriginLess(a: FugueNode?, b: FugueNode?): Boolean = when {
        a == b -> false
        a == null -> false   // null = end of list, not less than anything
        b == null -> true    // a (non-null) comes before end-of-list
        else -> isNodeLess(a, b)
    }

    /**
     * Returns true if node `a` comes before node `b` in the depth-first traversal.
     * Uses structural tree comparison (depth-equalise, find common ancestor, compare
     * side + sibling index).
     *
     * Mirrors the reference implementation's `isLess` function.
     */
    private fun isNodeLess(a: FugueNode, b: FugueNode): Boolean {
        val aDepth = treeDepth(a)
        val bDepth = treeDepth(b)
        var aAnc = a
        var bAnc = b
        var lastAncSideOfA = a.side
        var lastAncSideOfB = b.side

        if (aDepth > bDepth) {
            var d = aDepth
            while (d > bDepth) {
                lastAncSideOfA = aAnc.side
                aAnc = aAnc.parent ?: return false
                d--
            }
            if (aAnc === b) return lastAncSideOfA == FugueSide.Left
        }
        if (bDepth > aDepth) {
            var d = bDepth
            while (d > aDepth) {
                lastAncSideOfB = bAnc.side
                bAnc = bAnc.parent ?: return false
                d--
            }
            if (bAnc === a) return lastAncSideOfB == FugueSide.Right
        }

        while (aAnc.parent !== bAnc.parent) {
            lastAncSideOfA = aAnc.side
            lastAncSideOfB = bAnc.side
            aAnc = aAnc.parent ?: break
            bAnc = bAnc.parent ?: break
        }
        if (aAnc.side != bAnc.side) return aAnc.side == FugueSide.Left
        val ancParent = aAnc.parent ?: return false
        val siblings = if (aAnc.side == FugueSide.Left) ancParent.leftChildren else ancParent.rightChildren
        return siblings.indexOf(aAnc) < siblings.indexOf(bAnc)
    }

    private fun treeDepth(node: FugueNode): Int {
        var depth = 0
        var current: FugueNode = node
        while (true) {
            current = current.parent ?: break
            depth++
        }
        return depth
    }

    /**
     * Returns the leftmost descendant of [node] by repeatedly following the first
     * left child. Returns [node] itself if it has no left children.
     */
    private fun leftmostDescendant(node: FugueNode): FugueNode {
        var current = node
        while (current.leftChildren.isNotEmpty()) current = current.leftChildren.first()
        return current
    }

    /**
     * Returns the [FugueId] of the next node after [node] in the depth-first
     * traversal that is NOT a descendant of [node], or null (for HEAD sentinel =
     * "end of list"). [node] has no right children.
     *
     * Only [insertOpViaRebuildOracle] walks the tree for it: [insertAt] reads [FugueNode.next], so each
     * checks the other.
     */
    private fun nextNonDescendantId(node: FugueNode): FugueId? {
        var current = node
        while (true) {
            val parentNode = current.parent ?: break
            val siblings = if (current.side == FugueSide.Left) parentNode.leftChildren else parentNode.rightChildren
            val idx = siblings.indexOf(current)
            if (idx < siblings.size - 1) {
                // The next sibling's subtree immediately follows.
                return leftmostDescendant(siblings[idx + 1]).id
            }
            // If we just finished the left children, the parent itself is next. HEAD is no element: its first right child is.
            if (current.side == FugueSide.Left) {
                if (parentNode.id != FugueId.HEAD) return parentNode.id
                return parentNode.rightChildren.firstOrNull()?.let { leftmostDescendant(it).id }
            }
            current = parentNode
        }
        return null // reached the root, no next element
    }

    /**
     * Materialise the traversal order of [node]'s subtree into [result]:
     * for each node, emit all left children (recursively), then the node itself
     * (unless [emitSelf] is false — the top-level HEAD call), then all right
     * children (recursively). Used by [rebuildSeqState] and [visibleSequenceFrom].
     */
    private fun traverseSubtree(node: FugueNode, result: MutableList<FugueId>, emitSelf: Boolean = true) {
        // Iterative (explicit LIFO stack) so a degenerate single-spine tree — a long
        // append-only chain — cannot overflow the native stack (#1207). Self is emitted
        // BETWEEN the left- and right-child subtrees (and not at all for the top-level
        // HEAD call, which passes emitSelf = false), so a plain node stack won't do:
        // we push tagged steps. To expand Traverse(n, emitSelf) we push, in reverse of
        // the desired pop order, right children (Traverse, emitSelf = true), then
        // Emit(n) if emitSelf, then left children (Traverse, emitSelf = true) — so they
        // pop in left → self → right order, siblings in listed order.
        val stack = ArrayDeque<FugueTraversalStep>()
        stack.addLast(FugueTraversalStep.Traverse(node, emitSelf))
        while (stack.isNotEmpty()) {
            when (val step = stack.removeLast()) {
                is FugueTraversalStep.Emit -> result.add(step.id)
                is FugueTraversalStep.Traverse -> {
                    val n = step.node
                    for (i in n.rightChildren.indices.reversed()) {
                        stack.addLast(FugueTraversalStep.Traverse(n.rightChildren[i], emitSelf = true))
                    }
                    if (step.emitSelf) stack.addLast(FugueTraversalStep.Emit(n.id))
                    for (i in n.leftChildren.indices.reversed()) {
                        stack.addLast(FugueTraversalStep.Traverse(n.leftChildren[i], emitSelf = true))
                    }
                }
            }
        }
    }

    // ── Test-only differential oracle (#1207) ───────────────────────────────
    //
    // Not used by buildTree/rebuildSeqState above (production). Preserves the
    // pre-#1207 *recursive* sort/traverse, but for sharing placeNodes and
    // sortRightChildren (#4730), so a differential test can assert the iterative
    // rewrite produces identical output to this oracle across many randomized
    // trees. Recursion depth here is only ever bounded by the depth of the bushy
    // (not deep-chain) trees such a test generates — never call this against a
    // real, potentially-deep op-log.

    /**
     * Test-only oracle for the materialized sequence ([toList]): rebuilds the
     * Fugue tree and walks it with the pre-#1207 recursive sort/traverse instead
     * of the production iterative rewrite. `internal` purely so a dual-track
     * ordering test can differentially verify the fix.
     */
    internal fun computeSequenceViaRecursiveOracle(): List<V> {
        val tree = buildTreeRecursiveOracle()
        val headNode = tree[FugueId.HEAD] ?: return emptyList()
        val result = mutableListOf<FugueId>()
        traverseSubtreeRecursiveOracle(headNode, result, emitSelf = false)
        return result
            .filter(::isVisible)
            .map { id -> insertsById.getValue(id).value }
    }

    private fun buildTreeRecursiveOracle(): Map<FugueId, FugueNode> {
        val nodes = placeNodes()
        sortChildrenRecursiveOracle(nodes.getValue(FugueId.HEAD))
        return nodes
    }

    private fun sortChildrenRecursiveOracle(node: FugueNode) {
        node.leftChildren.sortWith(compareBy { it.id })
        sortRightChildren(node)
        for (child in node.leftChildren) sortChildrenRecursiveOracle(child)
        for (child in node.rightChildren) sortChildrenRecursiveOracle(child)
    }

    private fun traverseSubtreeRecursiveOracle(
        node: FugueNode,
        result: MutableList<FugueId>,
        emitSelf: Boolean = true,
    ) {
        for (child in node.leftChildren) traverseSubtreeRecursiveOracle(child, result)
        if (emitSelf) result.add(node.id)
        for (child in node.rightChildren) traverseSubtreeRecursiveOracle(child, result)
    }

    public companion object {
        /** Orders two inserts of one id by where they put the element; the higher one places it (#4743). */
        private val placementOrder: Comparator<FugueOp.Insert<*>> = compareBy { it.place() }

        /** The empty sequence with no ops. */
        public fun <V> empty(): Fugue<V> = Fugue(
            ops = emptySet(),
            lamport = 0L,
            cache = FugueCache.empty(),
            seqState = FugueSeqState.empty(),
        )

        /**
         * Package-internal factory for deserialization via [FugueSerializer].
         * Derived state is computed lazily from [ops] on first access. Its [FugueOp.Compact]s are joined into one,
         * and win over the ops they name.
         */
        internal fun <V> fromOps(ops: Set<FugueOp<V>>, lamport: Long): Fugue<V> {
            val compaction = compactionOf(ops)
            val compacted = if (compaction == null) ops.filterTo(mutableSetOf()) { it !is FugueOp.Compact }
                else engine<V>().compacted(ops, compaction.positions.keys, compaction)
            return Fugue(compacted, lamport, cache = null)
        }

        /**
         * Returns a [KSerializer] for [Fugue]`<V>` that correctly threads
         * [vSerializer] through the op-log, avoiding CBOR polymorphism limitations.
         *
         * **Use this instead of a generated serializer** when wiring [Fugue]
         * into a [us.tractat.kuilt.quilter.Quilter] or any transport that needs
         * an explicit element-type serializer.
         *
         * @param vSerializer the [KSerializer] for element type [V].
         */
        public fun <V> wireSerializer(vSerializer: KSerializer<V>): KSerializer<Fugue<V>> =
            FugueSerializer(vSerializer)

        /**
         * The canonical op serializer, without needing a [Fugue] instance — the companion form of
         * [OpLogCrdt.opSerializer].
         *
         * This matters more here than on [Rga]. `RgaOpSerializer` is already public, so an
         * instance-free consumer of that type always had a route; `FugueOpSerializer` is
         * `internal`, so before this the *only* way to canonically encode a [FugueOp] was to hold
         * a replica — and a decoder reading ops back out of storage has bytes and no replica. The
         * workaround was minting an empty [Fugue] purely to obtain a serializer, which is the tell
         * that the codec was never an instance concern.
         *
         * Without it the reachable alternative is the compiler-generated sealed serializer, whose
         * wire format differs (class-discriminator polymorphism rather than the canonical leading
         * `t` tag) and which CBOR cannot encode for a polymorphic element type — bytes outside the
         * golden-vector guarantee, written silently.
         *
         * @param vSerializer the [KSerializer] for element type [V].
         */
        public fun <V> opSerializer(vSerializer: KSerializer<V>): KSerializer<FugueOp<V>> =
            FugueOpSerializer(vSerializer)

        /**
         * The **sole** [FugueOp] → [LogOp] classifier. Both the internal [OpLogEngine] and the
         * public [OpLogCrdt.classify] read it, so the insert/remove-versus-compaction split — a
         * data-loss bug if a consumer gets it wrong — exists in exactly one place.
         */
        private fun <V> classifyOp(op: FugueOp<V>): LogOp<FugueId> = when (op) {
            is FugueOp.Insert -> LogOp.Insert(op.id)
            is FugueOp.Remove -> LogOp.Remove(op.id)
            is FugueOp.Compact -> LogOp.Compact(op.positions.keys)
        }

        /**
         * The shared op-log core (op classification + causal-dot projection) for [Fugue].
         * See [OpLogEngine].
         */
        private fun <V> engine(): OpLogEngine<FugueId, FugueOp<V>> = OpLogEngine(
            view = { classifyOp(it) },
            dotOf = { it.dot },
        )

        /** All the [FugueOp.Compact]s in [ops] as one, or `null` when they hold no places. */
        private fun compactionOf(ops: Set<FugueOp<*>>): FugueOp.Compact? =
            ops.filterIsInstance<FugueOp.Compact>().fold(null as FugueOp.Compact?) { all, next -> all.join(next) }

        /** The places of both, or `null` when there are none. The same instance when the other adds nothing. */
        private fun FugueOp.Compact?.join(other: FugueOp.Compact?): FugueOp.Compact? {
            if (other == null || other.positions.isEmpty()) return this
            if (this == null) return other
            val joined = positions.joinPlaces(other.positions)
            return if (joined === positions) this else if (joined === other.positions) other else FugueOp.Compact(joined)
        }
    }
}

/**
 * Incrementally-maintained derived state for [Fugue], threaded forward across
 * mutations to avoid rescanning the op-log on every operation.
 */
internal data class FugueCache<V>(
    val insertsById: Map<FugueId, FugueOp.Insert<V>>,
    val removed: Set<FugueId>,
    val contested: Set<FugueId>,
    /** The log's one [FugueOp.Compact], or `null` when nothing has been compacted. */
    val compaction: FugueOp.Compact?,
    val maxSeqByReplica: Map<ReplicaId, Long>,
) {
    companion object {
        fun <V> empty(): FugueCache<V> = FugueCache(
            insertsById = emptyMap(),
            removed = emptySet(),
            contested = emptySet(),
            compaction = null,
            maxSeqByReplica = emptyMap(),
        )
    }
}
