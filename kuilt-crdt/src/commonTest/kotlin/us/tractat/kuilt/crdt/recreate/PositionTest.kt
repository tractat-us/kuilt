package us.tractat.kuilt.crdt.recreate

import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PositionTest {
    private val people = listOf(ReplicaId("A"), ReplicaId("B"), ReplicaId("C"))
    private var next = 0L
    private fun dot(person: Int): Dot = Dot(people[person], ++next)

    /** What the order of a list rests on: a new position is between its neighbours, and unlike all others. */
    @Test
    fun aNewPositionIsBetweenItsNeighboursWhereverItGoes() {
        val random = Random(1)
        repeat(60) {
            val list = mutableListOf<Position>()
            repeat(80) {
                // Some elements have gone, so what is between two neighbours may not be free.
                if (list.size > 3 && random.nextInt(4) == 0) list.removeAt(random.nextInt(list.size))
                val index = random.nextInt(list.size + 1)
                list.add(index, Position.between(list.getOrNull(index - 1), list.getOrNull(index), dot(random.nextInt(3))))
                assertEquals(list, list.sorted())
                assertEquals(list.size, list.toSet().size)
            }
        }
    }

    /** Two people who add several elements at one spot, not hearing of each other, do not mix them. */
    @Test
    fun runsAddedAtOneSpotStayWhole() {
        val first = Position.between(null, null, dot(0))
        val last = Position.between(first, null, dot(0))
        for (backwards in listOf(false, true)) {
            fun run(person: Int): List<Position> = (1..4).fold(emptyList()) { run, _ ->
                if (backwards) listOf(Position.between(first, run.firstOrNull() ?: last, dot(person))) + run
                else run + Position.between(run.lastOrNull() ?: first, last, dot(person))
            }
            val one = run(1)
            val other = run(2)
            assertTrue((one + other).sorted() in listOf(one + other, other + one), "mixed when backwards=$backwards")
        }
    }

    /** A list that grows at its end or its front does not get longer names, whoever takes turns. */
    @Test
    fun addingAtAnEndKeepsPositionsShort() {
        for (writers in 1..3) for (atFront in listOf(true, false)) {
            val list = ArrayDeque<Position>()
            repeat(300) { index ->
                if (atFront) list.addFirst(Position.between(null, list.firstOrNull(), dot(index % writers)))
                else list.addLast(Position.between(list.lastOrNull(), null, dot(index % writers)))
            }
            assertAll(
                { assertTrue(list.maxOf { it.hops.size } <= writers + 1, "$writers writers: ${list.maxOf { it.hops.size }} hops") },
                { assertEquals(list.toList(), list.sorted()) },
            )
        }
    }
}
