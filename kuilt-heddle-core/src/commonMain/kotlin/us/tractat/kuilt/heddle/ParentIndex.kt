package us.tractat.kuilt.heddle

import us.tractat.kuilt.math.Int128

/**
 * One active child of a parent as its [ParentIndex] holds it: its weight, which names its class,
 * and its entry in that class's [CandidateTree].
 */
internal class IndexedChild(val weight: Weight, val entry: CandidateEntry, val nearTop: Boolean = false) {
    val id: AttachmentId get() = entry.key.id

    override fun equals(other: Any?): Boolean = other is IndexedChild && weight == other.weight && entry == other.entry && nearTop == other.nearTop

    override fun hashCode(): Int = 31 * (31 * weight.hashCode() + entry.hashCode()) + nearTop.hashCode()

    override fun toString(): String = "IndexedChild($weight, $entry${if (nearTop) ", near the top" else ""})"

    companion object {
        /**
         * [edge] as the index holds it: at its effective position, a candidate when it is seated and
         * demanding ([HeddlePolicy.isDemanding]), and [clocked] as the caller observed it.
         */
        fun of(edge: PolicyEdge, clocked: Boolean): IndexedChild = IndexedChild(
            edge.record.weight,
            CandidateEntry(
                CandidateKey(HeddlePolicy.effectiveTicksWide(edge), edge.record.id),
                candidate = edge.gauge != null && HeddlePolicy.isDemanding(edge),
                clocked = edge.gauge != null && clocked,
            ),
        )

        /**
         * [edge] as an allocator's carrier holds it: at its effective position, and a candidate and
         * clocked both when it is seated and the allocator last observed it [asking] ([ChildView]).
         * [nearTop] when its outstanding is within [LocalHeddle.MAX_RESERVATION] of `Long.MAX_VALUE`,
         * where its own need can trim a grant below every sibling's (#3707), so a pick that assumes
         * one grant for every candidate does not hold.
         */
        fun observed(edge: PolicyEdge, asking: Boolean): IndexedChild {
            val counted = edge.gauge != null && asking
            return IndexedChild(
                edge.record.weight,
                CandidateEntry(CandidateKey(HeddlePolicy.effectiveTicksWide(edge), edge.record.id), candidate = counted, clocked = counted),
                nearTop = edge.summary.outstanding > Long.MAX_VALUE - LocalHeddle.MAX_RESERVATION,
            )
        }
    }
}

/** One weight's children under a parent: never empty inside a [ParentIndex]. */
internal class WeightClass(val weight: Weight, val tree: CandidateTree)

/**
 * What an index read answers: the value, or that the parent's load is past [LOAD_GUARD], where the
 * index has nothing to say and the caller takes the scan (heddle-design §7.3, *Exact and
 * deterministic*).
 */
internal sealed interface IndexRead<out T> {
    class Exact<T>(val value: T) : IndexRead<T>

    data object Scan : IndexRead<Nothing>
}

/**
 * The active children of one parent, in weight classes ordered by weight, each a [CandidateTree]
 * keyed on `(effective position, id)`, with every child also found by its id (heddle-design §7.3,
 * *The index*). It answers the reads a step and a pick take at that parent from the classes' sums
 * and heads, `O(K)` or `O(K log n)` for `K` distinct weights, where the scan passes every child.
 *
 * Persistent, as [CandidateTree] is: an update copies the path it touches and shares the rest, and
 * an older index is never changed. Exact: no read here rounds, and each forms the value the scan
 * forms, on the same numbers.
 *
 * Kept in step with a ledger by [IndexedLedger]. The allocator's pick reads it
 * ([FairShareAllocator.pickChildStep]); the step before the pick still scans.
 */
