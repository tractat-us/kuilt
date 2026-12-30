/**
 * # kuilt-raft — distributed Raft consensus for Kotlin Multiplatform
 *
 * `kuilt-raft` implements the [Raft consensus algorithm](https://raft.github.io)
 * on top of any [RaftTransport], which is itself typically backed by a kuilt-core
 * [us.tractat.kuilt.core.Seam]. It provides strongly-consistent, replicated state
 * across a cluster of nodes without requiring a centralised coordinator.
 *
 * ## Quick start
 *
 * 1. **Build a [ClusterConfig]** — list the voter [NodeId]s (and optional learners).
 * 2. **Provide a [RaftTransport]** — use [SeamRaftTransport] to wrap a kuilt `Seam`,
 *    or implement the interface directly for other transports.
 * 3. **Provide a [RaftStorage]** — use [InMemoryRaftStorage] for tests; use
 *    [DurableStoreRaftStorage] over the platform's [us.tractat.kuilt.store.DurableStore]
 *    for production (durable across restarts, one store per node).
 * 4. **Call [CoroutineScope.raftNode]** — the node starts running inside the given
 *    scope. Its lifetime is tied to the scope's cancellation.
 * 5. **Propose** from **any** node by calling [RaftNode.propose] — non-leaders forward
 *    the command to the current leader (Raft §8); the call suspends until a quorum
 *    commits the entry and returns the committed [LogEntry].
 * 6. **Apply** by collecting [RaftNode.committed] on every node — committed
 *    instructions appear here in index order as [Committed] values.
 * 8. **(Optional) Compact** by publishing a state-machine snapshot into
 *    [RaftNode.snapshots]; raft discards the covered log prefix and catches lagging
 *    peers up with a [Committed.Install] reset.
 *
 * ## Example
 *
 * ```kotlin
 * val cluster = ClusterConfig.ofVoters(listOf(NodeId("a"), NodeId("b"), NodeId("c")))
 *
 * // On node "a": wrap a kuilt Seam as the transport
 * val seam: Seam = loom.host(Pattern("raft-cluster"))
 * val transport = SeamRaftTransport(seam)
 * // Durable in production: DurableStoreRaftStorage.open(FileChannelDurableStore(nodeDirectory))
 * val storage = InMemoryRaftStorage()
 *
 * val node: RaftNode = scope.raftNode(cluster, transport, storage)
 *
 * // Apply the committed stream (runs on every node in the cluster)
 * scope.launch {
 *     var appliedIndex = 0L
 *     node.committed.collect { committed ->
 *         when (committed) {
 *             is Committed.Entry -> { applyToStateMachine(committed.entry.command); appliedIndex = committed.entry.index }
 *             is Committed.Internal -> appliedIndex = committed.index  // raft bookkeeping: nothing to apply
 *             is Committed.Install -> { resetStateMachineTo(committed.snapshot.state); appliedIndex = committed.snapshot.throughIndex }
 *         }
 *         // Optionally publish a snapshot so raft can compact the log prefix:
 *         // node.snapshots.value = Snapshot(appliedIndex, serializeStateMachine())
 *     }
 * }
 *
 * // Propose from any node — the leader appends directly; followers/candidates/learners forward (Raft §8)
 * scope.launch {
 *     try {
 *         val committed = node.propose("set x=1".encodeToByteArray())
 *         println("committed at index ${committed.index}")
 *     } catch (e: LeadershipLostException) {
 *         // leader stepped down mid-flight — outcome unknown, retry with idempotent key
 *     }
 * }
 * ```
 *
 * ## Safety properties
 *
 * - **Election Safety** — at most one leader is elected per term.
 * - **Log Matching** — if two nodes have an entry at the same index and term,
 *   all preceding entries are identical.
 * - **Leader Completeness** — a leader's log contains every entry committed in
 *   any earlier term.
 * - **State Machine Safety** — if a node has applied an entry at index `i`, no
 *   other node applies a different entry at that index.
 *
 * ## Learners
 *
 * Nodes listed in [ClusterConfig.learners] are non-voting replicas. They receive
 * all log entries from the leader, count toward no quorum and never lead. (One that was a
 * voter until lately may stand for election: see [RaftRole].) [RaftNode.propose]
 * on a learner node forwards the command to the current leader (Raft §8) like any
 * non-leader; the committed entry replicates back through normal AppendEntries.
 *
 * @see RaftNode for the runtime interface
 * @see CoroutineScope.raftNode for the construction entry point
 */
package us.tractat.kuilt.raft

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.checkNotUnderTestDispatcher
import us.tractat.kuilt.raft.internal.RaftEngine

