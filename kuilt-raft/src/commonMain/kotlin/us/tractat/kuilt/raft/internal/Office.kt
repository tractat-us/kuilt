package us.tractat.kuilt.raft.internal

import us.tractat.kuilt.raft.RaftRole

/**
 * What a node does in its group, as the engine sees it. [RaftRole] is what the app is told of it.
 *
 * To lead is two duties. A leader copies its log to the others and counts their answers: that is what the others need from it. It
 * also serves the app and the other nodes' proposals. The engine asks for each by name, so that one can be had without the other.
 */
internal sealed interface Office {
    val shown: RaftRole

    data object Learner : Office {
        override val shown: RaftRole get() = RaftRole.Learner
    }

    data object Follower : Office {
        override val shown: RaftRole get() = RaftRole.Follower
    }

    data object Candidate : Office {
        override val shown: RaftRole get() = RaftRole.Candidate
    }

    data object Leader : Office {
        /** Whether it takes proposals, reads and changes of the voters. Every leader does. */
        val serves: Boolean get() = true
        override val shown: RaftRole get() = RaftRole.Leader
    }
}
