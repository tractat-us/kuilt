package us.tractat.kuilt.raft.internal

import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftRole

/**
 * What a node does in its group, as the engine sees it. The app is told of it in two values, [shown] and [leader].
 *
 * To lead is two duties. A leader copies its log to the others and counts their answers: that is what the others need from it. It
 * also serves the app and the other nodes' proposals. The engine asks for each by name, since a [Caretaker] has only the first.
 *
 * What kind of leader a node is does not change within a term. The memory of request ids relies on it: a leader that began to serve
 * half way would not know the requests that it had committed before, and would append one of them again.
 */
internal sealed interface Office {
    val shown: RaftRole

    /** Whom the app is told to be the leader. `null` while this node knows none. */
    val leader: NodeId?

    /** It has won its term: it copies its log to the others, counts their answers, and commits. */
    val leads: Boolean

    /** It takes proposals, reads and changes of the voters, its own app's and those that others forward. */
    val serves: Boolean

    data class Learner(override val leader: NodeId?) : Office {
        override val shown: RaftRole get() = RaftRole.Learner
        override val leads: Boolean get() = false
        override val serves: Boolean get() = false
    }

    data class Follower(override val leader: NodeId?) : Office {
        override val shown: RaftRole get() = RaftRole.Follower
        override val leads: Boolean get() = false
        override val serves: Boolean get() = false
    }

    data object Candidate : Office {
        override val shown: RaftRole get() = RaftRole.Candidate
        override val leader: NodeId? get() = null
        override val leads: Boolean get() = false
        override val serves: Boolean get() = false
    }

    data class Leader(val self: NodeId) : Office {
        override val shown: RaftRole get() = RaftRole.Leader
        override val leader: NodeId get() = self
        override val leads: Boolean get() = true
        override val serves: Boolean get() = true
    }

    /**
     * It has won its term, and is too old for its own log (#4572). Somebody has to lead, or its log might never reach a node that can read it. So
     * it brings the others up to date, and hands over by itself: see [SuccessorSearch]. The apps are told that there is no leader, its own included.
     */
    data object Caretaker : Office {
        override val shown: RaftRole get() = RaftRole.Follower
        override val leader: NodeId? get() = null
        override val leads: Boolean get() = true
        override val serves: Boolean get() = false
    }
}
