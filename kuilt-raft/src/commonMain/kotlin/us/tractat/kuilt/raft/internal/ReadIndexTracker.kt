package us.tractat.kuilt.raft.internal

import kotlinx.coroutines.CompletableDeferred
import us.tractat.kuilt.raft.NodeId

/** Captures a pending readIndex() call, to be resolved when a quorum heartbeat round confirms freshness. */
internal data class PendingRead(val readIndex: Long, val sinceRound: Long, val deferred: CompletableDeferred<Long>)

/**
 * A readIndex() call parked on the current-term no-op gate (§8). Holds both the caller's [deferred] and
 * the [reinvoke] closure that re-runs the request once the no-op commits ([ReadIndexTracker.onNoOpCommitted]).
 * Pairing them lets [ReadIndexTracker.failAll] complete the captured [deferred] on leadership loss/teardown
 * instead of dropping it (#1235) — the happy path still drains via [reinvoke].
 */
internal data class GatedRead(val deferred: CompletableDeferred<Long>, val reinvoke: () -> Unit)

/**
 * Leader-side linearizable-read (readIndex, §3.6–3.7 / §6.4) state machine. Owns the read-freshness
 * bookkeeping — the in-flight [PendingRead] queue, the per-voter last-ACK round, the monotonic
 * heartbeat [round] nonce, the current-term no-op gate index, and the parked re-invocations waiting on
 * that gate — plus the freshness/quorum arithmetic that decides when a read is confirmed. It is a
 * **synchronous, decision-returning** machine: it never sends, traces, mutates engine/[RaftState]
 * fields, or completes the read deferreds on the confirm/resolve path. The engine keeps every
 * `send(...)`, `emitTrace(...)`, `debug { }`, and `deferred.complete(...)` side-effect at the call
 * site; the machine returns *what* the engine should do next.
 *
 * The heartbeat [round] nonce lives here because it exists *for* read freshness: the engine stamps it
 * into outgoing `AppendEntries`/`InstallSnapshot` sends (`round = tracker.round`), bumps it once per
 * heartbeat tick ([bumpRound]), and followers echo it back so an ACK can be credited to the exact
 * round it answered. It has a second consumer: [SnapshotSender.onAck] tells a snapshot ack for the
 * current transfer from a late one for an earlier transfer by the echoed round (#2843).
 *
 * **BLOCKER 1 — round-slip nonce (do not regress).** [recordAck] stores the `echoedRound` the follower
 * actually answered — the round the leader stamped into the request that triggered the response — NOT
 * the current [round] at receipt. A read queued at `sinceRound = H` counts a voter as fresh only when
 * [lastAckRound]`[v] > H` ([resolve]). Without the nonce, an ACK generated in response to a round-H
 * heartbeat but arriving after the round advanced to `H+1` would be credited to `H+1` and wrongly
 * appear fresh for a read queued at `sinceRound = H` (round-slip). Crediting to the echoed round `H`
 * correctly excludes it. An echo *above* [round] is discarded outright (#1817) — an honest echo can
 * never exceed it, so nothing is lost, and a nonce admits no conservative in-range reading the way a
 * quantity does (see [recordAck]).
 *
 * **[recordAck] is fed by two engine lanes, and each needs its own pin** (#2050). The property is
 * one function's, but the `echoedRound` reaching it is minted per lane — `onAppendEntriesResponse`
 * and `onInstallSnapshotResponse` — so a regression on either lane is invisible to the other's
 * tests. Pinned by `roundSlipAckDoesNotConfirmReadIndex` (AppendEntries lane),
 * `InstallSnapshotReadFreshnessTest` (InstallSnapshot lane, both the receipt end and the five
 * `echoedRound = m.round` send sites), and `ReadIndexRoundClampTest` for the discard-vs-clamp
 * disposition of [recordAck] itself.
 *
 * `staleAckDoesNotConfirmReadIndex` is deliberately **not** in that list, though it long was: it
 * pins the *per-voter* half of BLOCKER 1 (a cumulative contact set inflating the quorum count), not
 * the nonce. Both ACKs it injects carry the default `echoedRound = 0L`, so its stale/fresh
 * distinction is carried by delivery order; crediting the round at receipt instead of the echo
 * leaves it green.
 *
 * **BLOCKER 2 — joint dual-majority (do not regress).** Freshness is checked via
 * [MembershipState.quorumOfContacts], which during a Joint configuration requires an independent fresh
 * majority in BOTH the old and new voter sets. Counting only the new (effective) config would let a
 * new-only majority confirm a read while the old majority is unreachable — violating linearizability
 * for writes committed under the old majority not yet covered by the new one. The single-voter
 * fast-path in [request] uses the same [MembershipState.quorumOfContacts] (with an empty contact set)
 * rather than `effectiveConfig.quorumSize == 1`, so a shrinking Joint (old={v1,v2,v3}, new={v1}) does
 * not bypass the old-majority requirement. Pinned by
 * `shrinkingJointFastPathDoesNotConfirmReadWithoutOldMajority` /
 * `jointConsensusReadRequiresBothOldAndNewMajority`.
 *
 * **Current-term no-op gate (§5.4.2 / §8 leader-completeness — do not regress).** A fresh leader's
 * commitIndex may not yet reflect all prior-term entries until its own current-term no-op commits, so a
 * read returned before that point could be stale. [request] parks the read's re-invocation in the
 * no-op gate while `commitIndex < currentTermNoOpIndex`; [onNoOpCommitted] releases the parked
 * re-invocations once the no-op commits. Pinned by `freshLeaderReadIndexWaitsForCurrentTermNoOpToCommit`.
 *
 * **Design note (Raft §6.4):** reads fail only on step-down (no per-read timeout). A partitioned
 * leader that cannot form a quorum is stepped down by CheckQuorum within one election-timeout window,
 * at which point [failAll] delivers `LeadershipLostException` to all callers. Adding per-read timeouts
 * would require a timer per read and improve latency only in the partition case, not safety.
 *
 * **Deferred completion is exactly-once — for both queued and gated reads.** Every read's deferred is
 * completed exactly once. A queued [PendingRead] completes on the resolve/self-quorum path (from [resolve] /
 * [ReadDecision.ResolveNow]) or via [failAll] on step-down/teardown. A read still parked in the §8 no-op
 * gate is a [GatedRead] holding the caller's deferred alongside its re-invocation: on the happy path
 * [onNoOpCommitted] re-runs the re-invocation once the no-op commits, and on leadership loss/teardown
 * [failAll] completes the captured deferred with `LeadershipLostException` (§6.4) rather than dropping it —
 * closing the pre-existing #1235 liveness hole where a gated read hung its caller forever. [reset] (leader
 * re-election) drops any residual reads without completing them; by construction it only runs after
 * `relinquishToFollower` has already failed the prior term's reads, so nothing is leaked there.
 *
 * **Concurrency:** actor-confined exactly like the fields it holds — every method is called only from
 * inside the engine's single dispatch loop (or the init-restore coroutine that strictly precedes it).
 * Confinement is provided by that single dedicated actor coroutine draining `cmd`, which the repo
 * thread-safety rule sanctions as a real primitive. It holds no locks, launches no coroutines, and
 * must never be handed to a coroutine that isn't an actor message handler.
 */
