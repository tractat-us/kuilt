package us.tractat.kuilt.crdt

/**
 * Where an element stands in a list, for ever. It is the element's name too.
 *
 * Two positions can be compared with nothing else at hand. So no element's place depends on another
 * that somebody may remove, or that has not arrived yet, and two elements never change places.
 *
 * It is a [way] down a tree. Each [Hop] goes to the left or to the right of where the hops before it
 * lead, as in a [Fugue]. What a tree of its own would find by looking up a parent, this writes out.
 *
 * [age] is one more than that of the newer element beside it when it was made. It tells the newer of two
 * neighbours. In the order it comes last, and counts only between positions with the same hops. No device makes
 * two of those, but one that used a dot twice can send them, and then all still have to read one order.
 */
internal data class Position(val way: Way, val age: Long) : Comparable<Position> {

    init {
        require(age >= 1) { "the age of a position starts at 1, and was $age" }
    }

    override fun compareTo(other: Position): Int {
        val byWay = way.compareTo(other.way)
        return if (byWay != 0) byWay else age.compareTo(other.age)
    }

    private fun leadsTo(other: Position): Boolean =
        way.size < other.way.size && way.sharedWith(other.way) == way.size

    private fun isBy(author: ReplicaId): Boolean = way.last.author == author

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
         * *One element with a long way does not close the spot beside it.* If there is no room there, any other place
         * between the two will do.
         *
         * @throws ListSpotFullException if every spot between the two is more than [MAX_HOPS] hops down.
         */
        fun between(before: Position?, after: Position?, dot: Dot): Position {
            val newest = maxOf(before?.age ?: 0, after?.age ?: 0)
            val age = if (newest == Long.MAX_VALUE) newest else newest + 1
            fun fits(way: Way) = Position(way, age).let { (before == null || before < it) && (after == null || it < after) }
            fun start(left: Boolean) = Hop(left, dot.replica, run = age, dot.seq)

            val left = after != null && (before == null || goesWithAfter(before, after, dot.replica))
            val beside = (if (left) after else before)?.way
            val way = beside?.fromTheTop().orEmpty().asSequence()
                .filter { it.last.left == left }
                .map { Way(it.before, if (it.last.author == dot.replica) it.last.copy(seq = dot.seq) else start(left)) }
                .firstOrNull(::fits)
                ?: if (beside == null || beside.size < MAX_HOPS) Way(beside, start(left)) else elsewhere(before, after, ::start).firstOrNull(::fits)
            return Position(way ?: throw ListSpotFullException(), age)
        }

        /** Every place where a way that [start]s a run can hang on the way to [before] or [after], or right below one of them. */
        private fun elsewhere(before: Position?, after: Position?, start: (Boolean) -> Hop): Sequence<Way> =
            listOfNotNull(before, after).asSequence()
                .flatMap { place -> place.way.fromTheTop().map { it.before } + place.way }
                .filter { it == null || it.size < MAX_HOPS }
                .flatMap { above -> listOf(Way(above, start(false)), Way(above, start(true))) }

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
 * The hops down to a [Position]: the way to the hop [before], and one more.
 *
 * It is a chain, so that ways with a beginning in common can hold it only once. Those that are read together do. Without that, a
 * message of 1 MB can fill hundreds of megabytes. Where two ways come to the same object, comparing them stops.
 */
internal class Way(val before: Way?, val last: Hop) : Comparable<Way> {
    val size: Int = (before?.size ?: 0) + 1
    private val hash: Int = 31 * before.hashCode() + last.hashCode()

    init {
        requireHops(size.toLong())
    }

    /** The part of this way that has [hops] hops. */
    fun first(hops: Int): Way? {
        var way: Way? = this
        while (way != null && way.size > hops) way = way.before
        return way
    }

    /** Every way on this one, the shortest first, and itself last. */
    fun fromTheTop(): List<Way> = generateSequence(this) { it.before }.toList().asReversed()

    /** How many hops this way and [other] have in common, from the top. */
    fun sharedWith(other: Way): Int {
        var mine = first(other.size)
        var theirs = other.first(size)
        var shared = minOf(size, other.size)
        while (mine != null && theirs != null && mine !== theirs) {
            if (mine.last != theirs.last) shared = mine.size - 1
            mine = mine.before
            theirs = theirs.before
        }
        return shared
    }

    override fun compareTo(other: Way): Int {
        if (this === other) return 0
        val shared = sharedWith(other)
        // With no hop left, one is on the way to the other, or they are the same.
        val mine = if (size > shared) first(shared + 1)?.last else null
        val theirs = if (other.size > shared) other.first(shared + 1)?.last else null
        return when {
            mine != null && theirs != null -> mine.compareTo(theirs)
            mine != null -> if (mine.left) -1 else 1
            theirs != null -> if (theirs.left) 1 else -1
            else -> 0
        }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is Way && size == other.size && hash == other.hash && sharedWith(other) == size

    override fun hashCode(): Int = hash
    override fun toString(): String = fromTheTop().joinToString(" ") { "${it.last}" }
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
 * Elements that share their way cost a sender little and a receiver much, so a small message could otherwise keep
 * whoever reads it busy for long.
 */
internal const val MAX_HOPS: Int = 512

internal fun requireHops(hops: Long) {
    require(hops <= MAX_HOPS) { "a position has $hops hops, where $MAX_HOPS is the most" }
}

/**
 * There is no room left at the spot in a list where an element was to go. It takes hundreds of elements that were each put right
 * beside the last one. Nothing was changed.
 *
 * To go on, *one* device writes the whole list again, with [JsonEditor.set]. That gives each element a short position. It also makes each a new element, so
 * what somebody else changes meanwhile in an old one will stand beside the new one. The spot is full for everybody, so if two
 * devices do it at once, each element is there twice. An app should so let a person do it, or one device that all agree on.
 */
public class ListSpotFullException internal constructor() : IllegalStateException(
    "no room for another element at this spot of the list: its position would have more than $MAX_HOPS hops. Let one device set the whole " +
        "list again to make room. If two do it at once, each element is there twice. The elements are new ones then, and what others " +
        "change meanwhile in the old ones stands beside them",
)
