package us.tractat.kuilt.nw

import us.tractat.kuilt.core.PeerId

/**
 * How many times a seam has dropped a peer from `peers`, whoever the peer was (#4372).
 *
 * A far end can send any 64 bits, so a negative one is refused here, and every sum stops at [MAX] and never wraps.
 */
internal class NwDropCount(val value: Long) : Comparable<NwDropCount> {
    init {
        require(value >= 0) { "malformed NwDropCount: $value is negative" }
    }

    /** One more, or [MAX]. */
    fun next(): NwDropCount = this + ONE

    /** Both together, or [MAX]. */
    operator fun plus(other: NwDropCount): NwDropCount =
        if (value > Long.MAX_VALUE - other.value) MAX else NwDropCount(value + other.value)

    override fun compareTo(other: NwDropCount): Int = value.compareTo(other.value)
    override fun equals(other: Any?): Boolean = other is NwDropCount && value == other.value
    override fun hashCode(): Int = value.hashCode()
    override fun toString(): String = value.toString()

    companion object {
        val ZERO = NwDropCount(0)
        val MAX = NwDropCount(Long.MAX_VALUE)
        private val ONE = NwDropCount(1)
    }
}

/**
 * Which of two links to one peer is kept: the greater rank (#4372).
 *
 * It is made from the link's two hellos and nothing else. Both ends have read the same two, so both keep the same
 * link. Nothing that one end alone knows may come into it, such as which link was dialled, or which has been silent.
 *
 *  1. **The two counts, added.** An end that has dropped the peer says so in its next hello, so a link opened since
 *     then outranks one from before, though the other end has not noticed that the old one is dead.
 *  2. **Then the smaller [canonicalLinkNonce].** That settles two links dialled at the same moment.
 */
internal class NwLinkRank private constructor(
    private val drops: NwDropCount,
    private val nonce: String,
) : Comparable<NwLinkRank> {

    override fun compareTo(other: NwLinkRank): Int = compareValuesBy(this, other) { it.drops }.takeIf { it != 0 } ?: other.nonce.compareTo(nonce)

    override fun toString(): String = "drops=$drops, nonce=$nonce"

    companion object {
        /** The rank of the link these two hellos were written on, in either order. */
        fun of(one: NwHello, other: NwHello): NwLinkRank =
            NwLinkRank(one.drops + other.drops, canonicalLinkNonce(one.nonce, other.nonce))
    }
}

/**
 * The highest count read from each peer (#4372). A peer whose hello says a lower one has started again and forgotten its
 * count. It is told the higher one, or its new links would go on losing to one from its earlier run.
 *
 * It holds the last [cap] peers heard from. One that falls out is told nothing: its links may lose once for each drop
 * of its earlier run, and no more.
 *
 * Not thread-safe: [NwSeam] calls it under its lock.
 */
internal class NwCountsRead(private val cap: Int) {
    private val highest = LinkedHashMap<PeerId, NwDropCount>()

    /** [peer]'s hello said [count]. Returns what to tell it, or `null` if it has forgotten nothing. */
    fun read(peer: PeerId, count: NwDropCount): NwDropCount? {
        val before = highest.remove(peer)
        val forgotten = before?.takeIf { it > count }
        highest[peer] = forgotten ?: count
        if (highest.size > cap) highest.remove(highest.keys.first())
        return forgotten
    }

    fun clear() {
        highest.clear()
    }
}
