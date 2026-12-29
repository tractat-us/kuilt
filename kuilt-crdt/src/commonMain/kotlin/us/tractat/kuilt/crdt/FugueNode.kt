package us.tractat.kuilt.crdt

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
    private val left = mutableListOf<FugueNode>()
    private val right = mutableListOf<FugueNode>()

    val leftChildren: List<FugueNode> get() = left
    val rightChildren: List<FugueNode> get() = right

    /** How many nodes are above this one. */
    val depth: Int = if (parent == null) 0 else parent.depth + 1

    /**
     * An ancestor further up, or the root itself for the root. It lets a walk to any ancestor take steps in proportion to the
     * logarithm of [depth]. A walk that went from parent to parent let a message of 158 KB stall a read for
     * more than a minute, since one that names a deep chain costs very few bytes (#4750).
     *
     * It skips as far as the parent's last two jumps together if those were equally long, and to the parent otherwise. So the
     * length depends on the depth alone, and two nodes of one depth jump to one depth.
     */
    val jump: FugueNode = when {
        parent == null -> this
        parent.depth - parent.jump.depth == parent.jump.depth - parent.jump.jump.depth -> parent.jump.jump
        else -> parent
    }

    /** Where this node stands among the children on its side of [parent]. */
    var index: Int = 0
        private set

    /**
     * The node that follows this one in the depth-first traversal (the
     * materialized sequence), or `null` for the last node. On the HEAD
     * sentinel it points at the first element. Maintained by [FugueSeqState]:
     * a local insert splices the new node in immediately after its left
     * origin.
     */
    var next: FugueNode? = null

    /** Put [child] after the others on its side. */
    fun addChild(child: FugueNode) {
        val siblings = if (child.side == FugueSide.Left) left else right
        child.index = siblings.size
        siblings += child
    }

    /** Give the right children the order of [sorted], which holds the same nodes. */
    fun reorderRightChildren(sorted: List<FugueNode>) {
        sorted.forEachIndexed { index, child ->
            child.index = index
            right[index] = child
        }
    }

    /**
     * Whether this node comes before [other] in the depth-first traversal, as the children stand now.
     *
     * One that is above the other has it on its left or its right. Otherwise the two branches that lead to them part at some
     * node, and are ordered by their side there, and on one side by their places among its children.
     */
    fun comesBefore(other: FugueNode): Boolean = comesBefore(other) {}

    /**
     * [comesBefore] that calls [onStep] each time the walk goes up, by a jump or to a parent. A test counts the steps with it.
     * It is inline, so the call above has nothing of it left.
     */
    inline fun comesBefore(other: FugueNode, onStep: () -> Unit): Boolean {
        if (this === other) return false
        var a = this
        var b = other
        if (a.depth > b.depth) {
            a = a.ancestorAt(b.depth + 1, onStep)
            if (a.parent === b) return a.side == FugueSide.Left
            a = a.above()
        } else if (b.depth > a.depth) {
            b = b.ancestorAt(a.depth + 1, onStep)
            if (b.parent === a) return b.side == FugueSide.Right
            b = b.above()
        }
        while (a.parent !== b.parent) {
            onStep()
            if (a.jump !== b.jump) {
                a = a.jump
                b = b.jump
            } else {
                a = a.above()
                b = b.above()
            }
        }
        return if (a.side != b.side) a.side == FugueSide.Left else a.index < b.index
    }

    /** The node at depth [target] on the way from this one to the root, this one included. */
    private inline fun ancestorAt(target: Int, onStep: () -> Unit): FugueNode {
        var node = this
        while (node.depth > target) {
            onStep()
            node = if (node.jump.depth >= target) node.jump else node.above()
        }
        return node
    }

    /** The parent. Only the root has none, and no walk goes past it. */
    fun above(): FugueNode = checkNotNull(parent) { "nothing is above the root" }
}
