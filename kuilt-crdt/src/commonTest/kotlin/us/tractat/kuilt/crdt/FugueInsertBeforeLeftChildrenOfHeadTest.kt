package us.tractat.kuilt.crdt

import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * An insert at 0 goes before elements that hang to the left of [FugueId.HEAD] (#4742).
 *
 * [Fugue.insertAt] never puts one there. A left child of an element that has not arrived hangs there until it does. A rebuild reads those first, so an insert that ignored them stood at 0 only until the next rebuild.
 */
class FugueInsertBeforeLeftChildrenOfHeadTest {
    private val a = ReplicaId("A")

    @Test
    fun `replicas agree on an insert at 0 before a child of a compacted or a missing element`() {
        val (one, insertA) = Fugue.empty<String>().insertAt(a, 0, "a")
        val (_, late) = one.insertAt(ReplicaId("B"), 0, "x")
        val delivered = VersionVector.of(mapOf(a to 1L))
        val (compacted, compact) = checkNotNull(checkNotNull(one.removeAt(0)).first.compact(delivered, delivered, delivered))
        val before = compacted.apply(late)
        val unparented = Fugue.empty<String>().apply(late)
        assertEquals(listOf("x"), before.toList())

        val oracle = before.insertOpViaRebuildOracle(a, 0, "n")
        val (mine, insertN) = before.insertAt(a, 0, "n")
        val theirs = listOf(insertA, late, compact, insertN).fold(Fugue.empty<String>()) { list, op -> list.apply(op) }

        assertAll(
            { assertEquals(listOf("n", "x"), mine.toList()) },
            { assertEquals(listOf("n", "x"), theirs.toList()) },
            { assertEquals(oracle, insertN) },
            {
                val (first, insert) = unparented.insertAt(a, 0, "n")
                assertEquals(unparented.insertOpViaRebuildOracle(a, 0, "n"), insert)
                assertEquals(listOf("n", "x"), first.toList())
                assertEquals(listOf("n", "x", "a"), first.apply(insertA).toList(), "once the parent is here")
            },
        )
    }

    /** Any tree a peer can send, some of it removed: an insert lands where it was asked to, and stays there when the list is rebuilt. */
    @Test
    fun `an insert keeps its place in a rebuild whatever hangs off HEAD`() {
        var beforeRemovedFirst = 0
        for (seed in 0L until 200L) {
            val random = Random(seed)
            val ops = randomTree(random, count = 12)
            check(ops.any { it.parent == FugueId.HEAD && it.side == FugueSide.Left }) { "rig: seed=$seed" }
            val all = Fugue.fromOps<Int>(ops.toSet(), lamport = ops.size.toLong())
            val removes = ops.filter { random.nextInt(4) == 0 }.map { FugueOp.Remove<Int>(it.id) }
            var list = Fugue.fromOps(ops.toSet() + removes, lamport = ops.size.toLong())
            if (list.toList().firstOrNull() != all.toList().first()) beforeRemovedFirst++
            for (value in 100 until 110) {
                val index = if (random.nextInt(3) == 0) 0 else random.nextInt(list.toList().size + 1)
                val expected = list.toList().toMutableList().also { it.add(index, value) }
                val oracle = list.insertOpViaRebuildOracle(a, index, value)

                val (next, op) = list.insertAt(a, index, value)

                assertEquals(oracle, op, "seed=$seed value=$value index=$index")
                assertEquals(expected, next.toList(), "seed=$seed value=$value index=$index")
                assertEquals(expected, Fugue.fromOps(next.ops, next.lamport).toList(), "rebuilt, seed=$seed value=$value index=$index")
                list = next
            }
        }
        check(beforeRemovedFirst > 0) { "rig: no list starts with a removed element" }
    }

    /** The first element hangs to the left of HEAD; each later one hangs anywhere, on either side. */
    private fun randomTree(random: Random, count: Int): List<FugueOp.Insert<Int>> {
        val ids = listOf(FugueId.HEAD) + List(count) { FugueId(lamport = it + 1L, replicaId = ReplicaId("R${it % 3}"), seq = it + 1L) }
        return List(count) { i ->
            val side = if (i == 0 || random.nextBoolean()) FugueSide.Left else FugueSide.Right
            val older = random.nextInt(i + 1)
            FugueOp.Insert(
                id = ids[i + 1],
                value = i,
                parent = ids[older],
                side = side,
                rightOrigin = if (side == FugueSide.Right && random.nextBoolean()) ids[random.nextInt(i + 1)] else null,
            )
        }
    }
}
