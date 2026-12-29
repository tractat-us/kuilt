package us.tractat.kuilt.crdt

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/**
 * A replicated tree that supports concurrent **move/reparent** operations without
 * ever producing a cycle.
 *
 * ## The algorithm
 *
 * Every [move] (and [addNode], which is sugar for "move a fresh node under a
 * parent") is recorded as a [MoveOp] stamped with a logical `(timestamp,
 * replicaId)` pair. Merging two replicas takes the **union** of their op-logs,
 * then **replays** them in timestamp order, smallest-first, breaking ties on
 * [ReplicaId] lexicographically (larger wins so a higher replicaId move
 * supersedes a lower one at the same instant).
 *
 * Before applying each op, the replay algorithm checks whether the node being
 * moved is an **ancestor** of the target parent. If it is, applying the move
 * would create a cycle, so the op is **skipped**. Otherwise it is applied,
 * updating that node's parent. Because every replica replays the same total
 * order of the same op-log union, every replica converges to the same tree —
 * the three semilattice laws hold.
 *
 * This is the algorithm from:
 * Kleppmann et al., "A highly-available move operation for replicated trees"
 * (IEEE TPDS 2021).
 *
 * ## Cycle prevention
 *
 * A move `move(node, newParent)` is safe if and only if `newParent` is **not** a
 * descendant of `node` (equivalently: `node` is not an ancestor of `newParent`).
 * The replay procedure checks this against the tree built from ops replayed so
 * far (the "effective" state at that point in the replay), so concurrent moves
 * that together would form a cycle are resolved without one: the lower-priority
 * op is skipped, and the higher-priority op alone is applied.
 *
 * ## Move-log GC
 *
 * Move-log GC is performed by [compact], which removes causally-stable ops whose
 * effect has been superseded by a later stable op on the same node. Causal
 * stability is determined by the `Quilter` replicator, which gossips delivered
 * version vectors and exposes them to `MovableTreeGcCoordinator`. [causalDots]
 * exposes each op's `(replica, seq)` dot so the `Quilter` can compute the
 * contiguous delivered VV. The compaction result ([MoveTreeCompact]) is
 * broadcast to peers so they can trim their own logs.
 *
 * @param N the type of node identifier — must be a stable, globally unique string
 *   (e.g. a UUID). The special [ROOT_ID] is reserved for the root node.
 * @param V the value stored at each node.
 *
 * @sample us.tractat.kuilt.crdt.sampleMovableTree
 */
