package us.tractat.kuilt.raft.test

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.raft.ClientId
import us.tractat.kuilt.raft.ClusterConfig
import us.tractat.kuilt.raft.Committed
import us.tractat.kuilt.raft.DedupKey
import us.tractat.kuilt.raft.LogEntry
import us.tractat.kuilt.raft.LogNeedsUpdateException
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.NotLeaderException
import us.tractat.kuilt.raft.RaftNode
import kotlin.random.Random
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.raft.RaftTraceEvent
import us.tractat.kuilt.raft.Snapshot
import us.tractat.kuilt.raft.asCommitted

/**
 * A test double for [RaftNode] with driver helpers for driving role transitions,
 * injecting committed entries, emitting trace events, and inspecting outgoing proposals.
 *
 * Defaults make `FakeRaftNode()` ready to use in one line:
 *
 * ```kotlin
 * val node = FakeRaftNode()
 * node.setRole(RaftRole.Leader)
 * val entry = node.propose("set x=1".encodeToByteArray())
 * val committed = node.committed.first() as Committed.Entry
 * // committed.entry.command == "set x=1".encodeToByteArray()
 * ```
 *
 * **Stream semantics — a deliberate divergence from the real [RaftNode].** The real
 * [RaftNode] documents [committed] and [trace] as *hot, no-replay* flows (late
 * collectors miss history). For test ergonomics this double backs them with
 * bounded, backpressured channels ([DeliveryPolicy.DEFAULT_CAPACITY] / SUSPEND), so
 * `pushCommitted(...)` followed by `committed.first()` works without racing a
 * collector (provided fewer than [DeliveryPolicy.DEFAULT_CAPACITY] items accumulate
 * before the first collect — always true in unit tests). Two consequences a consumer
 * should not encode as [RaftNode] guarantees:
 * - entries/events emitted before collection are **buffered and replayed** here,
 *   whereas the real [RaftNode] would drop them;
 * - [close] **completes** [committed]/[trace] (channel close), whereas the real
 *   engine cancels its backing scope without completing the flows.
 */
