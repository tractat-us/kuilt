package us.tractat.kuilt.raft

/**
 * The role a node holds at a given instant in Raft's state machine.
 *
 * A node listed in [ClusterConfig.learners] is a [Learner]: it receives log
 * replication from the leader, counts toward no quorum, and does not stand for election.
 *
 * **The exception is a voter that is made a learner.** It keeps its role until it knows
 * that this change is committed, and may be elected until then, since the group can need
 * it to finish the change. A node that restarts has forgotten what is committed. So with
 * that change still in its log it is a [Follower] again until a leader tells it, however
 * long ago the change was made. If the whole group restarts, it may even be [Leader] for
 * a moment. The voters do not follow it, so it commits nothing, and steps down.
 *
 * A learner can still call [RaftNode.propose]; the call forwards to the current
 * leader like any non-leader role, and the committed entry replicates back.
 */
public sealed interface RaftRole {
    /**
     * This node won a quorum vote and is currently the elected leader.
     *
     * The leader is the only node that accepts [RaftNode.propose] calls. It
     * sends heartbeats and replicates log entries to all other cluster members.
     */
    public data object Leader : RaftRole

    /**
     * This node is following the current leader and replicating its log.
     *
     * All cluster members start as followers and return to this role whenever
     * they observe a higher term or receive a valid AppendEntries from a leader.
     */
    public data object Follower : RaftRole

    /**
     * This node has not heard from a leader within the election timeout and is
     * soliciting votes to become the new leader.
     *
     * A candidate transitions to [Leader] when it receives votes from a quorum,
     * or back to [Follower] when it discovers a higher term.
     */
    public data object Candidate : RaftRole

    /**
     * This node is a learner: it receives replicated entries, its vote counts
     * for nothing, and it does not stand for election.
     *
     * Learners appear in [ClusterConfig.learners], not [ClusterConfig.voters].
     * [RaftNode.propose] on a learner forwards the command to the current leader
     * (Raft §8) exactly like a [Follower] or [Candidate] would; the learner is
     * never the appender. The committed entry replicates back to the learner
     * through the normal AppendEntries path.
     */
    public data object Learner : RaftRole
}