@Serializable
public class MovableTree<V> private constructor(
    /** Total-order log of every move op ever applied. Sorted by (ts, replicaId) ascending. */
    private val log: List<MoveOp<V>>,
    /**
     * Dense per-replica sequence counter: `replica → highest seq assigned to that replica`.
     * Bumped at op-creation time (addNode / move); merged (max) on piece().
     * Monotonically non-decreasing — never resets after compaction.
     */
    @Serializable(with = CanonicalMapSerializer::class)
    private val seqByReplica: Map<ReplicaId, Long>,
    /**
     * Dots of ops that have been garbage-collected by a [MoveTreeCompact].
     * Re-emitted in [causalDots] to keep the Quilter's contiguous delivered frontier gap-free
     * after GC removes raw ops from the log.
     *
     * Merged with `+` in [piece], which yields a `LinkedHashSet` in merge order — so the
     * auto-generated serializer encoded the same logical set differently depending on which side
     * of the join a replica saw first (#1957).
     */
    @Serializable(with = CanonicalSetSerializer::class)
    private val compactedDots: Set<Dot>,
    /**
     * Pre-computed effective parent map, or `null` if this instance was constructed
     * without one (deserialization, [empty]). In that case [effectiveParents] computes
     * it lazily on first access.
     *
     * `@Transient`: kotlinx.serialization skips fields not in the primary constructor's
     * parameter list, or fields explicitly annotated `@Transient`. This field has no
     * backing property in the serialized form — it is purely an in-memory cache.
     *
     * Invariant: when non-null, equals `replayLog(log)`. The only supplier is [piece],
     * which computes the incremental result before constructing the new instance.
     */
    @Transient
    private val cachedParents: Map<String, String>? = null,
) : Quilted<MovableTree<V>> {

    init {
        // Every entry is a seq its replica minted. One below 1 would make that replica's next mint
        // throw, and every one after it (#4746).
        seqByReplica.values.forEach(::requireDotSeq)
    }

    /**
     * The effective parent map. Computed from [cachedParents] when available (the common
     * path — avoids a full replay on every [piece] call), or lazily replayed from [log]
     * on first access (deserialization and [empty] paths).
     */
    private val effectiveParents: Map<String, String> by lazy { cachedParents ?: replayLog(log) }

    // ── Public read API ───────────────────────────────────────────────────────

    /** True if [nodeId] is present in this tree (root is always present). */
    public fun contains(nodeId: String): Boolean =
        nodeId == ROOT_ID || effectiveParents.containsKey(nodeId)

    /**
     * The parent of [nodeId], or `null` if [nodeId] is the root (which has no parent)
     * or is unknown to this replica.
     */
    public fun parentOf(nodeId: String): String? = effectiveParents[nodeId]

    /** All direct children of [nodeId]. */
    public fun childrenOf(nodeId: String): Set<String> =
        effectiveParents.filterValues { it == nodeId }.keys.toSet()

    /**
     * True if [ancestor] is a proper ancestor of [descendant] (i.e. [ancestor]
     * appears on the path from [descendant] to the root, excluding [descendant]
     * itself).
     */
    public fun isAncestor(ancestor: String, descendant: String): Boolean =
        ancestorPath(descendant, effectiveParents).drop(1).contains(ancestor)

    /**
     * True if [nodeId] has an unbroken path to [ROOT_ID] (i.e. it is reachable
     * from the root).
     */
    public fun hasPathToRoot(nodeId: String): Boolean =
        ancestorPath(nodeId, effectiveParents).lastOrNull() == ROOT_ID

    /** Number of ops in the move-log (grows with every [move] or [addNode] call; shrinks on compaction). */
    public val moveLogSize: Int get() = log.size

    // ── Mutation API ─────────────────────────────────────────────────────────

    /**
     * Add a fresh node under [parent].
     *
     * @param ts at least when it was made, in the order of all ops. **Leave it out:** the op then comes after
     *   every op in this tree. See [move] for what a given one does.
     * @return an [AddNodeResult] carrying the updated tree, the newly minted node id
     *   (`"<value>:<replica>:<ts>"`, with the time that the op got, which can be later than the given
     *   [ts]), and a [Patch] suitable for delta-propagation to
     *   peers via [Quilted.piece]. Mirrors [move]'s `Patch`-returning shape so
     *   `addNode` composes with `Quilter.apply()` without further bookkeeping.
     * @throws ArithmeticException if [replica]'s seq is already at [Long.MAX_VALUE], as a decoded
     *   move-log can leave it (#3417), or if the tree has no later time left ([move]).
     */
    public fun addNode(replica: ReplicaId, ts: Long = FIRST_TS, parent: String, value: V): AddNodeResult<V> {
        val at = timeFor(ts)
        val nodeId = "$value:${replica.value}:$at"
        val seq = nextSeqFor(replica)
        val op = MoveOp(ts = at, replica = replica, node = nodeId, newParent = parent, value = value, seq = seq)
        val delta = MovableTree<V>(listOf(op), mapOf(replica to seq), emptySet())
        return AddNodeResult(tree = applyOp(op, seq), nodeId = nodeId, patch = Patch(delta))
    }

    /**
     * Move [node] to [newParent].
     *
     * **An op comes after every op that its writer has seen.** All members replay the ops in the order of
     * their `(ts, replica)`, so of two moves of one node the later one decides. [ts] says how late this one is.
     * If the tree already holds an op that is as late or later, this one gets the next time after that. So an app
     * needs no clock of its own and leaves [ts] out. One that has a clock can pass it, such as a Lamport clock or
     * the time of day, and the op is never earlier than that.
     *
     * Without this, a move with a low [ts] would lose to one that its writer had already seen, and could change
     * the tree in a past that the others have cleaned up ([compact]).
     *
     * If [node] is [ROOT_ID], this is a no-op (root has no parent and cannot be
     * reparented). If applying the move would create a cycle, the op is silently
     * recorded in the log but skipped during replay — the node keeps its current
     * parent. This is correct: on merge, the op remains in the log union and
     * participates in the deterministic conflict resolution.
     *
     * @return the updated tree and a [Patch] carrying just the new op (for
     *   delta-propagation to peers).
     * @throws ArithmeticException if [replica]'s seq is already at [Long.MAX_VALUE], as a decoded
     *   move-log can leave it (#3417). The next seq would wrap to [Long.MIN_VALUE]. Also if the tree has no
     *   later time left. One peer can use up the times for all: every member that has its op with a huge [ts] goes
     *   on from there. [MoveOp] refuses [Long.MAX_VALUE], so the last op that a tree can hold is at one less.
     *   After that one nobody who has it can write to the tree. It can still be read.
     */
    public fun move(
        replica: ReplicaId,
        ts: Long = FIRST_TS,
        node: String,
        newParent: String,
    ): Pair<MovableTree<V>, Patch<MovableTree<V>>> {
        val seq = nextSeqFor(replica)
        val op = MoveOp<V>(ts = timeFor(ts), replica = replica, node = node, newParent = newParent, value = null, seq = seq)
        val updated = applyOp(op, seq)
        val delta = MovableTree<V>(listOf(op), mapOf(replica to seq), emptySet())
        return updated to Patch(delta)
    }

    // ── Quilted / merge ───────────────────────────────────────────────────────

    /**
     * The join: merge the two move-logs and replay the union in timestamp order.
     *
     * This satisfies all three semilattice laws:
     * - **Idempotent** — `piece(a, a)` deduplicates equal ops (same `(ts, replica)`)
     *   before replay, so the result is the same as `a`.
     * - **Commutative** — the total order is deterministic regardless of which
     *   replica's log appears on which side.
     * - **Associative** — follows from the set-union nature of the log merge and the
     *   determinism of the replay.
     *
     * ## Incremental replay optimization (#728)
     *
     * Rather than replaying the full merged log from scratch on every merge, we
     * identify the **earliest position** at which the merged log diverges from
     * `this.log` (the first op that was inserted from `other`). Everything before
     * that position has already been replayed into `this.effectiveParents`, so we
     * reuse that prefix and replay only from the divergence point forward.
     *
     * Common case — `other` contains only ops with timestamps **later than** every
     * op in `this.log` (monotone-advancing append): the divergence point equals
     * `this.log.size`, so we apply only the new ops to `effectiveParents`. This
     * reduces the per-merge cost from O(|merged| × depth) to O(|new| × depth).
     *
     * Worst case — an op arrives with a timestamp earlier than some ops in
     * `this.log` (out-of-order delivery): we replay from the insertion point, which
     * is still correct but more expensive (up to O(|merged| × depth)). Correctness
     * is preserved in all cases because the replay visits the identical total-order
     * log in the identical order.
     */
    override fun piece(other: MovableTree<V>): MovableTree<V> {
        val merged = mergeDistinctLogs(log, other.log)
        val mergedSeq = seqByReplica.mergeMax(other.seqByReplica)
        val mergedCompacted = compactedDots + other.compactedDots
        // Apply any compacted dots from the other side — remove ops that were GC'd there.
        val prunedLog = if (mergedCompacted.isEmpty()) merged
            else merged.filter { op -> op.dot !in mergedCompacted }
        val mergedParents = incrementalReplay(prunedLog)
        return MovableTree(prunedLog, mergedSeq, mergedCompacted, mergedParents)
    }

    // ── Causal GC ────────────────────────────────────────────────────────────

    /**
     * The causal [Dot]s this op-log has delivered: one dot per [MoveOp] in the log
     * (its `(replica, seq)` pair) **plus** the dots of any previously compacted ops
     * (so the Quilter's contiguous delivered frontier stays gap-free after GC).
     */
    override fun causalDots(): Set<Dot> {
        val liveDots = log.mapTo(mutableSetOf()) { op -> op.dot }
        return liveDots + compactedDots
    }

    /**
     * Garbage-collect causally-stable ops whose effect has been superseded.
     *
     * A [MoveOp] is eligible for GC when ALL hold:
     * 1. **Causally stable** — `op.seq ≤ stableCut[op.replica]`: every live peer delivered it.
     * 2. **Superseded** — a later causally-stable op exists on the same node whose effect is what
     *    the replay actually keeps; this op is not the winning placement for its node.
     * 3. **Not a creation op that is still referenced** — creation ops (`value != null`) that
     *    any live op still references as `node` or `newParent` must be retained.
     * 4. **Frontier-complete** — `delivered.dominates(frontierMax)`: self has delivered every
     *    op known to exist (guards against a concurrent move that would make an op non-superseded).
     *
     * An eligible op is kept while another op depends on it. A superseded move still decides which
     * later moves would have made a cycle, so dropping it could make a skipped move take effect, or
     * the other way round, and move a node that nobody moved. Such an op goes once the move that
     * depends on it is superseded too.
     *
     * The latest stable op always stays, so that [move] knows how late the next one has to be.
     *
     * Returns the compacted tree and a [MoveTreeCompact] to broadcast to peers, or `null` if
     * no op can go. Every node of the compacted tree has the parent that it had before.
     *
     * @param stableCut `S` — elementwise min over live peers' delivered VVs.
     * @param frontierMax `F` — elementwise max of live and retained-evicted peer frontiers.
     * @param delivered this replica's own contiguous delivered VV.
     */
    public fun compact(
        stableCut: VersionVector,
        frontierMax: VersionVector,
        delivered: VersionVector,
    ): Pair<MovableTree<V>, MoveTreeCompact>? {
        if (!delivered.dominates(frontierMax)) return null // condition 4 — frontier-complete

        val effective = opsTakingEffect(log)
        val winningOps = effective.associateBy { it.node } // the last one for each node
        val referencedNodes = referencedNodeIds()
        // The latest one stays, also if it was skipped: the next op has to come after it (move), on every peer.
        val latestStable = log.lastOrNull { op -> stableCut.contains(op.dot) }
        val superseded = log.filter { op -> op !== latestStable && isDroppable(op, stableCut, winningOps, referencedNodes) }
        val droppedDots = withoutChangingEffect(superseded.map { it.dot }, effective)
        if (droppedDots.isEmpty()) return null

        val newLog = log.filter { op -> op.dot !in droppedDots }
        val newCompacted = compactedDots + droppedDots
        val compactOp = MoveTreeCompact(droppedDots)
        // The winning op of each node remains and still takes effect, so the parent map is unchanged.
        return MovableTree(newLog, seqByReplica, newCompacted, effectiveParents) to compactOp
    }

    /**
     * Apply a [MoveTreeCompact] received from a peer, trimming the local log to match.
     * Idempotent — applying the same compact twice is safe.
     */
    public fun applyCompact(compact: MoveTreeCompact): MovableTree<V> {
        val newLog = log.filter { op -> op.dot !in compact.droppedDots }
        val newCompacted = compactedDots + compact.droppedDots
        // No cached parents: this log can hold a move that the peer had not seen, and that depends on
        // a dropped one. The parents must be the ones that piece() finds for the same ops.
        return MovableTree(newLog, seqByReplica, newCompacted)
    }

    override fun equals(other: Any?): Boolean =
        other is MovableTree<*> && log == other.log &&
            seqByReplica == other.seqByReplica && compactedDots == other.compactedDots

    override fun hashCode(): Int = 31 * (31 * log.hashCode() + seqByReplica.hashCode()) + compactedDots.hashCode()

    override fun toString(): String = "MovableTree(ops=${log.size}, nodes=${effectiveParents.size + 1})"

    // ── Internal helpers ──────────────────────────────────────────────────────

    /** [wanted], or the time after the latest op, if that is later. The log is sorted, and [compact] leaves its latest stable op. */
    private fun timeFor(wanted: Long): Long {
        val latest = log.lastOrNull()?.ts ?: return wanted
        if (wanted > latest) return wanted
        if (latest >= Long.MAX_VALUE - 1) throw ArithmeticException("the last move of this tree is at $latest, and there is no later time")
        return latest + 1
    }

    private fun nextSeqFor(replica: ReplicaId): Long =
        (seqByReplica[replica] ?: 0L).nextTick { "MovableTree seq for $replica" }

    private fun applyOp(op: MoveOp<V>, seq: Long): MovableTree<V> {
        val newSeq = seqByReplica + (op.replica to maxOf(seqByReplica[op.replica] ?: 0L, seq))
        val newLog = insertSorted(log, op)
        val newParents = incrementalReplay(newLog)
        return MovableTree(newLog, newSeq, compactedDots, newParents)
    }

    /**
     * Compute the incremental effective parent map for [newLog], reusing [effectiveParents]
     * as the cached prefix result.
     *
     * Finds the first position [k] at which [newLog] diverges from [log] (i.e. the first
     * position containing an op not already in [log] at that slot). Everything before [k]
     * has already been replayed into [effectiveParents]; we restart from the parent map
     * valid up to [k] and replay only [newLog[k..]].
     *
     * **Common case** (monotone append — all new ops have later timestamps):
     * [k] == [log].size, so we reuse [effectiveParents] fully and replay only the new
     * ops. Cost: O(|new ops| × depth) instead of O(|newLog| × depth).
     *
     * **Worst case** (out-of-order delivery): [k] < [log].size. We replay from [k],
     * which requires recomputing the prefix map for [newLog[0..k-1]] from scratch
     * first. Cost: O(|newLog| × depth) — no worse than the old full replay.
     *
     * **Correctness**: the replay visits [newLog] in the identical deterministic total
     * order regardless of which path is taken. The incremental path is equivalent to
     * full replay by induction: if [effectiveParents] == replayLog([log]), then
     * reusing it as the prefix of [newLog[0..k-1]] (which equals [log[0..k-1]])
     * and continuing with [newLog[k..]] produces replayLog([newLog]).
     */
    private fun incrementalReplay(newLog: List<MoveOp<V>>): Map<String, String> {
        val firstNew = firstDivergenceIndex(newLog)
        return if (firstNew == log.size) {
            // Fast path: all new ops are appended; reuse the cached prefix.
            replayLogFrom(newLog, startIndex = firstNew, initialParents = effectiveParents)
        } else {
            // Slow path: op(s) inserted in the middle; recompute prefix then continue.
            val prefixParents = replayLogFrom(newLog, startIndex = 0, endIndex = firstNew, initialParents = emptyMap())
            replayLogFrom(newLog, startIndex = firstNew, initialParents = prefixParents)
        }
    }

    /**
     * The first index [k] such that [newLog] differs from [log] at position [k]
     * (either a different op at that slot, or [newLog] ended before [log] did),
     * or [log].size if [newLog] is a strict extension of [log]:
     * - same ops at every position [0..[log].size-1], and
     * - [newLog] has additional ops at the end.
     *
     * Since both lists are sorted by the same total order and [mergeDistinctLogs]
     * deduplicates by `(ts, replica)`, any op from [log] that is also in [newLog]
     * occupies the same relative position. The first new op must appear at or after
     * its natural sorted position.
     *
     * The [log].size return value is only valid when [newLog] is a **superset** of
     * [log] (no ops removed, possibly some appended). If [newLog] is shorter (due to
     * compaction filtering), divergence is detected at [newLog].size.
     */
    private fun firstDivergenceIndex(newLog: List<MoveOp<V>>): Int {
        val limit = minOf(log.size, newLog.size)
        for (i in 0 until limit) {
            if (log[i] != newLog[i]) return i
        }
        // If newLog is shorter than log, there are missing ops from log's tail — divergence at newLog.size.
        // If newLog is longer or equal length, log's prefix is fully matched — divergence (new ops) at log.size.
        return if (newLog.size < log.size) newLog.size else log.size
    }

    /** The ops of [ops] that the replay applies, in order: all but those that would make a cycle. */
    private fun opsTakingEffect(ops: List<MoveOp<V>>): List<MoveOp<V>> {
        val parents = mutableMapOf<String, String>()
        return ops.filter { op ->
            val applies = op.node != ROOT_ID && !wouldCycle(op.node, op.newParent, parents)
            if (applies) parents[op.node] = op.newParent
            applies
        }
    }

    /**
     * Those of [candidates] that can go, on top of [dropped], while every op that stays does what it
     * did before: takes effect if it is in [effective], and is skipped if it is not.
     *
     * Nearly always that is all of them, at the cost of one replay. Otherwise it halves the list to
     * find the ones that must stay.
     */
    private fun withoutChangingEffect(
        candidates: List<Dot>,
        effective: List<MoveOp<V>>,
        dropped: Set<Dot> = emptySet(),
    ): Set<Dot> {
        if (candidates.isEmpty()) return dropped
        val all = dropped + candidates
        if (opsTakingEffect(log.filter { it.dot !in all }) == effective.filter { it.dot !in all }) return all
        if (candidates.size == 1) return dropped
        val half = candidates.size / 2
        val older = withoutChangingEffect(candidates.take(half), effective, dropped)
        return withoutChangingEffect(candidates.drop(half), effective, older)
    }

    /**
     * The set of all node ids referenced by any op in the log — either as the moved node
     * or as the target parent. Used to protect creation ops from being GC'd while any
     * live op still references the node.
     */
    private fun referencedNodeIds(): Set<String> =
        log.flatMapTo(mutableSetOf()) { op -> listOf(op.node, op.newParent) }

    /**
     * True if [op] is eligible for GC under the compaction safety conditions.
     *
     * Four conditions must ALL hold:
     * 1. **Causally stable** — `op.seq ≤ stableCut[op.replica]`.
     * 2. **Superseded** — a later op is the winning placement for this node.
     * 3. **Not a creation op still referenced** — creation ops (`value != null`) whose node
     *    is still referenced by any live op must be retained.
     * 4. **Winner also causally stable** — the winning op that supersedes this one must itself
     *    be causally stable. Without this gate, a slow peer could receive a [MoveTreeCompact]
     *    while the winner is still unknown to it, apply it, and regress to a phantom parent
     *    (transient divergence until the winner arrives). The winner must be universally
     *    delivered before any op it supersedes can be dropped.
     */
    private fun isDroppable(
        op: MoveOp<V>,
        stableCut: VersionVector,
        winningOps: Map<String, MoveOp<V>>,
        referencedNodes: Set<String>,
    ): Boolean {
        if (!stableCut.contains(op.dot)) return false // (1) not causally stable
        if (op.value != null && op.node in referencedNodes) return false // (3) creation op still referenced
        val winner = winningOps[op.node] ?: return false
        if (winner.dot == op.dot) return false // (2) this IS the winning op — not superseded
        return stableCut.contains(winner.dot) // (4) winner must also be causally stable
    }

    // ── Test accessors ────────────────────────────────────────────────────────

    /**
     * Exposes the internal log for test-only inspection.
     * Used by [MovableTreeIncrementalReplayTest] to compare the incremental parent
     * map against a from-scratch [replayLog] of the same log.
     */
    internal fun logForTest(): List<MoveOp<V>> = log

    /**
     * Exposes the cached effective parent map for test-only inspection.
     * The test asserts that this equals [replayLog] applied to [logForTest].
     */
    internal fun effectiveParentsForTest(): Map<String, String> = effectiveParents

    public companion object {
        /** The reserved id of the tree's root node. The root has no parent. */
        public const val ROOT_ID: String = "__root__"

        /** The time of the first op of a tree, unless the app gives a later one. */
        private const val FIRST_TS: Long = 1L

        /** An empty tree containing only [ROOT_ID]. */
        public fun <V> empty(): MovableTree<V> = MovableTree(emptyList(), emptyMap(), emptySet())
    }
}

