package us.tractat.kuilt.game

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import us.tractat.kuilt.raft.ClusterConfig
import us.tractat.kuilt.raft.LeadershipLostException
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.NotLeaderException
import us.tractat.kuilt.raft.RaftNode
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.raft.changeMembershipWithRetry
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

private val logger = KotlinLogging.logger("us.tractat.kuilt.game.HostMembership")

/**
 * How long [HostMembership.keepAdmitting] pauses after a failed change. A closed node keeps the role
 * it had, so one closed while leading refuses every change and still says it leads: without a pause
 * the loop would spin on it.
 */
private val ADMISSION_RETRY_PAUSE: Duration = 200.milliseconds

/**
 * [gameHost]'s only membership writer: every config it commits is the node's current config plus
 * exactly the one delta the caller intends, so a change never removes a member it did not mean to.
 *
 * Three loops change the host's membership — the voter admission loop, the spectator admission
 * loop and [VoterLivenessMonitor]'s eviction loop — each in its own coroutine. Each used to build an
 * absolute [ClusterConfig] from its own view, so one loop's change silently undid another's: a
 * voter admitted after a spectator committed a config with no learners at all, and the spectator
 * stopped receiving the log (#3135). Here every change is a transform of
 * [RaftNode.membership] read under one [Mutex], and the [voters] and [spectators] snapshots the
 * loops read are updated under the same lock. A change that commits updates them once it has. After
 * one that failed, [reread] or [keepAdmitting] takes voters from the node, whose config may not be
 * committed: a later leader can still undo it, and these snapshots do not follow that.
 *
 * ## Why resending a target on retry is safe here
 *
 * [changeMembershipWithRetry] resends the same absolute target after a
 * `MembershipChangeInProgressException`, and with a second writer that target can be stale (#3128).
 * Under this lock there is no second writer on this node, and each change that returns has
 * committed, so the only refusal left is an uncommitted config this node inherited on winning an
 * election. [RaftNode.membership] adopts a config on append, so the target was computed from that
 * inherited entry, and committing it changes nothing the target depends on.
 *
 * That premise is the whole guarantee: it holds only while nothing else on the host calls
 * [RaftNode.changeMembership]. A caller that changes the host's membership directly through
 * [GameSession.node] can still race these loops.
 */
internal class HostMembership(private val node: RaftNode, self: NodeId) {
    private val lock = Mutex()

    private val _voters = MutableStateFlow(setOf(self))

    /**
     * The voters this host has admitted, self included; updated once each change commits, and by
     * [reread] and [keepAdmitting] after one that failed.
     */
    val voters: StateFlow<Set<NodeId>> = _voters.asStateFlow()

    private val _spectators = MutableStateFlow(emptySet<NodeId>())

    /** The spectators this host has admitted as permanent learners. */
    val spectators: StateFlow<Set<NodeId>> = _spectators.asStateFlow()

    /**
     * Admit [joiner] as a learner, then promote it to voter. Every other member is kept.
     *
     * A joiner that is already a voter is left alone: two admission loops (the latecomer loop and
     * the eviction's replacement) can both pick the same peer, and the second must not add a voter
     * to the learner set as well.
     */
    suspend fun admitVoter(joiner: NodeId): Unit = lock.withLock {
        if (joiner !in node.membership.value.voters) {
            commit { it.copy(learners = it.learners + joiner) }
            commit { it.copy(voters = it.voters + joiner, learners = it.learners - joiner) }
        }
        _voters.update { it + joiner }
    }

    /** Admit [spectator] as a permanent, non-voting learner. Every other member is kept. */
    suspend fun admitSpectator(spectator: NodeId): Unit = lock.withLock {
        commit { it.copy(learners = it.learners + spectator) }
        _spectators.update { it + spectator }
    }

    /**
     * Run [admit], a loop that admits peers through this object, and run it again each time one of its
     * changes fails because this host lost its leadership, once it leads again (#3114). Any other
     * failure is thrown.
     *
     * A change that failed may have landed all the same. Before each new run, any voter the node has
     * and [voters] lacks is added, because a peer that has gone since will not be picked again.
     */
    suspend fun keepAdmitting(admit: suspend () -> Unit) {
        while (true) {
            val failure = try {
                return admit()
            } catch (e: LeadershipLostException) {
                e
            } catch (e: NotLeaderException) {
                e
            }
            logger.info { "admission.failed, trying again once this host leads: $failure" }
            delay(ADMISSION_RETRY_PAUSE)
            node.role.first { it is RaftRole.Leader }
            lock.withLock { _voters.update { it + node.membership.value.voters } }
        }
    }

    /** Remove [voter] from the voter set. Every other member is kept. */
    suspend fun evict(voter: NodeId): Unit = lock.withLock {
        commit { it.copy(voters = it.voters - voter) }
        _voters.update { it - voter }
    }

    /**
     * Take [voters] from the node after a change failed with its outcome unknown, so that a voter the
     * change did add is one this host knows about.
     *
     * [inDoubt] is kept if it is still in [voters], which means its own [evict] is what failed. The node
     * adopts a config on append, so its membership can already lack a voter whose removal a later
     * leader then undoes. Kept, it can be evicted again: if the removal stood, that commits nothing,
     * and the caller goes on to refill the seat.
     */
    suspend fun reread(inDoubt: NodeId): Unit = lock.withLock {
        _voters.update { known -> node.membership.value.voters + known.filter { it == inDoubt } }
    }

    /** Commit [delta] applied to the current membership; a delta that changes nothing commits nothing. */
    private suspend fun commit(delta: (ClusterConfig) -> ClusterConfig) {
        val current = node.membership.value
        val target = delta(current)
        if (target != current) node.changeMembershipWithRetry(target)
    }
}
