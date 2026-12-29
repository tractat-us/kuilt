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
        requireHops(hops.size.toLong())
        require(age >= 1) { "the age of a position starts at 1, and was $age" }
    }

    override fun compareTo(other: Position): Int {
        for (index in 0 until minOf(hops.size, other.hops.size)) {
            // Positions that were read together share their hops, and there may be very many.
            if (hops[index] === other.hops[index]) continue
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
         *
         * @throws ListSpotFullException if the only spot between the two is more than [MAX_HOPS] hops down.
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
                ?: if (hops.size < MAX_HOPS) Position(hops + start, age) else throw ListSpotFullException()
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
 * One turn on the way to a [Position]. A [run] is named by its author and the age of its first element, and grows away
 * from where it started. Of several runs at one spot, a newer one starts further from there.
 */
internal data class Hop(val left: Boolean, val author: ReplicaId, val run: Long, val seq: Long) : Comparable<Hop> {
    init {
        requireDotSeq(seq)
        require(run >= 1) { "a run is named by the age of its first element, which starts at 1, and was $run" }
    }

    override fun compareTo(other: Hop): Int {
        if (left != other.left) return if (left) -1 else 1
        val outwards = compareValuesBy(this, other, Hop::run, Hop::author, Hop::seq)
        return if (left) -outwards else outwards
    }
}

/**
 * The most hops in one [Position]. It is part of the format of a [Document], so it can only change with the format's number.
 *
 * Elements that share their way cost a sender little and a receiver much, so a small message could otherwise fill
 * the memory of whoever reads it.
 */
internal const val MAX_HOPS: Int = 512

internal fun requireHops(hops: Long) {
    require(hops <= MAX_HOPS) { "a position has $hops hops, where $MAX_HOPS is the most" }
}

/**
 * There is no room left at the spot in a list where an element was to go. It takes hundreds of elements that were each put right
 * beside the last one. Nothing was changed.
 *
 * To go on, [JsonEditor.set] the whole list again. That gives each element a short position. It also makes each a new element, so
 * what somebody else changes meanwhile in an old one will stand beside the new one.
 */
public class ListSpotFullException internal constructor() : IllegalStateException(
    "no room for another element at this spot of the list: its position would have more than $MAX_HOPS hops. Set the whole list again " +
        "to make room. Its elements are new ones then, and what others change meanwhile in the old ones stands beside them",
)