internal class ParentIndex private constructor(
    /** The classes, by weight, ascending; no class is empty. */
    val classes: List<WeightClass>,
    private val byId: IdMap<IndexedChild>,
    /** How many children are [IndexedChild.nearTop]: while any is, [pick]'s one grant may not hold for all. */
    val nearTop: Int,
) {
    /** The number of children. */
    val size: Int get() = byId.size

    /** Every child, summed across classes through [SubtreeSums.plus], so the load saturates as one total. */
    val sums: SubtreeSums get() = classes.fold(SubtreeSums.EMPTY) { acc, c -> acc + c.tree.sums }

    /** The child [id], or `null` when it is not in the index. */
    operator fun get(id: AttachmentId): IndexedChild? = byId[id]

    /** Every child, in id order. */
    fun children(): List<IndexedChild> = byId.values()

    /** This index with [child] in it, replacing whatever was held under its id: a move, a change of flags or of class. */
    fun put(child: IndexedChild): ParentIndex {
        val old = byId[child.id]
        val without = if (old == null) classes else classes.without(old)
        return ParentIndex(without.with(child), byId.put(child.id, child), nearTop - old.nearCount() + child.nearCount())
    }

    /**
     * Walks the whole index and lists what is wrong: classes out of weight order or empty, a class
     * tree's own [CandidateTree.checkInvariants], the id map's [IdMap.checkInvariants], and a child
     * the id map holds that its class does not, or the other way round. Empty for a sound index. A
     * check for tests.
     */
    fun checkInvariants(): List<String> = buildList {
        classes.zipWithNext { a, b -> if (a.weight >= b.weight) add("class ${a.weight} is not before ${b.weight}") }
        for (c in classes) {
            if (c.tree.size == 0) add("class ${c.weight} is empty")
            c.tree.checkInvariants().forEach { add("class ${c.weight}: $it") }
        }
        addAll(byId.checkInvariants())
        val held = classes.sumOf { it.tree.size }
        if (held != byId.size) add("the classes hold $held children and the id map ${byId.size}")
        val near = byId.values().count { it.nearTop }
        if (near != nearTop) add("$near children are near the top and the count says $nearTop")
        for (child in byId.values()) {
            val tree = classes.firstOrNull { it.weight == child.weight }?.tree
            if (tree?.get(child.entry.key) != child.entry) add("${child.id.value} is in the id map and not in class ${child.weight}")
        }
    }

    /** This index without the child [id]. Throws when it is not there. */
    fun remove(id: AttachmentId): ParentIndex {
        val old = requireNotNull(byId[id]) { "no child ${id.value} in the index" }
        return ParentIndex(classes.without(old), byId.remove(id), nearTop - old.nearCount())
    }

    /**
     * Whether the children's load, every `|position|` summed, is at most [POSITION_LIMIT]: the scan's
     * [loadFits] over every child. Exact at any load, since a load past the guard is past the limit.
     */
    fun loadFits(): Boolean = when (val p = sums.positions) {
        is PositionSums.Bounded -> p.load <= POSITION_LIMIT
        PositionSums.Beyond -> false
    }

    /**
     * The weighted mean over the candidates, `Σp / (G · Σw)`: the `V` a pick reads when every
     * candidate asks for the same grant. `null` when there is no candidate.
     *
     * @throws ArithmeticException where [VirtualTime.mean] throws on `L` or `S`.
     */
    fun mean(): IndexRead<VirtualTime?> = meanExcluding(emptyList())

    /**
     * The front every one of [joiners] is seated at or clamped to: the mean over the candidates
     * that are not joining, or, when none is left, the furthest-ahead child of all, the joiners
     * included (`FairShareAllocator.joinFront`). The candidates leave out every unseated child by
     * construction, so [joiners] need name only the seated ones for the two to agree; naming an
     * unseated child, or one that is not a candidate, changes nothing. A set, as the scan's is, so
     * no joiner's term can be taken out twice. Throws when the index is empty.
     *
     * @throws ArithmeticException where [VirtualTime.mean] throws on `L` or `S`.
     */
    fun joinFront(joiners: Set<AttachmentId>): IndexRead<VirtualTime> {
        check(size > 0) { "a front over no children" }
        val excluded = joiners.mapNotNull { byId[it] }.filter { it.entry.candidate }
        return when (val mean = meanExcluding(excluded)) {
            IndexRead.Scan -> IndexRead.Scan
            is IndexRead.Exact -> IndexRead.Exact(mean.value ?: furthestAhead())
        }
    }

    /** The furthest-ahead child, candidate or not, as its own virtual time: each class's last, compared across classes. */
    fun furthestAhead(): VirtualTime {
        var top: WeightClass? = null
        var topPosition = Int128.ZERO
        for (c in classes) {
            val last = checkNotNull(c.tree.last()).key.position
            val t = top
            if (t == null || compareVirtualWide(last, c.weight, topPosition, t.weight) > 0) {
                top = c
                topPosition = last
            }
        }
        return VirtualTime.of(topPosition, checkNotNull(top) { "no child to be furthest ahead" }.weight)
    }

    /**
     * The pick when every candidate asks for [quantum]: the least `(deadline, id)` over the
     * eligible class heads, each class's first candidate, eligible when [v] admits it (heddle-design
     * §7.3, *The observation the index rests on*). `null` when there is no candidate. Read only
     * while the load fits [POSITION_LIMIT], where every deadline `p + quantum · G` fits 128 bits.
     *
     * @throws IllegalStateException when no class head is eligible: step 3's assertion, as
     *   [HeddlePolicy.pick] makes it.
     */
    fun pick(v: VirtualTime, quantum: Long): IndexRead<AttachmentId?> {
        if (!loadFits()) return IndexRead.Scan
        val step = Int128.of(ticksOf(quantum))
        var best: CandidateEntry? = null
        var bestWeight = Weight.ONE
        var heads = 0
        for (c in classes) {
            val head = c.tree.firstCandidate() ?: continue
            heads++
            if (!v.admits(head.key.position, c.weight)) continue
            val b = best
            if (b == null || deadlineThenId(head, c.weight, b, bestWeight, step) < 0) {
                best = head
                bestWeight = c.weight
            }
        }
        check(heads == 0 || best != null) {
            "no eligible class head at V=$v: min(ev) ≤ V is a theorem of the candidates' weighted mean, so this is a policy bug"
        }
        return IndexRead.Exact(best?.key?.id)
    }

    /** The candidates' mean with [excluded]'s terms left out; `null` when none is left. */
    private fun meanExcluding(excluded: List<IndexedChild>): IndexRead<VirtualTime?> {
        val counts = classes.map { c -> c.weight to c.tree.sums.candidates - excluded.count { it.weight == c.weight } }
        if (counts.all { it.second == 0 }) return IndexRead.Exact(null)
        val positions = sums.positions as? PositionSums.Bounded ?: return IndexRead.Scan
        // Every partial sum is at most the load in size, so no order of these leaves 128 bits.
        val sum = excluded.fold(positions.candidatePositions) { acc, child -> acc - child.entry.key.position }
        return IndexRead.Exact(meanOf(counts, sum))
    }

    companion object {
        val EMPTY: ParentIndex = ParentIndex(emptyList(), IdMap.empty(), nearTop = 0)

        private fun IndexedChild?.nearCount(): Int = if (this?.nearTop == true) 1 else 0

        /** An index of [children], built in one sort per class. Throws when two share an id. */
        fun of(children: Collection<IndexedChild>): ParentIndex {
            var byId = IdMap.empty<IndexedChild>()
            for (child in children) {
                require(byId[child.id] == null) { "two children named ${child.id.value}" }
                byId = byId.put(child.id, child)
            }
            val classes = children.groupBy { it.weight }
                .map { (w, members) -> WeightClass(w, CandidateTree.of(members.map { it.entry })) }
                .sortedBy { it.weight }
            return ParentIndex(classes, byId, children.count { it.nearTop })
        }

        /**
         * `Σp / (G · Σw)` with `Σw = S / L`, formed from the classes as [VirtualTime.mean] forms it
         * from the children: `L` the least common multiple of the counted classes' denominators, and
         * `S = Σ cₖ · nₖ · L / dₖ`. A least common multiple does not depend on order or repeats, and
         * `S`'s terms are all positive, so each leaves `Long` exactly when the scan's fold does.
         */
        internal fun meanOf(counts: List<Pair<Weight, Int>>, sum: Int128): VirtualTime {
            var l = 1L
            for ((w, c) in counts) if (c > 0) l = checkedMul(l / gcdOf(l, w.denominator), w.denominator)
            var s = 0L
            for ((w, c) in counts) if (c > 0) s = checkedAdd(s, checkedMul(c.toLong(), checkedMul(w.numerator, l / w.denominator)))
            return VirtualTime(sum, s, l)
        }

        private fun deadlineThenId(a: CandidateEntry, wa: Weight, b: CandidateEntry, wb: Weight, step: Int128): Int {
            val byDeadline = compareVirtualWide(a.key.position + step, wa, b.key.position + step, wb)
            return if (byDeadline != 0) byDeadline else a.key.id.compareTo(b.key.id)
        }

        private fun List<WeightClass>.without(child: IndexedChild): List<WeightClass> = mapNotNull { c ->
            if (c.weight != child.weight) {
                c
            } else {
                val tree = c.tree.remove(child.entry.key)
                if (tree.size == 0) null else WeightClass(c.weight, tree)
            }
        }

        private fun List<WeightClass>.with(child: IndexedChild): List<WeightClass> {
            val at = indexOfFirst { it.weight >= child.weight }
            return when {
                at < 0 -> this + WeightClass(child.weight, CandidateTree.EMPTY.insert(child.entry))
                this[at].weight == child.weight ->
                    toMutableList().also { it[at] = WeightClass(child.weight, this[at].tree.insert(child.entry)) }
                else -> toMutableList().also { it.add(at, WeightClass(child.weight, CandidateTree.EMPTY.insert(child.entry))) }
            }
        }
    }
}