internal class ReadIndexTracker {
    /**
     * Monotonically increasing per-leadership heartbeat round counter; bumped on each broadcast. The
     * engine stamps it into outgoing `AppendEntries`/`InstallSnapshot` sends and followers echo it back.
     *
     * **Monotonic per leadership, and [SnapshotSender.onAck] depends on it as well as read freshness.**
     * It resets only in [reset] at the start of a leadership, which pairs with
     * [SnapshotSender.abandonAll] at its end. A reset partway through a leadership would let a late
     * InstallSnapshot ack for a dropped transfer pass as an ack for its replacement, and silently
     * re-open the fake-`Complete` window #2843 closed.
     */
    var round: Long = 0L
        private set

    /** In-flight readIndex() calls awaiting a quorum heartbeat ACK in a round after sinceRound. */
    private val pendingReads = mutableListOf<PendingRead>()

    /**
     * Per-voter last-ACK round: maps each voter to the `echoedRound` its most recent
     * AppendEntriesResponse/InstallSnapshotResponse actually answered (BLOCKER 1 fix — the round the
     * follower confirmed, not the current [round] at receipt). Read by [resolve] to count only voters
     * whose ACK arrived *strictly after* a read was queued.
     */
    private val lastAckRound = mutableMapOf<NodeId, Long>()

    /**
     * The log index of the no-op appended on becoming leader (§5.4.2). readIndex() must wait until
     * commitIndex reaches this before returning — the leader-completeness gate (§8).
     */
    private var currentTermNoOpIndex = 0L

    /**
     * readIndex() calls waiting for the current-term no-op to commit. Each holds the caller's deferred
     * alongside the re-invocation of the engine's read-request entry point: [onNoOpCommitted] drains the
     * re-invocations once commitIndex ≥ [currentTermNoOpIndex] (the happy path), while [failAll] completes
     * the captured deferreds exceptionally on leadership loss/teardown so a gated read never hangs (#1235).
     */
    private val pendingNoOpGate = mutableListOf<GatedRead>()

