package us.tractat.kuilt.heddle

/**
 * The names a [LocalHeddle] lets a lease end at, beyond being a leaf: what its topology declares
 * work can be charged to.
 *
 * Being a leaf is not enough, and the ledger alone cannot say more. A group whose children are all
 * inactive reads as a leaf ([EntitlementLedger.isLeaf]) whether it is a declared lane or a group
 * that simply has nothing attached right now, such as a group with a template before
 * its first child is attached. Only the [Topology] tells the two apart, so the engine keeps one.
 *
 * A group is **leasable** when it is a leaf and this declares it. That one predicate is what
 * [LocalHeddle.acquire] ends a descent at, what lifts a waiting or eligible name into demand, and
 * what [LocalHeddle.admit] and [LocalHeddle.explain] accept; see "What a lease ends at" there.
 */
internal sealed interface Leasable {

    /** Whether a lease may end at [group] when it is a leaf. */
    fun declares(group: GroupId): Boolean

    /**
     * The most leases that may be open beneath [group] at once, or `null` for no ceiling: its
     * node's [Topology.Node.maxConcurrent], or for an attached child, the
     * [Topology.ChildTemplate.maxConcurrent] of the template it is attached under, which caps each
     * child on its own.
     */
    fun ceilingOf(group: GroupId): Long?

    /** Whether any node has a ceiling. When none does, nothing is counted and nothing is filtered. */
    val hasCeilings: Boolean

    /**
     * What [topology] declares: each of its lanes, and each attached child whose template carries no
     * [template][Topology.ChildTemplate.template] of its own. A child under a template is declared by
     * its path alone; whether it is attached is the ledger's to say, and a leaf with no ACTIVE lineage
     * is never reached anyway. An attached child whose template carries a template is a group of
     * attached children, never leasable, even while nothing is attached beneath it and the ledger
     * reads it as a leaf.
     */
    class ByTopology(val topology: Topology) : Leasable {
        private val lanes = HashSet<GroupId>()

        /**
         * The template of each declared group that has one, by its id: what [attachedTemplateOf]
         * reads an attached child's template from without parsing the declared part of its id.
         * Built once from the topology, so it is never written after construction and needs no
         * lock, and it holds one entry per declared group, however many children attach.
         */
        private val templates = HashMap<String, Topology.ChildTemplate>()

        /** The ceiling of each declared group and lane that has one. */
        private val ceilings = HashMap<GroupId, Long>()

        /** Whether any template, nested ones included, sets a ceiling for each child attached under it. */
        private val hasTemplateCeilings: Boolean

        init {
            fun walk(parent: String, nodes: List<Topology.Node>) {
                for (node in nodes) {
                    val id = declaredChildId(parent, node.name)
                    node.maxConcurrent?.let { ceilings[GroupId(id)] = it }
                    when (node) {
                        is Topology.Lane -> lanes += GroupId(id)
                        is Topology.Group -> {
                            node.template?.let { templates[id] = it }
                            walk(id, node.children)
                        }
                    }
                }
            }
            walk(escapeSegment(topology.root), topology.children)
            hasTemplateCeilings = templates.values.any { top -> generateSequence(top) { it.template }.any { it.maxConcurrent != null } }
        }

        /** The template the attached child [group] is attached under, or `null` for any other group. */
        private fun ownTemplate(group: GroupId): Topology.ChildTemplate? = attachedTemplateOf(group) { templates[it] }

        override fun declares(group: GroupId): Boolean =
            group in lanes || ownTemplate(group)?.let { it.template == null } == true

        override fun ceilingOf(group: GroupId): Long? =
            ceilings[group] ?: if (hasTemplateCeilings) ownTemplate(group)?.maxConcurrent else null

        override val hasCeilings: Boolean get() = ceilings.isNotEmpty() || hasTemplateCeilings
    }

    /**
     * Every group: the seam for a hand-built ledger, whose ids no topology prints, and for an engine
     * built over one. A lease then ends at any leaf. Tests only: every public engine has a topology.
     */
    data object EveryGroup : Leasable {
        override fun declares(group: GroupId): Boolean = true

        override fun ceilingOf(group: GroupId): Long? = null

        override val hasCeilings: Boolean get() = false
    }
}

/**
 * Whether a lease can end at [group] in a tree rooted at [root]: a leaf (no ACTIVE child edge)
 * other than the root that [leasable] declares. The one predicate every caller reads, the engine
 * and a [LocalHeddleView] alike; see "What a lease ends at" on [LocalHeddle].
 */
