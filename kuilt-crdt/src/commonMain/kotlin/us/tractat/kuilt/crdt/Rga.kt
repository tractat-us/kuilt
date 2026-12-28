package us.tractat.kuilt.crdt

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/**
 * A unique, totally-ordered identity for a single RGA element.
 *
 * Carries two orthogonal counters:
 * - [lamport] — the total-order tiebreak used by `computeSequence`. Monotonic per
 *   author but **not dense** (the clock jumps to `max(seen) + 1`).
 * - [seq] — a **dense, contiguous per-author delivery counter** (1, 2, 3, …). This
 *   is the quantity Lamports cannot provide: it certifies *contiguous* delivery, so
 *   it is the key into the causal-stability version vectors used by [Rga.compact]
 *   (ADR-003 addendum v3, #262). [seq] orders nothing an honest author mints.
 *
 * Total order ([compareTo]): higher [lamport] wins; [replicaId] breaks ties
 * deterministically. [seq] tracks delivery and comes last. It decides only between two ids that
 * share both, which an honest author does not mint (#4743).
 * Two real ids from the same author can never share a [lamport] (an author's clock
 * is strictly monotonic), so the order is still total.
 *
 * The special sentinel [HEAD] sorts before every real id and is used as the
 * "insert at front" predecessor; its [seq] is `0` (it is never an author dot).
 */
@Serializable
public data class RgaId(
    public val lamport: Long,
    public val replicaId: ReplicaId,
    public val seq: Long,
) : Comparable<RgaId> {
    override fun compareTo(other: RgaId): Int {
        val byLamport = lamport.compareTo(other.lamport)
        if (byLamport != 0) return byLamport
        val byReplica = replicaId.value.compareTo(other.replicaId.value)
        return if (byReplica != 0) byReplica else seq.compareTo(other.seq)
    }

    /** This id's causal [Dot] — `(replicaId, seq)`. The key into causal-stability VVs. */
    public val dot: Dot get() = Dot(replicaId, seq)

    public companion object {
        /**
         * Sentinel predecessor meaning "insert at the very beginning of the list".
         * Sorts before every real [RgaId]; its [seq] is `0` (never an author dot).
         */
        public val HEAD: RgaId = RgaId(lamport = Long.MIN_VALUE, replicaId = ReplicaId.Bottom, seq = 0L)
    }
}

/**
 * An operation on an [Rga] sequence.
 *
 * Operations are immutable, serializable, and carry their own [RgaId] so they
 * can be delivered in any order and still produce a deterministic sequence.
 */
@Serializable
public sealed interface RgaOp<out V> {

    /**
     * Insert [value] with identity [id] immediately after the element whose id
     * is [after] ([RgaId.HEAD] means "insert at the front").
     *
     * Concurrent inserts after the same [after] are resolved by [id]: the
     * larger id wins the slot immediately after [after]; the smaller id follows.
     *
     * [after] is always lower than [id], which was made once [after] had been seen (#4722).
     *
     * No honest author mints two inserts with one [id]. If a peer sends them, the element stands after the
     * highest [after]. If their values differ it is not visible, on any replica, and stays so (#4743).
     * [V] needs value equality for this.
     *
     * @throws IllegalArgumentException if [after] is not lower than [id], or the [RgaId.seq] of [id] is
     *   below 1.
     */
    @Serializable
    public data class Insert<V>(
        public val id: RgaId,
        public val value: V,
        public val after: RgaId,
    ) : RgaOp<V> {
        init {
            requireDotSeq(id.seq)
            requireOlder(id, after)
        }
    }

    /**
     * Tombstone the element with [id]. Tombstones are retained in the op-log so
     * that future causal references to [id] remain resolvable.
     *
     * @throws IllegalArgumentException if the [RgaId.seq] of [id] is below 1, as [RgaId.HEAD]'s is.
     */
    @Serializable
    public data class Remove<V>(
        public val id: RgaId,
    ) : RgaOp<V> {
        init {
            requireDotSeq(id.seq)
        }
    }

    /**
     * Records that the [positions] entries have been garbage-collected from the op-log.
     *
     * The map carries each compacted id's predecessor at GC time (`id → Insert.after`).
     * [computeSequence] uses this to reattach surviving successors to the nearest surviving
     * ancestor (positional reroot, #293) rather than to [RgaId.HEAD].
     *
     * The ids that are purged are [positions].keys. Merging two [Compact] ops via [Rga.piece]
     * unions their [positions] maps — sound because a given id's `after` is fixed when its
     * [Insert] was created, so two replicas always agree on the value.
     *
     * Applying a [Compact] removes every [Insert] and [Remove] op whose id is in [positions].keys.
     * Receiving the same [Compact] twice is idempotent.
     *
     * Every predecessor is lower than the id it is recorded for, as in the [Insert] it came from. So
     * following them always ends: two that named each other would hang [Rga.toList] (#4722).
     *
     * @throws IllegalArgumentException if a predecessor is not lower than its id, or an id's [RgaId.seq]
     *   is below 1.
     */
    @Serializable
    public data class Compact(
        /**
         * Serialized in canonical key order (#1978): the map is built from a merge-ordered
         * tombstone set, so two replicas at the same logical state hold `equal` [Compact] ops
         * whose plain-map encodings differ. [RgaOpSerializer] — the wire path, via
         * [Rga.wireSerializer] — applies the same [CanonicalMapSerializer]; the annotation covers
         * the compiler-generated serializer a consumer reaches through `Compact.serializer()`.
         */
        @Serializable(with = CanonicalMapSerializer::class)
        public val positions: Map<RgaId, RgaId>,
    ) : RgaOp<Nothing> {
        init {
            positions.forEach { (id, after) ->
                requireDotSeq(id.seq)
                requireOlder(id, after)
            }
        }
    }
}

/**
 * Incrementally-maintained derived state, threaded forward across mutations to avoid
 * O(ops) rescans on every [Rga.insertAfter], [Rga.apply], and [Rga.piece] call.
 *
 * Passed via the `@Transient` [Rga.cache] parameter so the kotlinx-serialization
 * plugin does not include it in the wire format. Deserialization always reconstructs
 * these from the op-log via [Rga.fromOps].
 */
internal data class RgaCache<V>(
    val insertsById: Map<RgaId, RgaOp.Insert<V>>,
    val maxSeqByReplica: Map<ReplicaId, Long>,
    val removed: Set<RgaId>,
    val contested: Set<RgaId>,
    val compactedIds: Set<RgaId>,
    val compactPositions: Map<RgaId, RgaId>,
    /**
     * The **full** materialized [Rga.sequence] — tombstones included — when this state's
     * producer could prove it without recomputing, else `null` (#2193).
     *
     * Deliberately **required**, not defaulted: it gates a functional code path, and every
     * construction site has to state its disposition rather than inherit `null` by accident.
     * Threading a *wrong* list here is a silent divergence — [Rga.equals] compares `ops` and
     * [Rga.compactedBelow] only, so two states carrying different orders still compare equal —
     * and no equality assertion can see it. `null` is always sound; only pass a list when the
     * producer holds the argument for it.
     *
     * Two rules govern who may pass one, both pinned by `RgaSequenceThreadingTest`:
     *
     * 1. **An append is only an append when `after` is the last element of the *full* sequence.**
     *    Then it is the sole child of a leaf and the descending-id sibling tiebreak never
     *    engages, so the result really is `old + minted`. "Last *visible* element" is not
     *    enough: with a trailing tombstone the new op becomes a **sibling** of it and its higher
     *    Lamport sorts it *ahead*, so the true order interleaves where a suffix would not.
     * 2. **Producing one must never force the cold lazy.** [Rga.insertAfter] /
     *    [Rga.insertAllAfter] / [Rga.applyRemove] draw from `Rga.materializedSequence`, which is
     *    a sequence *already* in hand — threaded here, or forced by an earlier read — and never
     *    computes: a `sequence.last()` probe would re-introduce the very `computeSequence()`
     *    this exists to remove, on the fill path that today never pays it. Warmth enters the
     *    chain either at [Rga.removeAt] / [Rga.removeFirst] / [Rga.insertAt], which force the
     *    lazy anyway and thread the result here, or at any plain read of [Rga.sequence] (#2225).
     */
    val sequence: List<RgaId>?,
) {
    companion object {
        fun <V> empty(): RgaCache<V> = RgaCache(
            insertsById = emptyMap(),
            maxSeqByReplica = emptyMap(),
            removed = emptySet(),
            contested = emptySet(),
            compactedIds = emptySet(),
            compactPositions = emptyMap(),
            // Not `emptyList()`: seeding it would thread from birth, and then every append on
            // the fill path would pay an O(N) list copy on a path that reads the sequence not
            // at all. Warmth arrives at the first eviction or the first read — see rule 2 above.
            sequence = null,
        )
    }
}

/**
 * A Replicated Growable Array (RGA): an op-based sequence CRDT for ordered
 * collections such as chat messages or collaborative text.
 *
 * **How it fits [Quilted].** Unlike the delta-state types in this module, RGA's
 * natural unit is an **operation**, not a state fragment. The "state" here is the
 * full op-log: a set of [RgaOp]s. [piece] is an idempotent union of two op-logs —
 * that union satisfies the lattice laws (idempotent, commutative, associative)
 * because the ops are uniquely identified and set-union has those properties.
 * Any two replicas that have absorbed the same set of ops compute the identical
 * sequence from [toList], regardless of the order in which they absorbed them.
 *
 * **Concurrent-insert tiebreak.** When two `Insert(idA, _, p)` and
 * `Insert(idB, _, p)` share the same predecessor `p`, the larger id wins the
 * immediately-after slot. With `idA > idB` the resulting list is `… p A B …`.
 *
 * **Tombstones.** Removed elements remain in the op-log. This is deliberate:
 * a future `Insert(id, _, removedId)` must still find the predecessor. GC of
 * tombstones is performed by [compact].
 *
 * **Lamport clock.** Each replica tracks a local [lamport] counter. Minting a
 * new op increments it and records the current maximum observed across all
 * received ops.
 *
 * @param V the element type. Must be serializable for wire transport, and `equals` must compare content, so
 *   that a value equals its decoded copy. Two copies of one element with values that are not equal hide it
 *   (#4743). A `ByteArray` compares by identity and does not work: wrap it in a class that
 *   compares its bytes.
 *
 * @sample us.tractat.kuilt.crdt.sampleRga
 */
