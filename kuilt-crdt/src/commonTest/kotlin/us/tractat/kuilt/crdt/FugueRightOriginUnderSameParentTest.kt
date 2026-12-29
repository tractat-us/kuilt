package us.tractat.kuilt.crdt

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Inserts whose right origin is another child of their own parent (#4730).
 *
 * [Fugue.insertAt] never mints one: a new right child is always its parent's only one, and its right
 * origin is outside that parent's subtree. A peer can still send them, and compaction makes them when
 * it moves a child up to its grandparent. [Fugue] has to read them the same way everywhere. Right
 * siblings sort by where their right origins sit, so here the answer depends on the very list being
 * sorted.
 *
 * Every list below ends up with all its elements under [FugueId.HEAD], so [expectedOrder] can say
 * what the answer is without building a tree.
 */
class FugueRightOriginUnderSameParentTest {

    @Test
    fun `reading a wide list of them returns every element`() {
        for (seed in 0L until SEEDS) {
            val ops = siblingsNamingEachOther(Random(seed), count = 128)

            val read = Fugue.fromOps(ops.toSet(), lamport = ops.size.toLong()).toList()

            assertEquals(ops.map { it.value }.toSet(), read.toSet(), "seed=$seed")
            assertEquals(ops.size, read.size, "seed=$seed")
        }
    }

    @Test
    fun `siblings sort by their right origins as ranked by id`() {
        for (count in listOf(3, 8, 31, 32, 128)) {
            for (seed in 0L until SEEDS) {
                val ops = siblingsNamingEachOther(Random(seed), count)

                val read = Fugue.fromOps(ops.toSet(), lamport = ops.size.toLong()).toList()

                assertEquals(expectedOrder(ops), read, "count=$count seed=$seed")
            }
        }
    }

    @Test
    fun `the order does not depend on the order the inserts arrived in`() {
        for (seed in 0L until SEEDS) {
            val random = Random(seed)
            val ops = siblingsNamingEachOther(random, count = 40)

            repeat(3) {
                val arrived = ops.shuffled(random).fold(Fugue.empty<Int>()) { list, op -> list.apply(op) }

                assertEquals(expectedOrder(ops), arrived.toList(), "seed=$seed")
            }
        }
    }

    @Test
    fun `two inserts whose ids differ only in seq read in one order`() {
        val first = FugueId(lamport = 1L, replicaId = ReplicaId("R"), seq = 1L)
        val ops = listOf(first, first.copy(seq = 2L)).mapIndexed { i, id ->
            FugueOp.Insert(id = id, value = i, parent = FugueId.HEAD, side = FugueSide.Right, rightOrigin = null)
        }

        val inOrder = ops.fold(Fugue.empty<Int>()) { list, op -> list.apply(op) }
        val reversed = ops.reversed().fold(Fugue.empty<Int>()) { list, op -> list.apply(op) }

        assertEquals(listOf(1, 0), inOrder.toList())
        assertEquals(listOf(1, 0), reversed.toList())
    }

    /**
     * The honest way in. Four replicas each insert into an empty list, and two more insert after one
     * of those. The compactor removes and compacts the two parents before the children reach it: every
     * replica had delivered the parents, and nothing it had heard told it of the children. Both
     * children then move up to HEAD, beside the elements their right origins name.
     */
    @Test
    fun `children that compaction moved up beside their right origins sort by them`() {
        val roots = listOf("A", "B", "C", "D").mapIndexed { i, name -> Fugue.empty<Int>().insertAt(ReplicaId(name), 0, i) }
        val everyRoot = roots.map { it.first }.reduce { a, b -> a.piece(b) }
        assertEquals(listOf(3, 2, 1, 0), everyRoot.toList())
        val (_, afterD) = everyRoot.insertAt(ReplicaId("E"), 1, 4)
        val (_, afterB) = everyRoot.insertAt(ReplicaId("F"), 3, 5)
        val delivered = VersionVector.of(roots.associate { (_, op) -> op.id.replicaId to 1L })

        val withoutD = checkNotNull(everyRoot.removeAt(0)).first
        val withoutDAndB = checkNotNull(withoutD.removeAt(1)).first
        val (compacted, _) = checkNotNull(withoutDAndB.compact(delivered, delivered, delivered))
        assertEquals(listOf(2, 0), compacted.toList())

        // Both name an element under HEAD now: 4 names C's, which ranks after A's, which 5 names.
        assertEquals(listOf(2, 0, 4, 5), compacted.apply(afterD).apply(afterB).toList())
        assertEquals(listOf(2, 0, 4, 5), compacted.apply(afterB).apply(afterD).toList())
    }

    /** [count] right children of HEAD; each names an older sibling, or the end of the list. */
    private fun siblingsNamingEachOther(random: Random, count: Int): List<FugueOp.Insert<Int>> {
        val ids = List(count) { i ->
            FugueId(lamport = i + 1L, replicaId = ReplicaId("R${random.nextInt(5)}"), seq = i + 1L)
        }
        return ids.mapIndexed { i, id ->
            FugueOp.Insert(
                id = id,
                value = i,
                parent = FugueId.HEAD,
                side = FugueSide.Right,
                rightOrigin = if (i == 0 || random.nextInt(8) == 0) null else ids[random.nextInt(i)],
            )
        }
    }

    /** Later right origin first, the end of the list being latest of all; ties by higher id first. */
    private fun expectedOrder(ops: List<FugueOp.Insert<Int>>): List<Int> {
        val rankById = ops.map { it.id }.sorted().withIndex().associate { (rank, id) -> id to rank }
        return ops
            .sortedWith(
                compareByDescending<FugueOp.Insert<Int>> { op -> op.rightOrigin?.let(rankById::getValue) ?: Int.MAX_VALUE }
                    .thenByDescending { it.id },
            )
            .map { it.value }
    }

    private companion object {
        const val SEEDS = 200L
    }
}
