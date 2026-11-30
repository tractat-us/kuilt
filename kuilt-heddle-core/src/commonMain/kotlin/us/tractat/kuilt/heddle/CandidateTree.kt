package us.tractat.kuilt.heddle

import us.tractat.kuilt.math.Int128

/**
 * Where a child sits in its weight class's [CandidateTree]: its effective position, then its id.
 * Within one weight that is the order a pick's deadlines take (heddle-design §7.3, *The observation
 * the index rests on*), and it is a total order on values, so no walk depends on hashing.
 */
internal class CandidateKey(val position: Int128, val id: AttachmentId) : Comparable<CandidateKey> {
    override fun compareTo(other: CandidateKey): Int {
        val byPosition = position.compareTo(other.position)
        return if (byPosition != 0) byPosition else id.compareTo(other.id)
    }

    override fun equals(other: Any?): Boolean = other is CandidateKey && position == other.position && id == other.id

    override fun hashCode(): Int = 31 * position.hashCode() + id.hashCode()

    override fun toString(): String = "($position, ${id.value})"
}

/**
 * One active child in a [CandidateTree].
 *
 * @property candidate seated and demanding: the child's term is in the pick's mean.
 * @property clocked seated and last seen asking: the clock counts it.
 */
internal data class CandidateEntry(val key: CandidateKey, val candidate: Boolean, val clocked: Boolean)

/**
 * The positions a subtree holds, summed: either both sums, exact, or the fact that the load is past
 * [LOAD_GUARD].
 *
 * The sum of the candidates' positions lives only inside [Bounded], because only there is it safe:
 * every partial sum of the positions, in any order, is at most the load in size, so while the load
 * is at most `2¹²⁷ − 1` no order of adding them leaves 128 bits. Past it a sum kept in the tree's
 * order might fit where the scan's left fold throws, so the index has nothing to say and a caller
 * takes the scan (heddle-design §7.3, *Exact and deterministic*).
 */
internal sealed interface PositionSums {
    /**
     * @property load every child's `|position|`, summed: at most [LOAD_GUARD].
     * @property candidatePositions the candidates' positions, summed.
     */
    class Bounded(val load: Int128, val candidatePositions: Int128) : PositionSums {
        override fun equals(other: Any?): Boolean =
            other is Bounded && load == other.load && candidatePositions == other.candidatePositions

        override fun hashCode(): Int = 31 * load.hashCode() + candidatePositions.hashCode()

        override fun toString(): String = "Bounded(load=$load, candidatePositions=$candidatePositions)"
    }

    /** The load is past [LOAD_GUARD]. */
    data object Beyond : PositionSums

    companion object {
        val EMPTY: PositionSums = Bounded(Int128.ZERO, Int128.ZERO)

        fun of(entry: CandidateEntry): PositionSums {
            val p = entry.key.position
            // `|MIN|` is 2¹²⁷, past the guard on its own; every other magnitude fits an Int128.
            if (p == INT128_MIN) return Beyond
            val size = if (p < Int128.ZERO) Int128.ZERO - p else p
            return Bounded(size, if (entry.candidate) p else Int128.ZERO)
        }
    }
}

/**
 * The sum of two disjoint sets' [PositionSums]. Saturating at [LOAD_GUARD], and the load's terms are
 * never negative, so whether the result is [PositionSums.Beyond] depends only on the true total,
 * never on how the tree happened to group the terms.
 */
internal operator fun PositionSums.plus(other: PositionSums): PositionSums {
    if (this !is PositionSums.Bounded || other !is PositionSums.Bounded) return PositionSums.Beyond
    if (load > LOAD_GUARD - other.load) return PositionSums.Beyond
    return PositionSums.Bounded(load + other.load, candidatePositions + other.candidatePositions)
}

/**
 * What a [CandidateTree] subtree holds, summed.
 *
 * @property size the children.
 * @property candidates the children that are [CandidateEntry.candidate].
 * @property clocked the children that are [CandidateEntry.clocked].
 * @property positions the load and the candidates' summed positions.
 */
internal data class SubtreeSums(val size: Int, val candidates: Int, val clocked: Int, val positions: PositionSums) {
    operator fun plus(other: SubtreeSums): SubtreeSums = SubtreeSums(
        size + other.size,
        candidates + other.candidates,
        clocked + other.clocked,
        positions + other.positions,
    )

