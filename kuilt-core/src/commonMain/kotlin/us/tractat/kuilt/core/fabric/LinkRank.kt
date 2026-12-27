package us.tractat.kuilt.core.fabric

/**
 * Which of two links between the same two peers is kept: the greater one. `docs/architecture/nw-rejoin.md` has the rule.
 *
 * It is made from what the two ends said on the link and nothing else, so both ends rank it alike. Nothing that one end
 * alone knows may come into it, such as which link was dialled, or which has been silent.
 *
 *  1. **The two drop counts, added.** An end that has let the peer go says so on its next link, which so outranks every
 *     link from before. The other end may not have noticed that the old one is dead.
 *  2. **Then the smaller nonce.** That settles two links dialled at the same moment.
 */
internal class LinkRank private constructor(private val drops: Long, private val nonce: String) : Comparable<LinkRank> {
    override fun compareTo(other: LinkRank): Int =
        drops.compareTo(other.drops).takeIf { it != 0 } ?: other.nonce.compareTo(nonce)

    override fun toString(): String = "drops=$drops, nonce=$nonce"

    companion object {
        /** The rank of the link on which the two ends said these, in either order. */
        fun of(one: ReplaceableSettings, other: ReplaceableSettings): LinkRank {
            // A far end can name any count, so the sum stops at the top and never wraps.
            val drops = if (one.drops > Long.MAX_VALUE - other.drops) Long.MAX_VALUE else one.drops + other.drops
            return LinkRank(drops, listOf(one, other).map { it.nonce.toHexString() }.sorted().joinToString(":"))
        }
    }
}
