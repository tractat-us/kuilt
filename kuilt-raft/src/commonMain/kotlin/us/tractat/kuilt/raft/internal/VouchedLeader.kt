package us.tractat.kuilt.raft.internal

import us.tractat.kuilt.raft.LeaderForTerm
import us.tractat.kuilt.raft.NodeId

/**
 * The leader that a voter of this node's own set says it follows, whether or not that set names the leader too (#4899).
 *
 * A node that was away while the voters changed holds an old set. It refuses a leader that the old set does not name,
 * and only that leader can bring it the new one. So it asks the voters that it knows, and takes messages from the leader
 * that one of them names: from that leader alone, and for all of that term alone. The word does not end when a set names the
 * leader. The node may get that leader's log in pieces, and the set in one piece can name it while the next does not.
 *
 * It is lost in a restart, and asking again costs one round.
 */
internal class VouchedLeader {
    private var named: LeaderForTerm? = null

    /** Whether a voter has vouched for [from] as the leader of [term]. */
    fun covers(from: NodeId, term: Long?): Boolean = named?.let { it.leaderId == from && it.term == term } ?: false

    /**
     * A voter says that it follows [claim]. Returns `false` if somebody else is already vouched for in that term. A term has
     * one leader, so one of the two voters lies, or was lied to, and the first word stands: a second one is no reason to switch.
     */
    fun take(claim: LeaderForTerm): Boolean {
        val before = named
        if (before != null && before.term > claim.term) return true
        if (before != null && before.term == claim.term) return before.leaderId == claim.leaderId
        named = claim
        return true
    }
}