// ── AddNode result ────────────────────────────────────────────────────────────

/**
 * The result of [MovableTree.addNode]: the updated tree, the newly minted node id,
 * and the [Patch] that encodes the insertion delta for delta-propagation to peers.
 *
 * Supports three-element destructuring:
 * ```kotlin
 * val (tree, nodeId, patch) = base.addNode(alice, ts = 1L, parent = ROOT_ID, value = "A")
 * // ship `patch` to peers; they absorb with `peer.piece(patch)`
 * ```
 *
 * Two-element destructuring also compiles when the patch is not needed locally:
 * ```kotlin
 * val (tree, nodeId) = base.addNode(...)
 * ```
 */
public data class AddNodeResult<V>(
    /** The tree after the new node has been applied. */
    public val tree: MovableTree<V>,
    /** The id minted for the new node (`"<value>:<replica>:<ts>"`). */
    public val nodeId: String,
    /** Delta patch carrying just the insertion op — absorb on peers with [MovableTree.piece]. */
    public val patch: Patch<MovableTree<V>>,
)

// ── Op record ────────────────────────────────────────────────────────────────

/**
 * One move operation: "set the parent of [node] to [newParent]".
 *
 * When [node] is freshly created by [MovableTree.addNode], [value] carries the
 * initial value for the node. For plain reparents (from [MovableTree.move]),
 * [value] is `null` — the node's value was set when it was first created and
 * never changes.
 *
 * The `(ts, replica)` pair is the logical timestamp that determines the
 * operation's position in the total replay order. Two ops with the same pair are
 * treated as identical (idempotency). [MovableTree.move] and [MovableTree.addNode] never
 * use a time again.
 *
 * [seq] is a dense per-replica delivery counter (1, 2, 3, …) used by the
 * causal-stability GC machinery. It is assigned at op-creation time by the
 * replica named in [replica] and is separate from [ts] (which is a Lamport clock,
 * not dense). The [dot] property (`Dot(replica, seq)`) is the causal identifier
 * consumed by `Quilter`.
 *
 * **Logical identity** is `(ts, replica)` — [seq] is a delivery-tracking field that
 * does not participate in [equals] or [hashCode]. Two ops with the same `(ts, replica)`
 * represent the same logical operation; the one with the higher [seq] is canonical
 * (minted by the true author). `[insertSorted]` deduplicates by `(ts, replica)` and
 * retains the op with the higher seq so the canonical author's seq survives merges.
 *
 * **Wire-format note:** adding [seq] is a breaking change. This is intentional
 * and cheap pre-1.0 (see docs/op-log-crdt-compaction.md, #725).
 *
 * @throws IllegalArgumentException if [seq] is below 1, or [ts] is [Long.MAX_VALUE]. A state that holds such
 *   an op does not decode.
 */
