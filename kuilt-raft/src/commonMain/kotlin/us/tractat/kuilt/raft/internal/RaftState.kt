package us.tractat.kuilt.raft.internal

import us.tractat.kuilt.raft.ClusterConfig
import us.tractat.kuilt.raft.ConfigPayload
import us.tractat.kuilt.raft.LogEntry
import us.tractat.kuilt.raft.NodeId

/**
 * The shared consensus core of [RaftEngine]: term/vote, the replicated log, the commit and
 * snapshot boundary, the effective membership, and the leader-side per-peer replication indices.
 * These are exactly the fields that more than one engine concern reads and writes, consolidated
 * behind one holder so the later machines can be handed [RaftState] instead of a back-reference
 * to the whole engine.
 *
 * ## Locking model — actor-confined, no locks
 *
 * Every field on a [RaftState] instance is actor-confined: it is mutated and read only from
 * inside [RaftEngine]'s single actor loop — the one dedicated coroutine draining the engine's
 * `cmd` channel — or from the init-restore coroutine that runs strictly *before* the actor
 * starts (sequential happens-before). That single dedicated Channel-draining actor is what
 * serialises all access; per the repo thread-safety rule it is a legitimate concurrency
 * primitive, unlike `limitedParallelism(1)` confinement. No locks are added here because no new
 * concurrency is introduced — this type only consolidates fields that were already
 * actor-confined `var`s and mutable collections on the engine.
 *
 * Never hand a [RaftState] to a coroutine that is not an actor message handler. Cross-thread
 * reads go through [RaftEngine]'s StateFlows (`_role`/`_leader`/`_commitIndex`/`_membership`/…),
 * which are the proper thread-safe surfaces.
 *
 * @param bootstrapConfig the static seed config — the initial [membershipState] baseline until
 *   the first log load recomputes it.
 * @param knows the highest [LogEntry.needs] that this build reads.
 */
internal class RaftState(bootstrapConfig: ClusterConfig, private val patience: Int, private val knows: Int = KNOWN_NEEDS) {

    // ── Election / term ───────────────────────────────────────────────────────

    /**
     * Raft §5.1 `currentTerm` — the latest term this node has seen.
     *
     * **Write invariant:** mutate only via `RaftEngine.persistTermAndVote` / `persistVote` (the sole
     * exception being the `init`-restore load, which reads it straight from storage). Those choke-points
     * are **storage-first** — they persist to [RaftStorage] durably *before* updating this field, so the
     * durable term never lags the in-memory one across a crash. A bare `state.currentTerm = t` would
     * silently break that ordering; never write it directly.
     */
    var currentTerm: Long = 0L

    /**
     * Raft §5.1 `votedFor` — the candidate this node granted its vote to in [currentTerm], or null.
     *
     * **Write invariant:** same as [currentTerm] — mutate only via `RaftEngine.persistTermAndVote` /
     * `persistVote` (or the `init`-restore load). Storage-first: the vote is durable before this field
     * changes, so a crash can never resurrect a node that forgot a vote it already cast (double-voting).
     */
    var votedFor: NodeId? = null

    // ── Log / commit ──────────────────────────────────────────────────────────
    private val entries: MutableList<LogEntry> = mutableListOf()

    /** Changed only by the four functions below, which keep [lastReadable] true. */
    val log: List<LogEntry> get() = entries
    var currentCommitIndex: Long = 0L

    /** The index of the first entry in [log] that needs more than this build [knows], or null. */
    private var firstUnreadable: Long? = null

    fun append(added: List<LogEntry>) {
        entries += added
        if (firstUnreadable == null) firstUnreadable = firstUnreadableIn(added)
    }

    fun append(added: LogEntry): Unit = append(listOf(added))

    fun truncateFrom(index: Long) {
        entries.removeAll { it.index >= index }
        firstUnreadable = firstUnreadable?.takeIf { it < index }
    }

    fun discardThrough(index: Long) {
        entries.removeAll { it.index <= index }
        if (firstUnreadable?.let { it <= index } == true) firstUnreadable = firstUnreadableIn(entries)
    }

    fun clearLog(): Unit = truncateFrom(0L)

    private fun firstUnreadableIn(entries: List<LogEntry>): Long? = entries.firstOrNull { it.needs > knows }?.index

    /**
     * How far the app may be given the log. It is given nothing from the first entry on that this build cannot read, and nothing at all of a snapshot
     * that it cannot read, nor of what comes behind one.
     */
    val lastReadable: Long
        get() = if (snapshotNeeds > knows) 0L else firstUnreadable?.let { it - 1L } ?: Long.MAX_VALUE

