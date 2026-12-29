package us.tractat.kuilt.game

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.raft.ClusterConfig
import us.tractat.kuilt.raft.LeadershipLostException
import us.tractat.kuilt.raft.MembershipChangeInProgressException
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.NotLeaderException
import us.tractat.kuilt.raft.RaftNode
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.raft.VoterNotCaughtUpException
import us.tractat.kuilt.raft.changeMembershipWithRetry
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger("us.tractat.kuilt.game.HostMembership")

/**
 * How long [HostMembership.keepAdmitting] pauses after a failed change. A closed node keeps the role
 * it had, so one closed while leading refuses every change and still says it leads: without a pause
 * the loop would spin on it.
 */
private val ADMISSION_RETRY_PAUSE: Duration = 200.milliseconds

/** The same pause after a change that did not fit the transport, whose budget moves as links come and go. */
private val OVER_BUDGET_RETRY_PAUSE: Duration = 5.seconds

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
 * loops read are updated under the same lock. A change that commits updates them once it has. One
 * that failed with the leadership may have landed, so once this host leads again [voters] is taken
 * from the node, and [spectators] loses whoever is no learner there. That config may not be committed
 * yet, but only this host, as leader, can replace it, and if it stops leading first both are done
 * again when it next leads.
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
 *
 * ## A change the transport cannot carry
 *
 * Each method throws [PayloadTooLarge] when the engine refuses the config it needs, leaving
 * [voters] and [spectators] as they were. A refused [admitVoter] can leave the joiner a learner,
 * because promoting it needs a larger config than admitting it; calling it again resumes there.
 */
internal class HostMembership(private val node: RaftNode, self: NodeId) {
    private val lock = Mutex()

    private val _voters = MutableStateFlow(setOf(self))

    /**
     * The voters this host has admitted, self included; updated once each change commits. After one
     * that failed, [followWhileLeading] and [keepAdmitting] take them from the node once it leads again.
     */
    val voters: StateFlow<Set<NodeId>> = _voters.asStateFlow()

    private val _spectators = MutableStateFlow(emptySet<NodeId>())

    /**
     * The spectators this host has admitted as permanent learners, each with a place in the gallery. One leaves when
     * [admitVoter] seats him or [dismissSpectator] takes him out.
     *
     * After a change that failed because this host lost its leadership, he is in here if he may be a learner: his
     * admission may have landed, and his removal may not have. Once the host leads again [followWhileLeading] and
     * [keepAdmitting] take him out if the node says that he is none. They add nobody: a learner who is not in here is a
     * joiner on his way to a seat.
     */
    val spectators: StateFlow<Set<NodeId>> = _spectators.asStateFlow()

    /**
     * Admit [joiner] as a learner, then promote it to voter, unless all [seats] are taken by then. Every
     * other member is kept.
     *
     * Returns `false` if the node will not promote it yet, because the joiner has not caught up (#4906). It is a learner
     * then, and the caller tries again. This does not wait for it: the lock would hold up every other change,
     * and a joiner that is away may never catch up.
     *
     * A joiner who was a spectator gives his place in the gallery up at the first try, and keeps it if every seat is taken by
     * then. If the seats go to others while he catches up, he has neither.
     * He is taken out of the config first: he comes back with an empty log, and what the node remembers of the old
     * one must not count for a voter.
     *
     * A joiner that is already a voter is left alone, so a voter is never added to the learner set as
     * well. The seats are counted under the lock and on the node, not in [voters], which can still show
     * a seat as open that an undone removal has filled. If they are all taken, [voters] is brought up to
     * date when this host leads. When it does not, the node's config may be undone, so this throws
     * [NotLeaderException], as the change itself would have.
     */
    suspend fun admitVoter(joiner: NodeId, seats: Int): Boolean = lock.withLock {
        val seated = node.membership.value.voters
        if (joiner !in seated && seated.size >= seats) {
            if (node.role.value !is RaftRole.Leader) throw NotLeaderException()
            _voters.value = seated
            return@withLock true
        }
        if (joiner !in seated) {
            if (joiner in _spectators.value) dismiss(joiner)
            commit { it.copy(learners = it.learners + joiner) }
            if (!promote(joiner)) return@withLock false
        }
        _voters.update { it + joiner }
        true
    }

    /** One attempt, and `false` if it is too early for it. */
    private suspend fun promote(joiner: NodeId): Boolean {
        val current = node.membership.value
        return try {
            node.changeMembership(current.copy(voters = current.voters + joiner, learners = current.learners - joiner))
            true
        } catch (e: VoterNotCaughtUpException) {
            logger.debug { "admission.waiting joiner=${joiner.value}: ${e.message}" }
            false
        } catch (e: MembershipChangeInProgressException) {
            logger.debug { "admission.waiting joiner=${joiner.value}: ${e.message}" }
            false
        }
    }