internal fun EntitlementLedger.isLeasable(group: GroupId, root: GroupId, leasable: Leasable): Boolean =
    group != root && isLeaf(group) && leasable.declares(group)

/**
 * Every group of [groups] a lease can end at and a delegation from [root] can reach — leasable,
 * with every edge of its lineage ACTIVE and the lineage ending at [root] — together with every
 * group on those lineages: the lift a demand view, an admission and an explanation all read.
 */
internal fun EntitlementLedger.reachable(groups: Collection<GroupId>, root: GroupId, leasable: Leasable): Set<GroupId> =
    withDelegableLineages(groups.filter { isLeasable(it, root, leasable) }, root)

/** Whether a lease can end at [group] and a delegation reach it: [isLeasable], through ACTIVE edges only. */
internal fun EntitlementLedger.canEndAt(group: GroupId, root: GroupId, leasable: Leasable): Boolean =
    group in reachable(listOf(group), root, leasable)

/**
 * How many of the leases open down [paths] lie beneath each group that has a ceiling: a lease counts
 * once at every group an edge of its path leads to, a draining edge included, since work still
 * running there still runs. Empty when [leasable] declares no ceiling, so an uncapped engine counts
 * nothing. Derived from the open leases on every call, so nothing new is kept or persisted.
 */
internal fun EntitlementLedger.openBeneath(paths: Sequence<List<AttachmentId>>, leasable: Leasable): Map<GroupId, Int> {
    if (!leasable.hasCeilings) return emptyMap()
    val counts = HashMap<GroupId, Int>()
    for (path in paths) {
        for (edge in path) {
            val child = checkNotNull(record(edge)) { "an open lease's path edge ${edge.value} has no record" }.child
            if (leasable.ceilingOf(child) != null) counts[child] = (counts[child] ?: 0) + 1
        }
    }
    return counts
}

/** [open] with [more] added, group by group: the leases a throwaway engine opened beside the ones it started with. */
internal fun Map<GroupId, Int>.plusCounts(more: Map<GroupId, Int>): Map<GroupId, Int> =
    if (more.isEmpty()) this else HashMap(this).also { sum -> for ((group, n) in more) sum[group] = (sum[group] ?: 0) + n }

/**
 * The ceiling [leaf] waits on: the group nearest the root on its lineage that is **at its
 * ceiling**, one whose open leases, as [open] counts them, have reached its [Leasable.ceilingOf], so
 * a ceiling of `0` always holds. `null` when no group on the lineage is, when [leaf] has no lineage,
 * or when [leasable] declares no ceiling. The one test [belowCeilings] and [LocalHeddleView.explain]
 * share, so a leaf the pick drops is the leaf `explain` names a ceiling for.
 */
internal fun EntitlementLedger.ceilingOver(leaf: GroupId, open: Map<GroupId, Int>, leasable: Leasable): WaitExplanation.AtCeiling? {
    if (!leasable.hasCeilings) return null
    for (edge in lineageOf(leaf) ?: return null) {
        val group = checkNotNull(record(edge)) { "lineage edge ${edge.value} has no record" }.child
        val limit = leasable.ceilingOf(group) ?: continue
        if ((open[group] ?: 0) >= limit) return WaitExplanation.AtCeiling(group, limit)
    }
    return null
}

/**
 * [leaves] without every leaf a pick could end at whose lineage meets a group at its ceiling
 * ([ceilingOver]). What a pick filters its eligible set through before it builds its demand views,
 * and never its waiting set: a capped subtree can be picked for nothing, but it still wants its
 * slots, so it stays demanding at its parent (#3835). A [LocalHeddleView]'s `entitlement` and
 * `shareLine` filter their waiting set through it too, so they owe a capped subtree nothing.
 *
 * A name no pick can end at ([canEndAt] from [root]) is kept, capped or not, so the pick and
 * `explain` report it as they would with no ceiling, as `NoLiveLineage`; the demand lift drops it
 * anyway. Returns [leaves] itself when [leasable] declares no ceiling.
 */
internal fun EntitlementLedger.belowCeilings(leaves: Set<GroupId>, open: Map<GroupId, Int>, root: GroupId, leasable: Leasable): Set<GroupId> {
    if (!leasable.hasCeilings) return leaves
    return leaves.filterTo(HashSet()) { leaf -> ceilingOver(leaf, open, leasable) == null || !canEndAt(leaf, root, leasable) }
}
