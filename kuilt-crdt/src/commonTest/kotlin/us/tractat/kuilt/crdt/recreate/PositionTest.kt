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
                val dot = Dot(people[random.nextInt(3)], ++next)
                list.add(index, Position.between(list.getOrNull(index - 1), list.getOrNull(index), dot))
                assertEquals(list, list.sorted())
                assertEquals(list.size, list.toSet().size)
            }
        }
    }

    /** A list that grows at its end or its front stays flat, whoever adds to it: also when each of many people adds one element. */
    @Test
    fun addingAtAnEndKeepsPositionsShort() {
        val many = (100..399).map { ReplicaId("$it") }
        for (writers in listOf(1, 2, 3, many.size)) for (atFront in listOf(true, false)) {
            val list = ArrayDeque<Position>()
            for (index in many.indices) {
                val (before, after) = if (atFront) null to list.firstOrNull() else list.lastOrNull() to null
                val position = Position.between(before, after, Dot(many[index % writers], ++next))
                if (atFront) list.addFirst(position) else list.addLast(position)
            }
            assertAll(
                { assertTrue(list.maxOf { it.hops.size } <= 2, "$writers writers: ${list.maxOf { it.hops.size }} hops") },
                { assertEquals(list.toList(), list.sorted()) },
            )
        }
    }
}