public class FakeRaftNode(
    /** Stable identifier for this node — exposed as a convenience field, not on [RaftNode]. */
    public val selfId: NodeId = NodeId("self"),
    initialRole: RaftRole = RaftRole.Follower,
    initialLeader: NodeId? = null,
    initialCommitIndex: Long = 0L,
    /**
     * This node's Raft §8 dedup identity, stamped onto the [LogEntry] returned by [propose]. Defaults
     * to a deterministic auto id derived from [selfId] (distinct per node id, stable per instance);
     * pass a fixed [ClientId] to assert exact dedup keys. A fixed id does not make this node durable:
     * unlike a real node under `ClientIdentity.Durable`, it still accepts the one-argument [propose].
     */
    public val clientId: ClientId = ClientId.auto(selfId, Random(selfId.value.hashCode())),
    initialMembership: ClusterConfig = ClusterConfig.ofVoters(listOf(NodeId("self"))),
) : RaftNode {

    /** Monotonic auto-serial for the no-requestId [propose] form. */
    private var serial: Long = 0L

    private val _role = MutableStateFlow(initialRole)
    override val role: StateFlow<RaftRole> = _role.asStateFlow()

    private val _leader = MutableStateFlow(initialLeader)
    override val leader: StateFlow<NodeId?> = _leader.asStateFlow()

    private val _membership = MutableStateFlow(initialMembership)
    override val membership: StateFlow<ClusterConfig> = _membership.asStateFlow()

    private val _commitIndex = MutableStateFlow(initialCommitIndex)
    override val commitIndex: StateFlow<Long> = _commitIndex.asStateFlow()

    private val _needsUpdate = MutableStateFlow(false)
    override val needsUpdate: StateFlow<Boolean> = _needsUpdate.asStateFlow()

    private val _groupWaitsForUpdate = MutableStateFlow(false)
    override val groupWaitsForUpdate: StateFlow<Boolean> = _groupWaitsForUpdate.asStateFlow()

    private val committedChannel = Channel<Committed>(
        capacity = DeliveryPolicy.DEFAULT_CAPACITY,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )
    override val committed: Flow<Committed> = committedChannel.receiveAsFlow()

    // Backs committedFrom: an ordered history of committed entries for replay, plus a
    // live tail so late subscribers catch up then follow along (see committedFrom KDoc).
    private val committedHistory = mutableListOf<LogEntry>()
    private val committedTail = MutableSharedFlow<LogEntry>(extraBufferCapacity = Int.MAX_VALUE)

    override fun committedFrom(fromIndex: Long): Flow<Committed> = flow {
        coroutineScope {
            val buffer = Channel<LogEntry>(
                capacity = DeliveryPolicy.DEFAULT_CAPACITY,
                onBufferOverflow = BufferOverflow.SUSPEND,
            )
            val tail = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    committedTail.collect { buffer.send(it) }
                } finally {
                    buffer.close()
                }
            }
            val cutIndex = _commitIndex.value
            // Faithful to the engine: every committed index is represented exactly once, internal
            // entries as index-only markers rather than dropped (see asCommitted / #1718).
            committedHistory
                .filter { it.index in fromIndex..cutIndex }
                .forEach { emit(it.asCommitted()) }
            for (entry in buffer) {
                if (entry.index > cutIndex) emit(entry.asCommitted())
            }
            tail.cancel()
        }
    }

    /**
     * Snapshot publish channel — present to satisfy [RaftNode]. This double runs no real compaction
     * loop, so setting it has no functional effect; drive [setCompactionFloor] to simulate a floor and
     * [pushInstall] to inject a [Committed.Install] on the [committed] stream.
     */
    override val snapshots: MutableStateFlow<Snapshot?> = MutableStateFlow(null)

    private val _compactionFloor = MutableStateFlow(0L)
    override val compactionFloor: StateFlow<Long> = _compactionFloor.asStateFlow()

    private val traceChannel = Channel<RaftTraceEvent>(
        capacity = DeliveryPolicy.DEFAULT_CAPACITY,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )
    override val trace: Flow<RaftTraceEvent> = traceChannel.receiveAsFlow()

    private val _proposals = mutableListOf<ByteArray>()

    /**
     * The close-once latch. Atomic rather than a plain `var` (#2328): a fake is what a consumer's
     * own concurrency is measured against, so a permissive one is how a defect stops being visible
     * to every suite built on it. `compareAndSet` in [close] also stops two callers both running
     * the body, and gives [closed] a defined value when read from a thread other than the closer's.
     */
    private val _closed = atomic(false)
    private var _nextIndex = initialCommitIndex + 1L

    /** Dedup key the in-flight [propose] wants stamped onto its committed entry; null outside a propose. */
    private var stampForNextCommit: DedupKey? = null

    /**
     * Synthetic identity + monotonic serial for entries injected by the command-only [pushCommitted]
     * convenience outside a [propose]. A real committed application entry is *always* stamped (the
     * engine stamps the auto-serial path too), so the double stamps these "foreign" commits under a
     * distinct foreign [ClientId] — keeping the no-null invariant without colliding with this node's
     * own propose serials. Tests that need an exact key push an explicit [LogEntry] instead.
     */
    private val foreignClientId = ClientId("foreign:${selfId.value}")
    private var foreignSerial: Long = 0L

    /** All commands passed to [propose], in call order. */
    public val proposals: List<ByteArray> get() = _proposals.toList()

    /** Whether [close] has been called. */
    public val closed: Boolean get() = _closed.value

    /**
     * Behavior of [propose]. Defaults to contract-faithful: throws [NotLeaderException]
     * unless [role] is [RaftRole.Leader], otherwise appends the command to [committed]
     * and returns the resulting [LogEntry]. While [needsUpdate] is `true`, every proposal fails with
     * [LogNeedsUpdateException] before this runs.
     *
     * Override to inject specific outcomes:
     * ```kotlin
     * node.proposeBehavior = { _ -> throw LeadershipLostException() }
     * ```
     */
    public var proposeBehavior: suspend (ByteArray) -> LogEntry = { command ->
        if (_role.value !is RaftRole.Leader) throw NotLeaderException()
        pushCommitted(command)
    }

    /**
     * Behavior of [readIndex]. Defaults to contract-faithful: throws [NotLeaderException]
     * unless [role] is [RaftRole.Leader], otherwise confirms immediately and returns the
     * current [commitIndex] (the single-voter fast path — this double has no peers to poll).
     *
     * Override to script a **deposed-but-unaware leader** — a node whose [role] still reads
     * [RaftRole.Leader] but that can no longer assemble a voter quorum at its term:
     * ```kotlin
     * node.readIndexBehavior = { throw LeadershipLostException("deposed") }
     * ```
     */
    public var readIndexBehavior: suspend () -> Long = {
        if (_role.value !is RaftRole.Leader) throw NotLeaderException("readIndex: not the current leader")
        _commitIndex.value
    }

    // ── RaftNode interface ────────────────────────────────────────────────────

    override suspend fun propose(command: ByteArray): LogEntry = proposeStamped(command, ++serial)

    override suspend fun propose(command: ByteArray, requestId: Long): LogEntry =
        proposeStamped(command, requestId)

    override suspend fun readIndex(): Long = readIndexBehavior()

    /**
     * Run [proposeBehavior] for [command] with `DedupKey(clientId, requestId)` stamped onto both the
     * committed-stream entry (via [pushCommitted]'s [stampForNextCommit] hook) and the returned entry,
     * so they stay equal. A custom [proposeBehavior] that bypasses [pushCommitted] still gets the key
     * copied onto whatever entry it returns.
     */
    private suspend fun proposeStamped(command: ByteArray, requestId: Long): LogEntry {
        if (_needsUpdate.value) throw LogNeedsUpdateException()
        _proposals.add(command)
        val key = DedupKey(clientId, requestId)
        stampForNextCommit = key
        return try {
            proposeBehavior(command).copy(dedupKey = key)
        } finally {
            stampForNextCommit = null
        }
    }

    override suspend fun close() {
        if (!_closed.compareAndSet(expect = false, update = true)) return
        committedChannel.close()
        traceChannel.close()
    }

    // ── Test-driver helpers ───────────────────────────────────────────────────

    /** Transition [role] to [newRole]. */
    public fun setRole(newRole: RaftRole) {
        _role.value = newRole
    }

    /** Update [leader] to [newLeader]. */
    public fun setLeader(newLeader: NodeId?) {
        _leader.value = newLeader
    }

    /** Update [membership] to [newMembership]. */
    public fun setMembership(newMembership: ClusterConfig) {
        _membership.value = newMembership
    }

    /** Set [commitIndex] to [index]. Does not push any entry onto [committed]. */
    public fun setCommitIndex(index: Long) {
        _commitIndex.value = index
    }

    /**
     * Set [needsUpdate], as on a node that is too old for its log. A real node also stops [committed] and [commitIndex]
     * there, so push nothing more while it is `true`.
     */
    public fun setNeedsUpdate(needed: Boolean) {
        _needsUpdate.value = needed
    }

    /** Set [groupWaitsForUpdate]. A real group has no [leader] then, so set that to `null` as well. */
    public fun setGroupWaitsForUpdate(waits: Boolean) {
        _groupWaitsForUpdate.value = waits
    }

    /**
     * Push [entry] onto [committed] and advance [commitIndex] to [entry]'s index.
     *
     * ```kotlin
     * node.pushCommitted(LogEntry(index = 1, term = 1, command = byteArrayOf(42)))
     * val entry = node.committed.first()
     * ```
     *
     * An internal entry (a §5.4.2 no-op or a §6 config entry) surfaces as a payload-free
     * [Committed.Internal] marker at its index, exactly as the real engine withholds it — see
     * [asCommitted]. Push one to model what a consumer sees across an election or a membership
     * change (#1718).
     */
    public suspend fun pushCommitted(entry: LogEntry): LogEntry {
        committedChannel.send(entry.asCommitted())
        committedHistory.add(entry)
        _commitIndex.value = entry.index
        committedTail.emit(entry)
        return entry
    }

    /**
     * Push a [Committed.Install] onto [committed], advancing [compactionFloor] and [commitIndex] to
     * [snapshot]'s `throughIndex` — the test-double analogue of the engine accepting an InstallSnapshot.
     */
    public suspend fun pushInstall(snapshot: Snapshot) {
        committedChannel.send(Committed.Install(snapshot))
        _compactionFloor.value = snapshot.throughIndex
        if (_commitIndex.value < snapshot.throughIndex) _commitIndex.value = snapshot.throughIndex
    }

    /** Set [compactionFloor] to [index] without emitting a [Committed.Install]. */
    public fun setCompactionFloor(index: Long) {
        _compactionFloor.value = index
    }

    /**
     * Convenience: create a [LogEntry] at the next auto-incremented index (term=1)
     * with [command], push it onto [committed], and return it.
     *
     * ```kotlin
     * node.pushCommitted("set x=1".encodeToByteArray())
     * val entry = node.committed.first()
     * ```
     */
    public suspend fun pushCommitted(command: ByteArray): LogEntry =
        pushCommitted(
            LogEntry(
                index = _nextIndex++,
                term = 1L,
                command = command,
                // Within a propose, use that propose's key; otherwise stamp a foreign key so the
                // injected entry is stamped like every real committed application entry.
                dedupKey = stampForNextCommit ?: DedupKey(foreignClientId, ++foreignSerial),
            ),
        )

    /**
     * Push [event] onto [trace].
     *
     * ```kotlin
     * node.emitTrace(RaftTraceEvent.BecomeLeader(clock = 1, node = NodeId("self"), term = 2))
     * val event = node.trace.first()
     * ```
     */
    public suspend fun emitTrace(event: RaftTraceEvent) {
        traceChannel.send(event)
    }
}