    companion object {
        val EMPTY: SubtreeSums = SubtreeSums(0, 0, 0, PositionSums.EMPTY)

        fun of(entry: CandidateEntry): SubtreeSums = SubtreeSums(
            1,
            if (entry.candidate) 1 else 0,
            if (entry.clocked) 1 else 0,
            PositionSums.of(entry),
        )
    }
}

/** `2¹²⁷ − 1`: the largest load at which a [CandidateTree]'s sums are read. */
internal val LOAD_GUARD: Int128 = Int128.fromTwosComplement(Long.MAX_VALUE, -1L)

private val INT128_MIN: Int128 = Int128.fromTwosComplement(Long.MIN_VALUE, 0L)

/**
 * The active children of one parent that share one weight, ordered by [CandidateKey], with
 * [SubtreeSums] kept at every node (heddle-design §7.3, *The index*).
 *
 * Persistent: an update copies the `O(log n)` nodes on its path and shares the rest, so keeping an
 * old tree costs nothing and a fork of an allocator holding one is `O(1)`. An AVL tree, so its height
 * stays within `1.44 · log₂(n + 2)`. Its shape depends on the history of updates; its contents,
 * sums and answers do not.
 *
 * Not yet read by the allocator: the identity-checked read that wires it in is #3199's next slice.
 */
internal class CandidateTree private constructor(private val root: Node?) {

    /** Every child in the tree, summed. */
    val sums: SubtreeSums get() = sumsOf(root)

    /** The number of children. */
    val size: Int get() = sums.size

    /** The longest path from the root to a leaf, in nodes; 0 when empty. */
    val height: Int get() = heightOf(root)

    /** The entry at [key], or `null` when no child sits there. */
    fun get(key: CandidateKey): CandidateEntry? {
        var node = root
        while (node != null) {
            val c = key.compareTo(node.entry.key)
            if (c == 0) return node.entry
            node = if (c < 0) node.left else node.right
        }
        return null
    }

    /** This tree with [entry] added. Throws when a child already sits at its key. */
    fun insert(entry: CandidateEntry): CandidateTree = CandidateTree(insert(root, entry))

    /** This tree without the child at [key]. Throws when no child sits there. */
    fun remove(key: CandidateKey): CandidateTree = CandidateTree(remove(root, key))

    /**
     * This tree with the child at [from] replaced by [to]: a move, a change of flags, or both. Throws
     * when no child sits at [from], or another already sits at [to]'s key.
     */
    fun replace(from: CandidateKey, to: CandidateEntry): CandidateTree = remove(from).insert(to)

    /** The least child that is a candidate: the class's head, the only one a pick checks. */
    fun firstCandidate(): CandidateEntry? {
        var node = root
        while (node != null) {
            node = when {
                sumsOf(node.left).candidates > 0 -> node.left
                node.entry.candidate -> return node.entry
                else -> node.right
            }
        }
        return null
    }

    /** The greatest child that is a candidate. */
    fun lastCandidate(): CandidateEntry? {
        var node = root
        while (node != null) {
            node = when {
                sumsOf(node.right).candidates > 0 -> node.right
                node.entry.candidate -> return node.entry
                else -> node.left
            }
        }
        return null
    }

    /** The greatest child, candidate or not: the furthest ahead. */
    fun last(): CandidateEntry? {
        var node = root ?: return null
        while (true) node = node.right ?: return node.entry
    }

    /** Every child, in key order. */
    fun entries(): List<CandidateEntry> = buildList(size) { walk(root, this) }

    /**
     * Walks every node and lists what is wrong: keys out of strict order, a node whose children differ
     * in height by more than 1, a stored height or stored sums that a recomputation from the children
     * disagrees with. Empty for a sound tree. A check for tests: a rebuilt tree has a different shape,
     * so two trees are compared by this plus their root's sums, never node by node.
     */
    fun checkInvariants(): List<String> = buildList { checkNode(root, null, null, this) }

    private class Node(val entry: CandidateEntry, val left: Node?, val right: Node?) {
        val height: Int = 1 + maxOf(heightOf(left), heightOf(right))
        val sums: SubtreeSums = sumsOf(left) + SubtreeSums.of(entry) + sumsOf(right)
    }

