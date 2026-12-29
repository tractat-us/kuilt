package us.tractat.kuilt.raft.internal

import us.tractat.kuilt.raft.LeaderForTerm
import us.tractat.kuilt.raft.NodeId

/**
 * A leader that this node's own voter set does not name, and that a voter which it does name says it follows (#4899).
 *
 * A node that was away while the voters changed holds an old set. It refuses a leader that the old set does not name,
 * and only that leader can bring it the new one. So it asks the voters that it knows, and takes messages from the leader
 * that one of them names: from that leader alone, in that term alone, and until its own set names the leader too.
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

    /** From now on [voters] decides, if it names the leader. */
    fun yieldTo(voters: Set<NodeId>) {
        if (named?.leaderId in voters) named = null
    }
}
