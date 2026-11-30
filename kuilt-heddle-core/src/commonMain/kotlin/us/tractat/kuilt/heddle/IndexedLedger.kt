package us.tractat.kuilt.heddle

import us.tractat.kuilt.math.Int128

/**
 * What an index needs besides the ledger to place a child: the allocator's own view of it. Its
 * demand decides whether the child is a candidate, its wake offset moves its position, and whether
 * it was last seen asking makes it [CandidateEntry.clocked].
 *
 * The index is kept in step with the ledger by [IndexedLedger.advance] alone, so whatever this
 * answers must not change while an [IndexedLedger] built over it is read. The writers that change
 * these, the wake offsets and the observed demand, updating the index too is #3199's next slice.
 */
internal interface ChildView {
    fun demand(id: AttachmentId): Demand

    fun offsetTicks(id: AttachmentId): Int128

    fun clocked(id: AttachmentId): Boolean
}

/**
 * A ledger value and the [ParentIndex]es kept in step with it (heddle-design §7.3, *Kept in step by
 * identity, not by a list*). The index is a cache, so the danger is a stale one, and two rules turn
 * a stale index into a slow pick, never a wrong one:
 *
 * - [indexAt] answers only when handed **this** [ledger], by identity. Any other value, however
 *   equal, gets `null`, and the caller takes the scan.
 * - [advance] is the one way to move the ledger on, and it updates the index from the edges the
 *   delta names ([EntitlementLedger.namedEdges]), so the index cannot be told of a change that did
 *   not happen, or miss one that did.
 *
 * The constructor is private, so no call site can pair a ledger with an index by hand.
 *
 * Persistent: [advance] and [indexing] return a new carrier and leave this one as it was, sharing
 * every class tree they do not touch, so a fork of an allocator that holds one is `O(1)` in the
 * children.
 */
internal class IndexedLedger private constructor(
    val ledger: EntitlementLedger,
    private val view: ChildView,
    private val parents: Map<GroupId, ParentIndex>,
) {
    /**
     * The index of [parent]'s active children, when [ledger] is the very value this carries and
     * [parent] has been [indexing]; `null` otherwise, and the caller scans.
     */
    fun indexAt(parent: GroupId, ledger: EntitlementLedger): ParentIndex? =
        if (ledger === this.ledger) parents[parent] else null

    /**
     * This carrier with [parent]'s active children indexed, built in one sort per weight class: what
     * a parent's first pick on a restored or reloaded engine pays. Itself when [parent] is already
     * indexed.
     */
    fun indexing(parent: GroupId): IndexedLedger {
        if (parent in parents) return this
        val children = ledger.activeChildren(parent).mapNotNull { childOf(ledger, it) }
        return IndexedLedger(ledger, view, parents + (parent to ParentIndex.of(children)))
    }

    /**
     * [delta] pieced into [ledger], with every indexed parent's index moved by the edges [delta]
     * names: each such edge is put where the new ledger places it, or taken out of a parent it is no
     * longer an active child of. Nothing else is visited.
     */
    fun advance(delta: EntitlementLedger): IndexedLedger {
        val next = ledger.piece(delta)
        if (parents.isEmpty()) return IndexedLedger(next, view, parents)
        val updated = parents.toMutableMap()
        for (edge in delta.namedEdges().sorted()) {
            val placed = next.record(edge)?.parent?.takeIf { it in updated }?.let { parent ->
                next.edge(edge)?.takeIf { next.lifecycle(edge) == Lifecycle.ACTIVE }?.let { childOf(next, it) }?.let { parent to it }
            }
            for (parent in updated.keys.toList()) {
                val index = updated.getValue(parent)
                if (parent != placed?.first && index[edge] != null) updated[parent] = index.remove(edge)
            }
            if (placed != null) updated[placed.first] = updated.getValue(placed.first).put(placed.second)
        }
        return IndexedLedger(next, view, updated)
    }

    private fun childOf(s: EntitlementLedger, summary: EdgeSummary): IndexedChild? {
        val id = summary.attachment
        val edge = policyEdgeOf(s, summary, view.demand(id), view.offsetTicks(id)) ?: return null
        return IndexedChild.of(edge, view.clocked(id))
    }

    companion object {
        /** A carrier of [ledger] with nothing indexed yet. */
        fun of(ledger: EntitlementLedger, view: ChildView): IndexedLedger = IndexedLedger(ledger, view, emptyMap())
    }
}