    /**
     * Bump the heartbeat round before a broadcast so ACKs referencing it are strictly newer than any pre-send read. The
     * engine also bumps it where one peer's [EntryStream] begins again, to tell the answers from before that apart.
     */
    fun bumpRound() {
        round++
    }

    /**
     * Record that [from] answered a heartbeat that echoed [echoedRound] (BLOCKER 1a). Crediting the ACK
     * to the round it actually responded to — not the current [round] — is what defeats round-slip.
     *
     * An `echoedRound` above [round] is **discarded, not clamped** (#1817). [round] only ever increases
     * within a leadership term and only this leader stamps it into an outgoing request, so any round a
     * follower could honestly be echoing was necessarily stamped while [round] was at or below its
     * present value: an honest echo always satisfies `echoedRound <= round`, including a *late* one,
     * which keeps its older echoed round and so preserves BLOCKER 1. `echoedRound > round` is therefore
     * positive proof this leader never sent that round.
     *
     * Discarding rather than clamping is load-bearing, and this is the one place the [matchIndex]-style
     * precedent does **not** transfer. `matchIndex` is a *quantity*, so `minOf` with a valid bound is a
     * meaningful conservative answer. A round is a *nonce*: clamping maps a forged value onto the most
     * favourable value in range — the round the leader has just broadcast and not yet heard an answer
     * to — which is indistinguishable from an honest reply. That does not close the hole, it only
     * re-arms it per frame: echoing `Long.MAX_VALUE` on every response would keep the sender in
     * [resolve]'s fresh set for every read for the rest of the term, serving a stale read as
     * linearizable (§3.7). §6.4 freshness means the leader exchanged heartbeats with a majority *after
     * the read arrived*, and crediting an unanswered round severs exactly the request→response link the
     * nonce exists to enforce. Dropping the frame's freshness evidence is the only disposition that
     * preserves it — the sender simply stays at its last honestly-answered round.
     * Pinned by `forgedEchoArrivingAfterBumpMustNotConfirmRead`.
     */
    fun recordAck(from: NodeId, echoedRound: Long) {
        if (echoedRound <= round) lastAckRound[from] = echoedRound
    }

    /**
     * Forget the ack evidence of every peer outside [targets] — call on every membership change
     * (#3124). Dropping evidence is always conservative: it can only delay a read, never confirm one.
     */
    fun retain(targets: Set<NodeId>) {
        lastAckRound.keys.retainAll(targets)
    }

    /** Every peer this tracker holds ack evidence for. */
    fun ackedPeers(): Set<NodeId> = lastAckRound.keys.toSet()

    /** Arm the §5.4.2 leader-completeness gate: reads must not resolve before commit reaches [index]. */
    fun onNoOpAppended(index: Long) {
        currentTermNoOpIndex = index
    }

    /**
     * Handle a readIndex() request. The engine has already confirmed leadership; this decides freshness.
     *
     * - `commitIndex < currentTermNoOpIndex`: the §8 gate is not yet crossed — park [reinvoke] to be
     *   redelivered once the no-op commits ([onNoOpCommitted]) and return [ReadDecision.Gated].
     * - self alone is a fresh quorum ([MembershipState.quorumOfContacts] with no contacts — Simple
     *   single-voter, or a Joint where self majorities BOTH sets): return [ReadDecision.ResolveNow] so
     *   the engine completes the deferred immediately.
     * - otherwise: queue a [PendingRead] captured at the current [round] and return [ReadDecision.Queued]
     *   for the engine to log; it resolves on a later post-queue quorum ACK ([resolve]).
     */
    fun request(
        deferred: CompletableDeferred<Long>,
        commitIndex: Long,
        membership: MembershipState,
        selfId: NodeId,
        reinvoke: () -> Unit,
    ): ReadDecision {
        // §8 leader-completeness gate: block until the current-term no-op commits. Park the caller's
        // deferred alongside its re-invocation so failAll can complete it on leadership loss (#1235).
        if (commitIndex < currentTermNoOpIndex) {
            pendingNoOpGate += GatedRead(deferred, reinvoke)
            return ReadDecision.Gated
        }
        val ri = commitIndex
        if (membership.quorumOfContacts(emptySet(), selfId)) {
            // Self alone constitutes a quorum of every active voter set (Simple single-voter, or Joint
            // where self is a majority of BOTH old and new). Freshness is trivially satisfied.
            // NOTE: gating on effectiveConfig.quorumSize == 1 is wrong during a shrinking Joint:
            // effectiveConfig = new, so quorumSize = 1 fires even when old still needs a majority.
            return ReadDecision.ResolveNow(ri)
        }
        // Multi-voter: queue the read to be resolved when a post-queue heartbeat round ACK majority arrives.
        pendingReads += PendingRead(ri, round, deferred)
        return ReadDecision.Queued(ri, round, pendingReads.size)
    }

