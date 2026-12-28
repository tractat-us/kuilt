package us.tractat.kuilt.crdt.recreate

import kotlinx.serialization.Serializable
import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.crdt.ReplicaId

/**
 * Where an element stands in a list, for ever. It is the element's name too.
 *
 * Two positions can be compared with nothing else at hand. So no element's place depends on another
 * that somebody may remove, or that has not arrived yet, and two elements never change places.
 *
 * It is a way down a tree. Each [Hop] goes to the left or to the right of where the hops before it
 * lead, as in a Fugue. What a tree of its own would find by looking up a parent, this writes out.
 */
@Serializable
internal data class Position(val hops: List<Hop>) : Comparable<Position> {

    override fun compareTo(other: Position): Int {
        for (index in 0 until minOf(hops.size, other.hops.size)) {
            val byHop = hops[index].compareTo(other.hops[index])
            if (byHop != 0) return byHop
        }
        // One is on the way to the other, or they are the same.
        return when {
            hops.size < other.hops.size -> if (other.hops[hops.size].left) 1 else -1
            hops.size > other.hops.size -> if (hops[other.hops.size].left) -1 else 1
            else -> 0
        }
    }

    private fun leadsTo(other: Position): Boolean =
        hops.size < other.hops.size && other.hops.subList(0, hops.size) == hops

    internal companion object {
        /**
         * A new position between [before] and [after]. [dot] is one that its author has never used
         * for a position, which makes this one unlike any other.
         *
         * An element put after another hangs to its right, and one put before another to its left. So
         * two people who add at one spot at once do not mix their elements. If the author already has
         * a run of elements on the way there, the new one goes on with that run, and the way does
         * not get longer.
         */
        fun between(before: Position?, after: Position?, dot: Dot): Position {
            val left = after != null && (before == null || before.leadsTo(after))
            val beside = if (left) after else before
            val hops = beside?.hops.orEmpty()
            val goingOn = hops.indices.asSequence()
                .filter { hops[it].left == left && hops[it].author == dot.replica }
                .map { Position(hops.subList(0, it) + hops[it].copy(seq = dot.seq)) }
                .firstOrNull { (before == null || before < it) && (after == null || it < after) }
            return goingOn ?: Position(hops + Hop(left, dot.replica, run = dot.seq, seq = dot.seq))
        }
    }
}

/** One step of a [Position]. A [run] is named by the number of its first element, and grows away from where it started. */
@Serializable
internal data class Hop(val left: Boolean, val author: ReplicaId, val run: Long, val seq: Long) : Comparable<Hop> {
    override fun compareTo(other: Hop): Int = when {
        left != other.left -> if (left) -1 else 1
        run != other.run -> run.compareTo(other.run)
        author != other.author -> author.compareTo(other.author)
        left -> other.seq.compareTo(seq)
        else -> seq.compareTo(other.seq)
    }
}
