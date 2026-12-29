package us.tractat.kuilt.crdt

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Right siblings are sorted by where their right origins stand, and finding that takes few steps however deep those are (#4750).
 *
 * The order is fixed for good, so it is compared with [WalkingFugue], which goes from parent to parent as [Fugue] used to.
 */
class FugueDeepRightOriginsTest {

    @Test
    fun `lists that people typed read as before`() {
        repeat(SEEDS) { seed ->
            val random = Random(seed)
            val copies = MutableList(3) { Fugue.empty<Int>() }
            repeat(80) { step ->
                val at = random.nextInt(copies.size)
                val copy = copies[at]
                copies[at] = when {
                    random.nextInt(4) == 0 -> copy.piece(copies.random(random))
                    // Often at one spot, so that several insert there without seeing each other.
                    else -> copy.insertAt(ReplicaId("R$at"), if (random.nextBoolean()) copy.size / 2 else random.nextInt(copy.size + 1), step).first
                }
            }
            assertReadsAsBefore("seed $seed", copies.reduce { x, y -> x.piece(y) }.ops.filterIsInstance<FugueOp.Insert<Int>>())
        }
    }

    /** Any parent, side and right origin, missing and higher ones too. [reach] near 1 makes deep trees, and a high one wide ones. */
    @Test
    fun `lists that nobody honest wrote read as before`() {
        for (reach in listOf(1, 2, 5, 200)) {
            repeat(SEEDS) { seed ->
                val random = Random(seed)
                val ids = List(random.nextInt(2, 200)) { FugueId(it + 1L, ReplicaId("R${random.nextInt(4)}"), it + 1L) }
                val ops = ids.mapIndexed { i, id ->
                    val parent = if (i == 0 || random.nextInt(20) == 0) FugueId.HEAD else ids[random.nextInt(maxOf(0, i - reach), i)]
                    val rightOrigin = when (random.nextInt(8)) {
                        0 -> null
                        1 -> FugueId.HEAD
                        2 -> FugueId(1_000L, ReplicaId("nowhere"), 1L)
                        3 -> ids[random.nextInt(ids.size)]
                        else -> ids[random.nextInt(maxOf(1, i))]
                    }
                    FugueOp.Insert(id, i, parent, if (random.nextInt(3) == 0) FugueSide.Left else FugueSide.Right, rightOrigin)
                }
                assertReadsAsBefore("reach $reach, seed $seed", ops)
            }
        }
    }

    /** Going from parent to parent, this took more than a minute. As a compaction record it is 158 KB. */
    @Test
    fun `ten thousand siblings with right origins deep in a chain are sorted`() {
        val chain = List(DEEP) { FugueId(it + 1L, ReplicaId("a"), it + 1L) }
        val random = Random(1)
        val depths = List(WIDE) { random.nextInt(DEEP) }
        val siblings = depths.mapIndexed { i, depth ->
            FugueOp.Insert(FugueId(DEEP + i + 1L, ReplicaId("b"), i + 1L), DEEP + i, FugueId.HEAD, FugueSide.Right, chain[depth])
        }
        val ops = chain.mapIndexed { i, id ->
            FugueOp.Insert(id, i, if (i == 0) FugueId.HEAD else chain[i - 1], FugueSide.Right, null)
        } + siblings
        // The deeper a link of the chain, the later it is read, and the sibling that names the latest goes first.
        val sorted = depths.indices.sortedWith(compareByDescending<Int> { depths[it] }.thenByDescending { it })
        assertEquals(chain.indices + sorted.map { DEEP + it }, Fugue.fromOps(ops.toSet(), DEEP + WIDE.toLong()).toList())
    }

    /** The walk goes up from the deeper of two nodes until both are equally deep. */
    @Test
    fun `few steps compare two nodes of one deep chain`() {
        val chain = chainBelow(head(), "a")
        val last = chain.last()
        assertFewSteps(chain.dropLast(1).everyFew().map { it to last })
    }

    /** From there on the walk goes up from both at once, here as far as the top. */
    @Test
    fun `few steps compare two equally deep nodes of chains that part at the top`() {
        val head = head()
        assertFewSteps(chainBelow(head, "a").zip(chainBelow(head, "b")).everyFew())
    }

    @Test
    fun `few steps compare any two nodes of chains that part at the top`() {
        val head = head()
        val first = chainBelow(head, "a")
        val last = chainBelow(head, "b").last()
        assertFewSteps(first.everyFew().map { it to last })
    }

    /** The first of each pair comes before the second, and no walk that finds this out is long, whichever of them is asked. */
    private fun assertFewSteps(pairs: List<Pair<FugueNode, FugueNode>>) {
        var most = 0
        for ((before, after) in pairs) {
            var steps = 0
            assertTrue(before.comesBefore(after) { steps++ })
            most = maxOf(most, steps)
            steps = 0
            assertFalse(after.comesBefore(before) { steps++ })
            most = maxOf(most, steps)
        }
        // None at all would mean that the walk no longer counts them.
        assertTrue(most in 1..MOST_STEPS, "up to $most steps between nodes of chains of $DEEP")
    }

    private fun head() = FugueNode(FugueId.HEAD, parent = null, side = FugueSide.Right, rightOrigin = null)

    private fun chainBelow(top: FugueNode, author: String): List<FugueNode> {
        var node = top
        return List(DEEP) { i ->
            FugueNode(FugueId(i + 1L, ReplicaId(author), i + 1L), node, FugueSide.Right, rightOrigin = null)
                .also { node.addChild(it); node = it }
        }
    }

    private fun <T> List<T>.everyFew(): List<T> = filterIndexed { i, _ -> i % 37 == 0 || i > size - 100 }

    private fun assertReadsAsBefore(message: String, ops: List<FugueOp.Insert<Int>>) =
        assertEquals(WalkingFugue(ops).read(), Fugue.fromOps(ops.toSet(), lamport = 1_000L).toList(), message)

    private companion object {
        const val SEEDS = 300
        const val DEEP = 100_000
        const val WIDE = 10_000

        /** The longest walk takes 64 steps here. From parent to parent it would take a hundred thousand. */
        const val MOST_STEPS = 100
    }
}

/** The tree of [inserts], built and sorted as [Fugue] did it until #4750, with nothing remembered about a node's depth or place. */
private class WalkingFugue(private val inserts: List<FugueOp.Insert<Int>>) {
    private class Node(val id: FugueId, val value: Int?, val parent: Node?, val side: FugueSide, val rightOrigin: Node?) {
        val left = mutableListOf<Node>()
        val right = mutableListOf<Node>()
    }

    private val head = Node(FugueId.HEAD, null, null, FugueSide.Right, null)

    fun read(): List<Int> {
        val nodes = mutableMapOf(FugueId.HEAD to head)
        for (op in inserts.sortedBy { it.id }) {
            val parent = nodes[op.parent] ?: head
            val node = Node(op.id, op.value, parent, op.side, op.rightOrigin?.let { nodes[it] ?: head })
            nodes[op.id] = node
            if (op.side == FugueSide.Left) parent.left += node else parent.right += node
        }
        sort(head)
        return buildList { traverse(head) { node -> node.value?.let(::add) } }
    }

    private fun sort(node: Node) {
        val sorted = node.right.sortedWith { a, b ->
            when {
                isLess(a.rightOrigin, b.rightOrigin) -> 1
                isLess(b.rightOrigin, a.rightOrigin) -> -1
                else -> b.id.compareTo(a.id)
            }
        }
        node.right.clear()
        node.right += sorted
        node.left.forEach(::sort)
        node.right.forEach(::sort)
    }

    private fun traverse(node: Node, visit: (Node) -> Unit) {
        node.left.forEach { traverse(it, visit) }
        visit(node)
        node.right.forEach { traverse(it, visit) }
    }

    private fun isLess(a: Node?, b: Node?): Boolean = a != b && a != null && (b == null || isNodeLess(a, b))

    private fun isNodeLess(a: Node, b: Node): Boolean {
        val pathA = generateSequence(a) { it.parent }.toList().asReversed()
        val pathB = generateSequence(b) { it.parent }.toList().asReversed()
        val shared = pathA.zip(pathB).count { (x, y) -> x === y }
        val nextA = pathA.getOrNull(shared) ?: return pathB[shared].side == FugueSide.Right
        val nextB = pathB.getOrNull(shared) ?: return nextA.side == FugueSide.Left
        if (nextA.side != nextB.side) return nextA.side == FugueSide.Left
        val siblings = if (nextA.side == FugueSide.Left) pathA[shared - 1].left else pathA[shared - 1].right
        return siblings.indexOf(nextA) < siblings.indexOf(nextB)
    }
}
