package us.tractat.kuilt.core.fabric

/**
 * Which of two links between the same two peers is kept: the greater one. `docs/architecture/nw-rejoin.md` has the rule.
 *
 * It is made from what the two ends said on the link and nothing else, so both ends rank it alike. Nothing that one end
 * alone knows may come into it, such as which link was dialled, or which has been silent.
 *
 *  1. **The number.** Each end says the number of the link that it has with the peer, or of the last one that it lost. The
 *     later of the two is this link's, and one more if either end has no link to the peer that it trusts. So such an end's
 *     link outranks every one from before, though the other end may not have noticed that the old one is dead.
 *  2. **Then the smaller nonce.** That settles two links dialled at the same moment, and a dial over a link that nobody doubts.
 *
 * @property number which link of the two peers it is, in the order in which they replace each other. The first is 1.
 */
internal class LinkRank private constructor(val number: Long, private val nonce: String) : Comparable<LinkRank> {
    override fun compareTo(other: LinkRank): Int =
        number.compareTo(other.number).takeIf { it != 0 } ?: other.nonce.compareTo(nonce)

    override fun toString(): String = "number=$number, nonce=$nonce"

    companion object {
        /** The rank of the link on which the two ends said these, in either order. */
        fun of(one: ReplaceableSettings, other: ReplaceableSettings): LinkRank {
            val later = maxOf(one.standing.number, other.standing.number)
            // A far end can name any number, so it stops at the top and never wraps. Links with that number tie.
            val starts = (one.standing.trustsNoLink || other.standing.trustsNoLink) && later < Long.MAX_VALUE
            return LinkRank(if (starts) later + 1 else later, listOf(one, other).map { it.nonce.toHexString() }.sorted().joinToString(":"))
        }
    }
}

/**
 * How one end stands with a peer, as it says it on a new link to that peer.
 *
 * @property number the [LinkRank.number] of the link that it has with the peer, or of the last one that it lost, or 0.
 * @property trustsNoLink whether it has no link to the peer, or has one that it doubts.
 */
internal data class LinkStanding(val number: Long, val trustsNoLink: Boolean) {
    init {
        require(number >= 0) { "a link's number is never negative, was $number" }
    }

    companion object {
        /** That of an end that knows of no link to the peer. */
        val NEW: LinkStanding = LinkStanding(number = 0, trustsNoLink = true)
    }
}
