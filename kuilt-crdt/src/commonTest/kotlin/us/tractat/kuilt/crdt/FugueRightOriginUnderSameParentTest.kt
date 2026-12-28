package us.tractat.kuilt.crdt

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Inserts whose right origin is another child of their own parent (#4730).
 *
 * [Fugue.insertAt] never mints one: a new right child is always its parent's only one, and its right
 * origin is outside that parent's subtree. A peer can still send them, and [Fugue] has to read them
 * the same way everywhere. Right siblings sort by where their right origins sit, so here the answer
 * depends on the very list being sorted.
 *
 * Every list below hangs all its elements off [FugueId.HEAD], so [expectedOrder] can say what the
 * answer is without building a tree.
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