    /**
     * Take out every learner that is on its way to a seat. It would go on reading the game without having asked to watch. If
     * there is still a seat for it, the next loop that fills seats adds it again.
     */
    suspend fun dismissJoiners(): Unit = lock.withLock {
        commit { it.copy(learners = it.learners intersect _spectators.value) }
    }

    /**
     * Admit [spectator] as a permanent, non-voting learner. Every other member is kept.
     *
     * A seated voter is left alone, so nobody is a voter and a learner at once (#3684). It is checked
     * under the lock and on the node, as [admitVoter] counts seats, and [voters] is brought up to date
     * the same way, so a caller that waits for him to leave [voters] does wait. When this host does not
     * lead, this throws [NotLeaderException].
     */
    suspend fun admitSpectator(spectator: NodeId): Unit = lock.withLock {
        val seated = node.membership.value.voters
        if (spectator in seated) {
            if (node.role.value !is RaftRole.Leader) throw NotLeaderException()
            _voters.value = seated
            return@withLock
        }
        try {
            commit { it.copy(learners = it.learners + spectator) }
        } catch (e: LeadershipLostException) {
            // It may have landed, and then he holds a place that has to be freed one day.
            _spectators.update { it + spectator }
            throw e
        }
        _spectators.update { it + spectator }
    }

    /**
     * Remove [spectator] from the learners, and free his place, if he [isGone]. That is asked under the lock, since he can
     * be back by the time the change before this one is through. Every other member is kept, and so is he if he has a
     * seat by now.
     */
    suspend fun dismissSpectator(spectator: NodeId, isGone: () -> Boolean): Unit = lock.withLock {
        if (isGone()) dismiss(spectator)
    }

    private suspend fun dismiss(spectator: NodeId) {
        commit { it.copy(learners = it.learners - spectator) }
        _spectators.update { it - spectator }
    }

    /**
     * Run [admit], a loop that admits peers through this object, and run it again each time one of its
     * changes fails because this host lost its leadership, once it leads again (#3114). Any other
     * failure is thrown, except [PayloadTooLarge].
     *
     * A change too large for the transport (#2721) is tried again every [OVER_BUDGET_RETRY_PAUSE], since it
     * may fit later. Nobody is left to catch the refusal, and letting it out would end the game for every
     * seated player over one who does not fit. It warns once, then logs at debug.
     *
     * A change that failed may have landed all the same, so [voters] and [spectators] are brought up to the
     * node's config before each new run: a peer that was seated and has gone since will not be picked again,
     * and a spectator who was taken out and is back will be.
     */
    suspend fun keepAdmitting(admit: suspend () -> Unit) {
        var warnedOverBudget = false
        while (true) {
            val failure = try {
                return admit()
            } catch (e: LeadershipLostException) {
                e
            } catch (e: NotLeaderException) {
                e
            } catch (e: PayloadTooLarge) {
                e
            }
            if (failure is PayloadTooLarge) {
                val line = "admission.over-budget, trying again every $OVER_BUDGET_RETRY_PAUSE: ${failure.message}"
                if (warnedOverBudget) logger.debug { line } else logger.warn { line }
                warnedOverBudget = true
                delay(OVER_BUDGET_RETRY_PAUSE)
            } else {
                logger.info { "admission.failed, trying again once this host leads: $failure" }
                delay(ADMISSION_RETRY_PAUSE)
            }
            node.role.first { it is RaftRole.Leader }
            takeMembersWhileLeading()
        }
    }

    /** Remove [voter] from the voter set. Every other member is kept. */
    suspend fun evict(voter: NodeId): Unit = lock.withLock {
        commit { it.copy(voters = it.voters - voter) }
        _voters.update { it - voter }
    }

    /**
     * Take [voters] from the node, and whoever is no learner there out of [spectators], each time its role
     * or its config changes while it leads, until cancelled (#4636).
     *
     * A change that failed with the leadership may have landed, and a later leader may keep it or undo
     * it. While this host does not lead, its node's config can be one that will be undone, so both
     * hold what they last knew. Once the host leads again its own log decides, and so does its config.
     */
    suspend fun followWhileLeading() {
        combine(node.role, node.membership) { _, _ -> }.collect { takeMembersWhileLeading() }
    }

    private suspend fun takeMembersWhileLeading() = lock.withLock {
        if (node.role.value is RaftRole.Leader) {
            val config = node.membership.value
            _voters.value = config.voters
            _spectators.update { it intersect config.learners }
        }
    }

    /** Commit [delta] applied to the current membership; a delta that changes nothing commits nothing. */
    private suspend fun commit(delta: (ClusterConfig) -> ClusterConfig) {
        val current = node.membership.value
        val target = delta(current)
        if (target != current) node.changeMembershipWithRetry(target)
    }
}
