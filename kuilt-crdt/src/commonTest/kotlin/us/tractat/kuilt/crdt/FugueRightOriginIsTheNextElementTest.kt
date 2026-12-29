package us.tractat.kuilt.crdt

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The right origin [Fugue.insertAt] records is the element that came next, removed or not (#4752).
 *
 * The next element is read from [everyElement], which knows nothing of how [Fugue] finds it.
 */
class FugueRightOriginIsTheNextElementTest {
    private val a = ReplicaId("A")

    @Test
    fun `after the last left child of an element the next one is that element`() {
        val (one, insertP) = Fugue.empty<String>().insertAt(a, 0, "P")
        val (two, _) = one.insertAt(a, 1, "R")
        val (three, _) = two.insertAt(a, 0, "L")

        val (four, insertM) = three.insertAt(a, 1, "M")

        assertEquals(listOf("L", "M", "P", "R"), four.toList())
        assertEquals(insertP.id, insertM.rightOrigin)
    }

    /**
     * What a wrong right origin did to the list. `M` and `N` were both typed between `L` and `P`, so the later id
     * comes first. While `M` named `R`, which `B` had not seen, it claimed the place before `N`.
     */
    @Test
    fun `two inserts at one place sort by id though one author has seen more`() {
        val b = ReplicaId("B")
        val shared = Fugue.empty<String>().insertAt(a, 0, "P").first.insertAt(a, 0, "L").first
        val (listA, insertM) = shared.insertAt(a, 2, "R").first.insertAt(a, 1, "M")

        val clockAhead = listOf("x", "y", "z").fold(shared) { list, value -> list.insertAt(b, 0, value).first }
        val (listB, insertN) = clockAhead.insertAt(b, 4, "N")
        check(insertN.id > insertM.id) { "rig: N has to have the later id" }

        val expected = listOf("L", "N", "M", "P", "R")
        assertEquals(expected, listA.piece(listB).toList().filter { it in expected })
        assertEquals(expected, listB.piece(listA).toList().filter { it in expected })
    }

    @Test
    fun `the right origin is the next element in any list`() {
        val replicas = listOf(a, ReplicaId("B"), ReplicaId("C"))
        var checked = 0
        var removedNext = 0
        for (seed in 0L until 200L) {
            val random = Random(seed)
            val lists = MutableList(replicas.size) { Fugue.empty<Int>() }
            repeat(40) { step ->
                val r = random.nextInt(replicas.size)
                val list = lists[r]
                when (random.nextInt(10)) {
                    in 0..5 -> {
                        val index = random.nextInt(list.size + 1)
                        val (next, op) = list.insertAt(replicas[r], index, step)
                        if (op.side == FugueSide.Right) {
                            val all = everyElement(list)
                            val leftOrigin = if (index == 0) -1 else all.indexOf(list.toList()[index - 1])
                            val expected = all.getOrNull(leftOrigin + 1)
                            val named = op.rightOrigin?.let { valueOf(list, it) }
                            assertEquals(expected, named, "seed=$seed step=$step")
                            checked++
                            if (expected != null && expected !in list.toList()) removedNext++
                        } else {
                            assertNull(op.rightOrigin, "seed=$seed step=$step")
                        }
                        lists[r] = next
                    }
                    in 6..7 -> if (list.size > 0) lists[r] = checkNotNull(list.removeAt(random.nextInt(list.size))).first
                    else -> lists[r] = list.piece(lists[random.nextInt(replicas.size)])
                }
            }
        }
        check(checked > 1000 && removedNext > 100) { "rig: checked=$checked removedNext=$removedNext" }
    }

    /** The list as it would read had nothing been removed. */
    private fun everyElement(list: Fugue<Int>): List<Int> =
        list.operations().filterNot { it is FugueOp.Remove }.fold(Fugue.empty<Int>()) { all, op -> all.apply(op) }.toList()

    private fun valueOf(list: Fugue<Int>, id: FugueId): Int =
        list.operations().filterIsInstance<FugueOp.Insert<Int>>().single { it.id == id }.value
}