@Serializable
public class MoveOp<V>(
    public val ts: Long,
    public val replica: ReplicaId,
    public val node: String,
    public val newParent: String,
    public val value: V?,
    /** Dense per-replica delivery sequence number. Used by [MovableTree.causalDots] for GC. */
    public val seq: Long,
) {
    init {
        requireDotSeq(seq)
        require(ts != Long.MAX_VALUE) { "a move at Long.MAX_VALUE leaves no time for the next one" }
    }

    /** This op's causal [Dot] — `(replica, seq)`. The key into causal-stability VVs. */
    public val dot: Dot get() = Dot(replica, seq)

    /** Logical identity is (ts, replica) — seq is a delivery-tracking field. */
    override fun equals(other: Any?): Boolean =
        other is MoveOp<*> && ts == other.ts && replica == other.replica

    override fun hashCode(): Int = 31 * ts.hashCode() + replica.hashCode()

    override fun toString(): String =
        "MoveOp(ts=$ts, replica=${replica.value}, node=$node, newParent=$newParent, seq=$seq)"

    public fun copy(
        ts: Long = this.ts,
        replica: ReplicaId = this.replica,
        node: String = this.node,
        newParent: String = this.newParent,
        value: V? = this.value,
        seq: Long = this.seq,
    ): MoveOp<V> = MoveOp(ts, replica, node, newParent, value, seq)
}

