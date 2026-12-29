package us.tractat.kuilt.raft

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Applies a membership change to this node, retrying while a prior change is still settling, or while a member that the
 * change needs has not yet caught up.
 *
 * Raft serializes membership changes: only one config entry may be uncommitted at a time, so a
 * change requested while an earlier one is still in flight fails with
 * [MembershipChangeInProgressException]. This helper waits [retryDelay] and tries again — once the
 * in-flight change commits, the next attempt succeeds.
 *
 * A learner that has only just been added needs a moment to read the log, and a leader that has only just been elected has
 * heard from nobody yet, so [VoterNotCaughtUpException] is retried in the same way. A node that is no member is sent nothing
 * and never catches up, so for one of those it is thrown at once.
 *
 * The receiver is a **fixed** [RaftNode]: this does not re-acquire the leader between attempts. If
 * leadership is lost mid-retry, [changeMembership] throws [NotLeaderException] or
 * [LeadershipLostException], which propagates immediately. A caller
 * that needs a fresh leader must await one **once** before calling (e.g. `mesh.awaitLeader()`).
 *
 * Failure contract:
 * - **Success** — returns as soon as an attempt's [changeMembership] commits.
 * - **Give up** — after [maxAttempts] refusals, **throws** [VoterNotCaughtUpException] if that was the last one,
 *   and [IllegalStateException] otherwise. This is a hard failure, not a silent no-op: a genuinely stuck cluster
 *   (no leader, or a leader that keeps losing leadership) surfaces to the caller rather than leaving
 *   the change unapplied without a trace.
 * - **[CancellationException]** is rethrown immediately (structured-concurrency correctness).
 * - Any other throwable propagates unchanged.
 *
 * @param newConfig the target [ClusterConfig] to commit.
 * @param maxAttempts the maximum number of attempts before giving up.
 * @param retryDelay the delay between retry attempts.
 * @throws IllegalStateException if the change does not commit within [maxAttempts] attempts.
 * @throws VoterNotCaughtUpException if a new voter is no member yet, or somebody the change needs has not caught up by the last attempt.
 */
public suspend fun RaftNode.changeMembershipWithRetry(
    newConfig: ClusterConfig,
    maxAttempts: Int = 20,
    retryDelay: Duration = 200.milliseconds,
) {
    repeat(maxAttempts) { attempt ->
        try {
            changeMembership(newConfig)
            return
        } catch (e: CancellationException) {
            throw e
        } catch (e: MembershipChangeInProgressException) {
            delay(retryDelay)
        } catch (e: VoterNotCaughtUpException) {
            val members = membership.value
            if (attempt == maxAttempts - 1 || !(members.voters + members.learners).containsAll(e.nodes)) throw e
            delay(retryDelay)
        }
    }
    error("changeMembership gave up after $maxAttempts attempts for config=$newConfig")
}