/**
 * The runtime interface for a single Raft cluster member.
 *
 * Obtain an instance via [CoroutineScope.raftNode]. The node starts running
 * immediately and remains active until [close] is called or the owning
 * [CoroutineScope] is cancelled.
 *
 * **Testing multi-node clusters?** Use `MultiNodeRaftSim` from `:kuilt-raft-test` — it handles
 * the ceremony (in-process network, per-node seeded [RaftConfig.random] for symmetry-breaking,
 * child scopes on `backgroundScope`, bounded await helpers) so you don't hand-roll it per test.
 */
public interface RaftNode {
    /**
     * The current [RaftRole] of this node — [RaftRole.Leader], [RaftRole.Follower],
     * [RaftRole.Candidate], or [RaftRole.Learner].
     *
     * Collect this flow to react to leadership changes. The value is [RaftRole.Follower] on every
     * node until it has read its storage. After that a voter starts as [RaftRole.Follower] and a
     * learner as [RaftRole.Learner]. A learner that has been a voter, and still has that in its
     * log, starts as [RaftRole.Follower] too: see [RaftRole].
     *
     * A node that is too old for its log ([needsUpdate]) is never shown as [RaftRole.Leader]. If it wins an election, it only brings the others
     * up to date and hands over. Meanwhile it is shown as [RaftRole.Follower], and [leader] is `null` on every node.
     */
    public val role: StateFlow<RaftRole>

    /**
     * The [NodeId] of the node this node currently believes to be the leader,
     * or `null` if no leader is known (e.g. during an election).
     *
     * Informational; [propose] automatically forwards to the leader — callers
     * do not need to redirect manually.
     */
    public val leader: StateFlow<NodeId?>

    /**
     * The effective cluster membership this node is currently operating under: the
     * [ClusterConfig] of the **latest config entry in its log, committed or not**.
     *
     * Config entries are **adopted on append**, not on commit — the cardinal §6 rule
     * (dissertation §4.1): a server always uses the latest configuration in its log,
     * regardless of whether that entry is committed. During a joint-consensus transition
     * this flow carries the target C_new, while commit and election still require
     * majorities of *both* C_old and C_new until the final `Simple(C_new)` entry is
     * appended and adopted in turn.
     *
     * **An observed config can be superseded.** An appended-but-uncommitted config can
     * still be truncated by a later leader (§5.3); the node re-resolves membership from
     * what remains of its log and this flow emits the replacing config — as an ordinary
     * new value, with nothing marking it a rollback. So a consumer can act on a membership
     * that never appears in any committed log, and (this being a [StateFlow], which
     * conflates) a short-lived config may never be observed at all.
     *
     * That makes this the right feed for whatever must track the config the node is
     * *acting under* — routing, voter authentication, a hash ring such as
     * [us.tractat.kuilt.warp.WarpNode]'s via `raftNode.rosterSnapshot()`. It is **not** a
     * committed-membership surface: config entries are withheld from [committed] /
     * [committedFrom] and surface there only as payload-free [Committed.Internal] markers,
     * indistinguishable from the §5.4.2 election no-op. A leader learns that its own change
     * committed by [changeMembership] returning; a follower has no equivalent signal.
     *
     * The initial value is the bootstrap [ClusterConfig] passed to [CoroutineScope.raftNode].
     */
    public val membership: StateFlow<ClusterConfig>

    /**
     * The index of the highest log entry known to be committed by a quorum. While [needsUpdate] is `true`, only the entries
     * before the first one that this node cannot read count here.
     *
     * Advances monotonically. An entry at index `i` is safe to apply to a
     * state machine once `commitIndex >= i`.
     */
    public val commitIndex: StateFlow<Long>

    /**
     * `true` while this node's log holds something that its kuilt is too old to read, because a newer one wrote it. Ask the user for an update.
     * Nothing is lost: the node keeps all of it, and passes it on to the others.
     *
     * Until it is updated:
     * - [committed], [committedFrom] and [commitIndex] stop before the first such entry. If a newer kuilt has already made it part of a snapshot,
     *   [committedFrom] has nothing to give at all, not even what this app was given before.
     * - [propose] fails at once with [LogNeedsUpdateException], whoever leads. Your app cannot see what the others have done since, so
     *   what it decides would leave that out.
     * - [snapshots] that you publish cannot cover such an entry, so the log grows.
     *
     * It is `false` until the node has read its storage. It goes back to `false` without an update only if the entry was never committed
     * and another leader drops it. Most entries do commit, so ask at once and do not wait for that.
     *
     * @sample us.tractat.kuilt.raft.sampleNeedsUpdate
     */
    public val needsUpdate: StateFlow<Boolean>