/**
 * A persistent map from [AttachmentId], an AVL tree with path copying: what finds a child's key in
 * a [ParentIndex] from its id alone, which its classes' trees, ordered by position, cannot.
 */
internal class IdMap<V : Any> private constructor(private val root: Node<V>?) {
    val size: Int get() = root?.size ?: 0

    operator fun get(id: AttachmentId): V? {
        var node = root
        while (node != null) {
            val c = id.compareTo(node.id)
            if (c == 0) return node.value
            node = if (c < 0) node.left else node.right
        }
        return null
    }

    fun put(id: AttachmentId, value: V): IdMap<V> = IdMap(put(root, id, value))

    fun remove(id: AttachmentId): IdMap<V> = IdMap(remove(root, id))

    /** Every value, in id order. */
    fun values(): List<V> = buildList(size) { walk(root, this) }

    /**
     * Walks every node and lists what is wrong: ids out of strict order, a node whose children differ
     * in height by more than 1, a stored height or size a recomputation disagrees with. Empty for a
     * sound map. A check for tests, as [CandidateTree.checkInvariants] is.
     */
    fun checkInvariants(): List<String> = buildList { checkNode(root, null, null, this) }

    private class Node<V : Any>(val id: AttachmentId, val value: V, val left: Node<V>?, val right: Node<V>?) {
        val height: Int = 1 + maxOf(left?.height ?: 0, right?.height ?: 0)
        val size: Int = 1 + (left?.size ?: 0) + (right?.size ?: 0)
    }