// ── Compact op ───────────────────────────────────────────────────────────────

/**
 * Records that the ops identified by [droppedDots] have been garbage-collected from the move-log.
 *
 * Broadcast to peers so they can apply the same trim via [MovableTree.applyCompact].
 * Receiving the same [MoveTreeCompact] twice is idempotent.
 *
 * The [droppedDots] are re-emitted by [MovableTree.causalDots] in the compacted tree so that the
 * Quilter's contiguous delivered frontier has no holes after GC removes raw ops from the log.
 */
@Serializable
public data class MoveTreeCompact(
    /** The `(replica, seq)` dots of ops that were dropped by this compaction. */
    public val droppedDots: Set<Dot>,
)

// ── Pure replay logic (top-level functions for easy unit inspection) ──────────

/**
 * Merge two sorted, deduplicated op-logs into one sorted, deduplicated list.
 * Deduplication is by `(ts, replica)` identity — two ops with the same timestamp
 * and replicaId are the same logical op. When both lists contain the same op,
 * the version with the higher [MoveOp.seq] is kept (canonical author seq wins).
 *
 * Both inputs are already sorted and deduplicated (invariant maintained by [insertSorted]),
 * so a standard merge-step suffices.
 */
internal fun <V> mergeDistinctLogs(a: List<MoveOp<V>>, b: List<MoveOp<V>>): List<MoveOp<V>> {
    val merged = mutableListOf<MoveOp<V>>()
    var i = 0; var j = 0
    while (i < a.size && j < b.size) {
        val opA = a[i]; val opB = b[j]
        val cmp = compareOps(opA, opB)
        when {
            cmp < 0 -> { merged += opA; i++ }
            cmp > 0 -> { merged += opB; j++ }
            else    -> {
                // Same (ts, replica) — canonical op has the higher seq.
                merged += if (opA.seq >= opB.seq) opA else opB
                i++; j++
            }
        }
    }
    while (i < a.size) merged += a[i++]
    while (j < b.size) merged += b[j++]
    return merged
}