    /**
     * `true` while the group stands still until somebody updates, or somebody with a newer kuilt comes back. The log holds something that a newer kuilt wrote, and
     * the voters that are there cannot read it. If one can, it has been asked to lead more than once and did not win, as when too few of the others can hear it.
     * So nobody leads: [leader] is `null`, and [propose] waits. Nothing is lost.
     *
     * On a node that can read the log itself, [needsUpdate] is `false` and this is `true`. It is a learner then, or such a voter.
     * Tell the user that the others have to update.
     *
     * **`false` does not promise a leader.** It is `false` as long as a voter that is there may still take over, also one that never gets all of the log, and
     * in a group that has lost its majority. A node that hears nothing for an election timeout goes back to `false`, since it cannot tell a group that waits
     * from one that it has lost.
     *
     * @sample us.tractat.kuilt.raft.sampleGroupWaitsForUpdate
     */
    public val groupWaitsForUpdate: StateFlow<Boolean>

    /**
     * A hot [Flow] of committed instructions in index order, delivered as [Committed] values.
     *
     * Every node in the cluster — leader and followers alike — emits the same sequence here.
     * Collect this flow to drive a state machine: apply [Committed.Entry] entries and reset
     * to [Committed.Install] snapshots as they arrive.
     *
     * Raft's own bookkeeping — the internal §5.4.2 election no-op ([LogEntry.isNoOp]) and §6
     * membership-change entries ([LogEntry.config]) — is **withheld**: its contents never appear
     * here, so a consumer applying [Committed.Entry] sees only application commands and need not
     * filter. Application-proposed entries always surface, including those with an empty
     * [LogEntry.command].
     *
     * Those entries still occupy a committed index, so each surfaces as a payload-free
     * [Committed.Internal] marker in its own position in the stream. Fold it by advancing your
     * applied index and doing nothing else — then every index [commitIndex] counts is accounted for,
     * which is what makes an applied prefix comparable to [readIndex]'s fence (#1718).
     *
     * Replay=0; late collectors miss entries emitted before they subscribed.
     * To resume without gaps after subscribing late (e.g. on crash recovery),
     * use [committedFrom].
     */
    public val committed: Flow<Committed>

    /**
     * A cold [Flow] that **replays** already-committed [Committed] values from
     * [fromIndex] (inclusive), then transparently tails the live [committed] stream —
     * with no gap or duplicate at the seam.
     *
     * Unlike [committed] (replay=0), this lets a late subscriber catch up: a state
     * machine that has applied up to index `i` resumes with `committedFrom(i + 1)`
     * and sees every subsequent instruction exactly once, in index order. Withholding works
     * exactly as on [committed] — the §5.4.2 no-op and §6 config entries never surface as
     * [Committed.Entry], on the replayed prefix or the live tail; each replays as a payload-free
     * [Committed.Internal] marker at its own index.
     *
     * **Every committed index is represented exactly once**, so folding this stream advances an
     * applied prefix as fast as [commitIndex] and it can therefore reach a [readIndex] fence. A
     * consumer that drops [Committed.Internal] instead of folding it re-opens the #1718 trap: right
     * after an election or a membership change its applied index sits legitimately below the fence
     * until unrelated application traffic commits past the gap.
     *
     * If [fromIndex] falls at or below [compactionFloor], a [Committed.Install] is
     * emitted first so the consumer can reset its state machine before replaying entries
     * above the floor.
     *
     * Each collection is independent and snapshots the committed log on subscription,
     * so collecting is more expensive than [committed]; prefer [committed] when you
     * subscribe before the first proposal and only need the live tail.
     *
     * @param fromIndex the first log index to replay (1-based). `0` or `1` replays
     *   from the start of the retained log.
     */
    public fun committedFrom(fromIndex: Long): Flow<Committed>

    /**
     * The outbound snapshot channel. The consumer publishes its latest durable state-machine snapshot
     * here on its own clock (`snapshots.value = Snapshot(appliedIndex, bytes)`); raft samples it on its
     * own clock to compact the log prefix and to serve a lagging follower. Conflated — only the newest
     * snapshot matters. Leaving it `null` disables compaction (the pre-compaction behavior).
     */
    public val snapshots: MutableStateFlow<Snapshot?>

    /**
     * The `lastIncludedIndex` of the most recent compaction, or `0` if nothing has been compacted. It is above [commitIndex] while the
     * node holds a snapshot that it is too old to read. See [needsUpdate].
     */
    public val compactionFloor: StateFlow<Long>

