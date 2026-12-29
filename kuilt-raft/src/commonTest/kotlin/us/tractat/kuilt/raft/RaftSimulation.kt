@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.raft

import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.encodeToByteArray
import us.tractat.kuilt.raft.internal.ForwardOutcome
import us.tractat.kuilt.raft.internal.RaftMessage
import us.tractat.kuilt.raft.internal.raftCbor
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Drives a multi-node real-[RaftNode] cluster for testing under deterministic virtual time.
 *
 * Runs on the [StandardTestDispatcher] installed by [raftRunTest] — see the banner in
 * [RaftTestFixtures] for the full determinism contract. Pass the test's
 * [kotlinx.coroutines.test.TestScope] as [scope] and [kotlinx.coroutines.test.TestScope.backgroundScope]
 * as [nodeScope] so the infinite election/heartbeat loops are cancelled when the test body completes.
 *
 * Wait on cluster state through the bounded `await*` helpers (or [settle]) only; each suspends on
 * virtual `delay`, which `runTest` auto-advances, so they drive time forward in bounded steps and
 * fail fast with a [dumpState] on non-convergence. Never `advanceUntilIdle()` — the engine never
 * quiesces. See #383.
 */
class RaftSimulation(
    val nodeIds: List<NodeId>,
    private val scope: CoroutineScope,
    /**
     * Scope used to create per-node child scopes. In tests, pass [TestScope.backgroundScope]
     * so that the node coroutines (infinite heartbeat/election loops) are cancelled when the
     * test body finishes without causing [UncompletedCoroutinesError].
     */
    private val nodeScope: CoroutineScope = scope,
    /**
     * Per-message payload limit reported to the engine via [RaftTransport.maxPayloadBytes].
     * A tiny value forces InstallSnapshot to span many chunks (see [InMemoryRaftNetwork]).
     */
    maxPayloadBytes: Int? = null,
    /** The highest [LogEntry.needs] that a node reads, for [checkInvariants]. Given only where a test plays a newer build, and 0 elsewhere. */
    private val knows: ((NodeId) -> Int)? = null,
    private val nodeFactory: (NodeId, RaftTransport, RaftStorage, CoroutineScope) -> RaftNode,
) {
    val network = InMemoryRaftNetwork(maxPayloadBytes, deliveryScope = nodeScope)
    val storages: Map<NodeId, InMemoryRaftStorage> = nodeIds.associateWith { InMemoryRaftStorage() }
    private val scopes: MutableMap<NodeId, CoroutineScope> = mutableMapOf()
    val nodes: MutableMap<NodeId, RaftNode> = mutableMapOf()

    /** Bounded per-node ring buffer of [RaftTraceEvent]s, for [dumpState]. */
    private val traces: MutableMap<NodeId, ArrayDeque<RaftTraceEvent>> = mutableMapOf()

    /** One [AppliedStateMachine] per node, re-created on [restart] so a crashed-then-restarted node stays tracked. */
    private val stateMachines: MutableMap<NodeId, AppliedStateMachine> = mutableMapOf()

    private fun start(id: NodeId) {
        val child = CoroutineScope(nodeScope.coroutineContext + Job(nodeScope.coroutineContext[Job]))
        scopes[id] = child
        val node = nodeFactory(id, network.transport(id), storages.getValue(id), child)
        nodes[id] = node
        collectTrace(id, node)
        collectStateMachine(id, node)
    }

    /** (Re)bind a fresh [AppliedStateMachine] for [node] on [nodeScope] so a restarted node is retracked from its first commit. */
    private fun collectStateMachine(id: NodeId, node: RaftNode) {
        val sm = AppliedStateMachine()
        stateMachines[id] = sm
        nodeScope.launch {
            node.committed.collect { c ->
                noteUnreadable(id, "committed", c)
                sm.apply(c)
            }
        }
        if (knows == null) return
        nodeScope.launch { node.committedFrom(1L).collect { noteUnreadable(id, "committedFrom", it) } }
        nodeScope.launch { node.commitIndex.collect { noteUnreadable(id, "commitIndex", it) } }
    }

    /** What an app was given that its kuilt cannot read, see [checkInvariants]. */
    private val unreadable = mutableListOf<String>()

    private suspend fun noteUnreadable(id: NodeId, how: String, given: Committed) =
        noteUnreadable(id, how, given.index(), needs = (given as? Committed.Entry)?.entry?.needs ?: 0)

    private suspend fun noteUnreadable(id: NodeId, how: String, index: Long, needs: Int = 0) {
        val known = knows?.invoke(id) ?: 0
        val first = firstUnreadable(id, known)
        if (needs > known || first != null && index >= first) unreadable += "$id was given index $index by $how, needs=$needs, and cannot read $first"
    }

    /**
     * Where the stored log of [id] first needs more than [known]. A snapshot does not tell which of its entries it was, so then it is the snapshot's
     * own index.
     *
     * It reads the whole stored log only in a test with a newer build. For each entry of a long log that costs too much elsewhere, where nobody
     * writes one.
     */
    private suspend fun firstUnreadable(id: NodeId, known: Int): Long? {
        val stored = storages.getValue(id)
        stored.loadSnapshot()?.meta?.let { if (it.needs > known) return it.lastIncludedIndex }
        return if (knows == null) null else stored.entries().firstOrNull { it.needs > known }?.index
    }

    /** Nodes that were too old for their log, and were shown to somebody as the leader, see [checkInvariants]. */
    private val servedTooOld = mutableSetOf<String>()

    private fun noteWhoServesTooOld() {
        if (knows == null) return
        nodes.filter { (id, node) -> node.needsUpdate.value && (node.role.value is RaftRole.Leader || node.leader.value == id) }
            .forEach { (id, node) -> servedTooOld += "$id as ${node.role.value}, leader=${node.leader.value}" }
    }

    private fun Committed.index(): Long = when (this) {
        is Committed.Entry -> entry.index
        is Committed.Internal -> index
        is Committed.Install -> snapshot.throughIndex
    }

    /**
     * Collect [node]'s trace into a bounded ring buffer on [nodeScope] (NOT the test
     * [scope]). A hot `trace.collect` on the test scope never completes and would trip
     * [kotlinx.coroutines.test.UncompletedCoroutinesError] at teardown.
     */
    private fun collectTrace(id: NodeId, node: RaftNode) {
        val ring = ArrayDeque<RaftTraceEvent>(TRACE_RING_CAPACITY)
        traces[id] = ring
        nodeScope.launch {
            node.trace.collect { event ->
                // Monotonic count of election-cycle markers across all nodes; the await helpers bound
                // the churn a single await may tolerate so a non-converging cluster (leadership that
                // never settles) FAILS FAST with a dump instead of running out the wall clock.
                if (event is RaftTraceEvent.Timeout || event is RaftTraceEvent.BecomeLeader) churnEvents++
                if (ring.size >= TRACE_RING_CAPACITY) ring.removeFirst()
                ring.addLast(event)
            }
        }
    }

    /**
     * Monotonic count of election-cycle markers ([RaftTraceEvent.Timeout] + [RaftTraceEvent.BecomeLeader])
     * observed across every node. A converging scenario fires only a handful per await; runaway
     * leadership thrash inflates it without bound. See [tick] / [MAX_ELECTION_THRASH].
     */
    private var churnEvents: Long = 0L

    /**
     * Upper bound on [churnEvents] for the in-flight await, set by [awaitOrDump] to
     * `churnEvents + MAX_ELECTION_THRASH`. [tick] trips when it is exceeded.
     *
     * NOTE: this catches non-convergence that still *advances virtual time* (delay-based election
     * timers keep firing, so [tick] keeps running and can observe the churn). A pathological scenario
     * that spins the scheduler CPU-bound at a *single* virtual instant starves [tick] itself and is an
     * engine bug — it must be fixed at the source, not papered over here.
     */
    private var churnDeadline: Long = Long.MAX_VALUE

    /**
     * One virtual-time poll step: trip the election-thrash bound if this await has churned past
     * [churnDeadline], else advance virtual time by 1 ms so the engine actors run to a quiescent point.
     */
    private suspend fun tick() {
        noteWhoServesTooOld()
        if (churnEvents > churnDeadline) {
            throw AssertionError(withContext(NonCancellable) {
                dumpState("election thrash exceeded $MAX_ELECTION_THRASH cycles — cluster is not converging")
            })
        }
        delay(1)
    }

    fun crash(id: NodeId) {
        scopes[id]?.cancel()
        scopes.remove(id)
        nodes.remove(id)
        // Keep the trace ring so a post-crash dump still shows what this node did.
    }
    fun restart(id: NodeId) { start(id) }
    fun partition(a: Set<NodeId>, b: Set<NodeId>) = network.partition(a, b)
    fun heal() = network.heal()
    fun dropLink(from: NodeId, to: NodeId) = network.dropLink(from, to)

    /**
     * Encode and inject a [RaftMessage.PreVote] directly into [to]'s incoming channel,
     * bypassing the normal partition/drop rules.
     */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    suspend fun deliverPreVote(
        to: NodeId,
        from: NodeId,
        term: Long,
        lastLogIndex: Long,
        lastLogTerm: Long,
        round: Long = 1L,
    ) {
        val bytes = raftCbor.encodeToByteArray<RaftMessage>(
            RaftMessage.PreVote(term, lastLogIndex, lastLogTerm, round)
        )
        network.deliver(from = from, to = to, bytes = bytes)
    }

    /**
     * Encode and inject a [RaftMessage.RequestVote] directly into [to]'s incoming channel,
     * bypassing the normal partition/drop rules.
     *
     * [leadershipTransfer] sets the §4.2.3 "permission to disrupt" flag, which bypasses the
     * recipient's leader-stickiness deny. Use it to probe the §5.4.1 up-to-dateness decision on a
     * node that still believes a leader is alive — stickiness would otherwise short-circuit the vote
     * before the log comparison runs, hiding whatever the log check would have said.
     */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    suspend fun deliverRequestVote(
        to: NodeId,
        from: NodeId,
        term: Long,
        lastLogIndex: Long,
        lastLogTerm: Long,
        leadershipTransfer: Boolean = false,
    ) {
        val bytes = raftCbor.encodeToByteArray<RaftMessage>(
            RaftMessage.RequestVote(term, lastLogIndex, lastLogTerm, leadershipTransfer)
        )
        network.deliver(from = from, to = to, bytes = bytes)
    }

    /**
     * Encode and inject a [RaftMessage.PreVoteResponse] directly into [to]'s incoming channel,
     * bypassing the normal partition/drop rules. [round] is the pre-vote round nonce; use a stale
     * value to simulate a delayed response from a previous round.
     */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    suspend fun deliverPreVoteResponse(
        to: NodeId,
        from: NodeId,
        term: Long,
        voteGranted: Boolean,
        proposedTerm: Long,
        round: Long,
        follows: NodeId? = null,
    ) {
        val bytes = raftCbor.encodeToByteArray<RaftMessage>(
            RaftMessage.PreVoteResponse(term, voteGranted, proposedTerm, round, follows)
        )
        network.deliver(from = from, to = to, bytes = bytes)
    }

    /**
     * Encode and inject a [RaftMessage.TimeoutNow] directly into [to]'s incoming channel,
     * bypassing the normal partition/drop rules. The frame carries only a term; its sender is the
     * transport-level [from], which is what the receiver's sender-authentication guard checks
     * against the leader it recognises. Use this to simulate a stale or spoofed TimeoutNow from a
     * peer that is not the current leader.
     */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    suspend fun deliverTimeoutNow(to: NodeId, from: NodeId, term: Long) {
        val bytes = raftCbor.encodeToByteArray<RaftMessage>(
            RaftMessage.TimeoutNow(term)
        )
        network.deliver(from = from, to = to, bytes = bytes)
    }

    /**
     * Encode and inject a [RaftMessage.AppendEntries] directly into [to]'s incoming channel, bypassing
     * the normal partition/drop rules. Models a higher-term leader's heartbeat reaching a peer: a
     * higher-[term] AppendEntries from [from] deposes the recipient (if it is a leader) and makes it
     * recognise [from] as the new leader. Defaults describe an empty heartbeat at the log origin.
     */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    suspend fun deliverAppendEntries(
        to: NodeId,
        from: NodeId,
        term: Long,
        prevLogIndex: Long = 0L,
        prevLogTerm: Long = 0L,
        entries: List<LogEntry> = emptyList(),
        leaderCommit: Long = 0L,
        round: Long = 0L,
        caretaker: Boolean = false,
        groupWaits: Boolean = false,
    ) {
        val bytes = raftCbor.encodeToByteArray<RaftMessage>(
            RaftMessage.AppendEntries(term, prevLogIndex, prevLogTerm, entries, leaderCommit, round, caretaker, groupWaits)
        )
        network.deliver(from = from, to = to, bytes = bytes)
    }

    /**
     * Encode and inject a [RaftMessage.AppendEntriesResponse] directly into [to]'s incoming channel,
     * bypassing the normal partition/drop rules. Models a **non-leader-authored** higher-term message
     * reaching an old leader — e.g. a follower that adopted a higher term from elsewhere echoing it in
     * an AppendEntries reject (the #1243 false-SUCCESS route: the echo's *sender* is not the new leader).
     */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    suspend fun deliverAppendEntriesResponse(
        to: NodeId,
        from: NodeId,
        term: Long,
        success: Boolean = false,
        matchIndex: Long = 0L,
        echoedRound: Long = 0L,
    ) {
        val bytes = raftCbor.encodeToByteArray<RaftMessage>(
            RaftMessage.AppendEntriesResponse(term, success, matchIndex, echoedRound = echoedRound)
        )
        network.deliver(from = from, to = to, bytes = bytes)
    }

    /**
     * Encode and inject a single-chunk (`offset = 0`, [done]) [RaftMessage.InstallSnapshot] directly
     * into [to]'s incoming channel, bypassing the normal partition/drop rules. Models a delayed /
     * duplicate or behind-commit snapshot arriving at a caught-up follower — the safety regressions
     * in #1219 (stale duplicate below the compaction floor) and #1220 (behind-commit retain-suffix).
     * The frame names no leader; the transport-level [from] is the sender the receiver reads.
     *
     * [config] is the snapshot's membership payload — the field a real `sendSnapshotChunk` copies from
     * [us.tractat.kuilt.raft.SnapshotMeta] onto **every** chunk, and the second of this issue's two
     * wire routes for a config the recipient adopts without appending an entry (#2663).
     */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    suspend fun deliverInstallSnapshot(
        to: NodeId,
        from: NodeId,
        term: Long,
        lastIncludedIndex: Long,
        lastIncludedTerm: Long,
        data: ByteArray = byteArrayOf(0),
        done: Boolean = true,
        round: Long = 0L,
        config: ConfigPayload? = null,
        needs: Int = 0,
        caretaker: Boolean = false,
        groupWaits: Boolean = false,
    ) {
        val bytes = raftCbor.encodeToByteArray<RaftMessage>(
            RaftMessage.InstallSnapshot(
                term = term,
                lastIncludedIndex = lastIncludedIndex,
                lastIncludedTerm = lastIncludedTerm,
                offset = 0L,
                data = data,
                done = done,
                round = round,
                config = config,
                needs = needs,
                caretaker = caretaker,
                groupWaits = groupWaits,
            )
        )
        network.deliver(from = from, to = to, bytes = bytes)
    }

    /**
     * Encode and inject a [RaftMessage.InstallSnapshotResponse] directly into the leader [to]'s
     * incoming channel, bypassing the normal partition/drop rules — a hand-driven follower ack.
     * [nextOffset] is the byte offset the follower reports as next-expected; the leader advances the
     * in-flight transfer to it. [term] must equal the leader's current term (else the leader ignores
     * the ack). Use to drive a snapshot transfer partway forward from a crashed/absent follower so a
     * heartbeat can be interleaved mid-transfer (issue #1222).
     */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    suspend fun deliverInstallSnapshotResponse(
        to: NodeId,
        from: NodeId,
        term: Long,
        nextOffset: Long,
        echoedRound: Long = 0L,
    ) {
        val bytes = raftCbor.encodeToByteArray<RaftMessage>(
            RaftMessage.InstallSnapshotResponse(term, nextOffset, echoedRound)
        )
        network.deliver(from = from, to = to, bytes = bytes)
    }

    /**
     * Encode and inject a [RaftMessage.ForwardResponse] directly into [to]'s incoming channel,
     * bypassing the normal partition/drop rules. The transport-level sender is [from], so a peer that
     * never received the correlated `Forward` exercises the receiver's response-provenance guard
     * (issue #1911): a `ForwardResponse` carries no term and no leader identity, so [from] is the only
     * thing tying the receipt to the peer the forward was actually sent to.
     */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    internal suspend fun deliverForwardResponse(to: NodeId, from: NodeId, clientRequestId: Long, outcome: ForwardOutcome) {
        val bytes = raftCbor.encodeToByteArray<RaftMessage>(
            RaftMessage.ForwardResponse(clientRequestId, outcome)
        )
        network.deliver(from = from, to = to, bytes = bytes)
    }

    /**
     * Let pending work at the current virtual instant run without advancing the clock: deliberately
     * yield-only (no `delay`). Under [StandardTestDispatcher]'s FIFO scheduling, yielding hands the
     * single test thread back to the scheduler so already-scheduled coroutines (e.g. a freshly
     * launched collector, or a queued actor step) run at *this* instant. Use it after launching a
     * collector you expect to observe a subsequent emission, and to drain a live emission before
     * asserting — without firing the leader-lease/heartbeat timers an `advanceTimeBy` would.
     */
    suspend fun settle() = repeat(10) { yield() }

    // ── Bounded, dump-on-timeout await helpers ──────────────────────────────
    // Every cluster-state await in a raft test must go through one of these so a
    // non-converging cluster FAILS FAST with a full state dump rather than hanging
    // for the whole runTest timeout. Each polls the target condition under a
    // withTimeout(within) bound and, on expiry, throws AssertionError(dumpState(...)).
    //
    // Determinism contract (#383): each helper advances virtual time in bounded 1 ms steps via
    // tick()/pollUntil under StandardTestDispatcher's FIFO scheduling — never advanceUntilIdle().
    // This is what lets a test simply `awaitLeader(sim)` and get a deterministic, load-independent
    // result. To write a new deterministic await, build it on pollUntil/awaitOrDump, not on a raw
    // flow.first or advanceUntilIdle.

    /** Suspend until [index] is committed on every node in [on]; fail fast with a dump otherwise. */
    suspend fun awaitCommit(
        index: Long,
        on: Collection<NodeId> = nodeIds,
        within: Duration = DEFAULT_AWAIT,
    ) {
        awaitOrDump("awaitCommit($index) on $on", within) {
            pollUntil { true.takeIf { on.all { id -> committedTo(id) >= index } } }
        }
    }

    private fun committedTo(id: NodeId): Long = nodes[id]?.commitIndex?.value ?: -1L

    /** Suspend until some node is [RaftRole.Leader]; return it, or fail fast with a dump. */
    suspend fun awaitLeader(within: Duration = DEFAULT_AWAIT): RaftNode =
        awaitOrDump("awaitLeader", within) {
            pollUntil { leader() }
        }

    /**
     * Suspend until a node whose id is in [among] is [RaftRole.Leader]; return it, or fail fast.
     *
     * Use after a partition when a leader from a non-quorum partition may still be transiently in
     * [RaftRole.Leader] mid-step-down: scoping the await to the surviving voters ignores that stale
     * leader and waits for the partition that actually holds a quorum to elect one.
     */
    suspend fun awaitLeader(among: Set<NodeId>, within: Duration = DEFAULT_AWAIT): RaftNode =
        awaitOrDump("awaitLeader(among=$among)", within) {
            pollUntil { nodes.entries.firstOrNull { it.key in among && it.value.role.value is RaftRole.Leader }?.value }
        }

    /**
     * Apply a membership change against whichever node is currently leader, re-acquiring the leader
     * and retrying as leadership moves. A dynamic-membership change legitimately races leader
     * elections (a freshly-promoted voter may time out and unseat the leader, a removed leader steps
     * down), so a test must not pin a single `leader` reference across the call. Retries on
     * [NotLeaderException] (leadership moved), [VoterNotCaughtUpException] and [MembershipChangeInProgressException] (a change —
     * possibly a prior attempt completed by a new leader — is still settling). Returns the committed
     * config once a leader accepts and commits the change. A new voter is made a learner first, which is the only way in (#4906).
     */
    suspend fun changeMembershipOnLeader(target: ClusterConfig, within: Duration = DEFAULT_AWAIT): ClusterConfig =
        awaitOrDump("changeMembershipOnLeader($target)", within) {
            while (true) {
                val l = leader()
                if (l == null) { tick(); continue }
                try {
                    l.addAsLearners(target.voters)
                    return@awaitOrDump l.changeMembership(target)
                } catch (_: NotLeaderException) {
                    tick()
                } catch (_: VoterNotCaughtUpException) {
                    tick()
                } catch (_: MembershipChangeInProgressException) {
                    tick()
                }
            }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        }

    /**
     * Propose against the current leader (optionally restricted to [among]), re-acquiring + retrying
     * on [NotLeaderException]. Returns the committed entry. Use instead of a pinned `leader.propose`
     * when leadership may move during a membership test.
     */
    suspend fun proposeOnLeader(
        command: ByteArray,
        among: Set<NodeId>? = null,
        within: Duration = DEFAULT_AWAIT,
    ): LogEntry = awaitOrDump("proposeOnLeader", within) {
        while (true) {
            val l = leader()?.takeIf { among == null || nodeIdOf(it) in among }
            if (l == null) { tick(); continue }
            try {
                return@awaitOrDump l.propose(command)
            } catch (_: NotLeaderException) {
                tick()
            }
        }
        @Suppress("UNREACHABLE_CODE") error("unreachable")
    }

    private fun nodeIdOf(node: RaftNode): NodeId = nodes.entries.first { it.value === node }.key

    /** Suspend until node [id] holds [role]; fail fast with a dump otherwise. */
    suspend fun awaitRole(id: NodeId, role: RaftRole, within: Duration = DEFAULT_AWAIT) {
        awaitOrDump("awaitRole($id, $role)", within) {
            pollUntil { nodes[id]?.takeIf { it.role.value == role } }
        }
    }

    /** Suspend until node [id] satisfies [pred]; return it, or fail fast with a dump. */
    suspend fun awaitNode(id: NodeId, within: Duration = DEFAULT_AWAIT, pred: (RaftNode) -> Boolean): RaftNode =
        awaitOrDump("awaitNode($id)", within) {
            pollUntil { nodes[id]?.takeIf(pred) }
        }

    /** Suspend until [cond] holds (polled each virtual ms); fail fast with a dump on timeout. */
    suspend fun awaitTrue(what: String, within: Duration = DEFAULT_AWAIT, cond: () -> Boolean) {
        awaitOrDump(what, within) { pollUntil { true.takeIf { cond() } } }
    }

    /**
     * Poll [probe] every virtual millisecond until it returns non-null, then return that value.
     *
     * Each `delay(1)` (in [tick]) advances virtual time by one ms; `runTest` auto-advances to it and
     * runs every coroutine scheduled at that instant under [StandardTestDispatcher]'s FIFO order, so
     * the engine actors (election, heartbeat, propose) make deterministic progress between probes.
     * The enclosing [withTimeout] in [awaitOrDump] bounds the loop and turns non-convergence into a
     * fast dump.
     */
    private suspend fun <T : Any> pollUntil(probe: () -> T?): T {
        while (true) {
            probe()?.let { return it }
            tick()
        }
    }

    private suspend fun <T> awaitOrDump(
        what: String,
        within: Duration = DEFAULT_AWAIT,
        block: suspend () -> T,
    ): T {
        val priorDeadline = churnDeadline
        churnDeadline = churnEvents + MAX_ELECTION_THRASH
        return try {
            withTimeout(within) { block() }
        } catch (_: TimeoutCancellationException) {
            // withTimeout cancelled us; suspend again on a fresh job to render the dump.
            throw AssertionError(withContext(NonCancellable) { dumpState("$what timed out after $within") })
        } finally {
            churnDeadline = priorDeadline
        }
    }

    /** Isolates a single node from every other node — the offline-follower scenario. */
    fun partitionOff(id: NodeId) = partition(setOf(id), nodeIds.filter { it != id }.toSet())

    /**
     * A committed index on [id] safely past the start of the log yet below its current commit, so a
     * snapshot through it both discards the prefix an offline follower still needs *and* leaves a
     * suffix that must replicate via AppendEntries after the install — exercising the full rejoin.
     */
    fun compactionFloorCandidate(id: NodeId): Long {
        val commit = nodes.getValue(id).commitIndex.value
        return maxOf(2L, commit - 5L)
    }

    /**
     * A live, in-order capture of every [Committed.Install] delivered to [id]'s state machine.
     * Start it before healing a partition so the install raised by the rejoin is recorded.
     */
    fun collectInstalls(id: NodeId): List<Committed.Install> {
        val installs = mutableListOf<Committed.Install>()
        nodeScope.launch {
            nodes.getValue(id).committed.collect { if (it is Committed.Install) installs += it }
        }
        return installs
    }

    /**
     * The applied state of [id]'s state machine, modelled as the ordered concatenation of every
     * committed command — reset whenever a [Committed.Install] arrives, then extended by the
     * snapshot's opaque state and any subsequent entries. Two nodes agree iff this matches.
     */
    fun appliedState(id: NodeId): ByteArray = stateMachines.getValue(id).bytes()

    /**
     * The opaque state bytes a consumer would snapshot for [id] covering exactly entries up to and
     * including [throughIndex] — the concatenation of those entries' commands. Equals what a peer
     * reaches by applying the same prefix, so a node that installs this snapshot and then replays the
     * suffix lands in the identical applied state as a node that applied the whole log linearly.
     */
    suspend fun stateBytes(id: NodeId, throughIndex: Long): ByteArray {
        val acc = ArrayList<Byte>()
        storages.getValue(id).entries().filter { it.index <= throughIndex && !it.isNoOp }
            .forEach { acc.addAll(it.command.asList()) }
        return acc.toByteArray()
    }

    /** Construct + start every node. Declared last so all properties above are initialized before [start] runs. */
    init { nodeIds.forEach { start(it) } }

    /** Folds a node's [Committed] stream into opaque bytes — entries append, installs reset to the snapshot state. */
    private class AppliedStateMachine {
        private val acc = ArrayList<ByteArray>()   // not one object for each byte: a run can commit many MiB
        fun apply(c: Committed) = when (c) {
            is Committed.Entry -> { acc += c.entry.command; Unit }
            // Raft bookkeeping carries no state bytes — it moves an applied index, not applied state.
            is Committed.Internal -> Unit
            is Committed.Install -> { acc.clear(); acc += c.snapshot.state; Unit }
        }
        fun bytes(): ByteArray {
            val all = ByteArray(acc.sumOf { it.size })
            acc.fold(0) { at, part -> part.copyInto(all, at); at + part.size }
            return all
        }
    }

    suspend fun checkInvariants() {
        // 1. Election Safety: at most one leader at a time
        val leaders = nodes.values.filter { it.role.value is RaftRole.Leader }
        assertTrue(leaders.size <= 1,
            "Election Safety violated: ${leaders.size} simultaneous leaders (${leaders.map { it.role.value }})")

        // No app is given an entry or a snapshot that its kuilt is too old for, nor anything behind one, by any of the three ways (#4572)
        assertTrue(unreadable.isEmpty(), "given to an app that cannot read it: $unreadable")

        // A node that is too old for its log serves nobody
        noteWhoServesTooOld()
        assertTrue(servedTooOld.isEmpty(), "too old for its log, and shown as the leader: $servedTooOld")

        // 2. State Machine Safety: no two nodes committed different commands at same index
        val minCommit = nodes.values.minOfOrNull { it.commitIndex.value } ?: 0L
        if (minCommit > 0L) {
            val snapshots: Map<NodeId, List<LogEntry>> = nodes.keys.associateWith { id ->
                storages.getValue(id).entries(1L)
            }
            val reference = snapshots.values.firstOrNull() ?: return
            snapshots.entries.drop(1).forEach { (nodeId, entries) ->
                (1..minCommit).forEach { idx ->
                    val ref = reference.firstOrNull { it.index == idx }
                    val oth = entries.firstOrNull { it.index == idx }
                    if (ref != null && oth != null) {
                        assertTrue(ref.command.contentEquals(oth.command),
                            "State Machine Safety violated at index $idx between reference and $nodeId")
                    }
                }
            }
        }
    }

    fun leader(): RaftNode? = nodes.values.firstOrNull { it.role.value is RaftRole.Leader }
    fun followers(): List<RaftNode> = nodes.values.filter { it.role.value is RaftRole.Follower }

    /**
     * Render a per-node diagnostic: role, term, commitIndex, the durable per-term leader **pin**,
     * log range, and the trace-event histogram (Timeout / BecomeLeader / BecomeFollower) that makes
     * leadership thrash and term inflation obvious at a glance. Used as the message of the
     * [AssertionError] thrown by the await helpers on timeout, and callable directly from a failing
     * assertion.
     *
     * `pin=` is [RaftStorage.leaderForTerm], and it is here because it is the one piece of refusing
     * state nothing else shows (#2674): a node denied by `RefusalGate.ForgedLeaderForTerm` renders as
     * `leader=null` after a restart — the restore brings back the pin but not `_leader` — so a dump
     * without it says only "this node is stuck" and hides the value that is doing the sticking.
     */
    suspend fun dumpState(reason: String): String = buildString {
        appendLine("RaftSimulation state dump — $reason")
        nodeIds.forEach { id ->
            appendLine(nodeLine(id))
        }
        worstOffNode()?.let { id ->
            appendLine("Last $RECENT_EVENTS events for worst-off node $id:")
            recentEvents(id).forEach { appendLine("    $it") }
        }
    }

    private suspend fun nodeLine(id: NodeId): String {
        val node = nodes[id]
        val ring = traces[id].orEmpty()
        val state = if (node == null) "CRASHED" else {
            val role = node.role.value::class.simpleName
            "role=$role leader=${node.leader.value} commitIndex=${node.commitIndex.value}"
        }
        return "  $id: $state pin=${storages.getValue(id).leaderForTerm()} log=${logRange(id)} ${eventCounts(ring)}"
    }

    private suspend fun logRange(id: NodeId): String {
        val entries = storages.getValue(id).entries(1L)
        return if (entries.isEmpty()) "[]" else "[${entries.first().index}..${entries.last().index}]"
    }

    private fun eventCounts(ring: Collection<RaftTraceEvent>): String {
        val timeouts = ring.count { it is RaftTraceEvent.Timeout }
        val becameLeader = ring.count { it is RaftTraceEvent.BecomeLeader }
        val becameFollower = ring.count { it is RaftTraceEvent.BecomeFollower }
        return "Timeout=$timeouts BecomeLeader=$becameLeader BecomeFollower=$becameFollower"
    }

    /** The node with the most leadership churn (Timeout + BecomeLeader + BecomeFollower). */
    private fun worstOffNode(): NodeId? = traces.keys.maxByOrNull { id ->
        traces[id].orEmpty().count {
            it is RaftTraceEvent.Timeout ||
                it is RaftTraceEvent.BecomeLeader ||
                it is RaftTraceEvent.BecomeFollower
        }
    }

    private fun recentEvents(id: NodeId): List<RaftTraceEvent> =
        traces[id].orEmpty().toList().takeLast(RECENT_EVENTS)

    private companion object {
        const val TRACE_RING_CAPACITY = 256
        const val RECENT_EVENTS = 12

        /**
         * Election-cycle markers a single await tolerates before [tick] fails fast. Generous enough to
         * absorb the few elections a legitimate crash/partition scenario provokes, tight enough to trip
         * on a cluster that never converges. Tune up only if a real converging scenario exceeds it.
         */
        const val MAX_ELECTION_THRASH = 60L
        val DEFAULT_AWAIT = 2.seconds
    }
}

/** Makes learners of those [voters] that are no members yet: only a member can answer the leader, and only then become a voter (#4906). */
private suspend fun RaftNode.addAsLearners(voters: Set<NodeId>) {
    val now = membership.value
    val fresh = voters - now.voters - now.learners
    if (fresh.isNotEmpty()) changeMembership(ClusterConfig(now.voters, now.learners + fresh))
}

/** [RaftNode.changeMembership] for a [target] with new voters: learners first, and voters as soon as they have answered. */
internal suspend fun RaftNode.changeVoters(target: ClusterConfig) {
    addAsLearners(target.voters)
    changeMembershipWithRetry(target, maxAttempts = 1_000, retryDelay = 1.milliseconds)
}