/**
 * Insert [op] into the sorted [log] in-place (by value, producing a new list).
 *
 * Deduplication is by logical identity `(ts, replica)`. When a duplicate is detected,
 * the op with the **higher [seq]** wins — that is the canonical version minted by the
 * true author. This ensures that a locally-assigned temporary seq is replaced by the
 * author's canonical seq when the authoritative op arrives via a patch.
 */
internal fun <V> insertSorted(log: List<MoveOp<V>>, op: MoveOp<V>): List<MoveOp<V>> {
    if (log.isEmpty()) return listOf(op)
    val existingIdx = log.indexOfFirst { it.ts == op.ts && it.replica == op.replica }
    if (existingIdx >= 0) {
        // Duplicate — keep the version with the higher seq (canonical author seq wins).
        val existing = log[existingIdx]
        return if (op.seq > existing.seq) log.toMutableList().also { it[existingIdx] = op } else log
    }
    val insertAt = log.indexOfFirst { compareOps(op, it) < 0 }.takeIf { it >= 0 } ?: log.size
    return log.toMutableList().also { it.add(insertAt, op) }
}

/**
 * Replay the log in order to build the effective parent map.
 *
 * For each op (in ascending `(ts, replica)` order):
 * 1. If the op moves the root, skip it.
 * 2. If the proposed [MoveOp.newParent] is a descendant of [MoveOp.node] in the
 *    tree built so far, skip the op (cycle prevention).
 * 3. Otherwise, set `parents[node] = newParent`.
 *
 * Ops that create a new node (have a non-null [MoveOp.value]) also register the
 * node in the parent map; without a prior registration, a later move-only op
 * targeting that node would have nowhere to anchor.
 */