    /**
     * Hot [Flow] of [RaftTraceEvent]s — one event per engine state transition.
     *
     * Useful for testing (assert exact transition sequences), debugging (replay
     * chaos-test failures), and TLC trace validation. Replay=0; late collectors
     * miss historical events.
     *
     * The event vocabulary follows etcd TLA+ action names for compatibility with
     * the Vanlightly standard-raft TLC trace specification.
     */
    public val trace: Flow<RaftTraceEvent>

    /**
     * Proposes [command] for replication and suspends until a quorum commits it.
     *
     * Returns the committed [LogEntry] (which carries the assigned [LogEntry.index]
     * and [LogEntry.term]).
     *
     * May be called from **any** node in the cluster (Raft §8):
     * - The **leader** appends the entry directly.
     * - Every other role (**Follower**, **Candidate**, **Learner**) forwards the command
     *   to the current leader and suspends until the leader commits it. The committed
     *   entry then replicates back to the calling node through the normal AppendEntries path.
     * - If no leader is known yet (during an election), the call waits, cancellably, until
     *   a leader is elected and then forwards.
     *
     * **Cancellation is best-effort.** A forward still waiting for a leader when the caller cancels
     * is guaranteed not to be sent. However, a command already forwarded to — or appended by —
     * the leader may still commit even if the caller cancels; Raft does not support revocation
     * of in-flight proposals. A non-leader releases its forwarding copy of [command] once the caller
     * cancels, so a timeout-and-retry loop does not accumulate them there. A leader's entries stay in
     * its log.
     *
     * **A forwarded proposal relies on caller-side timeout for a leader *crash*.** If the leader a
     * proposal was forwarded to *steps down*, its rejection surfaces here as [LeadershipLostException]
     * (retry below). But if that leader *crashes*, no rejection is ever delivered, so this call
     * suspends until the caller cancels it — the library does not spontaneously fail such a proposal.
     * Wrap `propose` in your own timeout and retry against the next leader; use the
     * [requestId][propose] overload so the retry is exactly-once-safe, and retry before issuing a
     * higher `requestId`, for the reason that overload gives. (This is the standard distributed-propose
     * contract: eventual completion of a forwarded proposal is a caller timeout+retry responsibility,
     * not a library guarantee.)
     *
     * **A torn transport seam does not end the node.** Over a [SeamRaftTransport] whose seam is
     * torn, the node stays up and drops every send, so a follower's forward is never answered and
     * this call suspends until the caller cancels it. Nothing ends the node: the owner must watch
     * `seam.state` and [close] the node or cancel its scope. This gap is tracked by #3053.
     *
     * @throws AutoSerialRefusedException on a node with a [ClientIdentity.Durable] id, before anything
     *   is drawn or sent: a serial the node drew for itself cannot be persisted before it is issued, so
     *   that identity's floor could not cover it. Use the [requestId][propose] overload.
     * @throws LeadershipLostException if a forwarded proposal is rejected by the target leader
     *   (e.g. the leader stepped down); the caller may retry on the new leader.
     * @throws ForwardedProposalFailedException if the leader a proposal was forwarded to reports it
     *   failed for a non-retryable reason. Do not retry the same command. A leader whose kuilt is too old
     *   to read the command reports one.
     * @throws LogNeedsUpdateException while [needsUpdate] is `true`, and if it becomes `true` while the
     *   call still waits for a leader. The command was not sent. A call whose command is already with a
     *   leader goes on waiting for the answer.
     * @throws NotLeaderException only in terminal cases: the node is [close]d, or the leader
     *   is rejecting proposals because a leadership transfer is in flight. A torn transport seam
     *   is not one of them: the call suspends instead (see above, #3053).
     * @throws PayloadTooLarge if [command] exceeds the transport's published payload budget less an
     *   envelope reserve (#2069). The caller preflight refuses before drawing a serial. Admission
     *   checks again on the actor, before forwarding or appending, so a changed budget can refuse
     *   after a serial was drawn. A non-leader may also receive the **leader's** refusal when that
     *   budget is smaller (#2155); then the numbers are the leader's. This attempt appends nothing,
     *   and a new proposal with a smaller command is safe. A transport that publishes no budget
     *   imposes no local limit. A size refusal is never a [LeadershipLostException].
     */
    public suspend fun propose(command: ByteArray): LogEntry

