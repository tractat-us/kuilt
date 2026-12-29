package us.tractat.kuilt.crdt

/**
 * Finds the moves that a [MovableTree] can forget, by going through the settled front of its log once.
 *
 * **The settled front** is the log up to the first op that is not causally stable. Every member has the same
 * ops there, and every op that anybody still writes sorts after them.
 *
 * **Step by step.** [take] is given the ops of the front in order. After each one it lets go what the tree no
 * longer needs *at this point*:
 * - an op that is skipped, since it changed nothing;
 * - an op that a later one on the same node has replaced, if every op between the two is still applied without it.
 *   Those are the only ones that can tell the difference: after the later one, the tree is the same. And none of them
 *   may be a skipped op that made a node: it stays in the log for its value, and without the replaced op it might count.
 *
 * So what is gone after an op depends on nothing that comes later. A member whose front is longer has let go of all
 * that one with a shorter front has, and more. That is why the clean-ups of two members never contradict each other,
 * and why a front may be cut short anywhere. Letting go of everything that is replaced *in the end* has neither
 * property: a move can be skipped for two reasons, and two members that each drop the other's reason make it count (#4829).
 *
 * **So the rule is part of what members agree on,** like the wire format. Two builds in one room that let go by different
 * rules can contradict each other. A vector in `MovableTreeCleanUpsTogetherTest` pins it. [run] may stop anywhere.
 *
 * An op that has to stay remembers what holds it ([hold]), and is looked at again only once one of those is gone.
 */
internal class MoveLogCleanUp<V>(front: List<MoveOp<V>>) {
    private val ids = HashMap<String, Int>()
    private val ops = front.filter { it.node != MovableTree.ROOT_ID }
    private val node = IntArray(ops.size) { idOf(ops[it].node) }
    private val parent = IntArray(ops.size) { idOf(ops[it].newParent) }

    /** The ops that are kept and applied, as a list in log order. An op is named by its place in [ops]. */
    private val later = IntArray(ops.size) { NONE }
    private val earlier = IntArray(ops.size) { NONE }
    private var first = NONE
    private var last = NONE

    /** The kept op that placed the same node before, and after. */
    private val placedBefore = IntArray(ops.size) { NONE }
    private val placedAfter = IntArray(ops.size) { NONE }

    /** The kept op that placed each node last. */
    private val placement = IntArray(ids.size) { NONE }

    /** Whether some op has put a node under this one. */
    private val isParent = BooleanArray(ids.size)

    /** The ops that make a node and were skipped, in log order. An app can cause one by moving a node before it is made. */
    private val skippedMakers = mutableListOf<Int>()

    /** The replaced ops that an op holds. */
    private val holds = HashMap<Int, MutableSet<Int>>()

    private val gone = mutableSetOf<Dot>().apply { front.filter { it.node == MovableTree.ROOT_ID }.mapTo(this) { it.dot } }

    /** The tree in the middle of a check: which op placed each node. */
    private val placementThen = IntArray(ids.size)

    /** The nodes above the one that is checked, in that tree. */
    private val isAbove = BooleanArray(ids.size)

    /** Steps taken so far, each the look at one op or one node. */
    private var steps = 0L

    /**
     * What can go, in the order in which it went. Each op went while those before it were gone and those after it were
     * not, so the first of them, however many, can go by themselves. It stops about [maxSteps] steps after the first op that can. So calls one after the other
     * get through the whole front, though each goes once more through what the ones before have left.
     */
    fun run(maxSteps: Long): Set<Dot> {
        var end = Long.MAX_VALUE
        val rootMoves = gone.size // One of them can be the last of the front, which stays. So they start no count.
        for (op in ops.indices) {
            if (steps > end) break
            take(op)
            if (end == Long.MAX_VALUE && gone.size > rootMoves) end = steps + minOf(maxSteps, Long.MAX_VALUE - 1 - steps)
        }
        return gone
    }

    private fun take(op: Int) {
        if (wouldCycle(op)) {
            if (ops[op].value == null) gone += ops[op].dot else skippedMakers += op
            return
        }
        append(op)
        val replaced = placedBefore[op]
        if (replaced != NONE) letGo(replaced)
    }

    /** Lets [replaced] go if nothing holds it, and then whatever only it held, the oldest first. */
    private fun letGo(replaced: Int) {
        val toCheck = mutableSetOf(replaced)
        while (toCheck.isNotEmpty()) {
            val op = toCheck.min()
            toCheck -= op
            if (ops[op].value != null || isHeld(op)) continue // The op that made a node carries its value.
            remove(op)
            gone += ops[op].dot
            holds.remove(op)?.let { freed -> toCheck += freed.filter { !isGone(it) } }
        }
    }