internal fun <V> replayLog(log: List<MoveOp<V>>): Map<String, String> =
    replayLogFrom(log, startIndex = 0, initialParents = emptyMap())

/**
 * Replay a slice of [log] starting at [startIndex] (inclusive) and ending at
 * [endIndex] (exclusive, defaults to [log].size), seeding the parent map from
 * [initialParents].
 *
 * Used by [MovableTree.incrementalReplay] to avoid full replay on every merge:
 * the prefix result (already in [initialParents]) is reused directly, and only
 * the new suffix is replayed. The same cycle-prevention logic applies — the
 * ancestor check walks [initialParents], which already encodes the prefix state.
 */
internal fun <V> replayLogFrom(
    log: List<MoveOp<V>>,
    startIndex: Int,
    initialParents: Map<String, String>,
    endIndex: Int = log.size,
): Map<String, String> {
    val parents = initialParents.toMutableMap()
    for (i in startIndex until endIndex) {
        val op = log[i]
        if (op.node == MovableTree.ROOT_ID) continue
        if (wouldCycle(op.node, op.newParent, parents)) continue
        parents[op.node] = op.newParent
    }
    return parents
}

/**
 * True if moving [node] to [newParent] would introduce a cycle, i.e. if [node]
 * is an ancestor-or-equal of [newParent] in [parents].
 */