    /**
     * Proposes [command] with a caller-pinned [requestId] (Raft §8 client serial) under this node's
     * `clientId`, then suspends until a quorum commits it (same semantics as [propose]).
     *
     * A **durable** client replays the *same* [requestId] on a post-crash retry to get exactly-once
     * across the crash: the proposer stamps `DedupKey(clientId, requestId)` onto the entry, it rides
     * the forward hop unchanged, and the consumer's dedup table ([ClientSessionTable]) skips a serial
     * it has already applied. The auto-serial [propose] form draws the next monotonic serial itself,
     * and is refused under a durable id.
     *
     * Under [ClientIdentity.Durable], commit a new [requestId] as the id's `issuedThrough`, with the
     * [command] bytes a retry would have to resend, **before** this call: [ClientIdentity.Durable] says
     * what a stale floor gets. A retry needs no new write.
     *
     * **Do not issue a higher [requestId] while a lower one is unresolved: issuing it abandons the lower
     * one.** A consumer's [ClientSessionTable] keeps one high-water serial per id, so a later retry of
     * the lower serial returns success, commits, and is dropped. A caller's own timeout gets there as
     * surely as a crash. So when this call times out, retry the same [requestId] and only then issue the
     * next. That gap is tracked by #3107.
     *
     * A [requestId] names one command: a retry must carry the **same command bytes**. While the
     * current leader holds the committed result in its best-effort cache, a retry gets that result
     * back, even if the leader's payload limit has since shrunk below the command. The cache lasts
     * for that leader's tenure and is dropped when it steps down. A non-leader still checks its own
     * forward-hop budget before sending, even for a committed retry; the leader's cache cannot
     * bypass that hop.
     *
     * @throws RequestIdConflictException if the leader has a cached result for [requestId] with
     *   different command bytes. The same type arrives whether this node leads or forwarded the
     *   proposal. Nothing was appended; do not retry under the same [requestId].
     * @throws PayloadTooLarge if a required forward hop cannot fit [command], or the leader has no
     *   cached result and the command exceeds its current payload budget less the envelope reserve.
     *   This attempt appends nothing; it does not prove an earlier attempt never committed. Do not
     *   reuse [requestId] for a smaller command after an ambiguous earlier attempt.
     */
    public suspend fun propose(command: ByteArray, requestId: Long): LogEntry

    /**
     * Whether [entry] could have been proposed by **this node instance**, judged by the client id
     * in its [LogEntry.dedupKey]. `false` is a proof: the entry was stamped under a client id this
     * instance has never held, so it is another writer's, or an earlier run's of the same node. That
     * is how a consumer tells an entry it wrote from one an earlier process left in the log under a
     * reproducible key of its own.
     *
     * `true` only means it cannot be ruled out, and is the answer whenever this instance cannot tell:
     *
     * - The entry carries no [LogEntry.dedupKey].
     * - The id is one this instance holds or has held. Under [ClientIdentity.Auto] that is the id it
     *   started with and every id it re-minted onto after a collision, so an entry proposed before
     *   a re-mint still answers `true` after it. Since a fresh process mints a fresh id, an earlier
     *   run's entry answers `false`.
     * - Under [ClientIdentity.Durable] the id is the same in every run, so an earlier run's entry
     *   answers `true`.
     *
     * The default answers `true` for every entry, so an implementation that does not override it
     * never rules an entry out. A Kotlin delegate (`RaftNode by engine`) forwards this member like
     * any other and answers with its delegate's result. **An implementation whose [propose] stamps
     * entries under a client id other than its delegate's must override this, or answer `true`:**
     * inheriting the delegate's answer would rule out its own entries, and a consumer that trusts a
     * `false` would refuse a write that applied. Safe to call from any thread.
     */
    public fun mayHaveProposed(entry: LogEntry): Boolean = true

    /**
     * Confirms this leader still holds a voter-quorum at its current term, then returns a
     * **read index**: a commit index `ri` such that any state machine that has applied through
     * `ri` reflects every write committed before this call. The read is linearizable once the
     * caller's apply loop reaches `ri`. The leader does **not** write to the log.
     *
     * Concurrent calls in the same heartbeat window share one round. A single-voter cluster
     * returns immediately. A freshly-elected leader suspends until its current-term no-op
     * commits before returning. Because the state machine is external (driven by [committed]),
     * the caller must wait until it has applied through the returned index — see [awaitRead].
     *
     * **The returned index is a [commitIndex], so it counts entries whose contents are withheld**
     * from [committed] — the §5.4.2 no-op this call may have just waited for, and any §6 config
     * entry. It is reachable anyway: each such index arrives as a [Committed.Internal] marker, so a
     * consumer that folds the whole stream (not just [Committed.Entry]) advances past them. A
     * consumer that folds only application entries will sit below the returned index after an
     * election or a membership change until unrelated traffic commits past the gap — a gate written
     * that way refuses a legitimate act, and a wait written that way blocks (#1718).
     *
     * @throws NotLeaderException if this node is not the leader (including learners).
     * @throws LeadershipLostException if leadership is lost before the round confirms.
     */
    public suspend fun readIndex(): Long {
        throw NotLeaderException("readIndex: not the current leader")
    }