    /**
     * Whether some op between [op] and the next one on its node would be skipped without [op]. The tree is then the
     * same but for this node, which is still where it was before. So only an op that moves a node above that old
     * place can make a cycle, and only if it moves it to somewhere below this node.
     *
     * A skipped op that made a node holds it for good, so that needs no note.
     */
    private fun isHeld(op: Int): Boolean {
        val replacedBy = placedAfter[op]
        if (isMakerSkippedBetween(op, replacedBy)) return true
        treeBefore(op)
        markAbove(node[op], NONE, true)
        var held = false
        var next = later[op]
        while (next != replacedBy && !held) {
            steps++
            if (!isAbove[node[next]]) {
                placementThen[node[next]] = next
            } else {
                val meets = firstAbove(parent[next], node[op])
                if (meets == node[op]) {
                    hold(op, next)
                    held = true
                } else {
                    // Above where the old and the new way up meet, nothing changes.
                    markAbove(node[next], meets, false)
                    placementThen[node[next]] = next
                    markAbove(node[next], meets, true)
                }
            }
            next = later[next]
        }
        markAbove(node[op], NONE, false)
        return held
    }

    /** A search, so that a log with many of them costs no steps that [run] does not count. */
    private fun isMakerSkippedBetween(op: Int, replacedBy: Int): Boolean {
        val next = skippedMakers.binarySearch(op).inv() // [op] itself is not among them
        return next < skippedMakers.size && skippedMakers[next] < replacedBy
    }

    /**
     * Notes what holds [op]: the op [blocker] that would be skipped without it, and those that then make up the
     * cycle, from where [blocker] moves its node to, up to that node. While all of them stay, so must [op].
     */
    private fun hold(op: Int, blocker: Int) {
        holds.getOrPut(blocker) { mutableSetOf() } += op
        var at = parent[blocker]
        while (at != node[blocker]) {
            steps++
            holds.getOrPut(placementThen[at]) { mutableSetOf() } += op
            at = parent[placementThen[at]]
        }
    }

    /** Works out [placementThen] as it was just before [op]. */
    private fun treeBefore(op: Int) {
        placementThen.fill(NONE)
        var at = first
        while (at != op) {
            steps++
            placementThen[node[at]] = at
            at = later[at]
        }
    }

    /** Sets [isAbove] for the nodes above [below], up to [end] and without it. */
    private fun markAbove(below: Int, end: Int, mark: Boolean) {
        var placed = placementThen[below]
        while (placed != NONE && parent[placed] != end) {
            steps++
            isAbove[parent[placed]] = mark
            placed = placementThen[parent[placed]]
        }
    }

    /** The first on the way from [start] up that is [checked] or above it, or [NONE] if the way ends before. */
    private fun firstAbove(start: Int, checked: Int): Int {
        var at = start
        while (at != checked && !isAbove[at]) {
            steps++
            val placed = placementThen[at]
            if (placed == NONE) return NONE
            at = parent[placed]
        }
        return at
    }

    /** Whether [op] would put its node below itself. */
    private fun wouldCycle(op: Int): Boolean {
        if (!isParent[node[op]]) return parent[op] == node[op]
        var at = parent[op]
        while (at != node[op]) {
            steps++
            val placed = placement[at]
            if (placed == NONE) return false
            at = parent[placed]
        }
        return true
    }

    private fun append(op: Int) {
        if (last == NONE) first = op else later[last] = op
        earlier[op] = last
        last = op
        val replaced = placement[node[op]]
        placedBefore[op] = replaced
        if (replaced != NONE) placedAfter[replaced] = op
        placement[node[op]] = op
        isParent[parent[op]] = true
    }

    /** Takes [op] out of the kept ones. It is not the last one on its node. */
    private fun remove(op: Int) {
        if (earlier[op] == NONE) first = later[op] else later[earlier[op]] = later[op]
        earlier[later[op]] = earlier[op]
        placedBefore[placedAfter[op]] = placedBefore[op]
        if (placedBefore[op] != NONE) placedAfter[placedBefore[op]] = placedAfter[op]
    }

    private fun isGone(op: Int): Boolean = ops[op].dot in gone

    private fun idOf(name: String): Int = ids.getOrPut(name) { ids.size }

    private companion object {
        const val NONE = -1
    }
}