    companion object {
        fun <V : Any> empty(): IdMap<V> = IdMap(null)

        private fun <V : Any> checkNode(node: Node<V>?, above: AttachmentId?, below: AttachmentId?, wrong: MutableList<String>) {
            if (node == null) return
            val id = node.id
            if (above != null && above >= id) wrong += "${id.value} is not after ${above.value}"
            if (below != null && id >= below) wrong += "${id.value} is not before ${below.value}"
            checkNode(node.left, above, id, wrong)
            checkNode(node.right, id, below, wrong)
            val lh = heightOf(node.left)
            val rh = heightOf(node.right)
            if (lh - rh !in -1..1) wrong += "at ${id.value} the children's heights are $lh and $rh"
            if (node.height != 1 + maxOf(lh, rh)) wrong += "at ${id.value} the stored height is ${node.height}"
            val size = 1 + (node.left?.size ?: 0) + (node.right?.size ?: 0)
            if (node.size != size) wrong += "at ${id.value} the stored size is ${node.size}, not $size"
        }

        private fun <V : Any> walk(node: Node<V>?, into: MutableList<V>) {
            if (node == null) return
            walk(node.left, into)
            into.add(node.value)
            walk(node.right, into)
        }

        private fun <V : Any> put(node: Node<V>?, id: AttachmentId, value: V): Node<V> {
            if (node == null) return Node(id, value, null, null)
            val c = id.compareTo(node.id)
            return when {
                c < 0 -> balance(node.id, node.value, put(node.left, id, value), node.right)
                c > 0 -> balance(node.id, node.value, node.left, put(node.right, id, value))
                else -> Node(id, value, node.left, node.right)
            }
        }

        private fun <V : Any> remove(node: Node<V>?, id: AttachmentId): Node<V>? {
            requireNotNull(node) { "no entry ${id.value}" }
            val c = id.compareTo(node.id)
            return when {
                c < 0 -> balance(node.id, node.value, remove(node.left, id), node.right)
                c > 0 -> balance(node.id, node.value, node.left, remove(node.right, id))
                else -> {
                    val right = node.right ?: return node.left
                    var successor = right
                    while (true) successor = successor.left ?: break
                    balance(successor.id, successor.value, node.left, remove(right, successor.id))
                }
            }
        }

        private fun <V : Any> heightOf(node: Node<V>?): Int = node?.height ?: 0

        private fun <V : Any> balance(id: AttachmentId, value: V, left: Node<V>?, right: Node<V>?): Node<V> {
            val lh = heightOf(left)
            val rh = heightOf(right)
            return when {
                lh > rh + 1 -> {
                    val l = requireNotNull(left)
                    if (heightOf(l.left) >= heightOf(l.right)) {
                        Node(l.id, l.value, l.left, Node(id, value, l.right, right))
                    } else {
                        val lr = requireNotNull(l.right)
                        Node(lr.id, lr.value, Node(l.id, l.value, l.left, lr.left), Node(id, value, lr.right, right))
                    }
                }
                rh > lh + 1 -> {
                    val r = requireNotNull(right)
                    if (heightOf(r.right) >= heightOf(r.left)) {
                        Node(r.id, r.value, Node(id, value, left, r.left), r.right)
                    } else {
                        val rl = requireNotNull(r.left)
                        Node(rl.id, rl.value, Node(id, value, left, rl.left), Node(r.id, r.value, rl.right, r.right))
                    }
                }
                else -> Node(id, value, left, right)
            }
        }
    }
}