    companion object {
        val EMPTY: CandidateTree = CandidateTree(null)

        /**
         * A balanced tree of [entries], in `O(n log n)`: one sort. What a parent's index is built from
         * after a reload or a restore. Throws when two entries share a key.
         */
        fun of(entries: Collection<CandidateEntry>): CandidateTree {
            val sorted = entries.sortedBy { it.key }
            for (i in 1 until sorted.size) {
                require(sorted[i - 1].key != sorted[i].key) { "two children at ${sorted[i].key}" }
            }
            return CandidateTree(build(sorted, 0, sorted.size))
        }

        private fun build(sorted: List<CandidateEntry>, from: Int, to: Int): Node? {
            if (from >= to) return null
            val mid = (from + to) ushr 1
            return Node(sorted[mid], build(sorted, from, mid), build(sorted, mid + 1, to))
        }

        private fun heightOf(node: Node?): Int = node?.height ?: 0

        private fun sumsOf(node: Node?): SubtreeSums = node?.sums ?: SubtreeSums.EMPTY

        private fun checkNode(node: Node?, above: CandidateKey?, below: CandidateKey?, wrong: MutableList<String>) {
            if (node == null) return
            val key = node.entry.key
            if (above != null && above >= key) wrong += "$key is not after $above"
            if (below != null && key >= below) wrong += "$key is not before $below"
            checkNode(node.left, above, key, wrong)
            checkNode(node.right, key, below, wrong)
            val lh = heightOf(node.left)
            val rh = heightOf(node.right)
            if (lh - rh !in -1..1) wrong += "at $key the children's heights are $lh and $rh"
            if (node.height != 1 + maxOf(lh, rh)) wrong += "at $key the stored height is ${node.height}"
            val sums = sumsOf(node.left) + SubtreeSums.of(node.entry) + sumsOf(node.right)
            if (node.sums != sums) wrong += "at $key the stored sums are ${node.sums}, not $sums"
        }

        private fun walk(node: Node?, into: MutableList<CandidateEntry>) {
            if (node == null) return
            walk(node.left, into)
            into.add(node.entry)
            walk(node.right, into)
        }

        private fun insert(node: Node?, entry: CandidateEntry): Node {
            if (node == null) return Node(entry, null, null)
            val c = entry.key.compareTo(node.entry.key)
            require(c != 0) { "a child already sits at ${entry.key}" }
            return if (c < 0) {
                balance(node.entry, insert(node.left, entry), node.right)
            } else {
                balance(node.entry, node.left, insert(node.right, entry))
            }
        }

        private fun remove(node: Node?, key: CandidateKey): Node? {
            requireNotNull(node) { "no child sits at $key" }
            val c = key.compareTo(node.entry.key)
            return when {
                c < 0 -> balance(node.entry, remove(node.left, key), node.right)
                c > 0 -> balance(node.entry, node.left, remove(node.right, key))
                else -> {
                    val right = node.right ?: return node.left
                    val successor = leftmost(right)
                    balance(successor, node.left, removeLeftmost(right))
                }
            }
        }

        private fun leftmost(node: Node): CandidateEntry {
            var at = node
            while (true) at = at.left ?: return at.entry
        }

        private fun removeLeftmost(node: Node): Node? {
            val left = node.left ?: return node.right
            return balance(node.entry, removeLeftmost(left), node.right)
        }

        /**
         * A node over [left] and [right], whose heights differ by at most 2, rotated so they differ by
         * at most 1. Every rotation builds fresh nodes, so nothing an older tree shares is changed.
         */
        private fun balance(entry: CandidateEntry, left: Node?, right: Node?): Node {
            val lh = heightOf(left)
            val rh = heightOf(right)
            return when {
                lh > rh + 1 -> {
                    val l = requireNotNull(left)
                    if (heightOf(l.left) >= heightOf(l.right)) {
                        Node(l.entry, l.left, Node(entry, l.right, right))
                    } else {
                        val lr = requireNotNull(l.right)
                        Node(lr.entry, Node(l.entry, l.left, lr.left), Node(entry, lr.right, right))
                    }
                }
                rh > lh + 1 -> {
                    val r = requireNotNull(right)
                    if (heightOf(r.right) >= heightOf(r.left)) {
                        Node(r.entry, Node(entry, left, r.left), r.right)
                    } else {
                        val rl = requireNotNull(r.left)
                        Node(rl.entry, Node(entry, left, rl.left), Node(r.entry, rl.right, r.right))
                    }
                }
                else -> Node(entry, left, right)
            }
        }
    }
}
