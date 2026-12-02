package us.tractat.kuilt.heddle

import us.tractat.kuilt.math.Int128

/**
 * What an index needs besides the ledger to place a child: the allocator's own view of it. Its wake
 * offset moves its position, and whether the allocator last observed it asking makes it a candidate
 * and [CandidateEntry.clocked] at once. After a step the two sets are one: the step observes every
 * child it reads, so a child is last seen asking exactly when the step's demand has it demanding.
 *
 * The index is kept in step with the ledger by [IndexedLedger.advance], and with this view by
 * [IndexedLedger.refresh], which every writer of an offset or an observation calls on the child it
 * wrote ([FairShareAllocator]). A view that changes without that call leaves the index stale.
 */
internal interface ChildView {
    fun offsetTicks(id: AttachmentId): Int128

    fun asking(id: AttachmentId): Boolean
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
     *
     * @throws ArithmeticException as [advance] does.
     */
    fun indexing(parent: GroupId): IndexedLedger {
        if (parent in parents) return this
        val children = ledger.activeChildren(parent).mapNotNull { childOf(ledger, it) }
        return IndexedLedger(ledger, view, parents + (parent to ParentIndex.of(children)))
    }

    /**
     * [delta] pieced into [ledger], with every indexed parent's index moved by the edges [delta]
     * names ([refresh]). Nothing else is visited.
     *
     * @throws ArithmeticException when a named child's position leaves 128 bits, where the scan
     *   refuses the step; the caller drops the index rather than the call.
     */
    fun advance(delta: EntitlementLedger): IndexedLedger {
        val next = IndexedLedger(ledger.piece(delta), view, parents)
        if (parents.isEmpty()) return next
        return next.refreshAll(delta.namedEdges().sorted(), previous = ledger)
    }

    /**
     * This carrier with [edge] put where [ledger] and the view now place it, or taken out of the index
     * it no longer belongs in: what a writer of [edge]'s offset or observation calls. Itself when
     * no indexed parent holds [edge] or could.
     *
     * @throws ArithmeticException as [advance] does.
     */
    fun refresh(edge: AttachmentId): IndexedLedger = if (parents.isEmpty()) this else refreshAll(listOf(edge), previous = ledger)

    /** This carrier reading [view] for every later [refresh]: the same index, for an allocator's fork or trial. */
    fun over(view: ChildView): IndexedLedger = IndexedLedger(ledger, view, parents)

    /**
     * Each of [edges] re-placed. An edge's parent is its record's, which never changes while the
     * record is whole, so the only indexes that can hold it are the parent [previous] names and the
     * parent [ledger] names: two lookups an edge, not one per indexed parent.
     */
    private fun refreshAll(edges: List<AttachmentId>, previous: EntitlementLedger): IndexedLedger {
        val updated = parents.toMutableMap()
        for (edge in edges) {
            val now = ledger.record(edge)?.parent
            val placed = now?.takeIf { it in updated }?.let { parent ->
                ledger.edge(edge)?.takeIf { ledger.lifecycle(edge) == Lifecycle.ACTIVE }?.let { childOf(ledger, it) }
            }
            val was = previous.record(edge)?.parent
            for (parent in setOfNotNull(was, now)) {
                val index = updated[parent] ?: continue
                if (index[edge] != null && !(parent == now && placed != null)) updated[parent] = index.remove(edge)
            }
            if (placed != null && now != null) updated[now] = updated.getValue(now).put(placed)
        }
        return IndexedLedger(ledger, view, updated)
    }

    /** Whether [parent] is indexed. */
    fun indexes(parent: GroupId): Boolean = parent in parents

    /** Every indexed parent, sorted: what a check rebuilds and compares. */
    fun indexedParents(): List<GroupId> = parents.keys.sorted()

    private fun childOf(s: EntitlementLedger, summary: EdgeSummary): IndexedChild? {
        val id = summary.attachment
        val edge = policyEdgeOf(s, summary, { Demand.NONE }, view.offsetTicks(id)) ?: return null
        return IndexedChild.observed(edge, view.asking(id))
    }

    companion object {
        /** A carrier of [ledger] with nothing indexed yet. */
        fun of(ledger: EntitlementLedger, view: ChildView): IndexedLedger = IndexedLedger(ledger, view, emptyMap())
    }
}