    /** This build is too old for what this node has stored, committed or not. */
    val tooOld: Boolean get() = lastReadable != Long.MAX_VALUE

    // ── Snapshot / compaction ─────────────────────────────────────────────────
    var snapshotIndex: Long = 0L
    var snapshotTerm: Long = 0L

    /** [us.tractat.kuilt.raft.SnapshotMeta.needs] of the snapshot at [snapshotIndex]. It never goes down, as each snapshot covers the one before it. */
    var snapshotNeeds: Int = 0

    /**
     * The effective config as of the baseline of the most recently installed or compacted snapshot
     * ([SnapshotMeta.config]), or null when no snapshot is in force or its covered prefix held no config
     * change. Seeded on restart-load, on snapshot install, and on local compaction; consumed by
     * `RaftEngine.recomputeMembership` as the "else snapshot's config" branch when the live log no longer
     * carries a config entry (the entry that set the [membershipState] was compacted away).
     */
    var snapshotConfig: ConfigPayload? = null

    /**
     * The index of the entry from which on the voters of [snapshotConfig] have been the voters. This node may have compacted that
     * entry away long ago, and the index stays, however often it cuts another snapshot. A node that started from its
     * snapshot, or was sent one, no longer knows the entry, and takes the snapshot's own index.
     */
    var snapshotVotersSince: Long = 0L

    // ── Effective membership ──────────────────────────────────────────────────

    /**
     * The effective membership: pure function of (log + snapshotConfig + bootstrapConfig).
     * Recomputed by `RaftEngine.recomputeMembership` on every append, truncate, and snapshot install —
     * never mutated ad hoc. Starts as Simple(bootstrapConfig) until the first log load.
     */
    var membershipState: MembershipState = MembershipState.Simple(bootstrapConfig)

    // ── Leader-side replication indices ───────────────────────────────────────

    /**
     * Raft §5.3 `nextIndex`, in [streams], and `matchIndex`: volatile leader state, keyed only by the current
     * replication targets (#3124). [resetPeerIndices] rebuilds both at election and
     * [retainPeerIndices] prunes them on every membership change. A peer that is absent begins at
     * `nextIndex = 1` and `matchIndex = 0`. Both are safe starting values: `matchIndex = 0` never
     * over-credits a commit, and `nextIndex` converges by §5.3 backup or InstallSnapshot.
     *
     * Keeping no key past its peer's membership matters for more than memory. The log can shrink
     * between two of this node's leaderships, so a value carried over from an earlier term can point
     * past the leader's own log (a `nextIndex` with no `prevLogTerm` to send) or credit a peer with
     * entries it never held (a `matchIndex` counted toward a joint quorum).
     */
    val streams: MutableMap<NodeId, EntryStream> = mutableMapOf()
    val matchIndex: MutableMap<NodeId, Long> = mutableMapOf()

    /**
     * Start a leadership: forget every peer, then track [targets] from [firstIndex] with
     * `matchIndex = 0` (Figure 2's "reinitialized after election"). Clearing first is what makes
     * every `matchIndex` value one produced in this term. Overwriting only [targets] left a peer that
     * was outside the config at election time holding a value from an earlier term (#3124).
     */
    fun resetPeerIndices(targets: Set<NodeId>, firstIndex: Long) {
        streams.clear()
        matchIndex.clear()
        targets.forEach { p ->
            streams[p] = newStream(firstIndex, since = 0L)
            matchIndex[p] = 0L
        }
    }

    fun newStream(nextIndex: Long, since: Long): EntryStream = EntryStream(nextIndex, since, patience)

    /** Drop every peer outside [targets]: the union of both sides during a Joint (#3124). */
    fun retainPeerIndices(targets: Set<NodeId>) {
        streams.keys.retainAll(targets)
        matchIndex.keys.retainAll(targets)
    }

    // ── Derived log helpers (pure functions of the moved fields) ──────────────

    fun entryAt(index: Long): LogEntry? = logEntryAt(log, snapshotIndex, index)

    val lastLogIndex: Long get() = log.lastOrNull()?.index ?: snapshotIndex

    val lastLogTerm: Long get() = log.lastOrNull()?.term ?: snapshotTerm

    /** Snapshot-aware last position for §5.4.1 comparisons — see [isLogUpToDate]. */
    val lastLogPosition: LogPosition get() = LogPosition(term = lastLogTerm, index = lastLogIndex)

    /** Term at [index], or `null` if [index] is in the compacted prefix (unknowable from in-memory state). */
    fun termAt(index: Long): Long? = when {
        index == snapshotIndex -> snapshotTerm
        index < snapshotIndex  -> null
        else                   -> entryAt(index)?.term
    }
}