    /**
     * Requests a cluster membership change to [target], suspending until the
     * change commits as C_new, then returning [target].
     *
     * Only the leader may call this. On non-leaders the default implementation
     * throws [NotLeaderException] immediately, so [FakeRaftNode] in
     * `:kuilt-raft-test` requires no change — it inherits this default.
     *
     * ## Two change classes
     *
     * If [target].voters equals the current voter set (a **learner-set-only** change),
     * a single `Simple(target)` config entry is appended — quorum is unchanged.
     * If the voter set differs (a **voter-set change**), the transition goes through
     * joint consensus: a `Joint(C_old, C_new)` entry is appended first (both old and
     * new majorities are required for commit and election during this phase), and once
     * it commits a final `Simple(C_new)` entry is appended. The call suspends until that
     * `Simple(C_new)` commits. If this leader is not a voter in C_new, it steps down once
     * C_new is durable.
     *
     * ## A new voter is a learner first
     *
     * The leader makes a node a voter only once that node has accepted the log from it, in its current term, as far as the
     * entry that names the present voters. Only a member is sent anything, so add the node as a learner, then make it a voter in a second change. The sample below
     * does it, with [changeMembershipWithRetry] to wait until the node has caught up. With a long log that takes a while.
     *
     * A node that is away then costs nobody anything. As a voter it would count against the majority at once, and one
     * that has never heard of the leader can refuse it when it comes back, which could stop the group for good.
     *
     * A learner that loses its storage and comes back under its old id in the same term still counts as caught up, though it
     * has read nothing. Give such a node a new id.
     *
     * ## The ones that have caught up have to be a majority of the new voters
     *
     * This is about the voters that stay as well. The leader counts, and so does each node that has caught up with it. A dead
     * voter can be removed, and one can stay while others are removed, as long as more than half of the new voters are there. A
     * leader that has only just been elected has heard from nobody yet, so it refuses for a moment. [changeMembershipWithRetry]
     * waits for that too.
     *
     * ## Failure modes
     *
     * - [NotLeaderException] — this node is not the leader, or a leadership transfer is in flight.
     * - [VoterNotCaughtUpException] — a new voter has not caught up yet, or too few of the new voters have. Nothing was
     *   appended. It names the nodes that are behind.
     * - [MembershipChangeInProgressException] — a config entry is already uncommitted;
     *   only one change may be in flight at a time. Its
     *   [reason][MembershipChangeInProgressException.reason] names which guard refused, as a
     *   [MembershipRefusal] rather than message text.
     * - [IllegalArgumentException] — [target].voters is empty.
     * - [PayloadTooLarge][us.tractat.kuilt.core.PayloadTooLarge], also an [IllegalArgumentException] —
     *   the config entry this change needs is larger than the transport can carry. Nothing was
     *   appended and the membership is unchanged. A voter-set change names both the old and the new
     *   config in one entry, so it can be refused where the target alone would fit. Resending it
     *   helps only if the transport's budget grows.
     * - [LeadershipLostException] — leadership was lost mid-transition; the change may
     *   or may not have committed on some nodes.
     *
     * @sample us.tractat.kuilt.raft.sampleAddAVoter
     */
    public suspend fun changeMembership(target: ClusterConfig): ClusterConfig {
        throw NotLeaderException("changeMembership: not the current leader")
    }

    /**
     * Suspends until this node is observed in the [RaftRole.Leader] role.
     *
     * Convenience over polling `role.value`. Returns immediately if already leader.
     * Honours structured concurrency: if the surrounding scope is cancelled while
     * waiting, this throws [kotlinx.coroutines.CancellationException]. A [RaftRole.Learner]
     * never becomes leader, so calling this on a learner node suspends forever (until cancelled).
     *
     * Example:
     * ```
     * node.awaitLeadership()
     * // this node is now the leader — safe to propose
     * ```
     */
    public suspend fun awaitLeadership() {
        role.first { it is RaftRole.Leader }
    }

