package us.tractat.kuilt.crdt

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

    /**
     * Bob types, Ann adds something after it, and Bob hears of that and types on. His next element goes on with
     * his own run, though hers is the newer neighbour. Hung beside hers, it would be a piece of its own.
     */
    @Test
    fun whoeverHearsOfAnotherWhileTypingGoesOnWithTheirOwnRun() {
        val (ann, bob) = people
        for (backwards in listOf(false, true)) {
            fun beside(own: Position, others: Position?, dot: Dot) =
                if (backwards) Position.between(others, own, dot) else Position.between(own, others, dot)
            val first = Position.between(null, null, Dot(bob, 1)).let { beside(it, null, Dot(bob, 2)) }
            val hers = beside(first, null, Dot(ann, 1))
            val next = beside(first, hers, Dot(bob, 3))
            assertAll(
                { assertTrue(hers.age > first.age, "hers is the newer neighbour") },
                { assertEquals(first.hops.map { it.author to it.run }, next.hops.map { it.author to it.run }, "backwards=$backwards") },
            )
        }
    }

    /** Where neither neighbour is one's own, the newer is the likelier to be in the middle of a run. */
    @Test
    fun betweenTwoOthersANewElementHangsBesideTheNewer() {
        val (ann, bob, cy) = people
        val older = Position.between(null, null, Dot(ann, 1))
        val behind = Position.between(older, null, Dot(bob, 1))
        val inFront = Position.between(null, older, Dot(bob, 1))
        assertAll(
            { assertEquals(behind.hops, Position.between(older, behind, Dot(cy, 1)).hops.dropLast(1)) },
            { assertEquals(inFront.hops, Position.between(inFront, older, Dot(cy, 1)).hops.dropLast(1)) },
        )
    }

    /** No age is too high to go on from, though no real list gets there. */
    @Test
    fun theHighestAgeStillLeavesRoom() {
        val old = Position(Position.between(null, null, Dot(people[0], 1)).hops, age = Long.MAX_VALUE)
        val next = Position.between(old, null, Dot(people[1], 1))
        assertAll({ assertTrue(old < next) }, { assertEquals(Long.MAX_VALUE, next.age) })
    }

    /** No device makes two of these, but one that used a dot twice may send them. Each of them is legal alone. */
    @Test
    fun positionsThatDifferOnlyInTheirAgeStillHaveAnOrder() {
        val young = Position.between(null, null, Dot(people[0], 1))
        val old = Position(young.hops, young.age + 1)
        assertEquals(listOf(young, old), listOf(old, young).sorted())
    }

    /** What a stranger may send: an element with all the hops there can be. Room is left on its other side, higher up. */
    @Test
    fun oneElementWithTheLongestWayClosesNoSpot() {
        val stranger = ReplicaId("Zoe")
        for (left in listOf(false, true)) {
            val deep = Position((1..MAX_HOPS).map { Hop(left, stranger, run = 1, seq = it.toLong()) }, age = 1)
            val first = Position.between(null, deep, Dot(people[0], 1))
            val last = Position.between(deep, null, Dot(people[0], 2))
            val second = Position.between(first, deep, Dot(people[1], 1))
            val list = listOf(first, second, deep, last)
            assertAll(
                { assertEquals(list, list.shuffled(Random(1)).sorted(), "left=$left") },
                { assertTrue(listOf(first, second, last).all { it.hops.size <= 2 }, "left=$left: ${list.map { it.hops.size }}") },
            )
        }
    }

    /** Two ways to the same place, once as one object and once as two, and with other ways below and beside them. */
    @Test
    fun waysCompareAlikeWhetherTheyShareTheirBeginningOrNot() {
        val random = Random(3)
        fun hops() = List(1 + random.nextInt(4)) { Hop(random.nextBoolean(), people[random.nextInt(2)], 1L + random.nextInt(2), 1L + random.nextInt(2)) }
        fun byList(one: List<Hop>, other: List<Hop>): Int {
            val at = one.indices.firstOrNull { it >= other.size || one[it] != other[it] } ?: return if (other.size == one.size) 0 else if (other[one.size].left) 1 else -1
            return if (at < other.size) one[at].compareTo(other[at]) else if (one[at].left) -1 else 1
        }
        repeat(3_000) {
            val start = hops()
            val (one, other) = start + hops() to (if (random.nextBoolean()) start else hops()) + hops()
            val trunk = Position(start, 1).way
            fun onTrunk(hops: List<Hop>) = hops.drop(start.size).fold(trunk) { way, hop -> Way(way, hop) }
            val (apart, otherApart) = Position(one, 1).way to Position(other, 1).way
            val sharing = onTrunk(one) to if (other.take(start.size) == start && other.size > start.size) onTrunk(other) else otherApart
            val expected = byList(one, other)
            assertEquals(List(2) { expected }, listOf(apart.compareTo(otherApart), sharing.first.compareTo(sharing.second)).map { it.coerceIn(-1, 1) }, "$one and $other")
            assertEquals(List(2) { one == other }, listOf(apart == otherApart, sharing.first == sharing.second))
            assertEquals(apart.hashCode(), sharing.first.hashCode())
        }
    }
}