    /**
     * Resolve any pending reads whose `sinceRound` predates the current [round], provided a voter-quorum
     * has ACKed in a round *strictly after* the read was queued. Returns the reads the engine should
     * confirm (emit `ReadIndexConfirmed` + complete the deferred); the machine has already removed them
     * from its queue. Also opportunistically drops reads whose deferred the caller already cancelled.
     *
     * BLOCKER 1 (round-slip): a voter counts as fresh only when [lastAckRound]`[v] > read.sinceRound`,
     * and [lastAckRound] holds the echoed round the follower answered (see [recordAck]).
     * BLOCKER 2 (joint dual-majority): [MembershipState.quorumOfContacts] requires a fresh majority in
     * BOTH the old and new voter sets during a Joint config.
     */
    fun resolve(membership: MembershipState, selfId: NodeId): List<PendingRead> {
        if (pendingReads.isEmpty()) return emptyList()
        // Drop reads whose caller cancelled before we resolved them.
        pendingReads.removeAll { it.deferred.isCompleted }
        if (pendingReads.isEmpty()) return emptyList()
        val now = round
        val ready = pendingReads.filter { read ->
            // Only voters whose ACK arrived strictly after the read was queued count as fresh.
            val freshContacts = lastAckRound.filterValues { ackRound -> ackRound > read.sinceRound }.keys
            // BLOCKER 2: require fresh quorum of BOTH old and new voter sets for Joint config.
            membership.quorumOfContacts(freshContacts, selfId) && now > read.sinceRound
        }
        if (ready.isEmpty()) return emptyList()
        pendingReads.removeAll(ready)
        return ready
    }

    /**
     * The commit index reached [commitIndex]; if that crosses the current-term no-op gate, return the
     * parked read re-invocations for the engine to re-run (and clear them). Returns empty when the gate
     * is not yet crossed or nothing is parked.
     */
    fun onNoOpCommitted(commitIndex: Long): List<() -> Unit> {
        if (commitIndex < currentTermNoOpIndex || pendingNoOpGate.isEmpty()) return emptyList()
        val gated = pendingNoOpGate.map { it.reinvoke }
        pendingNoOpGate.clear()
        return gated
    }

    /**
     * Reset read state for a new leadership term (becomeLeader): clear the pending reads, the no-op
     * gate, the round nonce, and the last-ACK rounds. Does NOT clear [currentTermNoOpIndex] — the caller
     * arms it immediately afterwards via [onNoOpAppended] when it appends the term's no-op, matching the
     * pre-extraction ordering. Any reads from a prior term were already failed by [failAll] on
     * relinquish, so nothing is leaked.
     */
    fun reset() {
        pendingReads.clear()
        pendingNoOpGate.clear()
        round = 0L
        lastAckRound.clear()
    }

    /**
     * Fail every in-flight readIndex() deferred with [cause] — the relinquish/step-down and
     * actor-teardown path. Completes both the queued [PendingRead]s and the no-op-[GatedRead]s exactly
     * once, then clears both queues.
     *
     * **#1235 fix:** the [pendingNoOpGate] entries now carry the caller's deferred (not just the opaque
     * re-invocation closure), so a read still gated on the current-term no-op at the moment leadership is
     * lost is completed with `LeadershipLostException` here instead of being dropped — it no longer hangs
     * its caller forever. The happy-path drain ([onNoOpCommitted], on no-op commit) is unchanged.
     */
    fun failAll(cause: Throwable) {
        pendingReads.forEach { it.deferred.completeExceptionally(cause) }
        pendingReads.clear()
        pendingNoOpGate.forEach { it.deferred.completeExceptionally(cause) }
        pendingNoOpGate.clear()
    }

    /** The engine's next action after a readIndex() request whose leadership was already confirmed. */
    sealed interface ReadDecision {
        /** Gated on the current-term no-op — the request's re-invocation was parked for redelivery. */
        data object Gated : ReadDecision

        /** Self alone is a fresh quorum — the engine completes the deferred with [readIndex] now. */
        data class ResolveNow(val readIndex: Long) : ReadDecision

        /** Queued at [sinceRound] ([pendingCount] now outstanding) — the engine logs and awaits a quorum ACK. */
        data class Queued(val readIndex: Long, val sinceRound: Long, val pendingCount: Int) : ReadDecision
    }
}