    /**
     * Initiates a graceful leadership transfer to [target] per Raft §3.10, and suspends until the
     * transfer is **confirmed** or fails. It returns normally only when this node observes a
     * **leader-authored message from [target]** — an AppendEntries/InstallSnapshot *sent by* [target]
     * at a term above the transfer's start term — proof the target actually won
     * an election. An intervening step-down does *not* resolve the call (the sender of the first
     * higher-term message identifies neither the winner nor even a campaigner): the transfer stays
     * pending until the confirmation arrives or the one-election-timeout auto-abandon fires. Failure
     * still means only that the transfer **could not be confirmed within the window**: on a
     * degraded/partitioned network the target may have won without its first leader message reaching
     * this node in time.
     *
     * **Protocol**:
     * 1. The leader stops accepting new [propose] and [changeMembership] calls (they receive
     *    [NotLeaderException]).
     * 2. The leader sends AppendEntries to bring [target]'s log **fully up to the leader's last log
     *    index** (§3.10 step 2 — not merely the current [commitIndex], so an uncommitted tail cannot
     *    trigger a premature transfer to a not-caught-up target).
     * 3. The leader sends a `TimeoutNow` message to [target].
     * 4. [target] immediately starts a real election (bypassing its election-timeout wait).
     * 5. If [target] wins, the old leader steps down on seeing the higher term, and this call
     *    returns normally once [target]'s first leader-authored message (typically its initial
     *    heartbeat) reaches this node.
     * 6. If that confirmation does not arrive within one election-timeout window, the auto-timeout
     *    fires: the node resumes normal operation (accepting proposals again if still leader) and
     *    this call throws [LeadershipTransferException]. The same exception is thrown if this node
     *    is re-elected leader itself before the confirmation arrives.
     *
     * **Cancellation**: call [cancelTransfer] from a separate coroutine to abort early.
     * The [LeadershipTransferException] will carry `"cancelled"` in its message.
     *
     * **Constraints**:
     * - Only the leader may call this. Non-leaders throw [NotLeaderException] immediately.
     * - [target] must be a voter in the current cluster config, and must not be `this` node's own id.
     *   Invalid targets throw [IllegalArgumentException] immediately.
     * - While a transfer is in flight, [propose] and [changeMembership] throw [NotLeaderException].
     * - A [target] that is too old for its log ([needsUpdate]) ignores the message, and this call times out.
     *
     * @param target The [NodeId] of the voter to transfer leadership to.
     * @throws NotLeaderException if this node is not currently the leader.
     * @throws IllegalArgumentException if [target] is not a known voter, or is this node's own id.
     * @throws LeadershipTransferException if the transfer timed out or was cancelled.
     */
    public suspend fun transferLeadership(target: NodeId): Unit =
        throw NotLeaderException("transferLeadership: not the current leader")

    /**
     * Aborts an in-flight [transferLeadership] and re-enables proposal acceptance.
     *
     * If no transfer that [transferLeadership] began on this node is in flight, this is a no-op. The suspended [transferLeadership] call
     * will throw [LeadershipTransferException] with reason "cancelled".
     *
     * The target may still take over, if the message that tells it to is already on its way.
     */
    public fun cancelTransfer(): Unit = Unit

    /**
     * Shuts down this node: stops the actor command loop, cancels the leader's election/heartbeat/
     * quorum-check/lease timer coroutines, and fails every in-flight or still-buffered request
     * ([propose]/[readIndex]/[changeMembership]/[transferLeadership] and the internal commit-cut) so no
     * caller's `await()` hangs.
     *
     * What had reached this node before is still handled and written to its storage, and that can go on after this returns. A later
     * request, such as [readIndex], fails once it is done.
     *
     * Idempotent. This is **not** the same as cancelling the owning [CoroutineScope]: coroutines whose
     * lifecycle is tied directly to the scope — notably the transport-message and snapshot collectors
     * launched at construction, and messages that a slow peer has not taken yet — end only when that scope is cancelled. For a full teardown that also
     * releases those, cancel the owning [CoroutineScope] (which additionally runs the same request-failing
     * cleanup). Call [close] when you want to retire the node but keep its scope alive.
     */
    public suspend fun close()
}

/**
 * Linearizable read barrier: confirms the read index via [RaftNode.readIndex], then suspends
 * until [applied] reaches it, returning that index. [applied] is the caller's own monotonic
 * applied-index flow, advanced as it consumes [RaftNode.committed].
 *
 * **[applied] must advance on every [Committed] value, not only [Committed.Entry].** The read index
 * is a commit index and counts entries raft withholds the contents of (the §5.4.2 election no-op,
 * §6 config entries); those arrive as [Committed.Internal] markers precisely so the applied prefix
 * can cross them. An [applied] fed only by application entries can sit legitimately below the read
 * index after an election or a membership change, and this call then blocks until unrelated traffic
 * commits past the gap (#1718):
 *
 * ```kotlin
 * val applied = MutableStateFlow(0L)
 * scope.launch {
 *     node.committed.collect { c ->
 *         when (c) {
 *             is Committed.Entry -> { apply(c.entry.command); applied.value = c.entry.index }
 *             is Committed.Internal -> applied.value = c.index          // nothing to apply
 *             is Committed.Install -> { reset(c.snapshot.state); applied.value = c.snapshot.throughIndex }
 *         }
 *     }
 * }
 * val fenced = node.awaitRead(applied)
 * ```
 *
 * @throws NotLeaderException if not the leader.
 * @throws LeadershipLostException if leadership is lost before the round confirms.
 */