@Serializable
public class Rga<V> private constructor(
    /** All ops ever seen by this replica. Op-log is the source of truth. */
    internal val ops: Set<RgaOp<V>>,
    /** This replica's current Lamport timestamp (max seen + 1 after any op). */
    public val lamport: Long,
    /**
     * Per-author high-water of dots this replica has **compacted away** — every dot
     * `(r, s)` with `s <= compactedBelow[r]` is permanently suppressed.
     *
     * This is the bounded form of [RgaOp.Compact]: a `Compact` retains one
     * `(RgaId -> RgaId)` pair per dropped element forever, so it is Θ(elements ever);
     * a floor is O(authors). It can only describe a **downward-closed** compacted set,
     * which [dropWindow] guarantees by advancing it across a contiguous own-dot run only.
     *
     * Merged by [VersionVector.ceilWith] under [piece]: the product of (op-set under
     * union) and (floor under elementwise max) is a join-semilattice, so the [Quilted]
     * laws hold by construction. Part of [equals] — it is state, not a cache.
     *
     * **Accepted constraint: a floor's positional reroot degrades to [RgaId.HEAD].** An
     * [RgaOp.Compact] records each dropped element's predecessor, so a survivor whose
     * predecessor was GC'd re-attaches to that predecessor's own surviving ancestor
     * (`computeSequence`'s #293 reroot). A floor records nothing — recording it would be the
     * per-element map, and therefore the Θ(elements ever) cost, this field exists to remove.
     * So a survivor whose predecessor was floored away re-roots to [RgaId.HEAD] instead, and
     * HEAD's child list is sorted by id **descending**: a high-lamport survivor can land ahead
     * of older HEAD-anchored records. This is **not** confined to cross-author logs. One author
     * that mints `A` after HEAD, `B` after HEAD, then `C` after `A` reads `B, A, C` (HEAD's two
     * children sort descending, so the later `B` leads); flooring `A` re-roots `C` to HEAD, where
     * its still-higher lamport puts it ahead of `B` — `C, B`. [insertAt] at index `0` produces
     * that after-HEAD shape routinely, so a single-author log reorders too.
     *
     * This is a **reordering, not a divergence.** The sequence stays a deterministic function
     * of `(ops, compactedBelow)`, and [piece] merges the floor on both sides, so every replica
     * that has absorbed the same ops and the same floor computes the identical order. What is
     * given up is the *stability* of a survivor's position across its predecessor being
     * dropped — the price of the bound, paid deliberately.
     */
    public val compactedBelow: VersionVector = VersionVector.EMPTY,
    /**
     * Pre-computed derived state. When non-null (all mutation paths), the fields are
     * used directly instead of scanning [ops]. When null (deserialization via
     * [fromOps]), each field is computed from [ops] on first access.
     * Excluded from the wire format by [@Transient].
     */
    @Transient private val cache: RgaCache<V>? = null,
) : Quilted<Rga<V>>, OpLogCrdt<RgaId, V, RgaOp<V>> {

    /**
     * All ids that have been garbage-collected by any [RgaOp.Compact] in this op-log — the
     * *unbounded* half of the compaction record, as against the O(authors) [compactedBelow] floor.
     *
     * Public because a consumer that partitions the op-log across storage segments has to decide
     * whether a segment is fully superseded before it may drop it, and suppression comes from the
     * two together: a dot is suppressed iff [compactedBelow] contains it **or** its id is in this
     * set. Reading only the floor would judge a *foreign* author's windowed-away element
     * unsuppressed — [dropWindow] can never fold a foreign dot into the floor — and so keep its
     * segment on disk forever.
     *
     * [Fugue.compactedIds] is public for the same reason and is kept at the same visibility on
     * purpose (#2223) — the two op-log CRDTs are meant to be interchangeable behind [OpLogCrdt],
     * so a consumer that swaps one for the other must not hit a wall here.
     */
    public val compactedIds: Set<RgaId> by lazy {
        cache?.compactedIds ?: computeCompactedIds()
    }

    /**
     * The set of all [RgaId]s in [sequence] that are not visible: those that have been removed and not yet
     * compacted, and those that two inserts give different values (#4743).
     *
     * Exposed for `WindowPolicy` (in :kuilt-quilter) implementations that need to
     * inspect the current tombstone set (e.g. `WindowPolicy.byCount`).
     */
    public val tombstones: Set<RgaId> by lazy { if (contested.isEmpty()) removed else removed + contested }

    /** The ids that a [RgaOp.Remove] names, not yet compacted. [compact] collects these and no others. */
    private val removed: Set<RgaId> by lazy { cache?.removed ?: computeRemoved() }

    /** The ids whose inserts carry different values, not yet compacted; see [InsertsById] (#4743). */
    private val contested: Set<RgaId> by lazy { cache?.contested ?: computedInserts.contested }

    private val computedInserts: InsertsById<RgaId, RgaOp.Insert<V>> by lazy { computeInserts() }

    /**
     * Map from each [RgaId] to its insert op, for O(1) lookup by id.
     * Excludes compacted ids — their Insert ops have been removed from the log.
     * Threaded forward by mutations to avoid O(ops) rescans.
     * Exposed as `internal` for test verification; consumers should use [toList]/[sequence].
     */
    internal val insertsById: Map<RgaId, RgaOp.Insert<V>> by lazy {
        cache?.insertsById ?: computedInserts.placed
    }

    /**
     * Ceiling of the [RgaId.seq] seen per [ReplicaId], incremented O(1) on each insert, folded
     * from a [RgaOp.Compact]'s recorded dots on the compact paths, raised off the floor by
     * `cacheAfterFloor`, and merged on [piece]. Powers [nextSeqFor] without scanning the op-log.
     * Exposed as `internal` for test verification.
     *
     * **A ceiling, never a suppressor.** Unlike [compactedBelow] — which is downward-closed and
     * makes [apply] *discard* an op whose dot it covers — this map gates nothing; [nextSeqFor],
     * for the replica being minted as, is its sole reader. That is why a `Compact` may raise a
     * **foreign** author's entry here while `withCompactedBelow` warns against raising one in the
     * floor: this claims only "these specific dots were minted", never a range over dots nobody
     * has minted yet, and raising a foreign entry changes no behaviour on this replica at all.
     */
    internal val maxSeqByReplica: Map<ReplicaId, Long> by lazy {
        cache?.maxSeqByReplica ?: computeMaxSeqByReplica()
    }

    /**
     * Union of all [RgaOp.Compact] ops' [RgaOp.Compact.positions] maps in this log.
     * Maps each compacted id to its [RgaOp.Insert.after] at GC time.
     * Used by [computeSequence] to resolve orphaned elements to their nearest surviving ancestor.
     * Honest records do not collide: a given id's [RgaOp.Insert.after] is fixed at insert time,
     * so two [RgaOp.Compact] ops can carry the same key only with the same value. Of two that
     * disagree the higher one counts ([mergePositions], #4743).
     */
    private val compactPositions: Map<RgaId, RgaId> by lazy {
        cache?.compactPositions ?: computeCompactPositions()
    }

    /**
     * The materialized sequence of all [RgaId]s in RGA order, including tombstones.
     * Computed lazily and cached.
     *
     * Exposed for `WindowPolicy` (in :kuilt-quilter) implementations that need to
     * inspect the full ordered sequence (e.g. `WindowPolicy.byCount`).
     *
     * A mutation that can prove the result without recomputing threads it forward through
     * [RgaCache.sequence] (#2193), so a chain of appends pays one `computeSequence()` rather
     * than one per turn. Every other path leaves it `null` and this recomputes once.
     *
     * **Any order this instance already holds propagates, threaded or merely forced** (#2225).
     * [removeAt] / [removeFirst] / [insertAt] force this lazy and thread the result on through
     * [RgaCache.sequence]; an instance whose [sequence] a **plain read** forced carries nothing
     * there, but [materializedSequence] reads the forced lazy directly, so an append on it
     * threads too. An append-then-read loop therefore pays one `computeSequence()` in total
     * rather than one per turn. Both supplies are sound for the same reason: the guard's
     * premise is that its base equals `computeSequence()` of the current state, and a forced
     * lazy satisfies that exactly as a threaded one does.
     */
    public val sequence: List<RgaId> get() = sequenceLazy.value

    /**
     * The backing store for [sequence], held explicitly rather than through `by lazy` so that
     * [materializedSequence] can ask [Lazy.isInitialized] whether it has been forced. A
     * delegated property hides its `Lazy` behind a synthetic field reachable only by
     * reflection, which is neither cheap nor uniformly available across this module's targets.
     */
    private val sequenceLazy: Lazy<List<RgaId>> = lazy { cache?.sequence ?: computeSequence() }

    /**
     * The [sequence] this instance **already holds** — threaded into [RgaCache.sequence] by its
     * producer, or forced by an earlier read — and `null` when reading [sequence] would have to
     * compute it. Never forces the lazy; [Lazy.isInitialized] cannot, and that is rule 2 of
     * [RgaCache.sequence]. This is the supply every threading site draws from.
     *
     * Safe to read concurrently. [sequenceLazy] is the default synchronized [Lazy], so a racing
     * [Lazy.isInitialized] either observes the fully-published list or does not observe it yet —
     * there is no half-built list to see. Losing the race costs a threading opportunity, never
     * correctness, and the *wrong* list is the only outcome that could diverge two replicas
     * silently (see [RgaCache.sequence]).
     */
    private val materializedSequence: List<RgaId>?
        get() = cache?.sequence ?: sequenceLazy.takeIf { it.isInitialized() }?.value

    /**
     * The [sequence] this instance carries in its **cache** — the strictly narrower half of
     * [materializedSequence], blind to a forced lazy.
     *
     * `internal` for `RgaSequenceThreadingTest`, whose "never recomputes" assertions are
     * `assertSame(state.threadedSequence, state.sequence)`: a threaded list that [sequence]
     * hands straight back is proof no `computeSequence()` ran, with no counter, no global
     * state and no wall-clock. `insertsById` and `maxSeqByReplica` are `internal` for the
     * same reason.
     *
     * **Deliberately not widened to [materializedSequence]** (#2225). Those tests read it on a
     * state they have *just read the order of*, so a widened accessor would report `non-null`
     * for a state that threaded nothing and every one of them — including the
     * `recomputedOnTurn` counter that is the only pin on the optimisation firing at all —
     * would go partly vacuous. The narrow meaning is what makes it a probe.
     */
    internal val threadedSequence: List<RgaId>? get() = cache?.sequence

    /**
     * `[base] + [minted]` when appending after [after] provably yields exactly that, else `null`.
     *
     * The guard is `after == base.last()` on the **full** sequence (or [RgaId.HEAD] when it is
     * empty). Then [after] is a leaf — anything below it would follow it in the depth-first
     * order — so each minted id joins an empty sibling list and the descending-id tiebreak never
     * engages. Nothing pre-existing can move either: a freshly minted id is referenced by no
     * `Insert.after` and by no [compactPositions] entry, so no orphan's reroot changes.
     *
     * The parentheses around the elvis are for the reader, not the compiler: Kotlin's `?:`
     * binds **tighter** than `!=` (the reverse of the C-family intuition), so dropping them
     * compiles clean, warning-free, and means the same thing. Which is exactly why they are
     * written — a reader who assumes C precedence sees a comparison against a bare
     * `lastOrNull()` and reparenthesises the empty-[base] case away.
     *
     * A `null` [base] returns `null` without touching [sequence] — rule 2 of [RgaCache.sequence].
     * [minted] is only invoked when the guard holds, so a caller that fails it builds no ids.
     */
    private inline fun appendedSequence(
        base: List<RgaId>?,
        after: RgaId,
        minted: () -> List<RgaId>,
    ): List<RgaId>? {
        if (base == null) return null
        if (after != (base.lastOrNull() ?: RgaId.HEAD)) return null
        return base + minted()
    }

    // ---- Public API ----

    /**
     * The current visible (non-tombstoned) elements, in sequence order.
     */
    public fun toList(): List<V> = sequence
        .filter { id -> id !in tombstones }
        .map { id -> insertsById.getValue(id).value }

    /**
     * The visible elements paired with their [RgaId]s, in sequence order — the
     * id-carrying form of [toList] (`toList() == entries().map { it.second }`).
     *
     * Each pair is `(id, value)`. The [RgaId] is the element's total-order key:
     * [RgaId.compareTo] is `(lamport, replicaId, seq)`, so a consumer holding entries
     * from several replicas can interleave them into one deterministic order, and
     * [RgaId.dot] gives the causal `(replicaId, seq)` handle. Use this instead of
     * hand-zipping [sequence] against [toList] when you need each element's origin
     * and ordering position, not just its value.
     */
    public fun entries(): List<Pair<RgaId, V>> = sequence
        .filter { id -> id !in tombstones }
        .map { id -> id to insertsById.getValue(id).value }

    /**
     * The element [id] carries — O(1), and the only way to read **one** element's value.
     *
     * [toList] and [entries] are the whole-log readers: each builds two eager Θ(N) lists, so a
     * caller that wants the first few elements pays for all of them. This is the piecewise form,
     * and it exists so such a caller can walk [sequence] lazily — filter [tombstones], `take` what
     * it needs, and resolve only those.
     *
     * @sample us.tractat.kuilt.crdt.sampleRgaHeadWindow
     *
     * `WarpLogRecordExporter`'s eviction path is why: at a 10,000-record cap it read the leading
     * ~128 records per turn out of `entries()` and discarded the rest, ≈0.18 ms per record on an
     * iPhone XS (#2219).
     *
     * **Takes an [RgaId], so it cannot be a positional `get(index)`.** A positional accessor would
     * have to materialise the visible sequence to resolve the index — the exact cost this avoids —
     * and an index is not a stable handle in a replicated sequence anyway: a concurrent remote
     * insert shifts it. An [RgaId] names the same element on every replica, forever.
     *
     * @throws NoSuchElementException if [id] is not present — it was never inserted, or it was
     *   compacted away ([compactedIds]) and its `Insert` op is gone. A **tombstoned** id is still
     *   present and still resolves: the value is retained until compaction, which is what lets a
     *   caller read what it is about to remove. For an id that two inserts give different values, this is
     *   one of them, and replicas may differ in which.
     */
    public fun valueAt(id: RgaId): V = insertsById.getValue(id).value

    /**
     * The number of visible elements.
     */
    public val size: Int get() = sequence.count { it !in tombstones }

    /**
     * How many operations this log holds — Inserts, Removes and retained `Compact`s alike.
     *
     * A consumer that partitions the op-log across storage segments budgets in ops, and **in that
     * budget** a `Compact` occupies one slot exactly as an `Insert` does. It is invisible to both
     * [sequence] and [tombstones], so a `sequence.size + tombstones.size` estimate silently
     * undercounts a segment that carries one.
     *
     * The equality is one of *count*, not of cost: a `Compact` carries a `(RgaId -> RgaId)` pair
     * per position it suppresses and no value at all, so on the wire or on disk it can be much
     * smaller — or, having absorbed a whole window, much larger — than an `Insert` carrying one
     * element. A consumer budgeting **bytes** must measure them; this count will mislead it.
     */
    public val opCount: Int get() = ops.size

    /**
     * How many [RgaOp.Compact] ops this log retains.
     *
     * Public for the same storage-partitioning reason as [compactedIds], but answering the
     * converse question. A `Compact` is the only carrier of this class's "once compacted, always
     * compacted" guarantee for the ids it names, and **nothing ever prunes one** — [purgeBelow]
     * keeps it unconditionally and [piece] unions the positions it carries — so a consumer that
     * drops the storage holding one silently revokes that guarantee, and a peer that never
     * received the compaction can re-admit the purged element on the next [piece]. A segment
     * holding a `Compact` therefore may never be dropped, however superseded its other ops are.
     *
     * Deliberately not `compactedIds.isNotEmpty()`: that projection is blind to a `Compact`
     * carrying an empty positions map, and "may I delete this?" must not be decided by a
     * predicate with a false-negative case.
     */
    public val compactOpCount: Int get() = ops.count { it is RgaOp.Compact }

    /**
     * Insert [value] immediately after the element with [after] id, minting a
     * new [RgaId] on behalf of [replica].
     *
     * Returns the new [Rga] state and the [RgaOp.Insert] op to broadcast. Its id is later than [after],
     * even when this state has never seen [after]: the clock moves past it first, as it does for an op
     * that arrives.
     *
     * @throws ArithmeticException if the Lamport clock, that of [after], or [replica]'s seq is already at
     *   [Long.MAX_VALUE], as a decoded op-log or a peer's op can leave it (#3417). The next value
     *   would wrap to [Long.MIN_VALUE], the Lamport time of [RgaId.HEAD].
     */
    public fun insertAfter(
        replica: ReplicaId,
        after: RgaId,
        value: V,
    ): Pair<Rga<V>, RgaOp.Insert<V>> = mintInsert(replica, after, value, base = materializedSequence)

    /**
     * [insertAfter], with the caller's view of an already-materialized [sequence].
     *
     * [base] is the full sequence when the caller is holding one (it just forced the lazy, or
     * this instance carries a threaded one) and `null` otherwise — it is never a reason to
     * *compute* one. [appendedSequence] decides whether it may be threaded onward.
     */
    private fun mintInsert(
        replica: ReplicaId,
        after: RgaId,
        value: V,
        base: List<RgaId>?,
    ): Pair<Rga<V>, RgaOp.Insert<V>> {
        val newLamport = maxOf(lamport, after.lamport).nextTick { "Rga Lamport clock" }
        val seq = nextSeqFor(replica)
        val id = RgaId(lamport = newLamport, replicaId = replica, seq = seq)
        val op = RgaOp.Insert(id = id, value = value, after = after)
        val newOps = ops + op
        val newCache = RgaCache(
            insertsById = insertsById + (id to op),
            maxSeqByReplica = maxSeqByReplica + (replica to seq),
            removed = removed,
            contested = contested,
            compactedIds = compactedIds,
            compactPositions = compactPositions,
            sequence = appendedSequence(base, after) { listOf(id) },
        )
        return Rga(newOps, newLamport, compactedBelow, newCache) to op
    }

    /**
     * The next dense per-author [RgaId.seq] for [replica], derived from the
     * incrementally-maintained [maxSeqByReplica] map: O(1) lookup instead of
     * scanning the entire op-log.
     */
    private fun nextSeqFor(replica: ReplicaId): Long = currentSeqFor(replica).nextTick { "Rga seq for $replica" }

    private fun currentSeqFor(replica: ReplicaId): Long = maxSeqByReplica[replica] ?: 0L

    /**
     * Insert [value] at visible position [index] (0 = prepend before first
     * visible element). Computes the [after] id from the current visible
     * sequence.
     *
     * Reading [visibleSequence] forces [sequence], so the materialized list is in hand for
     * free and is offered to the threading guard (#2193) — an append-at-the-end `insertAt`
     * loop therefore computes the order once rather than once per call. A prepend or a
     * mid-sequence insert fails the guard and the next call recomputes, exactly as before.
     *
     * @throws IndexOutOfBoundsException if [index] is outside `0..size`.
     * @throws ArithmeticException if the Lamport clock or [replica]'s seq is already at
     *   [Long.MAX_VALUE], as a decoded op-log or a peer's op can leave it (#3417). The next value
     *   would wrap to [Long.MIN_VALUE], the Lamport time of [RgaId.HEAD].
     */
    public fun insertAt(
        replica: ReplicaId,
        index: Int,
        value: V,
    ): Pair<Rga<V>, RgaOp.Insert<V>> {
        val visible = visibleSequence()
        require(index in 0..visible.size) {
            "insertAt($index) out of range; visible size is ${visible.size}"
        }
        val after = if (index == 0) RgaId.HEAD else visible[index - 1]
        return mintInsert(replica = replica, after = after, value = value, base = sequence)
    }

    /**
     * Remove the visible element at [index].
     *
     * Returns the new [Rga] state and the [RgaOp.Remove] op to broadcast, or
     * `null` if the index is out of range (the list is empty, or [index] is
     * out of bounds).
     */
    public fun removeAt(index: Int): Pair<Rga<V>, RgaOp.Remove<V>>? {
        val visible = visibleSequence()
        if (index !in visible.indices) return null
        val id = visible[index]
        val op = RgaOp.Remove<V>(id = id)
        val newOps = ops + op
        val newCache = RgaCache(
            insertsById = insertsById,
            maxSeqByReplica = maxSeqByReplica,
            removed = removed + id,
            contested = contested,
            compactedIds = compactedIds,
            compactPositions = compactPositions,
            // The same list, not a copy: a Remove leaves `insertsById` untouched and
            // `computeSequence` reads nothing else, so the order is literally unchanged.
            // `visibleSequence()` above already forced the lazy, so this is where warmth
            // enters the chain at no cost (#2193).
            sequence = sequence,
        )
        return Rga(newOps, lamport, compactedBelow, newCache) to op
    }

    /**
     * Append [values] as a chain starting immediately after [after], minting one
     * [RgaOp.Insert] per element on behalf of [replica].
     *
     * The bulk sibling of [insertAfter], and **indistinguishable from calling it in a
     * loop** below the clock ceiling: the same ids, the same `after` links, the same Lamport
     * clock, the same op-set. At the ceiling they part (#3417): a loop whose clock would
     * pass [Long.MAX_VALUE] part-way mints the prefix that fits and then throws, while this
     * refuses the whole run and mints nothing. Otherwise what differs is the cost. [insertAfter] rebuilds `ops` and `insertsById`
     * on every call, so appending `k` elements to an `N`-op log is `k` copies of `N` —
     * Θ(k·N). This pays **one** `ops + newOps` and **one** cache build for the whole
     * run, so it is Θ(N + k).
     *
     * That is the amortisation `WarpLogRecordExporter` needs to stop paying a Θ(N)
     * append per log record (#2194), and it needs no persistent data structure and no
     * new dependency on this deliberately lean module. It does **not**
     * remove the Θ(N) term — one `ops` copy per run remains, which is #2193's Phase 3A.
     *
     * When this really is an append — `after` is the last element of the **full**
     * [sequence] — and this instance is already **holding** that order, the order is extended
     * instead of being recomputed (#2193's Phase 3B). Any other `after`, or an instance holding
     * no order, passes nothing on and the next read rebuilds once.
     *
     * "Already holding" means either half: an order threaded in from the producing mutation, or
     * one an earlier plain read forced (#2225). What it never means is *computing* one — see
     * rule 2 of [RgaCache.sequence].
     *
     * An empty [values] returns `this` — the same instance, not a copy.
     *
     * @return the new state, and the ops to broadcast **in append order**.
     * @throws ArithmeticException if the run would carry the Lamport clock, which first moves past
     *   that of [after], or [replica]'s seq past [Long.MAX_VALUE] (#3417). The whole run is refused;
     *   no prefix of it is minted.
     */
    public fun insertAllAfter(
        replica: ReplicaId,
        after: RgaId,
        values: List<V>,
    ): Pair<Rga<V>, List<RgaOp.Insert<V>>> {
        if (values.isEmpty()) return this to emptyList()
        var newLamport = maxOf(lamport, after.lamport)
        var seq = currentSeqFor(replica)
        var predecessor = after
        val minted = ArrayList<RgaOp.Insert<V>>(values.size)
        values.forEach { value ->
            // Checked per value: a run that starts below the ceiling can cross it part-way, and the
            // throw comes before anything is built, so the whole run is refused (#3417).
            newLamport = newLamport.nextTick { "Rga Lamport clock" }
            seq = seq.nextTick { "Rga seq for $replica" }
            val id = RgaId(lamport = newLamport, replicaId = replica, seq = seq)
            minted += RgaOp.Insert(id = id, value = value, after = predecessor)
            predecessor = id
        }
        val newCache = RgaCache(
            insertsById = insertsById + minted.associateBy { it.id },
            maxSeqByReplica = maxSeqByReplica + (replica to seq),
            removed = removed,
            contested = contested,
            compactedIds = compactedIds,
            compactPositions = compactPositions,
            sequence = appendedSequence(materializedSequence, after) { minted.map { it.id } },
        )
        return Rga(ops + minted, newLamport, compactedBelow, newCache) to minted
    }

    /**
     * The highest seq this state knows [replica] has minted, and so the seq [insertAfter] and
     * [insertAllAfter] mint past. `0` when it knows of none.
     *
     * It counts every op this state holds and its compaction floor, so it can be larger than any
     * seq a held op carries, and after [advanceClock] it is larger than every one. Read it beside
     * [lamport] to record where minting stands; see [advanceClock] for what raising it back costs.
     *
     * @sample us.tractat.kuilt.crdt.sampleRgaAdvanceClock
     */
    @CrdtInternalApi
    public fun seqHighWater(replica: ReplicaId): Long = currentSeqFor(replica)

    /**
     * This state with its [lamport] clock raised to at least [lamport], and [replica]'s seq to at
     * least [seq], so the next id minted as [replica] lies past both. Returns `this` when neither
     * rises. No op is added, removed or changed, so the result [equals] this state.
     *
     * For a replica that has lost sight of ops it minted. A log kept across several keys can come
     * back with one key unreadable, and the ids in that key are still taken: minting from what was
     * read hands one of them out again, and a later union shows neither record of the pair. Record
     * [lamport] and [seqHighWater] somewhere that is read with the rest, and raise the rebuilt state
     * to them before minting.
     *
     * Neither counter is on the wire: a decode derives both from the ops and the floor it finds. So
     * the raise does not outlive an encode, and the caller keeps the pair itself.
     *
     * Only [replica]'s seq moves. Another author's seq is that author's to mint, and nothing here
     * reads it; [lamport] is the one clock all authors share.
     *
     * **A raised seq breaks [RgaId.seq]'s density, and this state cannot repair it.** [RgaId.seq] is
     * dense per author; a raise past seqs this state does not hold leaves a hole at each of them.
     * Two things key on density, and each stalls at the first hole:
     *
     * - [dropWindow] folds [replica]'s drops into its floor only along an unbroken run up from the
     *   floor, so it stops below the first held-nowhere seq. Every later own drop above it is
     *   recorded as an explicit [RgaOp.Compact] instead, one pair per id. They accumulate until the
     *   missing ops are pieced back in, and the ones already recorded stay after that. If the ops
     *   never come back, the floor never moves again. [dropWindowPastUnheld] is the walk that
     *   crosses a hole, for a caller whose window drops oldest-minted first.
     * - [causalDots] reports no dot for a hole, so a frontier folded from it stops below the hole,
     *   and [compact] never collects [replica]'s ops past it, on this replica or on any peer that
     *   folds this frontier.
     *
     * **The raise lives in the derived caches alone**, which otherwise always match a rebuild from
     * the ops and the floor. A decode of this state is equal to it and holds the lower counters, so
     * a raise lost that way re-mints the ids it was meant to protect.
     *
     * So raise only past ops that exist somewhere a later [piece] can bring back, and only as far as
     * they go. A caller that cannot promise that pays the first cost for as long as they are away.
     *
     * @throws IllegalArgumentException if [lamport] or [seq] is negative.
     *
     * @sample us.tractat.kuilt.crdt.sampleRgaAdvanceClock
     */
    @CrdtInternalApi
    public fun advanceClock(replica: ReplicaId, lamport: Long, seq: Long): Rga<V> {
        require(lamport >= 0L) { "lamport must not be negative; got $lamport" }
        require(seq >= 0L) { "seq must not be negative; got $seq" }
        val raisesSeq = seq > currentSeqFor(replica)
        if (lamport <= this.lamport && !raisesSeq) return this
        val newCache = RgaCache(
            insertsById = insertsById,
            maxSeqByReplica = if (raisesSeq) maxSeqByReplica + (replica to seq) else maxSeqByReplica,
            removed = removed,
            contested = contested,
            compactedIds = compactedIds,
            compactPositions = compactPositions,
            // The same ops under the same floor, so the same order: a held one stays exact.
            sequence = materializedSequence,
        )
        return Rga(ops, maxOf(this.lamport, lamport), compactedBelow, newCache)
    }

    /**
     * Tombstone the first [count] **visible** elements, minting one [RgaOp.Remove] each.
     *
     * The bulk sibling of `removeAt(0)` repeated, and indistinguishable from it: the
     * same ids tombstoned, in the same order. The cost differs the same way
     * [insertAllAfter]'s does — one `ops + removes` copy and one cache build for the
     * whole run.
     *
     * It also materializes [sequence] once rather than once per removal, though since
     * #2193 that is the smaller half: `removeAt` now threads the order forward (a `Remove`
     * cannot reorder anything, so the same list is handed on), and a loop of `k` removals
     * computes it once too. Before that it was `k` full recomputations, which is why this
     * paragraph used to call the sequence the larger saving.
     *
     * Existing tombstones are skipped rather than counted, exactly as `removeAt(0)`
     * skips them — [count] is a number of *visible* elements.
     *
     * A [count] of zero or less returns `this` (the same instance, not a copy).
     *
     * @throws IllegalArgumentException if [count] exceeds [size].
     * @return the new state, and the ops to broadcast in removal order.
     */
    public fun removeFirst(count: Int): Pair<Rga<V>, List<RgaOp.Remove<V>>> {
        if (count <= 0) return this to emptyList()
        val visible = visibleSequence()
        require(count <= visible.size) {
            "removeFirst($count) exceeds the visible size of ${visible.size}"
        }
        val removed = visible.subList(0, count)
        val minted = removed.map { id -> RgaOp.Remove<V>(id = id) }
        val newCache = RgaCache(
            insertsById = insertsById,
            maxSeqByReplica = maxSeqByReplica,
            removed = this.removed + removed,
            contested = contested,
            compactedIds = compactedIds,
            compactPositions = compactPositions,
            // Same list, not a copy — `Remove`s leave `insertsById`, and therefore the order,
            // untouched. `visibleSequence()` above already forced the lazy, so this is free,
            // and it is the step that warms the chain for the appends that follow (#2193).
            sequence = sequence,
        )
        return Rga(ops + minted, lamport, compactedBelow, newCache) to minted
    }

    /**
     * Garbage-collect tombstoned elements that are **causally stable** under the
     * eviction-safe causal-stability barrier (ADR-003 addendum v3, #262).
     *
     * A tombstoned element with dot `(r, sᵢ)` is purged iff **all** hold:
     * 1. **Tombstoned, with its insert held** — a [RgaOp.Remove] may arrive before its insert, or
     *    name one that never comes, and there is nothing to purge for it.
     * 2. **Causally stable** — `sᵢ ≤ stableCut[r]`: every live peer has delivered it.
     * 3. **Frontier-complete** — `∀x: delivered[x] ≥ frontierMax[x]`: this replica
     *    has delivered every op below every known frontier, so condition 4 below is
     *    *complete* (any concurrent `Insert(_, after=id)` that exists anywhere has
     *    been delivered locally and is therefore visible to condition 4).
     * 4. **No surviving local successor** — no surviving [RgaOp.Insert] has
     *    `after == id`, preserving the structural-predecessor invariant.
     *
     * Conditions 2 and 3 are the author-independent barrier the prior scalar
     * watermark silently assumed: a concurrent `Insert(J, after=I)` minted by a
     * *different* author cannot coexist with a [frontierMax] this replica has fully
     * delivered. See the ADR for the by-construction safety argument against the
     * #272 (author-independence) and #275 (eviction) probes.
     *
     * @param stableCut `S` — elementwise **min** over all live peers' delivered VVs.
     * @param frontierMax `F` — elementwise **max** of the live frontier and the
     *   retained (evicted-peer) frontier; the set of dots known to *exist*.
     * @param delivered this replica's own contiguous delivered VV.
     *
     * Returns the compacted [Rga] and a [RgaOp.Compact] delta to broadcast to
     * peers, or `null` if no element qualifies (or condition 3 is not yet met).
     *
     * Peers that receive the [RgaOp.Compact] delta apply it via [apply] or absorb
     * it through [piece] — both paths strip the referenced ops from the log.
     */
    public fun compact(
        stableCut: VersionVector,
        frontierMax: VersionVector,
        delivered: VersionVector,
    ): Pair<Rga<V>, RgaOp.Compact>? {
        if (!delivered.dominates(frontierMax)) return null // condition 3 — frontier-complete
        val predecessors = insertsById.values.mapTo(mutableSetOf()) { it.after }
        val gcIds = removed
            .filter { id -> id in insertsById && stableCut.contains(id.dot) && id !in predecessors } // (1) + (2) + (4)
            .toSet()
        if (gcIds.isEmpty()) return null
        val positions = gcIds.associateWith { id -> insertsById.getValue(id).after }
        val compactOp = RgaOp.Compact(positions)
        val newOps = purgeAndRecord(ops, gcIds, compactOp)
        return withCompactCaches(newOps, gcIds, compactOp) to compactOp
    }

    /**
     * This state with its compaction floor raised to `compactedBelow ceilWith [floor]`,
     * purging every op the raised floor now covers.
     *
     * Low-level: it will happily raise **another** author's entry, which is unsound as a
     * local decision — a foreign dot that has not been minted yet would be annihilated
     * rather than resurfacing at the window boundary. Prefer [dropWindow], which raises
     * only this replica's own entry. This entry point exists for absorbing a floor that
     * arrived from its own author over the wire, and for tests.
     *
     * `internal`, not `public`, for exactly that reason: the sound public paths are [dropWindow]
     * (raises only this replica's own entry) and [piece]/[fromOps] (absorb a floor its author
     * already decided on).
     */
    internal fun withCompactedBelow(floor: VersionVector): Rga<V> {
        val merged = compactedBelow.ceilWith(floor)
        if (merged == compactedBelow) return this
        return Rga(purgeBelow(ops, merged), lamport, merged, cacheAfterFloor(merged))
    }

    /**
     * Drop [dropped] from this log — the **un-gated history-windowing** path (#254), not the
     * causal-stability barrier of [compact].
     *
     * Windowing deliberately forgets position, so unlike [compact] it may drop a live element
     * and needs no stability gate: reroot-to-HEAD keeps the retained window reachable, and a
     * concurrent `Insert(J, after = dropped-I)` resurfaces at the window boundary rather than
     * being orphaned.
     *
     * The drop is recorded in the cheapest sound form. This replica's **own** dots that form a
     * contiguous run up from `compactedBelow[self] + 1` fold into the floor — O(authors), and
     * the reason a windowed log stops growing. Everything else (a foreign author's dots; own
     * dots above the first retained one) keeps an explicit [RgaOp.Compact] entry, which costs
     * one `(RgaId -> RgaId)` pair each.
     *
     * Only [self]'s floor entry is ever raised. Raising a foreign author's would annihilate a
     * dot that author may not have minted yet. [self]'s own dots, by contrast, were all minted
     * here, so every one at or below a seq it drops exists. Some may not be held: a state rebuilt
     * from part of its log and raised by [advanceClock] lacks the rest, and they can arrive later.
     * That is why this walk stops at the first one it does not hold; [dropWindowPastUnheld]
     * crosses them for a caller that drops in arrival order. (The reason is *not* that a
     * single-author log is somehow safe — see [compactedBelow], where the reorder is shown to bite
     * within one author too.)
     *
     * **The floor's positional reroot degrades to [RgaId.HEAD].** A floor writes no
     * [RgaOp.Compact.positions], so a survivor whose predecessor this call floored away
     * re-roots to HEAD rather than to that predecessor's surviving ancestor, and can overtake
     * older HEAD-anchored records. That is a stated part of this contract, not a defect: see
     * [compactedBelow] for why it is accepted. Refusing to floor past a dot that still has a
     * surviving successor — the barrier [compact] uses — would reclaim nothing at all under a
     * drop-oldest window, which is the whole reason this entry point exists.
     *
     * **The floor is reported through [causalFloor], not [causalDots].** A raised floor purges its
     * ops and — unlike [RgaOp.Compact] — records no id set, so those dots leave [causalDots]
     * entirely. A consumer folding a delivered frontier must therefore read the two together (a
     * dot is delivered if it is in [causalDots] **or** at-or-below [causalFloor]); reading only
     * the dots would stop the walk at the first swallowed seq, and since the floor is
     * downward-closed that seq is `1`, collapsing the author's frontier to `0` — a regression
     * that, once gossiped, would leave [compact]'s condition 3 (`delivered.dominates(frontierMax)`)
     * permanently unsatisfiable for that author. `Quilter` reads both (#2127); a consumer that
     * folds its own frontier must do the same.
     *
     * @return `(newState, delta)` — the delta is a minimal [Rga], wrapped as a [Patch] so it
     *   cannot be swapped with the state at a destructuring site, that any peer absorbs through
     *   [piece] to perform the same drop — or `null` if [dropped] is empty.
     *
     * @sample us.tractat.kuilt.crdt.sampleRgaDropWindow
     */
    public fun dropWindow(self: ReplicaId, dropped: Set<RgaId>): Pair<Rga<V>, Patch<Rga<V>>>? =
        dropWindow(self, dropped, OwnFloorWalk.CONTIGUOUS)

    /**
     * [dropWindow], with [self]'s floor also stepping over the seqs of [self]'s own that this state
     * holds no op of, wherever a dropped own seq lies above them.
     *
     * The remedy for the first cost [advanceClock] names. A state raised past ops it does not hold
     * has a hole in [self]'s seqs at each of them, and [dropWindow]'s floor walk stops at the first
     * hole: every later own drop is recorded as an explicit [RgaOp.Compact], one pair per id, for as
     * long as the ops stay away, and the pairs already recorded stay after they return. Here the
     * walk crosses a run of held-nowhere seqs when the next seq above the run is one this call drops,
     * and so a windowed log keeps its O(authors) floor through the hole. A seq already compacted is
     * crossable inside such a gap but never licenses a crossing by itself, since a `Compact` may be
     * a peer's, over drops nobody here chose; on its own it extends the floor only where it is
     * contiguous with it, as in [dropWindow].
     *
     * **What it costs: the ops in a crossed hole are dropped too.** When they come back — a later
     * [piece] with the store or the peer that holds them — the floor purges them, and a peer that
     * absorbs the floor purges its copy as well. That is the right answer only for a caller whose
     * window drops this replica's records **oldest-minted first**, so that a held-nowhere record
     * minted before a dropped one would have been dropped before it. Seq order is mint order for one
     * author, but the list need not be: a state rebuilt past a hole inserts its next records after
     * the tail it loaded, and the hole's ops, pieced back, sort after them. So a caller means it
     * only if it drops in arrival order, every own op minted before one it drops included;
     * `WarpLogRecordExporter` widens each window pass to do exactly that.
     *
     * A run with no dropped seq above it is left alone, so a hole whose ops are newer than every
     * drop stays open and its ops are admitted when they return. Only [self]'s entry moves, as in
     * [dropWindow]; a foreign author's dots never fold.
     *
     * @return as [dropWindow].
     */
    @CrdtInternalApi
    public fun dropWindowPastUnheld(self: ReplicaId, dropped: Set<RgaId>): Pair<Rga<V>, Patch<Rga<V>>>? =
        dropWindow(self, dropped, OwnFloorWalk.ACROSS_UNHELD)

    /**
     * Every id [self] has minted dropped, held here or not: [self]'s floor entry raised to
     * [seqHighWater], purging every op of [self]'s this state holds and every one that returns.
     * `null` when the floor is already there.
     *
     * For a caller forgetting everything it ever minted. [dropWindowPastUnheld] cannot express that
     * when the newest of [self]'s seqs are held nowhere: its walk crosses a hole only below a seq
     * the call drops, so a hole above every held seq stays open, and its ops are admitted when they
     * return. A state raised past a part of its log it could not read has exactly that hole.
     *
     * Raising [self]'s own entry that far is sound even past seqs never minted, which a high-water
     * raised by [advanceClock] may include: [self] mints only past [seqHighWater], and the floor
     * keeps it there. The floor's costs are [dropWindow]'s: an op another author anchored on one of
     * these ids re-roots to [RgaId.HEAD], and only [self]'s entry moves, so a foreign author's dots
     * are left to [dropWindow].
     *
     * @return as [dropWindow], or `null` when nothing rises.
     */
    @CrdtInternalApi
    public fun dropAllOwn(self: ReplicaId): Pair<Rga<V>, Patch<Rga<V>>>? {
        val newFloor = compactedBelow.ceilWith(VersionVector.of(mapOf(self to currentSeqFor(self))))
        if (newFloor == compactedBelow) return null
        return withCompactedBelow(newFloor) to Patch(deltaOf<V>(newFloor, null))
    }

    /** How far [dropWindow]'s walk up [self]'s own seqs may go; see [dropWindowPastUnheld]. */
    private enum class OwnFloorWalk { CONTIGUOUS, ACROSS_UNHELD }

    private fun dropWindow(self: ReplicaId, dropped: Set<RgaId>, walk: OwnFloorWalk): Pair<Rga<V>, Patch<Rga<V>>>? {
        if (dropped.isEmpty()) return null
        val floorSeq = ownFloorAfter(self, dropped, walk)
        val newFloor = compactedBelow.ceilWith(VersionVector.of(mapOf(self to floorSeq)))

        // `it in insertsById` is load-bearing: positionsFor calls getValue and throws on an
        // unknown id, and a caller may legitimately re-pass an id an earlier drop already took.
        val residue = dropped.filterTo(mutableSetOf()) { !newFloor.contains(it.dot) && it in insertsById }
        val compactOp = if (residue.isEmpty()) null else RgaOp.Compact(positionsFor(residue))

        val state = withCompactedBelow(newFloor).let { if (compactOp == null) it else it.apply(compactOp) }
        return state to Patch(deltaOf<V>(newFloor, compactOp))
    }

    /**
     * The seq [self]'s floor entry may rise to when [dropped] leaves this log: up from the current
     * entry, over every seq being dropped or already compacted. Under [OwnFloorWalk.ACROSS_UNHELD]
     * it also crosses a gap of seqs this state holds no op of when the seq above the gap is one of
     * those; under [OwnFloorWalk.CONTIGUOUS] a gap ends the walk.
     */
    private fun ownFloorAfter(self: ReplicaId, dropped: Set<RgaId>, walk: OwnFloorWalk): Long {
        val ownSeqs = dropped.mapNotNullTo(mutableSetOf()) { if (it.replicaId == self) it.seq else null }
        // Own dots ALREADY dropped explicitly — recorded in a retained Compact, and therefore
        // never *reappear* in insertsById; a caller may still re-pass one, which the residue
        // filter below tolerates. Without these the walk cannot step over them and the floor
        // wedges below the first one FOREVER (see the wedge test).
        val ownCompacted = compactedIds.mapNotNullTo(mutableSetOf()) { if (it.replicaId == self) it.seq else null }
        var floorSeq = compactedBelow[self]
        fun extendContiguous() {
            while ((floorSeq + 1L) in ownSeqs || (floorSeq + 1L) in ownCompacted) floorSeq++
        }
        extendContiguous()
        if (walk == OwnFloorWalk.ACROSS_UNHELD) {
            // Only a seq THIS call drops licenses a crossing. A compacted seq is no candidate at
            // all: it may be a peer's Compact over this replica's dots, a drop nobody here chose,
            // so it can neither license a crossing nor block one; inside a gap it is crossed with
            // the rest. A held seq the call keeps does block, since the floor would purge it.
            val held = insertsById.keys.mapNotNullTo(mutableSetOf()) { if (it.replicaId == self) it.seq else null }
            for (seq in (ownSeqs + held).filter { it > floorSeq }.sorted()) {
                if (seq !in ownSeqs) break
                floorSeq = seq
            }
            extendContiguous()
        }
        return floorSeq
    }

    /** Rebuild the derived caches after the floor rose to [merged]. */
    private fun cacheAfterFloor(merged: VersionVector): RgaCache<V> = RgaCache(
        insertsById = insertsById.filterKeys { !merged.contains(it.dot) },
        // Sole pin: RgaCompactedFloorTest.aFloorRaisedPastTheHeldOpsStillHoldsTheSeqHighWaterUp.
        // maxSeqByReplica must NOT drop: the floor is itself evidence those seqs were minted.
        maxSeqByReplica = maxSeqByReplica.mergeMax(merged.entries),
        removed = removed.filterTo(mutableSetOf()) { !merged.contains(it.dot) },
        contested = contested.filterTo(mutableSetOf()) { !merged.contains(it.dot) },
        compactedIds = compactedIds,
        compactPositions = compactPositions,
        // A floor both removes elements and re-roots their survivors to HEAD (see
        // [compactedBelow]), so nothing about the prior order survives. Recompute.
        sequence = null,
    )

    /**
     * Returns a positions map for [ids]: each id mapped to its [RgaOp.Insert.after].
     * All ids must be present in [insertsById] (non-compacted — live or tombstoned).
     * Used by [us.tractat.kuilt.quilter.RgaGcCoordinator] to build positions
     * for window-dropped live elements when constructing a combined [RgaOp.Compact].
     */
    public fun positionsFor(ids: Set<RgaId>): Map<RgaId, RgaId> =
        ids.associateWith { id -> insertsById.getValue(id).after }

    /**
     * Apply an [op] received from a remote replica, advancing the Lamport clock.
     *
     * This is the receive path for op-based propagation: each received op is
     * absorbed exactly once. Duplicate delivery is safe — set-union is idempotent.
     *
     * Applying a [RgaOp.Compact] strips the referenced [RgaOp.Insert] and
     * [RgaOp.Remove] ops from the log. The [RgaOp.Compact] op itself is retained
     * so that a later [piece] with a peer that hasn't compacted yet re-applies GC.
     *
     * An [RgaOp.Insert] or [RgaOp.Remove] whose id is already compacted is **not**
     * re-added — a late raw apply of a purged op must not resurrect it. This makes
     * [apply] agree with [piece] (and [tombstones]): once compacted, always
     * compacted (ADR-003 addendum v3, #262).
     */
    public fun apply(op: RgaOp<V>): Rga<V> = when (op) {
        is RgaOp.Insert -> applyInsert(op)
        is RgaOp.Remove -> applyRemove(op)
        is RgaOp.Compact -> applyCompact(op)
    }

    private fun applyInsert(op: RgaOp.Insert<V>): Rga<V> {
        if (op.id in compactedIds || compactedBelow.contains(op.id.dot)) return this
        val newOps = ops + op
        val inserts = insertsWith(mapOf(op.id to op), emptySet())
        val newLamport = maxOf(lamport, op.id.lamport)
        val newCache = RgaCache(
            insertsById = inserts.placed,
            maxSeqByReplica = updateMaxSeq(maxSeqByReplica, op.id),
            removed = removed,
            contested = inserts.contested,
            compactedIds = compactedIds,
            compactPositions = compactPositions,
            // Never threaded, even under [appendedSequence]'s guard. A remote op lands
            // anywhere, and — unlike a freshly minted local id — it can be the missing
            // predecessor an already-held orphan reroots through, moving elements the guard
            // does not look at. The next read rebuilds once.
            sequence = null,
        )
        return Rga(newOps, newLamport, compactedBelow, newCache)
    }

    private fun applyRemove(op: RgaOp.Remove<V>): Rga<V> {
        if (op.id in compactedIds || compactedBelow.contains(op.id.dot)) return this
        val newOps = ops + op
        val newCache = RgaCache(
            insertsById = insertsById,
            maxSeqByReplica = maxSeqByReplica,
            removed = removed + op.id,
            contested = contested,
            compactedIds = compactedIds,
            compactPositions = compactPositions,
            // Correctness is [removeAt]'s — a `Remove` cannot reorder anything — but this path
            // never reads [sequence] today, so it propagates an already-present list and never
            // forces one: threading unconditionally would put a full `computeSequence()` on
            // every remote `Remove`, a new per-op Theta(N) on the gossip path (rule 2).
            sequence = materializedSequence,
        )
        return Rga(newOps, lamport, compactedBelow, newCache)
    }

    private fun applyCompact(op: RgaOp.Compact): Rga<V> {
        val newOps = purgeAndRecord(ops, op.positions.keys, op)
        return withCompactCaches(newOps, op.positions.keys, op)
    }

    /**
     * Build a new [Rga] whose caches reflect a compact operation that purges [gcIds].
     * Shared by [compact] (self-initiated) and [applyCompact] (remote-received).
     */
    private fun withCompactCaches(
        newOps: Set<RgaOp<V>>,
        gcIds: Set<RgaId>,
        compactOp: RgaOp.Compact,
    ): Rga<V> {
        val newCache = RgaCache(
            insertsById = insertsById - gcIds,
            // Folded through the engine, not passed through (#2173). A `Compact` records the
            // dots it collected, and those dots were minted — the same evidence [cacheAfterFloor]
            // reads out of a raised floor. Passing the map through left a remote `Compact` whose
            // dots sat *above* this replica's high-water disagreeing with
            // [computeMaxSeqByReplica], which folds the very same dots via [OpLogEngine]; the two
            // then handed [nextSeqFor] different answers for one `equals`-identical state.
            // Folding here is sound for a *foreign* author's entry too, which the floor's
            // equivalent is not: this map suppresses nothing and is read only by [nextSeqFor] for
            // the replica being minted as, and a `Compact` names specific delivered dots rather
            // than claiming a downward-closed range over dots nobody has minted yet.
            maxSeqByReplica = engine<V>().foldMaxSeq(maxSeqByReplica, compactOp),
            removed = removed - gcIds,
            contested = contested - gcIds,
            compactedIds = compactedIds + gcIds,
            compactPositions = compactPositions.mergePositions(compactOp.positions),
            // Compaction drops elements and reroots their survivors through
            // [compactPositions], so the prior order does not survive it. Shared by the
            // self-initiated [compact] and the remote [applyCompact] alike.
            sequence = null,
        )
        return Rga(newOps, lamport, compactedBelow, newCache)
    }

    /**
     * The causal [Dot]s this op-log has delivered: every `Insert`'s own dot
     * (`id.dot = (replicaId, seq)`) **plus** every dot recorded in a `Compact` op.
     *
     * This is the [Quilted] capability the causal-stability GC barrier consumes
     * (ADR-003 addendum v3, #262); the [Quilter] folds it into a **contiguous**
     * delivered version vector. The per-author seq space is dense and defined by
     * `Insert`s, so the set must stay gap-free across GC:
     *
     * - **`Insert` → its dot.**
     * - **`Compact` → its `ids`' dots.** A compaction *removes* the GC'd `Insert`s from
     *   [ops], but those dots **were delivered** (GC only fires once a dot is causally
     *   stable — at-or-below the min over all peers — so every replica delivered it).
     *   If they were dropped here, GC'ing a non-tail dot would punch a permanent hole in
     *   the contiguous frontier, pinning that author's delivered high-water below the gap
     *   forever and stalling all further GC for that author. Re-emitting the `Compact`'d
     *   dots keeps the frontier monotonic across compaction. Including them cannot
     *   over-claim: a `Compact` only exists for universally-delivered dots, and a late
     *   joiner receives them inside FullState's already-compacted state.
     * - **`Remove` → nothing.** A `Remove` reuses its *target Insert's* id (`removeAt`:
     *   `val id = visible[index]`); it mints no dot of its own. Counting it would
     *   over-claim when a `Remove(x)` is delivered out-of-order before `Insert(x)` —
     *   reporting `x` delivered while holding only the tombstone, prematurely advancing
     *   the stable cut (the #275-class hazard).
     */
    override fun causalDots(): Set<Dot> = engine<V>().causalDots(ops)

    /**
     * The delivered dots this replica compacted away **without** keeping their ids — exactly
     * [compactedBelow].
     *
     * The bounded half of the delivered surface: *raising* it purges an own dot's op without
     * recording a [RgaOp.Compact] for it — no per-dot id set, which is what keeps this O(authors)
     * instead of O(elements). That does not mean every dot beneath the floor is absent from
     * [causalDots], though: [dropWindow]'s contiguity walk steps over an own dot a still-retained
     * `Compact` already recorded (an inherited or previously-explicit one), so that dot can end up
     * beneath the floor while [causalDots] keeps re-emitting it. Read the two as a union, as
     * [Quilted.causalFloor] describes — the overlap is harmless.
     */
    override fun causalFloor(): VersionVector = compactedBelow

    // ---- OpLogCrdt ----

    /**
     * The ops this replica currently holds — see [OpLogCrdt.operations].
     *
     * A `Sequence` view, deliberately: the concrete collection behind the op-log is not part of
     * the public contract, so it stays free to change.
     *
     * **Not a complete history.** [compact] drops ops and records a [RgaOp.Compact] naming what
     * it dropped; [dropWindow] raises the [compactedBelow] floor and drops ops naming **nothing**.
     * After either, the ops are gone from here.
     */
    override fun operations(): Sequence<RgaOp<V>> = ops.asSequence()

    /** Classify one [RgaOp] — see [OpLogCrdt.classify]. Delegates to the sole classifier. */
    override fun classify(op: RgaOp<V>): LogOp<RgaId> = classifyOp(op)

    /** The causal dot [id] belongs to — see [OpLogCrdt.dotOf]. */
    override fun dotOf(id: RgaId): Dot = id.dot

    /**
     * The canonical [RgaOpSerializer] — see [OpLogCrdt.opSerializer].
     *
     * The op-level counterpart of [wireSerializer], which serializes the whole state.
     */
    override fun opSerializer(vSerializer: KSerializer<V>): KSerializer<RgaOp<V>> =
        Rga.opSerializer(vSerializer)

    /**
     * Merge two replicas' op-logs. The result is the idempotent union — both
     * replicas converge to the same [toList] after [piece].
     *
     * This satisfies the [Quilted] lattice laws:
     * - **Idempotent**: `a.piece(a) == a` (set union with itself)
     * - **Commutative**: `a.piece(b) == b.piece(a)` (set union is commutative)
     * - **Associative**: `a.piece(b).piece(c) == a.piece(b.piece(c))` (set union)
     *
     * Any [RgaOp.Compact] ops in the union are applied eagerly so that Insert/Remove
     * ops already GC'd on one peer do not re-inflate the op-log on merge.
     *
     * [compactedBelow] merges by [VersionVector.ceilWith] and suppresses alongside
     * [compactedIds]: a peer that still holds the raw ops under the other side's floor
     * must not resurrect them. The state is the product of (op-set under union) and
     * (floor under elementwise max), so both components are join-semilattices and the
     * laws above still hold.
     *
     * Derived caches are merged incrementally — no full O(ops) rescan on the merged result.
     */
    override fun piece(other: Rga<V>): Rga<V> {
        val mergedFloor = compactedBelow.ceilWith(other.compactedBelow)
        val rawUnion = ops + other.ops
        val mergedLamport = maxOf(lamport, other.lamport)
        val mergedCompactedIds = compactedIds + other.compactedIds
        val mergedCompactPositions = compactPositions.mergePositions(other.compactPositions)
        // Fast path only when NOTHING is suppressed — an empty id-set with a non-empty
        // floor still has to filter, and vice versa.
        val suppresses = mergedCompactedIds.isNotEmpty() || mergedFloor.entries.isNotEmpty()
        val survives = { id: RgaId -> id !in mergedCompactedIds && !mergedFloor.contains(id.dot) }
        val mergedInserts = insertsWith(other.insertsById, other.contested)
        val mergedInsertsById = if (!suppresses) mergedInserts.placed else mergedInserts.placed.filterKeys(survives)
        val rawRemoved = removed + other.removed
        val mergedRemoved = if (!suppresses) rawRemoved else rawRemoved.filterTo(mutableSetOf(), survives)
        val mergedContested = if (!suppresses) mergedInserts.contested
            else mergedInserts.contested.filterTo(mutableSetOf(), survives)
        // No fold of `mergedFloor` OR of the union's Compact dots here, and both elisions rest on
        // the same construction-site invariant: each side's `maxSeqByReplica` already dominates
        // every dot that side has delivered — its floor (`maxSeqByReplica[r] >= compactedBelow[r]`)
        // and its Compacts' recorded dots alike. The union's floor is `F_a ⊔ F_b` and its Compacts
        // are the union of both sides', so `a.maxSeq ⊔ b.maxSeq` dominates both. Adding a fold back
        // would be dead code, not defence in depth.
        //
        // The Compact half of that premise was false until #2173 — `withCompactCaches` passed the
        // map through, so a state that had absorbed a Compact above its high-water carried the low
        // value into this merge and out the other side. `mergeMax` cannot repair an input, so this
        // line carries no pin of its own: what holds it up is the fold at each construction site,
        // and `RgaCacheTest.cachedStateEqualsFromScratchAfterACompactAboveTheHighWater` is where
        // that is checked.
        val mergedMaxSeq = maxSeqByReplica.mergeMax(other.maxSeqByReplica)
        val mergedOps = if (!suppresses) rawUnion
            else purgeBelow(purge(rawUnion, mergedCompactedIds), mergedFloor)
        val newCache = RgaCache(
            insertsById = mergedInsertsById,
            maxSeqByReplica = mergedMaxSeq,
            removed = mergedRemoved,
            contested = mergedContested,
            compactedIds = mergedCompactedIds,
            compactPositions = mergedCompactPositions,
            // A union reorders arbitrarily — the other side's inserts interleave by id.
            sequence = null,
        )
        return Rga(mergedOps, mergedLamport, mergedFloor, newCache)
    }

    /**
     * Two [Rga] instances are equal when their op-sets **and** their [compactedBelow]
     * floors are equal — i.e. they represent the same CRDT state.
     *
     * The floor is part of the value, not a cache of the op-set. Two replicas can hold
     * identical surviving ops and still disagree about what may be re-admitted: one that
     * has floored `(r, 1..3)` will silently drop a late `Insert` with dot `(r, 2)`, while
     * one that has not will absorb it and grow a record the other can never show. They
     * are different states and must not compare equal — otherwise `piece` could return a
     * state `equal` to an input whose future behaviour differs, and the delta-fingerprint
     * that [us.tractat.kuilt.quilter.Quilter] derives from equality would elide a real
     * change. It also keeps `a.piece(b) == b.piece(a)` honest: the floor merges by
     * elementwise max, so both sides carry it and both sides must see it.
     *
     * The [lamport] high-water mark stays out: it is a clock convenience, and two
     * converged replicas may differ in it if one advanced its clock by merging with a
     * peer that had a higher clock, so including it would break `a.piece(a) == a`.
     *
     * [Fugue.equals] is still ops-only — it has no floor.
     */
    override fun equals(other: Any?): Boolean =
        other is Rga<*> && ops == other.ops && compactedBelow == other.compactedBelow

    override fun hashCode(): Int = 31 * ops.hashCode() + compactedBelow.hashCode()

    override fun toString(): String = "Rga(${toList()})"

    // ---- Private helpers ----

    private fun visibleSequence(): List<RgaId> = sequence.filter { it !in tombstones }

    /** Compute insertsById and contested from the op-log (fallback when no cache is provided). */
    private fun computeInserts(): InsertsById<RgaId, RgaOp.Insert<V>> =
        insertsById(ops.filterIsInstance<RgaOp.Insert<V>>(), { it.id }, placementOrder) { a, b -> a.value == b.value }

    /** [insertsById] and [contested], with another log's. */
    private fun insertsWith(other: Map<RgaId, RgaOp.Insert<V>>, otherContested: Set<RgaId>): InsertsById<RgaId, RgaOp.Insert<V>> =
        InsertsById(insertsById, contested).plus(other, otherContested, placementOrder) { a, b -> a.value == b.value }

    /**
     * Compute the maxSeqByReplica map from the op-log (fallback when no cache is provided).
     * Delegates to the shared [OpLogEngine], which folds in **compacted ids** as well as
     * live [RgaOp.Insert]s so a self-compaction can't regress the per-author high-water
     * and let [nextSeqFor] reuse a seq it already minted (#639).
     *
     * [compactedBelow] is folded in for the same reason and is **not** optional: a floor
     * purges the ops beneath it, so the op-log holds no evidence at all that those seqs were
     * minted, and a window that drained entirely would leave this map empty and let
     * [nextSeqFor] hand back `1` — a dot the floor itself suppresses, so the next record would
     * be silently annihilated by the very next [piece]. This is the no-cache path, which the wire
     * decode reaches through [fromOps] (#2127); [cacheAfterFloor] folds the floor in on the path
     * that raises one. [piece] needs no fold of its own — folding here and there makes
     * `maxSeqByReplica[r] >= compactedBelow[r]` hold at every construction site, so the merged
     * high-water already dominates the merged floor.
     */
    private fun computeMaxSeqByReplica(): Map<ReplicaId, Long> =
        engine<V>().maxSeqByReplica(ops).mergeMax(compactedBelow.entries)

    /** Compute compactedIds from the op-log (fallback when no cache is provided). */
    private fun computeCompactedIds(): Set<RgaId> =
        ops.filterIsInstance<RgaOp.Compact>()
            .flatMapTo(mutableSetOf()) { it.positions.keys }

    /** Compute removed from the op-log (fallback when no cache is provided). */
    private fun computeRemoved(): Set<RgaId> =
        ops.filterIsInstance<RgaOp.Remove<V>>()
            .mapTo(mutableSetOf()) { it.id }
            .apply { removeAll(compactedIds) }

    /** Compute compactPositions from the op-log (fallback when no cache is provided). */
    private fun computeCompactPositions(): Map<RgaId, RgaId> =
        highestPositions(ops.filterIsInstance<RgaOp.Compact>().map { it.positions })

    /**
     * Materializes the sequence from the op-log using the classic RGA ordering:
     *
     * 1. Start at [RgaId.HEAD].
     * 2. For each position, collect all inserts whose `after` points here.
     * 3. Sort them by [RgaId] descending — the largest id wins the slot
     *    immediately after the predecessor (concurrent-insert tiebreak).
     * 4. Recurse for each child in sorted order.
     *
     * This produces the canonical RGA sequence: deterministic across all replicas
     * that have seen the same op-log, regardless of insertion order.
     *
     * **Positional reroot (#293) — [RgaOp.Compact] only.** An [RgaOp.Insert] whose `after` was
     * removed *by a `Compact`* does not simply jump to [RgaId.HEAD]. Instead,
     * [nearestPresentAncestor] chain-walks [compactPositions] — the union of all
     * [RgaOp.Compact] `positions` maps — until it reaches either a present (non-compacted) id
     * or [RgaId.HEAD]. This preserves the relative order of surviving elements: a successor of
     * a GC'd element stays below the GC'd element's own surviving predecessor rather than
     * floating to the top.
     *
     * The chain-walk ends: every entry in `positions` names a lower id than its own, because
     * [RgaOp.Compact] refuses any other ([requireOlder]). It therefore reaches HEAD or a live
     * element within at most O(compacted depth) steps.
     *
     * **A [compactedBelow] floor does not get this.** A floor records no positions — that map
     * is the Θ(elements ever) cost the floor exists to eliminate — so [compactPositions] has no
     * entry for a floored predecessor and the walk falls through to [RgaId.HEAD]. A survivor
     * whose predecessor was floored away therefore **re-roots to HEAD**, not to the floored
     * element's surviving ancestor. See [compactedBelow] for why that is accepted rather than
     * fixed.
     */
    private fun computeSequence(): List<RgaId> {
        // Group each insert op by its effective predecessor: HEAD if `after` is HEAD or present,
        // else chain-walk compactPositions to the nearest surviving ancestor (positional
        // reroot, #293) — preserves relative order when GC removes an intermediate element.
        val present = insertsById.keys
        val positions = compactPositions
        val childrenOf = insertsById.values
            .groupBy(
                keySelector = { ins ->
                    val a = ins.after
                    if (a == RgaId.HEAD || a in present) a else nearestPresentAncestor(a, RgaId.HEAD, present, positions)
                },
                valueTransform = { it.id },
            )
            .mapValues { (_, ids) -> ids.sortedDescending() }
        val result = mutableListOf<RgaId>()
        appendChildren(RgaId.HEAD, childrenOf, result)
        return result
    }

    /**
     * Depth-first pre-order traversal of the RGA tree, appending children in
     * descending-id order at each node (the concurrent-insert tiebreak).
     *
     * Iterative (explicit LIFO stack) rather than recursive so a degenerate
     * single-spine tree — a long append-only chain — cannot overflow the native
     * stack (#1206). Children are pushed in reverse so the first child pops first,
     * reproducing "each child immediately followed by its full subtree, siblings
     * in listed order."
     */
    private fun appendChildren(
        parent: RgaId,
        childrenOf: Map<RgaId, List<RgaId>>,
        result: MutableList<RgaId>,
    ) {
        val stack = ArrayDeque<RgaId>()
        val roots = childrenOf[parent].orEmpty()
        for (i in roots.indices.reversed()) stack.addLast(roots[i])
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            result.add(node)
            val children = childrenOf[node].orEmpty()
            for (i in children.indices.reversed()) stack.addLast(children[i])
        }
    }

    // ── Test-only differential oracle (#1206) ───────────────────────────────
    //
    // Not used by computeSequence/appendChildren above (production). Preserves
    // the pre-#1206 *recursive* traversal exactly, so a differential test can
    // assert the iterative rewrite produces identical output to this oracle
    // across many randomized trees. Recursion depth here is only ever bounded
    // by the depth of the bushy (not deep-chain) trees such a test generates —
    // never call this against a real, potentially-deep op-log.

    /**
     * Test-only oracle for [computeSequence]: recomputes the same childrenOf
     * grouping, then walks it with the pre-#1206 recursive
     * [appendChildrenRecursiveOracle] instead of the production iterative
     * [appendChildren]. `internal` purely so a dual-track ordering test can
     * differentially verify the fix.
     */
    internal fun computeSequenceViaRecursiveOracle(): List<V> {
        val present = insertsById.keys
        val positions = compactPositions
        val childrenOf = insertsById.values
            .groupBy(
                keySelector = { ins ->
                    val a = ins.after
                    if (a == RgaId.HEAD || a in present) a else nearestPresentAncestor(a, RgaId.HEAD, present, positions)
                },
                valueTransform = { it.id },
            )
            .mapValues { (_, ids) -> ids.sortedDescending() }
        val result = mutableListOf<RgaId>()
        appendChildrenRecursiveOracle(RgaId.HEAD, childrenOf, result)
        return result.map { insertsById.getValue(it).value }
    }

    private fun appendChildrenRecursiveOracle(
        parent: RgaId,
        childrenOf: Map<RgaId, List<RgaId>>,
        result: MutableList<RgaId>,
    ) {
        for (child in childrenOf[parent].orEmpty()) {
            result.add(child)
            appendChildrenRecursiveOracle(child, childrenOf, result)
        }
    }

    public companion object {
        /** Orders two inserts of one id by where they put the element; the higher one places it (#4743). */
        private val placementOrder: Comparator<RgaOp.Insert<*>> = compareBy { it.after }

        /** The empty sequence with no ops. */
        public fun <V> empty(): Rga<V> = Rga(
            ops = emptySet(),
            lamport = 0L,
            compactedBelow = VersionVector.EMPTY,
            cache = RgaCache.empty(),
        )

        /**
         * Package-internal factory for deserialization via [RgaSerializer].
         * Uses the private constructor with no cache; derived state is computed
         * from the op-log lazily on first access.
         *
         * The ops are purged against [compactedBelow] on construction, so a decoded
         * blob whose op-set contradicts its own floor cannot present a resurrected
         * element — the floor wins, exactly as it does on every other path.
         *
         * **The floor is canonicalised through [VersionVector.of].** Its primary constructor
         * keeps a non-positive entry and kotlinx-serialization decodes through the constructor,
         * so a blob carrying `{r: 0}` would otherwise produce a floor that suppresses nothing yet
         * is `!equals` the canonical [VersionVector.EMPTY] — and since the floor is part of
         * [equals], `decode(encode(x)) != x` for a value whose ops are identical.
         */
        internal fun <V> fromOps(
            ops: Set<RgaOp<V>>,
            lamport: Long,
            compactedBelow: VersionVector = VersionVector.EMPTY,
        ): Rga<V> {
            val floor = VersionVector.of(compactedBelow.entries)
            return Rga(purgeBelow(ops, floor), lamport, floor)
        }

        /**
         * A minimal state carrying only a compaction record, for propagation through [piece].
         * The lamport is `0` deliberately: [piece] takes the elementwise max, so a delta can
         * never drag a peer's clock backwards.
         */
        private fun <V> deltaOf(floor: VersionVector, compactOp: RgaOp.Compact?): Rga<V> {
            val ops: Set<RgaOp<V>> = if (compactOp == null) emptySet() else setOf(compactOp)
            return Rga(ops, 0L, floor, null)
        }

        /**
         * Drop every [RgaOp.Insert]/[RgaOp.Remove] op whose dot is at-or-below [floor].
         * [RgaOp.Compact] ops carry no dot of their own and are kept.
         */
        internal fun <V> purgeBelow(ops: Set<RgaOp<V>>, floor: VersionVector): Set<RgaOp<V>> {
            if (floor.entries.isEmpty()) return ops
            return ops.filterTo(mutableSetOf()) { op ->
                when (op) {
                    is RgaOp.Insert -> !floor.contains(op.id.dot)
                    is RgaOp.Remove -> !floor.contains(op.id.dot)
                    is RgaOp.Compact -> true
                }
            }
        }

        /**
         * Returns a [kotlinx.serialization.KSerializer] for [Rga]`<V>` that correctly threads
         * [vSerializer] through the op-log serialization, avoiding the CBOR polymorphism
         * limitation of the compiler-generated `Rga$$serializer`.
         *
         * **Use this instead of `Rga.serializer(...)` when wiring [Rga] into a
         * [us.tractat.kuilt.quilter.Quilter]** — the generated serializer fails
         * for CBOR transport because it defaults to `PolymorphicSerializer(Any::class)` for the
         * element type [V] in [RgaOp.Insert.value].
         *
         * Usage:
         * ```kotlin
         * val msgSer = QuiltMessage.serializer(Rga.wireSerializer(serializer<String>()))
         * val replicator = Quilter(..., messageSerializer = msgSer)
         * ```
         *
         * @param vSerializer the [kotlinx.serialization.KSerializer] for element type [V].
         */
        public fun <V> wireSerializer(vSerializer: KSerializer<V>): KSerializer<Rga<V>> =
            RgaSerializer(vSerializer)

        /**
         * The canonical op serializer, without needing an [Rga] instance — the companion form of
         * [OpLogCrdt.opSerializer].
         *
         * The instance method serves the **append** side, which always holds the replica it is
         * appending from. A **decoder** does not: something reading ops back out of storage has
         * bytes and no replica, and minting an empty [Rga] purely to obtain a serializer would be
         * a tell that the codec was never an instance concern. [Fugue.opSerializer] mirrors this,
         * so neither type forces that workaround.
         *
         * @param vSerializer the [kotlinx.serialization.KSerializer] for element type [V].
         */
        public fun <V> opSerializer(vSerializer: KSerializer<V>): KSerializer<RgaOp<V>> =
            RgaOpSerializer(vSerializer)

        /**
         * The **sole** [RgaOp] → [LogOp] classifier. Both the internal [OpLogEngine] and the
         * public [OpLogCrdt.classify] read it, so the insert/remove-versus-compaction split — a
         * data-loss bug if a consumer gets it wrong — exists in exactly one place.
         */
        private fun <V> classifyOp(op: RgaOp<V>): LogOp<RgaId> = when (op) {
            is RgaOp.Insert -> LogOp.Insert(op.id)
            is RgaOp.Remove -> LogOp.Remove(op.id)
            is RgaOp.Compact -> LogOp.Compact(op.positions.keys)
        }

        /**
         * The shared op-log core (op classification + causal-dot projection) for [Rga].
         * See [OpLogEngine].
         */
        private fun <V> engine(): OpLogEngine<RgaId, RgaOp<V>> = OpLogEngine(
            view = { classifyOp(it) },
            dotOf = { it.dot },
        )

        /**
         * Strip Insert and Remove ops for all [gcIds] from [ops], merging the
         * [compactOp] in. The Compact op itself is retained.
         */
        internal fun <V> purgeAndRecord(
            ops: Set<RgaOp<V>>,
            gcIds: Set<RgaId>,
            compactOp: RgaOp.Compact,
        ): Set<RgaOp<V>> = engine<V>().purgeAndRecord(ops, gcIds, compactOp)

        /**
         * Remove all [RgaOp.Insert] and [RgaOp.Remove] ops whose id is in [gcIds].
         * [RgaOp.Compact] ops are left intact.
         */
        internal fun <V> purge(ops: Set<RgaOp<V>>, gcIds: Set<RgaId>): Set<RgaOp<V>> =
            engine<V>().purge(ops, gcIds)

        /** Update [map] with a single new [id], returning a new map only if the seq is higher. */
        private fun updateMaxSeq(map: Map<ReplicaId, Long>, id: RgaId): Map<ReplicaId, Long> {
            val current = map[id.replicaId]
            return if (current != null && id.seq <= current) map else map + (id.replicaId to id.seq)
        }
    }
}
