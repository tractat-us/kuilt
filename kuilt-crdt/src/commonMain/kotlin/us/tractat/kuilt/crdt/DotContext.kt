package us.tractat.kuilt.crdt

import kotlinx.serialization.Serializable

/**
 * The causal history of a replica: every [Dot] it has ever witnessed, live or
 * already removed. It is the memory that outlives a delete — that is what lets a
 * merge tell "I saw that dot and dropped it on purpose" from "I just haven't
 * seen it yet".
 *
 * Stored compactly: the contiguous prefix per replica is a version vector
 * ([vv]: `replica → highest contiguous seq`), and any non-contiguous dots wait
 * in a [cloud] until the gaps before them fill, at which point they compact into
 * the vector. The cloud is required because kuilt fabrics reorder and duplicate
 * frames, so dots can arrive out of order.
 *
 * It is itself a [Quilted]: [piece] is the join (union of both histories).
 * Equality is canonical — compaction pushes the cloud as far into the vector as
 * possible and drops already-covered dots — so two contexts with the same causal
 * history are structurally equal, which the conformance laws rely on.
 *
 * Serialized by [DotContextSerializer], which emits both [vv] and [cloud] in a
 * canonical sorted order so that two replicas at the same logical state produce
 * identical bytes regardless of delivery order (issue #713).
 */
@Serializable(with = DotContextSerializer::class)
public class DotContext private constructor(
    internal val vv: Map<ReplicaId, Long>,
    internal val cloud: Set<Dot>,
) : Quilted<DotContext> {

    /** True if [dot] has been witnessed — covered by the vector or held in the cloud. */
    public fun contains(dot: Dot): Boolean =
        dot.seq <= (vv[dot.replica] ?: 0L) || dot in cloud

    /**
     * Returns the next [Dot] for [replica] to mint for a new local operation.
     *
     * **Precondition — this context holds every dot [replica] has minted into it.** The
     * returned dot is one past [replica]'s gap-free high-water in *this* context, and
     * nothing else remembers how far [replica] has counted. A context that lacks dots
     * already minted under [replica] reissues them: two independently built contexts
     * both answer `seq = 1`, and so does one restored from a snapshot older than
     * [replica]'s last mint. Every causal CRDT that depends on dot uniqueness ([ORSet],
     * [MVRegister], [ORMap]) then produces wrong results with no runtime error.
     *
     * In practice: thread each object's mutations through that object's one context,
     * and let only one live holder mint for [replica] at a time. [ReplicaId] states
     * when an id may be reused.
     *
     * @throws ArithmeticException if [replica]'s contiguous seq is already [Long.MAX_VALUE], as it
     *   can be in a decoded context (#3417). The next seq would wrap and collide.
     */
    public fun nextDot(replica: ReplicaId): Dot =
        Dot(replica, (vv[replica] ?: 0L).nextTick { "DotContext seq for $replica" })

    /** This history with [dot] witnessed (idempotent; compacts the cloud). */
    public fun add(dot: Dot): DotContext = compact(vv, cloud + dot)

    /** The join: the union of two causal histories. */
    override fun piece(other: DotContext): DotContext = compact(vv.mergeMax(other.vv), cloud + other.cloud)

    override fun equals(other: Any?): Boolean =
        other is DotContext && vv == other.vv && cloud == other.cloud

    override fun hashCode(): Int = 31 * vv.hashCode() + cloud.hashCode()

    override fun toString(): String = "DotContext(vv=$vv, cloud=$cloud)"

    public companion object {
        /** The empty history — nothing witnessed. */
        public val EMPTY: DotContext = DotContext(emptyMap(), emptySet())

        /** A history witnessing exactly [dots]. */
        public fun of(vararg dots: Dot): DotContext = witnessing(dots.asList())

        /**
         * A history witnessing exactly [dots] and nothing else — built in **one pass**.
         *
         * Indistinguishable from folding [add] over the same dots from [EMPTY]: same vector, same
         * cloud, same bytes. What differs is the cost, and the difference is asymptotic rather than
         * constant. [add] normalizes eagerly, so it copies the whole cloud and re-scans it on every
         * call; a run of dots that cannot compact — anything not a contiguous `1, 2, 3…` per
         * replica — therefore grows the cloud to `n` and makes the fold Θ(n²). This groups by
         * replica, sorts once, and walks each replica's run to its contiguous frontier: Θ(n log n),
         * with nothing re-scanned.
         *
         * The non-compacting case is the normal one for a bulk delta, not a corner: [ORSet]'s
         * [ORSet.removeAll] witnesses the live dots of the elements it retires, and a store that has
         * ever evicted or merged holds dots with gaps in them — or a lowest seq far above 1, which
         * strands *every* dot in the cloud. Measured before this existed, the fold over 4,000 such
         * dots took 189 ms and quadrupled on each doubling of `n`.
         *
         * Internal because the dot layer is an implementation detail: callers build a context by
         * mutating a CRDT, not by naming dots. [DotContextTest] pins it against the fold.
         */
        internal fun witnessing(dots: Collection<Dot>): DotContext {
            if (dots.isEmpty()) return EMPTY
            val vv = HashMap<ReplicaId, Long>()
            val cloud = LinkedHashSet<Dot>()
            dots.groupBy { it.replica }.forEach { (replica, ownDots) ->
                val seqs = ownDots.map { it.seq }.sorted()
                // Extend the contiguous prefix while the next seq is already covered (a duplicate)
                // or sits exactly at the frontier — the fixpoint `compact` reaches, in one pass.
                var frontier = 0L
                var index = 0
                while (index < seqs.size && seqs[index] <= frontier + 1L) {
                    frontier = maxOf(frontier, seqs[index])
                    index++
                }
                if (frontier > 0L) vv[replica] = frontier
                // Everything past the first gap stays in the cloud until the gap fills.
                while (index < seqs.size) {
                    cloud += Dot(replica, seqs[index])
                    index++
                }
            }
            return DotContext(vv, cloud)
        }

        /**
         * Reconstruct a [DotContext] directly from its normalized parts, bypassing
         * the public [add] path. Used by [DotContextSerializer] to round-trip the
         * internal representation without re-adding each dot individually.
         *
         * **Precondition:** [vv] and [cloud] must already be in the canonical compact
         * form produced by [compact] — i.e. no cloud dot is covered by the vector, and
         * no cloud dot sits exactly at `vv[replica] + 1` (otherwise compaction would
         * have consumed it). The serializer ensures this because it serializes
         * already-compacted state.
         */
        internal fun fromParts(vv: Map<ReplicaId, Long>, cloud: Set<Dot>): DotContext =
            DotContext(vv, cloud)

        /**
         * Normalize `(vv, cloud)`: drop cloud dots already covered by the vector,
         * and repeatedly extend the vector by any cloud dot that sits exactly at
         * the next contiguous seq, until no more compaction is possible.
         */
        private fun compact(vv: Map<ReplicaId, Long>, cloud: Set<Dot>): DotContext {
            val newVv = HashMap(vv)
            val remaining = cloud.toMutableSet()
            var changed = true
            while (changed) {
                changed = false
                val iterator = remaining.iterator()
                while (iterator.hasNext()) {
                    val dot = iterator.next()
                    val current = newVv[dot.replica] ?: 0L
                    when {
                        dot.seq <= current -> iterator.remove()
                        dot.seq == current + 1L -> {
                            newVv[dot.replica] = dot.seq
                            iterator.remove()
                            changed = true
                        }
                        // else: a gap remains before this dot — keep it in the cloud
                    }
                }
            }
            return DotContext(newVv, remaining)
        }
    }
}
