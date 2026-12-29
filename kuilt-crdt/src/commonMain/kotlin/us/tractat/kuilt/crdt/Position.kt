package us.tractat.kuilt.crdt

/**
 * Where an element stands in a list, for ever. It is the element's name too.
 *
 * Two positions can be compared with nothing else at hand. So no element's place depends on another
 * that somebody may remove, or that has not arrived yet, and two elements never change places.
 *
 * It is a way down a tree. Each [Hop] goes to the left or to the right of where the hops before it
 * lead, as in a [Fugue]. What a tree of its own would find by looking up a parent, this writes out.
 *
 * [age] is one more than that of the newer element beside it when it was made. It tells the newer of two
 * neighbours. In the order it comes last, and counts only between positions with the same hops. No device makes
 * two of those, but one that used a dot twice can send them, and then all still have to read one order.
 */
internal data class Position(val hops: List<Hop>, val age: Long) : Comparable<Position> {

    init {
        require(hops.isNotEmpty()) { "a position needs at least one hop" }
    }

    override fun compareTo(other: Position): Int {
        for (index in 0 until minOf(hops.size, other.hops.size)) {
            val byHop = hops[index].compareTo(other.hops[index])
            if (byHop != 0) return byHop
        }
        // One is on the way to the other, or they are the same.
        return when {
            hops.size < other.hops.size -> if (other.hops[hops.size].left) 1 else -1
            hops.size > other.hops.size -> if (hops[other.hops.size].left) -1 else 1
            else -> age.compareTo(other.age)
        }
    }

    private fun leadsTo(other: Position): Boolean =
        hops.size < other.hops.size && other.hops.subList(0, hops.size) == hops

    private fun isBy(author: ReplicaId): Boolean = hops.last().author == author

    internal companion object {
        /**
         * A new position between [before] and [after], or at an end where one of them is `null`. [dot]
         * is one that its author has never used for a position, which makes this one unlike any other.
         *
         * *What somebody types in one go stays in one piece.* The new element hangs beside one of its
         * neighbours: to the right of the one before, or to the left of the one after. It takes its
         * author's own, or else the newer. So whoever types on, forwards or backwards, stays beside
         * what they typed last.
         *
         * *A list that grows at an end stays flat, whoever adds to it.* The new element hangs as high up
         * as it fits. If its author has a run of elements there, it goes on with that run, and else it
         * starts one.
         */
        fun between(before: Position?, after: Position?, dot: Dot): Position {
            val newest = maxOf(before?.age ?: 0, after?.age ?: 0)
            val age = if (newest == Long.MAX_VALUE) newest else newest + 1
            val left = after != null && (before == null || goesWithAfter(before, after, dot.replica))
            val hops = (if (left) after else before)?.hops.orEmpty()
            val start = Hop(left, dot.replica, run = age, dot.seq)
            return hops.indices.asSequence()
                .filter { hops[it].left == left }
                .map { Position(hops.subList(0, it) + if (hops[it].author == dot.replica) hops[it].copy(seq = dot.seq) else start, age) }
                .firstOrNull { (before == null || before < it) && (after == null || it < after) }
                ?: Position(hops + start, age)
        }

        /** Where one neighbour is on the way to the other, only the spot beside the lower one is free. */
        private fun goesWithAfter(before: Position, after: Position, author: ReplicaId): Boolean = when {
            before.leadsTo(after) -> true
            after.leadsTo(before) -> false
            before.isBy(author) != after.isBy(author) -> after.isBy(author)
            else -> after.age > before.age
        }
    }
}

/**
 * One step of a [Position]. A [run] is named by its author and the age of its first element, and grows away
 * from where it started. Of several runs at one spot, a newer one starts further from there.
 */
internal data class Hop(val left: Boolean, val author: ReplicaId, val run: Long, val seq: Long) : Comparable<Hop> {
    override fun compareTo(other: Hop): Int {
        if (left != other.left) return if (left) -1 else 1
        val outwards = compareValuesBy(this, other, Hop::run, Hop::author, Hop::seq)
        return if (left) -outwards else outwards
    }
}