public suspend fun RaftNode.awaitRead(applied: StateFlow<Long>): Long {
    val ri = readIndex()
    applied.first { it >= ri }
    return ri
}

/**
 * Creates and starts a [RaftNode] whose lifetime is tied to this [CoroutineScope].
 *
 * This is the single construction entry point for `kuilt-raft`. Using a scope
 * extension means the node participates in structured concurrency — it is
 * cancelled automatically when the scope completes or is cancelled, and any
 * exception in the node propagates to the scope's supervisor.
 *
 * **Test-dispatcher guard.** If the scope contains a `kotlinx.coroutines.test.TestDispatcher`,
 * a diagnostic is emitted because real `RaftNode` uses real-clock [kotlinx.coroutines.delay]
 * for elections — under virtual time those delays never advance automatically and the test will
 * deadlock silently for the full `runTest` timeout. Use `FakeRaftNode` from `:kuilt-raft-test`
 * for unit tests instead. Set [RaftConfig.strictTestGuard] to `true` to throw rather than warn.
 *
 * @param clusterConfig The cluster membership (voters + optional learners).
 * @param transport The messaging layer connecting this node to its peers.
 * @param storage Durable state for this node's term, vote, and log.
 * @param raftConfig Timing parameters. Defaults are suitable for LAN; adjust
 *   for high-latency or test environments.
 * @param identity How this node obtains its Raft §8 dedup [ClientId]. [ClientIdentity.Auto] (default)
 *   mints `ClientId.auto(thisNodeId, raftConfig.random)` — a per-incarnation id giving at-least-once
 *   forwarding without cross-crash dedup, re-minted on collision. Pass
 *   [ClientIdentity.Durable] with a **stable** [ClientId] and the serial floor the caller persists
 *   itself, for exactly-once across process restarts (replay the same `requestId` on retry). It
 *   takes the pinned [RaftNode.propose] form only. See [ClientSessionTable].
 * @param onMetric Optional callback invoked on the engine's coroutine at each [RaftMetric]
 *   transition. Use to route metrics to Prometheus, StatsD, OpenTelemetry, or a test
 *   assertion. **Must not block** — the callback runs synchronously on the engine actor;
 *   blocking stalls replication for the entire cluster. `null` (default) disables the hook.
 * @return A running [RaftNode] ready to receive proposals and emit committed entries. Its lifetime
 *   is this scope's, or [RaftNode.close]. A torn [SeamRaftTransport] seam does not end it: the node
 *   stays up and drops every send, so the owner must watch `seam.state` and close the node or
 *   cancel the scope (tracked by #3053).
 * @throws IllegalArgumentException if [clusterConfig] has no voters and its learners do not include
 *   `transport.selfId`. A bootstrap must seat at least one voter, or be a **learner seed**: no voters,
 *   with this node among the learners, as in `ClusterConfig(voters = emptySet(), learners = setOf(self))`.
 *   That is how a joiner starts until the leader's config seats it: Raft §4.4's empty start for a new
 *   server, with the intent to join spelled out. The refused shapes, `(voters = ∅, learners = ∅)` and
 *   `(voters = ∅, learners = {someone else})`, would join the same way and carry the same exposure as
 *   the seed: the §5.2 leader-authority gate stays unarmed until a config seats voters, so until then
 *   any peer's `AppendEntries` can move this node's term (#2676). They are refused so that the seed is
 *   the one voterless bootstrap, and because the likelier way to reach them is an accident, such as a
 *   roster computed as empty or the wrong node id. A deliberate joiner migrates by adding itself to
 *   `learners`.
 */
public fun CoroutineScope.raftNode(
    clusterConfig: ClusterConfig,
    transport: RaftTransport,
    storage: RaftStorage,
    raftConfig: RaftConfig = RaftConfig(),
    identity: ClientIdentity = ClientIdentity.Auto,
    onMetric: ((RaftMetric) -> Unit)? = null,
): RaftNode {
    checkNotUnderTestDispatcher(
        scope = this,
        typeName = "RaftNode",
        substitute = "FakeRaftNode from :kuilt-raft-test",
        strict = raftConfig.strictTestGuard,
        expectVirtualTime = raftConfig.expectVirtualTime,
    )
    return RaftEngine(clusterConfig, transport, storage, raftConfig, this, onMetric, identity)
}