internal fun wouldCycle(node: String, newParent: String, parents: Map<String, String>): Boolean {
    if (node == newParent) return true
    return node in ancestorPath(newParent, parents)
}

/**
 * The path from [nodeId] to the root, inclusive.
 * Returns `[ROOT_ID]` if [nodeId] is itself the root (a single-element path).
 * Returns a path ending at [ROOT_ID] if the node is connected, or a partial path
 * (not ending at [ROOT_ID]) if the node is not yet rooted (unknown parent).
 * Uses a visited-set to guard against infinite loops in a corrupt parent map.
 */
internal fun ancestorPath(nodeId: String, parents: Map<String, String>): List<String> {
    val path = mutableListOf<String>()
    val visited = mutableSetOf<String>()
    var current: String? = nodeId
    while (current != null && current != MovableTree.ROOT_ID && visited.add(current)) {
        path += current
        current = parents[current]
    }
    if (current == MovableTree.ROOT_ID) path += MovableTree.ROOT_ID
    return path
}

/** Total order for ops: ascending `ts`, then ascending `replica.value`. */
private fun <V> compareOps(a: MoveOp<V>, b: MoveOp<V>): Int {
    val tsCmp = a.ts.compareTo(b.ts)
    return if (tsCmp != 0) tsCmp else a.replica.value.compareTo(b.replica.value)
}
