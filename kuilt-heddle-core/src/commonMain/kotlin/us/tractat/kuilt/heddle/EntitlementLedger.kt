package us.tractat.kuilt.heddle

import us.tractat.kuilt.crdt.CanonicalMapSerializer
import us.tractat.kuilt.crdt.CanonicalSetSerializer
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.Quilted
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.math.Int128
import us.tractat.kuilt.math.Rounding
import us.tractat.kuilt.math.WideSum
import us.tractat.kuilt.math.timesWide
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/**
 * The replicated, conflict-free tally of who was granted what fairness
 * entitlement, who passed it down, and who spent it.
 *
 * It is the one genuinely-new CRDT of the fair-share layer: a
 * [`BoundedCounter`][us.tractat.kuilt.crdt.BoundedCounter] grown a *path*
 * dimension. Where a bounded counter escrows one shared budget across replicas,
 * this escrows a whole **tree** of budgets — indexed by the edge each grant
 * crossed — and every peer can merge its copy with any other and always agree,
 * with no clock and no central referee.
 *
 * ## What you can do with it
 *
 * Construct and merge ledger states (via [ZERO] and [bootstrap], or the internal
 * test factory) — the merge ([piece]) is a provable join-semilattice — and drive
 * the **economics** on top of it: [holdings] (derived spendable authority), the
 * conserving mutators [mint] / [delegate] / [release] / [transfer] / [spend] (each
 * returning a [Patch] or `null` when holdings are insufficient), and [validate]
 * (the integrity report).
 *
 * ## Safety vs. diagnostics
 *
 * **Safety is the local holdings check** each mutator runs on the actor's own complete
 * state before it emits a patch — a peer never spends beyond `holdings(P, self)`, with
 * zero coordination, because every term of that check reads a slot only that peer
 * writes. **[validate] is a diagnostic, not a safety gate.** It is eventually
 * consistent: on a fully-delivered state its report is exact, but under *partial*
 * delivery of a **multi-hop transfer-funded** charge it may transiently list a false
 * [LedgerConflict.PerEdgeSafety] / [LedgerConflict.PersistentNegativeHoldings] that a
 * later anti-entropy round dissolves. Each feasibility-consuming mutator carries a
 * witness that keeps the **direct and single-hop base-transfer** cases from false-firing;
 * deeper transfer chains — and a **carried** hand-off at any depth, which the witness does
 * not copy (#2594) — are the accepted transient. **Consumers must not hard-gate on
 * `validate().isEmpty()`** while rebalancing is in flight — gate on the mutator's `null`.
 *
 * ## One root per ledger (structural, plus a diagnostic)
 *
 * A ledger describes **one** tree, with exactly one root: the group [bootstrap] was called
 * with. [holdings] credits a group's `creditIn` from the minted supply whenever that group has
 * no inbound edge — and every [MintRecord] is **bound to the root it was minted at** (#1751),
 * so a rootless group is credited only the mints naming *it*. Merging two
 * independently-[bootstrap]ped ledgers therefore leaves each root holding its own supply and
 * Σ holdings still equal to `mintedTotal`: the double count is unrepresentable, not merely
 * undetected.
 *
 * Doing it is still a caller mistake — one ledger, one tree — so [validate] reports
 * [LedgerConflict.MultipleRoots] when the merged state carries mints at more than one root.
 * That is defence in depth over an already-structural guarantee, not the guarantee itself.
 *
 * ## Delta-state idiom: two patches from one base lose the first
 *
 * Every mutator reads the receiver and returns a patch carrying **absolute** slot values, and
 * the join is max. Two patches computed from the *same* base therefore do not compose — the
 * merge keeps the larger and silently drops the other:
 *
 * ```
 * val a = ledger.delegate(r, e, 10)!!   // issued(e)[r] = 10
 * val b = ledger.delegate(r, e, 5)!!    // issued(e)[r] = 5   ← also read from `ledger`
 * ledger.piece(a).piece(b)              // issued(e)[r] = 10, NOT 15
 * ```
 *
 * That is the price of absolute-value deltas, and it is what buys duplicate-delivery
 * idempotence — but it means a caller must **thread the state**: call each mutator on a
 * ledger that has already absorbed the previous patch, never fan several out from one
 * snapshot. `HeddleNode` does this by running each op inside its `Quilter.mutate` block, so
 * the op always sees fresh state.
 *
 * ## Lifecycle (H2)
 *
 * Each edge carries a [Lifecycle] in a per-edge **max-register**
 * (`PREPARED < ACTIVE < CLOSING < RETIRED`, join = max). The transitions
 * [prepare] / [activate] / [close] / [retire] climb that chain under strict
 * generation-and-drain discipline (design §5.3): [close] admits no new delegation,
 * [retire] finalizes only a **fully drained** edge (`outstanding == 0`): a closing one, or a
 * prepared one nothing has crossed. An edge
 * present without an explicit register entry defaults to [Lifecycle.ACTIVE] — the
 * H1b "present edge is ACTIVE" assumption, now made explicit rather than assumed.
 * Delegation is gated on [Lifecycle.ACTIVE], and two [Lifecycle.ACTIVE] inbound
 * generations for one child surface as [LedgerConflict.DualActiveInbound] with the
 * contested lineage quarantined (§5.2, §10.11).
 *
 * ## The representation
 *
 * Sixteen components, each already a join-semilattice, so [piece] is just their
 * componentwise join (the product-of-lattices idiom), and a seventeenth, `forgotten`, that is not
 * (see *Forgetting* below):
 *
 *  - [records] — the immutable topology (parent/child/weight per edge) as a
 *    grow-only **set of records per edge id**. A healthy id carries a singleton
 *    set; two divergent records under one id are **both retained** (never collapsed
 *    by a last-writer-wins on a parent pointer, which §5.2 forbids) so a later
 *    phase's `validate` can report the divergence.
 *  - [minted] — root supply, keyed by a unique [MintId] so mints union rather than
 *    collide.
 *  - `issued` / `returned` / `leafSpent` / `rollupSpent` — per-edge monotone
 *    [GCounter]s. Every `(edge, replica)` slot is written **exclusively** by that
 *    replica, so the merge is per-slot max and no honest concurrency can race.
 *  - `transfers` — peer-to-peer hand-offs at a path, a per-donor-row matrix keyed
 *    by [PathKey]; the row for a donor is written only by that donor.
 *  - the **relocation counters** — `issuedRelocIn`, `leafRelocIn`/`leafRelocOut`,
 *    `rollupRelocIn`/`rollupRelocOut`, and the row matrices
 *    `transferRelocIn`/`transferRelocOut`, described next.
 *  - `gauges` — the per-edge virtual-time seat register ([Gauge]), joined **componentwise**
 *    max. This is the only *multi-writer* per-edge component: unlike a counter slot, which
 *    exactly one replica writes, any peer may assert a position for any edge. The pairing of
 *    each position with the issuance its writer observed is what makes that safe under an
 *    order-free join — see [Gauge] and [grossVirtualService].
 *
 * The `spent` split ([leafSpent] vs [rollupSpent]) is the load-bearing choice: a
 * completed charge on a leaf path charges the leaf's own final edge in `leafSpent`
 * and every strict-prefix edge in `rollupSpent`, which keeps the conservation
 * identity topology-independent even when a former leaf later gains a child.
 *
 * All three lattice laws (idempotent, commutative, associative) hold by
 * construction, and duplicate or reordered delivery of any patch is absorbed
 * idempotently by the counters' max — convergence comes from the lattice, not from
 * event ids.
 *
 * ## Relocation counters — a net decrease without a decrement (#1665 slice 1)
 *
 * A generation is sometimes retired with entitlement still riding on it (the advisory-retire
 * race), and making the child whole means **moving** an already-recorded quantity from the
 * dead edge onto the live one. A grow-only [GCounter] cannot be decreased, so the move rides
 * a *second* monotone counter that cancels the first — the `PNCounter` idiom, applied
 * per-edge-per-slot:
 *
 * ```
 * effIssued(e)[r]      = issued(e)[r]      + issuedRelocIn(e)[r]
 * effLeafSpent(e)[r]   = leafSpent(e)[r]   + leafRelocIn(e)[r]   − leafRelocOut(e)[r]
 * effRollupSpent(e)[r] = rollupSpent(e)[r] + rollupRelocIn(e)[r] − rollupRelocOut(e)[r]
 * effTransfer(k)[s][r]  = transfers(k)[s][r] + transferRelocIn(k)[s][r] − transferRelocOut(k)[s][r]
 * ```
 *
 * Every **stored** component still only grows; the effective value is *derived* and may fall,
 * exactly as `outstanding`/[holdings] already do. There is no `issuedRelocOut` — issuance is
 * never net-decreased. Because the new families are ordinary [GCounter] maps joined
 * componentwise, [piece] stays idempotent/commutative/associative by the **same**
 * product-of-lattices argument that already covers the base eight; adding them makes the
 * CRDT strictly larger, not structurally different.
 *
 * The **transfer** pair (issue #2366) exists because a hand-off is keyed by the *generation* that
 * carried it, so a generation move has to move it too — and the pocket it belongs to is only right
 * if all three of its terms (net inflow, charged service, hand-offs) move together. Unlike the
 * counter pair it is symmetric in neither direction and its `Out` half is mandatory: the dead key's
 * rows must read zero afterwards, or a second `Reconcile` carries them a second time. See
 * [relocationPatch].
 *
 * **Slot ownership is what makes this sound.** The base counters on a *live* edge belong to
 * the data plane — replica `r` writes its own slot, and only ever a value it derived locally.
 * The relocation counters belong to the **control plane** exclusively (log apply); the data
 * plane never touches them. So a re-home adds its credit to `issuedRelocIn(t)[r]` rather than
 * fabricating an absolute on the contended base `issued(t)[r]` that `r`'s own [delegate]
 * writes concurrently — two writers on one max-joined slot would silently erase one side,
 * with conservation *and* per-edge safety blind to the loss.
 *
 * **Spend relocation rides the quiesce fence** (#1693). Moving an already-charged spend drains the
 * dead edge to zero headroom, so one straggler charge afterwards would leave a permanently
 * unclearable per-edge-safety violation. What makes it safe is that the move's magnitude is derived
 * from **log-recorded per-peer promises** rather than any peer's gossip view — see
 * [relocationPatch] and `ControlCommand.Quiesce`.
 *
 * ## Equal ledgers encode to equal bytes
 *
 * [piece] builds its maps through a `HashMap` (or takes one side's map as it is) and its record sets
 * with `+`, so iteration order follows the merge history. A `Quilter` hashes this encoding for its
 * anti-entropy root, and two peers whose bytes differ would ship the whole ledger to each other on
 * every round, so every unordered field, at every level, goes through a canonical serializer. A new
 * field must too, and it needs its own arm in `EntitlementLedgerCanonicalEncodingTest`, since no
 * test reds on a field it never writes.
 *
 * Its encoded shape is also part of [LocalHeddleSnapshot]'s format 1: a field added here
 * takes a default, and any other change needs a frozen surrogate there first.
 *
 * ## Forgetting (#3192, design §5.5)
 *
 * A retired edge stays in the books for good, because the work done under it still counts, so a
 * group whose children come and go grows without bound. The internal `forget` drops a retired leaf
 * edge's slots from the sixteen components and folds what they added up to into the seventeenth,
 * `forgotten`: [holdings], [leafSpentTotal], the generation floor and the "has child edges" test
 * read the fold beside the live edges, so each answers as it did before.
 *
 * Forgetting removes slots, so it is not a join, and it breaks §10 invariant 2 (monotonicity). It is
 * scoped to a single writer, as invariant 4's quiesced edge is: `LocalHeddle` is its only caller,
 * and [piece] throws rather than take a fold that is not the receiver's own, or accept from a
 * ledger that never forgot an edge numbered at or below the floor of the one that did. A replicated
 * ledger never holds a fold, and `:kuilt-heddle` refuses one at decode. Forgetting between peers is
 * open (#3332).
 *
 * @sample us.tractat.kuilt.heddle.sampleEntitlementLedgerMerge
 * @sample us.tractat.kuilt.heddle.sampleEntitlementLedgerLifecycle
 */
@Serializable
public class EntitlementLedger private constructor(
    @Serializable(with = CanonicalMapSerializer::class)
    private val records: Map<AttachmentId, @Serializable(with = CanonicalSetSerializer::class) Set<AttachmentRecord>>,
    @Serializable(with = CanonicalMapSerializer::class)
    private val minted: Map<MintId, MintRecord>,
    @Serializable(with = CanonicalMapSerializer::class)
    private val issued: Map<AttachmentId, GCounter>,
    @Serializable(with = CanonicalMapSerializer::class)
    private val returned: Map<AttachmentId, GCounter>,
    @Serializable(with = CanonicalMapSerializer::class)
    private val leafSpent: Map<AttachmentId, GCounter>,
    @Serializable(with = CanonicalMapSerializer::class)
    private val rollupSpent: Map<AttachmentId, GCounter>,
    @Serializable(with = CanonicalMapSerializer::class)
    private val transfers: Map<PathKey, @Serializable(with = CanonicalMapSerializer::class) Map<ReplicaId, GCounter>>,
    @Serializable(with = CanonicalMapSerializer::class)
    private val lifecycle: Map<AttachmentId, Lifecycle> = emptyMap(),
    @Serializable(with = CanonicalMapSerializer::class)
    private val issuedRelocIn: Map<AttachmentId, GCounter> = emptyMap(),
    @Serializable(with = CanonicalMapSerializer::class)
    private val leafRelocIn: Map<AttachmentId, GCounter> = emptyMap(),
    @Serializable(with = CanonicalMapSerializer::class)
    private val leafRelocOut: Map<AttachmentId, GCounter> = emptyMap(),
    @Serializable(with = CanonicalMapSerializer::class)
    private val rollupRelocIn: Map<AttachmentId, GCounter> = emptyMap(),
    @Serializable(with = CanonicalMapSerializer::class)
    private val rollupRelocOut: Map<AttachmentId, GCounter> = emptyMap(),
    @Serializable(with = CanonicalMapSerializer::class)
    private val gauges: Map<AttachmentId, Gauge> = emptyMap(),
    @Serializable(with = CanonicalMapSerializer::class)
    private val transferRelocIn: Map<PathKey, @Serializable(with = CanonicalMapSerializer::class) Map<ReplicaId, GCounter>> = emptyMap(),
    @Serializable(with = CanonicalMapSerializer::class)
    private val transferRelocOut: Map<PathKey, @Serializable(with = CanonicalMapSerializer::class) Map<ReplicaId, GCounter>> = emptyMap(),
    /** The fold of every edge this ledger has forgotten; [ForgottenEdges.NONE] on every replicated ledger. */
    private val forgotten: ForgottenEdges = ForgottenEdges.NONE,
    /** An [EdgeIndex] handed over by [piece]; derived state, see [index]. Never encoded, never compared. */
    @Transient private val carried: EdgeIndex? = null,
) : Quilted<EntitlementLedger> {

    /**
     * The edge index: who each group's child edges and inbound edges are, which children are not
     * retired, the folded net inflow of the ones that are, and the highest topology generation any
     * edge carries. **Derived state**, a function of `records`, `lifecycle`, `issued`,
     * `issuedRelocIn` and `returned`, and of which edges the counters mention: it is never encoded and
     * takes no part in [equals], so the bytes and the lattice are exactly what they were without it.
     *
     * Built on first read, in one pass over `records`, unless [piece] carried one over: a join whose
     * operand already has its index built derives the result's index from it, touching only the edges
     * the other operand names. That is what keeps a read after a small patch from paying for the
     * whole ledger again. A decoded state, or one built through [of], builds its own on first read.
     */
    @Transient private val index: Lazy<EdgeIndex> = carried?.let(::lazyOf) ?: lazy { buildIndex() }

    /** The join: the componentwise least-upper-bound of `this` and [other]. */
    override fun piece(other: EntitlementLedger): EntitlementLedger {
        val joined = join(other)
        // Carry the index from whichever operand has one built, preferring the larger topology so
        // the edges to revisit are the smaller operand's. Neither built ⇒ the result builds lazily.
        val mine = index.isInitialized()
        val theirs = other.index.isInitialized()
        val base = when {
            mine && (!theirs || records.size >= other.records.size) -> this
            theirs -> other
            else -> return joined
        }
        val delta = if (base === this) other else this
        return joined.withIndex(joined.carryIndex(base, delta))
    }

    /**
     * [piece] without the index: the componentwise join of the sixteen lattice components, and the
     * `forgotten` fold carried across ([joinForgotten]). A component either side leaves empty is
     * taken from the other side as it is, not copied: every map here is read-only once built, and a
     * patch touches only a few of the sixteen.
     */
    private fun join(other: EntitlementLedger): EntitlementLedger =
        EntitlementLedger(
            records = records.joinValues(other.records) { mine, theirs -> mine + theirs },
            minted = minted.joinValues(other.minted) { mine, theirs -> maxOf(mine, theirs) },
            issued = issued.mergeEdgeCounters(other.issued),
            returned = returned.mergeEdgeCounters(other.returned),
            leafSpent = leafSpent.mergeEdgeCounters(other.leafSpent),
            rollupSpent = rollupSpent.mergeEdgeCounters(other.rollupSpent),
            transfers = transfers.joinValues(other.transfers) { mine, theirs ->
                mine.mergeRows(theirs)
            },
            // The lifecycle max-register: join = max, so CLOSING/RETIRED dominates a
            // laggard's ACTIVE regardless of merge order (design §5.1, §10.10).
            lifecycle = lifecycle.joinValues(other.lifecycle) { mine, theirs -> maxOf(mine, theirs) },
            // The relocation families are ordinary GCounter maps, so they join exactly as the
            // base counters do — the product-of-lattices argument is unchanged in shape.
            issuedRelocIn = issuedRelocIn.mergeEdgeCounters(other.issuedRelocIn),
            leafRelocIn = leafRelocIn.mergeEdgeCounters(other.leafRelocIn),
            leafRelocOut = leafRelocOut.mergeEdgeCounters(other.leafRelocOut),
            rollupRelocIn = rollupRelocIn.mergeEdgeCounters(other.rollupRelocIn),
            rollupRelocOut = rollupRelocOut.mergeEdgeCounters(other.rollupRelocOut),
            // The virtual-time gauge: a per-edge register joined COMPONENTWISE (max
            // ticks as one 128-bit number, max fold) — never lexicographically by position, which
            // would keep a stale writer's pair whole and reintroduce the double count (#1752, see
            // [Gauge]).
            gauges = gauges.joinValues(other.gauges) { mine, theirs -> mine.join(theirs) },
            // The transfer relocation pair: the same per-donor-row matrix `transfers` is, joined by
            // the same rule, so the product-of-lattices argument covers them unchanged.
            transferRelocIn = transferRelocIn.joinValues(other.transferRelocIn) { mine, theirs ->
                mine.mergeRows(theirs)
            },
            transferRelocOut = transferRelocOut.joinValues(other.transferRelocOut) { mine, theirs ->
                mine.mergeRows(theirs)
            },
            forgotten = joinForgotten(other),
        )

    /**
     * The fold the join of `this` and [other] carries: this ledger's own, since forgetting is one
     * writer's act and a fold is not a lattice.
     *
     * Throws [IllegalArgumentException], and so makes [piece] partial, in the two states a single
     * writer never produces (design §5.5, §10 invariant 2):
     * - [other] carries a fold that is not this ledger's own. A delta never carries one, so it is a
     *   second writer's, or a forgetting ledger's being adopted by one that never forgot. The one
     *   fold accepted is the receiver's own, so `a.piece(a)` is still `a`;
     * - one side carries a fold and the other names an edge it does not, at or below its
     *   generation floor: an edge the forgetting side may have forgotten, coming back.
     */
    private fun joinForgotten(other: EntitlementLedger): ForgottenEdges {
        if (forgotten.isEmpty() && other.forgotten.isEmpty()) return ForgottenEdges.NONE
        require(other.forgotten.isEmpty() || other.forgotten == forgotten) {
            "a ledger cannot take a record of forgotten edges that is not its own: forgetting is one writer's act"
        }
        requireNothingResurrected(other)
        other.requireNothingResurrected(this)
        return forgotten
    }

    /**
     * Throws unless every edge [other] names that this ledger does not is above this ledger's forgotten floor.
     *
     * "Names" is [namedEdges], gauges included: a seat's patch is a gauge and nothing else, so one
     * written before its edge was forgotten would otherwise bring the edge back as a gauge with no
     * record (#3911).
     */
    private fun requireNothingResurrected(other: EntitlementLedger) {
        val floor = forgotten.generationFloor
        if (floor < 0L || other === this) return
        for (e in other.namedEdges()) {
            val generation = generationOf(e) ?: continue
            require(generation > floor || mentions(e)) {
                "${e.value} is at generation $generation, at or below the forgotten floor $floor, and this ledger does not hold it: it may be an edge this ledger forgot"
            }
        }
    }

    /** These same seventeen components, carrying [index] as already built. */
    private fun withIndex(index: EdgeIndex): EntitlementLedger = EntitlementLedger(
        records, minted, issued, returned, leafSpent, rollupSpent, transfers, lifecycle,
        issuedRelocIn, leafRelocIn, leafRelocOut, rollupRelocIn, rollupRelocOut, gauges,
        transferRelocIn, transferRelocOut, forgotten, carried = index,
    )

    // ─────────────────────────────────────────────────────────────────────────
    // Effective counter reads — base ± relocation. Derived, never stored; the only
    // values the economics and diagnostics ever look at (see the class KDoc).
    // ─────────────────────────────────────────────────────────────────────────

    /** `issued(e)[r] + issuedRelocIn(e)[r]` — [r]'s effective issuance across [e]. */
    private fun effIssuedSlot(e: AttachmentId, r: ReplicaId): Long =
        checkedAdd(slot(issued, e, r), slot(issuedRelocIn, e, r))

    /** `leafSpent(e)[r] + leafRelocIn(e)[r] − leafRelocOut(e)[r]`. */
    private fun effLeafSpentSlot(e: AttachmentId, r: ReplicaId): Long =
        checkedSub(checkedAdd(slot(leafSpent, e, r), slot(leafRelocIn, e, r)), slot(leafRelocOut, e, r))

    /** The edge-wide (all-replica) effective issuance across [e]. */
    private fun effIssuedTotal(e: AttachmentId): Long =
        checkedAdd(counterValue(issued, e), counterValue(issuedRelocIn, e))

    /** The edge-wide effective leaf spend on [e] — the conservation-identity term. */
    private fun effLeafSpentTotal(e: AttachmentId): Long =
        checkedSub(checkedAdd(counterValue(leafSpent, e), counterValue(leafRelocIn, e)), counterValue(leafRelocOut, e))

    /** The edge-wide effective roll-up spend through [e]. */
    private fun effRollupSpentTotal(e: AttachmentId): Long =
        checkedSub(checkedAdd(counterValue(rollupSpent, e), counterValue(rollupRelocIn, e)), counterValue(rollupRelocOut, e))

    /**
     * The parent-facing [EdgeSummary] for [id], or `null` if the edge is entirely
     * unknown to this ledger. Reported at **effective** values (base ± relocation, see the
     * class KDoc), so an edge that received a re-homed generation reads the credit it now
     * carries and a drained one reads zero outstanding. `spent` is the total charged through
     * the edge — effective `leafSpent + rollupSpent`.
     */
    public fun edge(id: AttachmentId): EdgeSummary? {
        if (!isKnown(id)) return null
        return EdgeSummary(
            attachment = id,
            issued = effIssuedTotal(id),
            returned = counterValue(returned, id),
            spent = checkedAdd(effLeafSpentTotal(id), effRollupSpentTotal(id)),
        )
    }

    /**
     * Summaries of every **[Lifecycle.ACTIVE]** edge whose parent is [parent], in a
     * deterministic order (by [AttachmentId]). Non-active generations (prepared,
     * closing, retired) are excluded — this is the parent-facing scheduling view, and
     * only active edges are candidates. An edge counts if **any** record under its id
     * names [parent] *and* its lifecycle is active — divergent records are retained,
     * not collapsed, and their reconciliation is a later concern.
     */
    public fun activeChildren(parent: GroupId): List<EdgeSummary> =
        activeChildEdges(parent).mapNotNull { edge(it) }.toList()

    /**
     * The [Lifecycle.ACTIVE] child edges of [parent], in [AttachmentId] order: the only edges entitlement
     * can still be handed down ([delegate] refuses every other lifecycle). [activeChildren], which the
     * allocator descends through, and [isLeaf], which gates [spend] and a node's reserve, both read this
     * one sequence, so a group is never a leaf to one of them and a group to the other.
     */
    private fun activeChildEdges(parent: GroupId): Sequence<AttachmentId> =
        index.value.unretired[parent].orEmpty().asSequence().filter { lifecycleOf(it) == Lifecycle.ACTIVE }

    /**
     * The single [AttachmentRecord] for [id] — its parent, child and weight — or `null` if
     * [id] is unknown *or divergent* (two conflicting records under
     * one id, which a healthy ledger never has; see [validate]). The parent-facing read a
     * scheduler pairs with [edge]'s [EdgeSummary] to build a policy input.
     */
    public fun record(id: AttachmentId): AttachmentRecord? = recordOf(id)

    // ─────────────────────────────────────────────────────────────────────────
    // The virtual-time gauge (issue #1752) — the replicated seat register and the
    // read path over it. Absent ⇒ the edge reads from zero, exactly as an unseated
    // edge should.
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * [id]'s stored virtual-time [Gauge], or `null` when the edge carries none — either it has
     * never been seated, or this view is simply missing the patch that seated it. The two are
     * indistinguishable here **on purpose**: absence is the seat-bump predicate (see [Gauge]),
     * and it is a *local* read, so a peer that has not seen the seat may re-seat from its own
     * front. That is safe precisely because its bump folds its own observed issuance.
     */
    public fun gauge(id: AttachmentId): Gauge? = gauges[id]

    /** The edges that carry a [Gauge], for a check that has to visit every one. */
    internal fun gaugedEdges(): Set<AttachmentId> = gauges.keys

    /**
     * [id]'s **base** issuance — `Σ_r issued(id)[r]`, excluding relocation credit. This is the
     * [Gauge]'s fold axis: the read advances the gauge's position by `(baseIssuance − folded)`
     * units of the edge's own service. It is published so a consumer can relate a [gauge]'s
     * [Gauge.folded] to the issuance it has seen since, for diagnostics; [grossVirtualService] and
     * [virtualService] are the reads that interpret the register. [edge]'s [EdgeSummary.issued] is
     * the *effective* value, which deliberately is not this.
     */
    public fun baseIssuance(id: AttachmentId): Long = counterValue(issued, id)

    /**
     * [id]'s **gross** virtual service — the [Gauge]'s position advanced by `(baseIssued − folded)`
     * units, over `G · w`, or `baseIssued / w` when no gauge is stored, read on the edge's
     * 1/16-unit grid ([grossVirtualServiceAt], #3313, #3353). `null` if [id] is unknown
     * *or divergent* (no single record ⇒ no single weight to divide by).
     *
     * ## Base issuance, not effective (issue #1752, F2)
     *
     * The fold axis is the **base** `issued` counter — deliberately *not* `effIssued`, which adds
     * `issuedRelocIn`. A relocated magnitude is *economics*: it restores a re-homed child's
     * spendable holdings, and it must not also advance the child's virtual clock, because the
     * service it accounts for was already charged against the strand's own virtual time on the
     * dead generation. Reading it here would make a relocation-receiving edge appear to have
     * consumed its entire re-homed strand the instant it received it — permanent starvation sized
     * by the strand. It is also what makes the register **arrival-order independent**: a
     * `reconcileStranded` patch touches no term of this read, so it cannot matter whether it lands
     * before or after the edge is seated.
     *
     * A position past the edge's ceiling reads as the ceiling rather than throwing (#3313); a pick
     * reads the wide position instead, and orders it exactly. One below its floor, `−ceiling`, reads
     * as the floor (#3353): higher than it is, the penalty side.
     */
    @Deprecated("A Rational read sticks at the ceiling once nothing rebases (design §7.1); read grossVirtualServiceWide(id), a VirtualTime, instead.", ReplaceWith("grossVirtualServiceWide(id)"))
    public fun grossVirtualService(id: AttachmentId): Rational? =
        recordOf(id)?.let { grossVirtualService(id, it) }

    /**
     * [grossVirtualService] as a [VirtualTime], exact: never held at a ceiling, never thrown on how
     * far the edge has run (design §7.1). `null` if [id] is unknown or divergent.
     */
    public fun grossVirtualServiceWide(id: AttachmentId): VirtualTime? {
        val record = recordOf(id) ?: return null
        return VirtualTime.of(gauges[id].exactGrossTicksAt(counterValue(issued, id)), record.weight)
    }

    /**
     * [id]'s virtual service net of returns — `grossVirtualService − returned / w` (design §7.1's
     * `b + committedService / weight`, with the gauge supplying `b` and the fold). The raw position a pick reads, before the wake clamp ([rawTicksAt]),
     * computed wide and narrowed only here. `null` if [id] is unknown or divergent. Past the
     * ceiling it reads the ceiling, and below the floor the floor, as [grossVirtualService] does.
     */
    @Deprecated("A Rational read sticks at the ceiling once nothing rebases (design §7.1); read virtualServiceWide(id), a VirtualTime, instead.", ReplaceWith("virtualServiceWide(id)"))
    public fun virtualService(id: AttachmentId): Rational? {
        val record = recordOf(id) ?: return null
        return readVirtual(rawTicks(id, record), record.weight)
    }

    /**
     * [virtualService] as a [VirtualTime], exact: never held at a ceiling, never thrown on how far
     * the edge has run (design §7.1). `null` if [id] is unknown or divergent.
     */
    public fun virtualServiceWide(id: AttachmentId): VirtualTime? {
        val record = recordOf(id) ?: return null
        return VirtualTime.of(rawTicks(id, record), record.weight)
    }

    /** [id]'s raw position, wide ([rawTicksAt], #3353). */
    private fun rawTicks(id: AttachmentId, record: AttachmentRecord): Int128 =
        gauges[id].rawTicksAt(counterValue(issued, id), counterValue(returned, id))

    /** [grossVirtualService] once the edge's single record is in hand. */
    private fun grossVirtualService(id: AttachmentId, record: AttachmentRecord): Rational =
        gauges[id].grossVirtualServiceAt(counterValue(issued, id), record.weight)

    /**
     * Zero, for every parent. 0.7.5 kept an origin per parent, raised by a rebase. Nothing rebases
     * now and no ledger holds one (design §7.1, step B): a position is absolute, and a 0.7.5 ledger
     * is read with each origin translated into its children's positions. Kept because 0.7.5
     * published it.
     */
    @Deprecated("Positions have no origin since design §7.1 step B; this always reads zero.")
    @Suppress("UNUSED_PARAMETER")
    public fun origin(parent: GroupId): Int128 = Int128.ZERO

    /** This ledger in [LocalHeddleSnapshot] format 1's frozen shape, with no origins. */
    internal fun toFormat1(): LedgerFormat1 = LedgerFormat1(
        records, minted, issued, returned, leafSpent, rollupSpent, transfers, lifecycle,
        issuedRelocIn, leafRelocIn, leafRelocOut, rollupRelocIn, rollupRelocOut, gauges,
        transferRelocIn, transferRelocOut, parents = emptyMap(), forgotten = forgotten,
    )

    /**
     * The [Lifecycle] of [id], or `null` if [id] is entirely unknown to this ledger.
     * A known edge with no explicit register entry reads as [Lifecycle.ACTIVE] (the
     * H1b default); the transitions [prepare] / [activate] / [close] / [retire] write
     * the register explicitly.
     *
     * **This derived read is not the register value and is not monotone.** An observer
     * that has seen only a counter patch (e.g. `delegate`) but not the edge's `prepare`
     * reads the default [Lifecycle.ACTIVE]; when the lagging `prepare` (carrying
     * [Lifecycle.PREPARED]) later merges, the read *regresses* ACTIVE→PREPARED. The
     * stored register itself is a monotone max-register (a real promotion never regresses);
     * only the default-for-absent read is transient, and it self-heals once the edge's
     * own lifecycle entry has arrived. Do not treat a single derived read as authoritative
     * mid-convergence.
     */
    public fun lifecycle(id: AttachmentId): Lifecycle? = if (isKnown(id)) lifecycleOf(id) else null

    /** Whether [id] is mentioned by any component (records or any counter). */
    private fun isKnown(id: AttachmentId): Boolean =
        id in records || id in issued || id in returned || id in leafSpent || id in rollupSpent ||
            id in lifecycle || id in issuedRelocIn || id in leafRelocIn || id in leafRelocOut ||
            id in rollupRelocIn || id in rollupRelocOut || id in gauges

    /** The lifecycle of a **known** edge: the stored value, or [Lifecycle.ACTIVE] by default. */
    private fun lifecycleOf(id: AttachmentId): Lifecycle = lifecycle[id] ?: Lifecycle.ACTIVE

    /** True when [id] can still carry entitlement (active or draining) — used for lineage. */
    private fun isLiveEdge(id: AttachmentId): Boolean =
        lifecycleOf(id) == Lifecycle.ACTIVE || lifecycleOf(id) == Lifecycle.CLOSING

    // ─────────────────────────────────────────────────────────────────────────
    // Topology helpers (H1b treats every present, singleton-recorded edge as ACTIVE)
    // ─────────────────────────────────────────────────────────────────────────

    /** The single record for [id], or `null` if [id] is unknown *or divergent* (`size > 1`). */
    private fun recordOf(id: AttachmentId): AttachmentRecord? = records[id]?.singleOrNull()

    /**
     * The **live** edges from the root down to [group]'s inbound edge, in root→group
     * order (empty when [group] is the root). Only [Lifecycle.ACTIVE]/[Lifecycle.CLOSING]
     * edges count as a live path — a closing edge still drains, but prepared and retired
     * edges carry nothing. `null` signals the lineage is **quarantined** and no holdings
     * may be derived:
     *  - a divergent record on the path ([LedgerConflict.RecordDivergence]);
     *  - two live inbound edges into one group — the [LedgerConflict.DualActiveInbound]
     *    topology fork, now reported (§5.2, §10.11) — so delegation across either is refused;
     *  - a group whose only inbound edges are all prepared/retired (no live path to the
     *    root — e.g. mid-reparent, before the new generation activates);
     *  - a cycle ([LedgerConflict.LineageCycle]).
     *
     * Of those four, three are reported by [validate]; the **no-live-path** case deliberately
     * is not. It is the one quarantine that is a *normal* step of an honest reshape — the
     * window after the old generation retires and before the new one activates — so reporting
     * it would flag healthy traffic. It is the standing exception to §10.11's
     * quarantine ⟺ report correspondence, and it clears as soon as the new generation
     * activates.
     */
    private fun lineageEdges(group: GroupId): List<AttachmentId>? = walkLineage(group).edges

    /**
     * One root-ward walk of [group]'s live lineage — the shared implementation behind
     * [lineageEdges] and [validate]'s cycle report, so the two can never disagree about what
     * "quarantined" means.
     *
     * [LineageWalk.onCycle] is `true` only when the walk re-entered **[group] itself**, i.e.
     * [group] lies *on* a cycle rather than merely below one. A group below a cycle is
     * quarantined too, but listing it would flood the report with the entire subtree; each
     * loop member re-enters at its own starting point, so every cycle is reported exactly
     * once per member and never for a descendant.
     */
    private fun walkLineage(group: GroupId): LineageWalk {
        val edges = ArrayDeque<AttachmentId>()
        val seen = HashSet<GroupId>()
        var cur = group
        while (true) {
            if (!seen.add(cur)) return LineageWalk(edges = null, onCycle = cur == group) // cycle
            val inboundIds = index.value.inbound[cur].orEmpty()
            if (inboundIds.isEmpty()) break // reached the root
            val liveInbound = inboundIds.filter { isLiveEdge(it) }
            if (liveInbound.isEmpty()) return LineageWalk.QUARANTINED // no live path to the root
            if (liveInbound.size > 1) return LineageWalk.QUARANTINED // dual live inbound
            val id = liveInbound.single()
            val rec = recordOf(id) ?: return LineageWalk.QUARANTINED // divergent record on the lineage
            edges.addFirst(id)
            cur = rec.parent
        }
        return LineageWalk(edges = edges.toList(), onCycle = false)
    }

    /**
     * The child edges of [group] — every edge **any** of whose records names [group] as
     * parent, sorted. Uses `any` (matching [activeChildren]/[lineageEdges]), deliberately
     * *not* `singleOrNull`: were a child edge to go divergent (`size > 1`) and drop out of
     * this set, its `issued(c)[r] − returned(c)[r]` would stop being subtracted and the
     * parent's [holdings] would **inflate** — re-spendable authority manufactured from a
     * conflict. Keeping the divergent child in the subtraction converts that into safe
     * *deflation*: the authority is frozen, never created (a double-spend the sum-wise
     * check alone would miss).
     */
    private fun childEdges(group: GroupId): List<AttachmentId> = index.value.children[group].orEmpty()

    /**
     * True when [group] has no [Lifecycle.ACTIVE] child edge (design §5.2: "leaves have no active
     * outbound edges"). These are the only groups at which [spend] may charge service. Exactly
     * when this is false, [activeChildren] is non-empty and the allocator can hand [group]'s
     * holdings down. So no group's holdings are usable both ways, and this predicate never refuses
     * a group the allocator does not descend into. ([spend] can still refuse one for other reasons:
     * the root has no edge to charge, and a quarantined lineage holds nothing.)
     *
     * The case that decides the rule is a reload that turns a group into a lane. Its old child
     * edges close, and they stay closing while their open work drains, which can take as long as
     * that work runs. The lane must be chargeable **at once**, not when the last child retires: the
     * allocator hands nothing down a closing edge, so for the whole drain nothing else could use
     * what the lane holds. Charging it mid-drain is sound because [holdings] subtracts every
     * child's net inflow whatever its lifecycle, so the lane spends only what it holds, never what
     * is still out at a child. Each unit a child gives back becomes the lane's to spend.
     *
     * So a child edge in any lifecycle but ACTIVE does not count:
     *  - **CLOSING** — as above. Across peers it matters more still: a crashed peer strands its
     *    earmarks (§8.1), so a closing child may never drain at all.
     *  - **RETIRED** — the lane keeps its retired children's records for good, and must still be
     *    charged.
     *  - **PREPARED** — nothing crosses it yet, and a reverted add may leave it prepared for good.
     *
     * So a group stops being a leaf when its first child edge **activates**, not when the record
     * lands, and becomes one again when its last active child closes. The child edges [holdings]
     * subtracts are a different set: every child edge ever recorded, in any lifecycle.
     */
    public fun isLeaf(group: GroupId): Boolean = activeChildEdges(group).none()

    // ─────────────────────────────────────────────────────────────────────────
    // The edge index — derived, never stored (see [index])
    // ─────────────────────────────────────────────────────────────────────────

    /** Every parent any record under [e] names; more than one only for a divergent edge. */
    private fun parentsOf(e: AttachmentId): Set<GroupId> = records[e]?.mapTo(HashSet()) { it.parent }.orEmpty()

    /** Every child any record under [e] names. */
    private fun childGroupsOf(e: AttachmentId): Set<GroupId> = records[e]?.mapTo(HashSet()) { it.child }.orEmpty()

    private fun isRetired(e: AttachmentId): Boolean = lifecycle[e] == Lifecycle.RETIRED

    /**
     * `effIssued(e)[r] − returned(e)[r]` for every replica with a slot on [e], exact in 128 bits and
     * zero entries dropped: what a retired [e] contributes to its parents' fold.
     */
    private fun inflowOf(e: AttachmentId): Map<ReplicaId, Int128> {
        val replicas = HashSet<ReplicaId>()
        issued[e]?.replicas()?.let(replicas::addAll)
        issuedRelocIn[e]?.replicas()?.let(replicas::addAll)
        returned[e]?.replicas()?.let(replicas::addAll)
        val out = HashMap<ReplicaId, Int128>()
        for (r in replicas) {
            val v = WideSum()
            v.add(slot(issued, e, r))
            v.add(slot(issuedRelocIn, e, r))
            v.sub(slot(returned, e, r))
            val exact = v.toInt128()
            if (exact != Int128.ZERO) out[r] = exact
        }
        return out
    }

    /** The whole index, from scratch: one pass over `records`, then one over each parent's children. */
    private fun buildIndex(): EdgeIndex {
        val children = HashMap<GroupId, MutableList<AttachmentId>>()
        val inbound = HashMap<GroupId, MutableList<AttachmentId>>()
        for (e in records.keys) {
            for (p in parentsOf(e)) children.getOrPut(p) { ArrayList() }.add(e)
            for (c in childGroupsOf(e)) inbound.getOrPut(c) { ArrayList() }.add(e)
        }
        children.values.forEach { it.sort() }
        inbound.values.forEach { it.sort() }
        val unretired = HashMap<GroupId, List<AttachmentId>>()
        val folds = HashMap<GroupId, HashMap<ReplicaId, WideSum>>()
        for ((p, edges) in children) {
            val live = edges.filterNot(::isRetired)
            if (live.isNotEmpty()) unretired[p] = live
            for (e in edges) {
                if (!isRetired(e)) continue
                for ((r, v) in inflowOf(e)) folds.getOrPut(p) { HashMap() }.getOrPut(r) { WideSum() }.add(v)
            }
        }
        var top = GenerationTop.NONE
        for (e in allEdges()) top = top.plus(e)
        return EdgeIndex(children, inbound, unretired, folds.settle(emptyMap()), top)
    }

    /**
     * Whether [allEdges] holds [e], without building it: the same three sources, `records`,
     * `lifecycle` and [allEdgeCounters], so a counter family added there is seen here too. The
     * generation fold in [carryIndex] counts an edge once, when this first turns true; were the two
     * to disagree, an edge would be counted twice and the floor would skip its scan.
     */
    internal fun mentions(e: AttachmentId): Boolean =
        e in records || e in lifecycle || allEdgeCounters().any { e in it }

    /**
     * This joined state's index, derived from [base]'s built one. An edge [delta] does not name has
     * the same records, lifecycle and counters in the join as in [base], so only [delta]'s edges are
     * revisited, and only the groups they touch are copied. Every other entry is shared with
     * [base]'s index, and when nothing changed the index itself is.
     *
     * Records only grow and RETIRED is the top of a max-register, so an edge is only ever added
     * under a group and only ever leaves the non-retired list. A retired edge's counters can still
     * move (a relocation drains `returned` on a dead edge, a late patch lands), so its fold term is
     * taken out at [base]'s value and put back at the join's.
     */
    private fun carryIndex(base: EntitlementLedger, delta: EntitlementLedger): EdgeIndex {
        val from = base.index.value
        val touched = HashSet<AttachmentId>()
        touched.addAll(delta.records.keys)
        touched.addAll(delta.lifecycle.keys)
        touched.addAll(delta.issued.keys)
        touched.addAll(delta.issuedRelocIn.keys)
        touched.addAll(delta.returned.keys)

        val childAdds = HashMap<GroupId, MutableList<AttachmentId>>()
        val inboundAdds = HashMap<GroupId, MutableList<AttachmentId>>()
        val liveAdds = HashMap<GroupId, MutableList<AttachmentId>>()
        val liveRemoves = HashMap<GroupId, MutableSet<AttachmentId>>()
        val foldDeltas = HashMap<GroupId, HashMap<ReplicaId, WideSum>>()
        for (e in touched) {
            val oldParents = base.parentsOf(e)
            val newParents = parentsOf(e)
            for (p in newParents) if (p !in oldParents) childAdds.getOrPut(p) { ArrayList() }.add(e)
            val oldChildren = base.childGroupsOf(e)
            for (c in childGroupsOf(e)) if (c !in oldChildren) inboundAdds.getOrPut(c) { ArrayList() }.add(e)

            val wasRetired = base.isRetired(e)
            val nowRetired = isRetired(e)
            for (p in newParents) {
                val wasLive = p in oldParents && !wasRetired
                if (!nowRetired && !wasLive) liveAdds.getOrPut(p) { ArrayList() }.add(e)
                if (nowRetired && wasLive) liveRemoves.getOrPut(p) { HashSet() }.add(e)
            }
            if (wasRetired) {
                val old = base.inflowOf(e)
                for (p in oldParents) for ((r, v) in old) foldDeltas.getOrPut(p) { HashMap() }.getOrPut(r) { WideSum() }.sub(v)
            }
            if (nowRetired) {
                val now = inflowOf(e)
                for (p in newParents) for ((r, v) in now) foldDeltas.getOrPut(p) { HashMap() }.getOrPut(r) { WideSum() }.add(v)
            }
        }

        val children = from.children.withSortedAdds(childAdds)
        val inbound = from.inbound.withSortedAdds(inboundAdds)
        val unretired = if (liveAdds.isEmpty() && liveRemoves.isEmpty()) {
            from.unretired
        } else {
            HashMap(from.unretired).apply {
                for (p in liveAdds.keys + liveRemoves.keys) {
                    val removes = liveRemoves[p].orEmpty()
                    val kept = get(p).orEmpty().filterNot { it in removes }
                    val next = mergeSorted(kept, liveAdds[p].orEmpty())
                    if (next.isEmpty()) remove(p) else put(p, next)
                }
            }
        }
        val retiredOutflow = foldDeltas.settle(from.retiredOutflow)
        // An edge, once mentioned, is mentioned for good, so the top only ever takes in new edges:
        // a retire cannot lower it, and neither can anything else.
        var top = from.generationTop
        for (e in delta.allEdges()) if (!base.mentions(e)) top = top.plus(e)
        if (children === from.children && inbound === from.inbound && unretired === from.unretired &&
            retiredOutflow === from.retiredOutflow && top == from.generationTop
        ) {
            return from
        }
        return EdgeIndex(children, inbound, unretired, retiredOutflow, top)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // holdings — spendable authority, derived, never stored (design §4.2)
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * The units [r] may spend at [group], derived from the merged state:
     *
     * ```
     * holdings = creditIn + transferNet(f, r)
     *          − Σ_{c ∈ childEdges(group)} (issued(c)[r] − returned(c)[r])
     *          − leafSpent(f)[r]
     * ```
     *
     * where `f = inbound(group)`; `creditIn` is the sum of minted amounts held by
     * [r] **at [group] itself** when [group] has no inbound edge (a [MintRecord] names the root it
     * was minted at, so no other group's supply is creditable here — #1751), else
     * `effIssued(f)[r] − returned(f)[r]`. `effLeafSpent(f)[r]` is
     * subtracted **unconditionally** — no `isLeaf` test — which keeps conservation
     * topology-independent when a former leaf later gains a child (design fix 1). Both the
     * issuance and the leaf-spend terms read **effective** values (base ± relocation), so a
     * re-homed generation credits the child that now owns it.
     *
     * Every subtracted term reads a slot only [r] writes, so a peer's local
     * feasibility check is sound with zero coordination. If [group]'s lineage is
     * quarantined (see [lineageEdges]) this returns `0` — quarantine is transitive
     * down the path (design §4.6). May be negative (a real overspell net; see
     * [LedgerConflict.PersistentNegativeHoldings]).
     *
     * ## Retired children are folded, not skipped
     *
     * The child sum runs over every child edge [group] ever had, and a retired one stays in it: a
     * served child retires with `issued − returned = spent > 0`, and that spend left this group.
     * The non-retired children are summed here; the retired ones come pre-summed from the [index]'s
     * per-parent fold, so a group with fifty thousand retired children pays for none of them. The
     * children this ledger has forgotten come pre-summed too, from `forgotten`.
     *
     * The sum is kept in 128 bits and narrowed once, at the end. Wherever the old term-by-term
     * `checkedAdd`/`checkedSub` sum returned a value, this returns the same one. It now throws on
     * fewer states: a partial sum that leaves `Long` no longer throws, and neither does a retired
     * child's own term, which the fold keeps exactly. What still throws is a result that does not
     * fit a `Long`, and an overflow inside one of the other terms (the inbound credit, the transfer
     * net, a non-retired child's net inflow, the leaf spend). Never a silent wrap (§10.12).
     */
    public fun holdings(group: GroupId, r: ReplicaId): Long {
        val lineage = lineageEdges(group) ?: return 0L
        val f = lineage.lastOrNull()
        val pathKey = if (f == null) PathKey.ROOT else PathKey.of(f)
        val creditIn = if (f == null) mintedHeldBy(group, r) else netInflow(f, r)
        val idx = index.value
        val acc = WideSum()
        acc.add(creditIn)
        acc.add(transferNet(pathKey, r))
        for (c in idx.unretired[group].orEmpty()) acc.sub(netInflow(c, r))
        idx.retiredOutflow[group]?.get(r)?.let(acc::sub)
        forgotten.outflow[group]?.get(r)?.let(acc::sub)
        if (f != null) acc.sub(effLeafSpentSlot(f, r))
        return acc.toLongExact()
    }

    /**
     * [edge]'s effective issuance, `issued + issuedRelocIn` summed over every replica: one of the two
     * lifetime counters a pick may not carry past [LIFETIME_WATERMARK] (#3475). `0` for an edge
     * this ledger does not know.
     */
    internal fun effectiveIssuance(edge: AttachmentId): Long = effIssuedTotal(edge)

    /**
     * Every mint record credited to [r] at [root], summed: the root's minted supply, the other
     * lifetime counter (#3475). The sum over every epoch's record, not one epoch's, since
     * [holdings] at the root adds all of them.
     */
    internal fun mintedSupply(root: GroupId, r: ReplicaId): Long = mintedHeldBy(root, r)

    /** `effIssued(edge)[r] − returned(edge)[r]` — [r]'s net inflow across one edge. */
    private fun netInflow(edge: AttachmentId, r: ReplicaId): Long =
        checkedSub(effIssuedSlot(edge, r), slot(returned, edge, r))

    /**
     * Σ minted amounts credited to [r] **at [root]** — the `creditIn` of a group with no inbound
     * edge. Scoped by root (#1751): a mint bound to some other tree's root is not creditable here,
     * so a state carrying two bootstraps hands each root its own supply instead of both roots all
     * of it. See the class KDoc's one-root-per-ledger section.
     */
    private fun mintedHeldBy(root: GroupId, r: ReplicaId): Long =
        minted.values.fold(0L) { acc, m ->
            if (m.holder == r && m.root == root) checkedAdd(acc, m.amount) else acc
        }

    /**
     * `Σ_s effRow(pathKey, s, r) − Σ_t effRow(pathKey, r, t)` — [r]'s **effective** net transfer at
     * a path, base ± relocation exactly as the counter families read (see the class KDoc).
     */
    private fun transferNet(pathKey: PathKey, r: ReplicaId): Long {
        // `donorsAt`/`recipientsOf` each allocate a list and a set, and this runs O(groups ×
        // replicas) inside `holdings`. A key absent from all three matrices has neither donors nor
        // recipients, so the whole derivation below is zero by construction.
        if (transferMatrices().none { pathKey in it }) return 0L
        var inflow = 0L
        for (donor in donorsAt(pathKey)) inflow = checkedAdd(inflow, effRow(pathKey, donor, r))
        var outflow = 0L
        for (to in recipientsOf(pathKey, r)) outflow = checkedAdd(outflow, effRow(pathKey, r, to))
        return checkedSub(inflow, outflow)
    }

    /**
     * `transfers + transferRelocIn − transferRelocOut` at one `(path, donor, recipient)` cell — the
     * hand-off's effective magnitude. The stored components stay grow-only; only this falls, exactly
     * as `effLeafSpentSlot` does for spend.
     */
    private fun effRow(path: PathKey, donor: ReplicaId, recipient: ReplicaId): Long = checkedSub(
        checkedAdd(row(transfers, path, donor, recipient), row(transferRelocIn, path, donor, recipient)),
        row(transferRelocOut, path, donor, recipient),
    )

    private fun row(
        matrix: Map<PathKey, Map<ReplicaId, GCounter>>,
        path: PathKey,
        donor: ReplicaId,
        recipient: ReplicaId,
    ): Long = matrix[path]?.get(donor)?.count(recipient) ?: 0L

    /** Every replica holding a row at [path] in any of the three transfer matrices. */
    private fun donorsAt(path: PathKey): Set<ReplicaId> =
        transferMatrices().flatMapTo(HashSet()) { it[path]?.keys.orEmpty() }

    /** Every replica [donor] has ever credited at [path], across all three transfer matrices. */
    private fun recipientsOf(path: PathKey, donor: ReplicaId): Set<ReplicaId> =
        transferMatrices().flatMapTo(HashSet()) { it[path]?.get(donor)?.replicas().orEmpty() }

    /** The base matrix and its relocation pair, in one list. */
    private fun transferMatrices(): List<Map<PathKey, Map<ReplicaId, GCounter>>> =
        listOf(transfers, transferRelocIn, transferRelocOut)

    // ─────────────────────────────────────────────────────────────────────────
    // Mutators — house idiom: check feasibility on `this`, return Patch?/null. The
    // `null` (insufficient holdings on the actor's own complete state) is the SAFETY
    // gate. Each feasibility-consuming patch also carries a witness (design fix 2,
    // narrowed): the observed credit slots its holdings check read along the lineage,
    // plus a depth-1 backing of any donor who transferred into the actor — at their
    // absolute values (max-safe). This keeps `validate` (a diagnostic, not a gate)
    // from false-firing on the direct and single-hop BASE-transfer cases under partial
    // delivery; a multi-hop transfer-funded charge is an accepted transient, and so is
    // a carried hand-off at any depth — the witness copies `transfers` but not the
    // control-plane-owned `transferRelocIn` (#2594, and see `witness`'s KDoc).
    // ─────────────────────────────────────────────────────────────────────────

    // ─────────────────────────────────────────────────────────────────────────
    // Topology transitions — climb the lifecycle chain under strict generation-and-
    // drain discipline (design §5.1–5.3). Same house idiom: check on `this`, return a
    // Patch?/null. The register merges by max, so a promotion never regresses under any
    // merge order (closure dominance, §10.10).
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Introduce a new attachment generation: record [record] and mark its edge
     * [Lifecycle.PREPARED] (design §5.3 *create*). `null` if the edge id is **already
     * known** to this ledger — each generation is prepared exactly once; changing a
     * weight or parent mints a *new* id, never re-preparing an old one. No entitlement
     * may cross a prepared edge until [activate].
     *
     * Also `null` for an id in the topology grammar at or below the highest generation this
     * ledger has forgotten (design §5.5): it may be a forgotten one, and [piece] would throw on
     * the patch at its resurrection guard. The floor cannot tell a forgotten id from one this
     * ledger never held, so it refuses both, which costs nothing, since every id a diff or an
     * attach prepares is numbered above the floor.
     */
    public fun prepare(record: AttachmentRecord): Patch<EntitlementLedger>? {
        if (isKnown(record.id)) return null
        if (generationOf(record.id)?.let { it <= forgotten.generationFloor } == true) return null
        return Patch(
            of(
                records = mapOf(record.id to setOf(record)),
                lifecycle = mapOf(record.id to Lifecycle.PREPARED),
            ),
        )
    }

    /**
     * Promote [edge] to [Lifecycle.ACTIVE] — delegation across it is now admitted
     * (design §5.3). `null` if [edge] is unknown/divergent, or already
     * [Lifecycle.CLOSING]/[Lifecycle.RETIRED] (a closing edge cannot be resurrected —
     * closure dominance, §10.10). Idempotent from prepared/active.
     */
    public fun activate(edge: AttachmentId): Patch<EntitlementLedger>? {
        recordOf(edge) ?: return null
        if (lifecycleOf(edge) >= Lifecycle.CLOSING) return null
        return Patch(of(lifecycle = mapOf(edge to Lifecycle.ACTIVE)))
    }

    /**
     * Promote [edge] to [Lifecycle.CLOSING] — no new delegation is admitted, but spend
     * and release still drain it (design §5.3). `null` if [edge] is unknown/divergent,
     * or already [Lifecycle.RETIRED]. Idempotent from closing.
     */
    public fun close(edge: AttachmentId): Patch<EntitlementLedger>? {
        recordOf(edge) ?: return null
        if (lifecycleOf(edge) == Lifecycle.RETIRED) return null
        return Patch(of(lifecycle = mapOf(edge to Lifecycle.CLOSING)))
    }

    /**
     * Finalize a **drained** edge: promote [edge] to [Lifecycle.RETIRED] (design §5.3).
     * `null` unless [edge] is currently [Lifecycle.CLOSING] **and** fully drained
     * ([EdgeSummary.outstanding] `== 0`, i.e. every delegated unit has been returned or
     * spent). This is the drain gate: a retire is refused while entitlement is still
     * outstanding across the edge. Once retired, nothing crosses again and its history
     * stays queryable via [edge] forever.
     *
     * **An unused [Lifecycle.PREPARED] edge retires too** (#3198): one that carries no counter
     * slot and no [Gauge], the same test [forget] makes of a prepared edge. Nothing has crossed it,
     * and RETIRED is the top of the lifecycle register, so the join skips CLOSING. That is what
     * lets a caller abandon a prepared edge without closing it first: a CLOSING edge is live, so
     * the close would give its child a second live inbound edge
     * ([LedgerConflict.DualActiveInbound]) until the retire landed. A PREPARED edge that carries
     * history is refused, whatever it adds up to.
     *
     * The patch carries a **drain witness** — the edge's observed `issued`/`returned`/
     * `leafSpent`/`rollupSpent` counter slots at their absolute values (max-safe, same
     * house idiom as the feasibility mutators' [witness]). Retirement is causally after
     * the drain, but that causality crosses writer streams; without the witness a laggard
     * holding `{delegate, close, retire}` but not the draining `release`/`spend` patch
     * would compute `outstanding != 0` against RETIRED and false-fire
     * [LedgerConflict.ClosureViolation] on honest single-hop delivery. The witness ships
     * the drained counters alongside RETIRED so the retired-and-drained state travels as one.
     */
    public fun retire(edge: AttachmentId): Patch<EntitlementLedger>? {
        recordOf(edge) ?: return null
        when (lifecycleOf(edge)) {
            Lifecycle.CLOSING -> Unit
            Lifecycle.PREPARED -> if (carriesHistory(edge)) return null
            else -> return null
        }
        val summary = edge(edge) ?: return null
        if (summary.outstanding != 0L) return null
        val retired = of(lifecycle = mapOf(edge to Lifecycle.RETIRED))
        return Patch(retired.piece(drainWitness(edge)))
    }

    /**
     * Whether any counter slot or a [Gauge] names [edge]: what a PREPARED edge never carries
     * honestly, and what [retire] and [forget] both refuse one for.
     */
    private fun carriesHistory(edge: AttachmentId): Boolean = allEdgeCounters().any { edge in it } || edge in gauges

    /**
     * The counter slots of [edge] at their observed absolute values — the witness a
     * [retire] patch carries so its RETIRED marker never outruns the drain that justified
     * it. Absolute values are max-safe: re-delivery is absorbed idempotently.
     */
    private fun drainWitness(edge: AttachmentId): EntitlementLedger = of(
        issued = issued[edge]?.let { mapOf(edge to it) } ?: emptyMap(),
        returned = returned[edge]?.let { mapOf(edge to it) } ?: emptyMap(),
        leafSpent = leafSpent[edge]?.let { mapOf(edge to it) } ?: emptyMap(),
        rollupSpent = rollupSpent[edge]?.let { mapOf(edge to it) } ?: emptyMap(),
        // Any relocation already recorded on the edge travels with the drain: the witness is a
        // republish of *observed* values, so max-join absorbs it, and shipping the base without
        // its cancelling relocation would let a laggard read a spend the edge no longer carries.
        issuedRelocIn = issuedRelocIn[edge]?.let { mapOf(edge to it) } ?: emptyMap(),
        leafRelocIn = leafRelocIn[edge]?.let { mapOf(edge to it) } ?: emptyMap(),
        leafRelocOut = leafRelocOut[edge]?.let { mapOf(edge to it) } ?: emptyMap(),
        rollupRelocIn = rollupRelocIn[edge]?.let { mapOf(edge to it) } ?: emptyMap(),
        rollupRelocOut = rollupRelocOut[edge]?.let { mapOf(edge to it) } ?: emptyMap(),
        // The gauge travels with any republished base `issued`, always (#1752). This witness is
        // the one other place in the ledger that republishes an edge's base issuance, and a
        // republish that shipped counters without their checkpoint is *precisely* the patch-split
        // the negative control shows reintroducing F1's double count — a receiver would hold the
        // advanced counter against an absent gauge and its next seat bump would count the service
        // twice. Harmless today only because a witnessed edge is RETIRED and so never a scheduling
        // candidate; co-carrying it costs one line and does not depend on that staying true.
        gauges = gauges[edge]?.let { mapOf(edge to it) } ?: emptyMap(),
    )

    /**
     * [edge]'s drain witness — its counter slots at their observed absolute values — read from **this**
     * (the proposer's) state so the **H5 control plane** can carry it in a governed [Retire] command.
     * Governed retire applies against a topology-only projection whose counters are empty, so without
     * this the published RETIRED patch would carry no witness and a laggard that received RETIRED before
     * the draining `release`/`spend` deltas would transiently false-fire [LedgerConflict.ClosureViolation].
     * Carrying the proposer's observed witness ships the drained counters alongside RETIRED (§5.1, §10.10).
     * [HeddleInternalApi] — control-plane support.
     */
    @HeddleInternalApi
    public fun drainWitnessFor(edge: AttachmentId): EntitlementLedger = drainWitness(edge)

    /**
     * The **§4 generation-move**: drain each fenced retired edge in [finals] and re-home everything it
     * carried — net inflow *and* already-charged service — onto the child's live inbound [liveEdge]
     * (relocation design §4, issue #1665 slice 3 / #1693). This is the conserving recovery for the
     * advisory-retire race, and it is **pure**: acked finals in, patch out.
     *
     * ## Why the child needs its FULL net inflow re-homed
     *
     * When a gossip-lagged peer retires an edge whose `delegate` it had not yet merged, the edge is
     * RETIRED with `outstanding != 0` and its budget is stranded on a generation no longer on the live
     * lineage (`GovernedHeddleNode.retire`). Once the child is legally reparented onto a fresh inbound
     * edge with `issued = 0`, [holdings] at the child derive **permanently negative** — a persistent
     * [LedgerConflict.PersistentNegativeHoldings] / [LedgerConflict.PerEdgeSafety] with zero real
     * overspend. `release` refuses a retired edge, so the data plane cannot recover it.
     *
     * The child's holdings under the old edge `s` were credited by its **full net inflow**
     * `n = effIssued(s)[r] − returned(s)[r]` — *not* its `outstanding` (which nets out `spent(s)`). So
     * making the child whole means re-homing `n`, and relocating the `sp = effLeafSpent + effRollupSpent`
     * that rode with it so `s` stays per-edge-safe.
     *
     * ## The patch, per fenced edge `s` and replica `r`
     *
     * ```
     * returned(s)[r]        → iss           # drain: netInflow(s)[r] → 0, outstanding(s) → 0
     * issued/leafSpent/rollupSpent(s)[r] → the acked finals   # republished (observer completeness, §6.4)
     * leafRelocOut(s)[r]    += lsp          leafRelocIn(t)[r]   += lsp
     * rollupRelocOut(s)[r]  += rsp          rollupRelocIn(t)[r] += rsp
     * issuedRelocIn(t)[r]   += n            # NEVER the live edge's base `issued` slot (#1691)
     * transferRelocOut(key(s))[r][to] += x  transferRelocIn(key(t))[r][to] += x   # the hand-offs
     * ```
     *
     * Every move sends equal and opposite relocation credits, so `Σ effLeafSpent` — the conservation
     * term — is invariant; the net-inflow half telescopes (the parent's subtraction of `netInflow(s)`
     * drops by `n` exactly as the child's `creditIn` rises by `n`). `mintedTotal` is untouched.
     *
     * ## The two inputs, and why neither is read from a gossip view
     *
     *  - **[finals]** — per fenced edge, each replica's log-recorded [SlotFinals] from its
     *    `ControlCommand.QuiesceAck`. Base slots are single-writer, and the acking replica has
     *    marked the edge locally unwritable, so these values are *final* and consensus-recorded.
     *  - **`this`** — the control plane's own accumulated relocation state (`FenceState.relocations`).
     *    The relocation families and a fenced edge's base slots are control-plane-owned exclusively
     *    (§6.3), so `this` holds their true values with no data-plane read at all.
     *
     * Both are functions of the committed log prefix, so **every peer derives the identical patch**
     * (Raft §5.4.3). That is what closes the Wall-A magnitude residual #1669 documented and what
     * removes §12.3's magnitude-freshness residual: a second move onto one live edge accumulates on
     * `this` rather than max-colliding with the first.
     *
     * ## The two callers that are not the control plane
     *
     * Neither derives a patch another peer must match, which is why neither needs a log.
     *
     *  - **A single writer** (`LocalHeddle`'s `Reconcile` step, `reconcileLocally`) reads [finals]
     *    and `this` off the ledger it alone writes, so they are final by construction.
     *  - **A static peer repairing its own row** (`HeddleNode.reconcileOwn` in `:kuilt-heddle`)
     *    passes [finals] holding **only itself**, and `this` is its own converged ledger. Every slot
     *    the patch reads or writes is then keyed by that replica — its base slots on each fenced
     *    edge, and its relocation slots there and on [liveEdge] — and on a static node that replica
     *    is their only writer, having marked the edge locally unwritable. So each peer's move touches
     *    a row no other peer's move touches, and the moves join cleanly in any order.
     *
     * ## …and why the hand-offs are part of it (#2366 / #2377)
     *
     * `transfers` is keyed by `PathKey.of(edge)` — the **generation's** id, not the child group — so
     * a move that carried only the counter families left the rows on the dead key where [holdings]
     * no longer reads them, silently reassigning a recipient's entitlement to the donor with
     * conservation intact and [validate] otherwise empty. The three terms of a pocket travel
     * together or the pocket is wrong.
     *
     * The magnitudes arrive the same way the counters' do — **through [finals]**, in
     * [SlotFinals.transfers], never off a gossip view. `transfers[key(s)][donor]` is single-writer
     * at `donor` and a retired `s` is no longer any group's live inbound, so [transfer] can never
     * write that key again: the row is frozen at barrier time at its own writer, which is exactly
     * what makes it declarable. That is also what puts the carry on the H5 control-plane path, whose
     * receiver (`FenceState.relocations`) is log-pure and holds no data-plane row at all.
     *
     * The carry is **not** a key move into `transfers[key(t)]` — that slot belongs to the donor and
     * ordinary [transfer] writes it concurrently, so two writers on one max-joined slot would erase
     * a side (#1691). It lands in the control-plane-owned `transferRelocIn` and is cancelled on the
     * dead key by `transferRelocOut`, the same equal-and-opposite pair the spend families use. The
     * `Out` half is what makes a second `Reconcile` carry **nothing**: a double-move is exactly as
     * sum-preserving as an abandonment, so conservation can never be what rejects one.
     *
     * ## Preconditions, checked per replica against the acked finals
     *
     *  - `n ≥ 0` — a replica that has **returned more than it was issued** on `s` cannot be drained,
     *    because the drain writes `returned(s)[r] := effIssued(s)[r]` and that slot is grow-only.
     *    Out of scope ⇒ [Relocation.Refused] (PR #1669 `break4`).
     *  - `cover ≥ charge`, where `cover = Σ (n + tn)` and `charge = Σ sp` over this replica's fenced
     *    edges — `tn` being its still-uncarried net transfer there. Cover counts the **whole** inbound
     *    half deliberately: a recipient that spent transferred credit has issuance nowhere, so a
     *    cover of `n` alone refused it for a shortfall that was never real.
     *  - `lsp ≥ 0`, `rsp ≥ 0` — an acked base below what has already been relocated out is
     *    protocol-impossible, so it fails closed rather than moving a negative quantity.
     *  - **every donor of a still-uncancelled carried row acked.** A row an earlier move carried
     *    onto this key lives in `transferRelocIn` — control-plane state on `this`, on no ack — so
     *    a donor whose only mark here is such a row is invisible to the enumeration above. Moving
     *    the rest of the key while it stays behind reassigns its recipients' credit to the donor
     *    upstream of it, which is #2366 one hop up, and it survives a departure because the fence
     *    quantifies over the enrolled roster.
     *
     *    Carrying it instead is not open, and **not** because "a peer that never acked has promised
     *    nothing" — that is true of a *base* row and false of this one, which is
     *    control-plane-authored and already committed to the log. It is this PR's own thesis one
     *    hop over: a pocket is `netInflow + transferNet − effLeafSpent`, and the covering
     *    `netInflow`/spend terms of *this* donor arrive only in *this* donor's ack, which is
     *    absent. Carrying the transfer term alone would move the hand-off onto the live key while
     *    the funding that makes it legitimate stays on the dead one — one pocket split across two
     *    generations, which is exactly the failure the whole carry exists to prevent. Three terms
     *    together or none; the transfer term is not exempt from the rule it motivated.
     *    ⇒ [Relocation.Refused], on a state [validate] now also reports as
     *    [LedgerConflict.OrphanedTransferPath]. Scoped to the **carried** residual
     *    (`transferRelocIn − transferRelocOut > 0`) so a drained carried row does not re-refuse —
     *    see [unackedCarriedDonors] for why §5.4 (iii) does not actually rest on that scoping.
     *
     * The live edge needs **no** data-plane read: the move adds `sp` to `t`'s effective spend and
     * `n ≥ sp` to its effective issuance, so per-edge safety on `t` survives by increment.
     *
     * `Relocation.Nothing` when every fenced edge is already drained — `n = 0`, `sp = 0` **and** no
     * row left to carry. The deterministic idempotence guard of §5.4 (iii): a second `Reconcile` for
     * one child moves nothing. All three halves matter; a strand whose counters closed at zero can
     * still owe a hand-off, and that is precisely the state #2366 abandoned.
     *
     * A replica that authored slots on `s` but is **absent from [finals]** (never acked) is left
     * untouched: its strand stays stranded on the same terms as a crashed peer's holdings
     * (`heddle-design.md` §8.1). Draining a slot whose owner never promised is precisely the
     * fabricate-beyond-owner violation the fence exists to prevent.
     *
     * [HeddleInternalApi] — the governed caller is `HeddleControlPlane`'s apply loop, which alone holds
     * log-pure inputs; the single-writer and own-row callers above hold inputs no other writer moves.
     */
    @HeddleInternalApi
    public fun relocationPatch(
        liveEdge: AttachmentId,
        finals: Map<AttachmentId, Map<ReplicaId, SlotFinals>>,
    ): Relocation {
        // ── pass 0: what each fenced edge's hand-offs still owe. A row is declared by its own donor
        // in that donor's ack (`SlotFinals.transfers`, #2377) and cancelled on the dead key by
        // `transferRelocOut`, so what is left to carry is `declared − alreadyOut` — the exact shape
        // `lsp`/`rsp` take below, and what makes a second Reconcile carry nothing (§5.4 iii).
        val pending = ArrayList<PendingRow>()
        for ((s, perReplica) in finals.entries.sortedBy { it.key }) {
            val deadPath = PathKey.of(s)
            // Donors are enumerated from the acks, so a donor whose *only* mark on this key is a
            // row an EARLIER move carried there — control-plane state on `this`, present on no ack
            // — is invisible to the loop below. Left that way it is not merely skipped: the rows
            // that ARE carried move the recipients they credit onto the live key while this one
            // stays behind, so the hand-off's beneficiary silently loses its credit to the donor
            // upstream of it. That is the #2366 defect one hop up, and it survives a departure
            // because production quantifies the fence over the enrolled roster.
            //
            // Carrying it anyway is not the remedy, and the reason is NOT "an unacked peer promised
            // nothing" — this row is control-plane-authored and already committed, so the promise
            // was made. It is that a pocket is three terms, and only one of them is here: the
            // donor's covering `netInflow` and already-charged spend on this edge travel in the
            // donor's own ack, which is missing. Move the hand-off alone and the pocket is split
            // across two generations — the credit on the live key, the funding on the dead one.
            // So refuse — loudly, and on a state `validate` now also reports (see
            // [orphanedTransferPaths]) — rather than move a fraction of the key.
            val unacked = unackedCarriedDonors(deadPath, perReplica.keys)
            if (unacked.isNotEmpty()) {
                return Relocation.Refused(
                    "relocate refused: ${unacked.joinToString { it.value }} still carr" +
                        "${if (unacked.size == 1) "ies" else "y"} an uncancelled hand-off at " +
                        "${deadPath.value} from an earlier move but did not ack the fence there — " +
                        "moving the rest of the key would reassign the recipients' credit",
                )
            }
            for ((donor, acked) in perReplica.entries.sortedBy { it.key }) {
                // §12.1 again, for rows: the ack declares what the DATA plane wrote, but `s` may
                // itself have received an earlier carry, and that credit lives in `transferRelocIn`
                // — control-plane-authored, so it is on `this` and on no ack. Reading the base alone
                // under-declares it and strands the row one generation back, exactly as reading
                // `acked.issued` instead of `effIssued(s)` would under-drain the counter.
                val recipients = (acked.transfers.keys + transferRelocIn[deadPath]?.get(donor)?.replicas().orEmpty())
                for (to in recipients.sortedBy { it.value }) {
                    val declared = checkedAdd(
                        acked.transfers[to] ?: 0L,
                        row(transferRelocIn, deadPath, donor, to),
                    )
                    val move = checkedSub(declared, row(transferRelocOut, deadPath, donor, to))
                    // `≤ 0` is the drained case, not an error: a re-ack may only ever raise a
                    // declared final (SlotFinals.join), so an already-carried row reads exactly 0.
                    if (move > 0L) pending += PendingRow(s, donor, to, move)
                }
            }
        }
        val transferNetOnStrand = HashMap<Pair<AttachmentId, ReplicaId>, Long>()
        for (p in pending) {
            transferNetOnStrand[p.edge to p.to] = checkedAdd(transferNetOnStrand[p.edge to p.to] ?: 0L, p.amount)
            transferNetOnStrand[p.edge to p.donor] =
                checkedSub(transferNetOnStrand[p.edge to p.donor] ?: 0L, p.amount)
        }

        // ── pass 1: derive every fenced slot, and total each replica's cover and charge.
        val drainable = ArrayList<DrainedSlot>()
        val coverByReplica = HashMap<ReplicaId, Long>()
        val chargeByReplica = HashMap<ReplicaId, Long>()

        for ((s, perReplica) in finals.entries.sortedBy { it.key }) {
            for ((r, acked) in perReplica.entries.sortedBy { it.key }) {
                val tn = transferNetOnStrand[s to r] ?: 0L
                val relIssIn = slot(issuedRelocIn, s, r)
                val relLeafIn = slot(leafRelocIn, s, r)
                val relLeafOut = slot(leafRelocOut, s, r)
                val relRollIn = slot(rollupRelocIn, s, r)
                val relRollOut = slot(rollupRelocOut, s, r)
                // §12.1: the drain target is effIssued(s)[r], not the base — s may itself have
                // received an earlier relocation, and draining against the base under-drains it.
                val iss = checkedAdd(acked.issued, relIssIn)
                // The control plane may already have drained this slot; max keeps the join honest.
                val ret = maxOf(acked.returned, slot(returned, s, r))
                val lsp = checkedSub(checkedAdd(acked.leafSpent, relLeafIn), relLeafOut)
                val rsp = checkedSub(checkedAdd(acked.rollupSpent, relRollIn), relRollOut)
                if (lsp < 0L || rsp < 0L) {
                    return Relocation.Refused(
                        "relocate refused: effective spend on ${s.value} for ${r.value} is negative " +
                            "(leaf=$lsp, rollup=$rsp) — an acked base below what was already relocated out",
                    )
                }
                val n = checkedSub(iss, ret)
                val sp = checkedAdd(lsp, rsp)
                if (n < 0L) {
                    return Relocation.Refused(
                        "relocate refused: ${r.value} is net-negative on ${s.value} (n=$n) — it returned " +
                            "more than it was issued, so the drain would have to LOWER a grow-only " +
                            "`returned` slot (out of scope)",
                    )
                }
                // Cover is the WHOLE inbound half — net inflow plus the hand-offs the strand still
                // carries — because that is what the move re-homes. Counting `n` alone refused every
                // recipient who spent transferred credit: it has issuance nowhere, by construction.
                coverByReplica[r] = checkedAdd(coverByReplica[r] ?: 0L, checkedAdd(n, tn))
                chargeByReplica[r] = checkedAdd(chargeByReplica[r] ?: 0L, sp)
                if (n == 0L && sp == 0L) continue // no counter slot to drain (a pure recipient)
                drainable += DrainedSlot(
                    edge = s,
                    replica = r,
                    acked = acked,
                    relIssIn = relIssIn,
                    relLeafIn = relLeafIn,
                    relRollIn = relRollIn,
                    relLeafOut = relLeafOut,
                    relRollOut = relRollOut,
                    iss = iss,
                    n = n,
                    lsp = lsp,
                    rsp = rsp,
                )
            }
        }
        // A strand with nothing left in its counters AND nothing left in its rows is already drained
        // (§5.4 iii). Both halves matter: a strand whose counters closed at zero can still owe a
        // hand-off, and that is exactly the state #2366 used to abandon.
        if (drainable.isEmpty() && pending.isEmpty()) return Relocation.Nothing

        // ── the `n ≥ sp` precondition, quantified per (child, replica) over the WHOLE derivation
        // rather than per edge (#1895). The re-home lands a charge on the live edge at charge time
        // but its covering issuance only arrives with this very Reconcile, so if that edge is itself
        // fenced before the recovery runs it reads spend-with-no-cover and a per-edge test refused
        // the whole child forever. The cover is genuinely there — on the sibling fenced edge the
        // entitlement came from before the re-home split charge from credit — so the honest question
        // is whether this replica's fenced edges TOGETHER cover what was charged through them.
        //
        // Aggregated per replica and NEVER across replicas: entitlement is per-replica, so funding
        // one replica's spend from another's surplus would be a real conservation break, not a fix.
        for (r in chargeByReplica.keys.sortedBy { it.value }) {
            val charge = chargeByReplica.getValue(r)
            // getValue, not `?: 0L`: the two maps are written in lockstep under the same key two
            // statements apart, so their key sets are identical by construction. A silent zero here
            // would refuse undiagnosably if that ever stopped being true.
            val cover = coverByReplica.getValue(r)
            if (cover < charge) {
                return Relocation.Refused(
                    "relocate refused: ${r.value}'s fenced edges cannot cover what was charged " +
                        "through them (cover=$cover < spent=$charge)",
                )
            }
        }

        // ── pass 2: drain each fenced slot, and accumulate the live edge's credit.
        val drain = EdgePatchBuilder()
        val creditIssued = HashMap<ReplicaId, Long>()
        val creditLeaf = HashMap<ReplicaId, Long>()
        val creditRollup = HashMap<ReplicaId, Long>()
        for (d in drainable) {
            // ── the fenced edge: drain it, and republish every premise of that conclusion so no
            // observer can hold `relocOut` without the base it cancels (§6.4 / §5.3 proviso).
            drain.put(CounterFamily.RETURNED, d.edge, d.replica, d.iss)
            drain.put(CounterFamily.ISSUED, d.edge, d.replica, d.acked.issued)
            drain.put(CounterFamily.LEAF_SPENT, d.edge, d.replica, d.acked.leafSpent)
            drain.put(CounterFamily.ROLLUP_SPENT, d.edge, d.replica, d.acked.rollupSpent)
            drain.put(CounterFamily.ISSUED_RELOC_IN, d.edge, d.replica, d.relIssIn)
            drain.put(CounterFamily.LEAF_RELOC_IN, d.edge, d.replica, d.relLeafIn)
            drain.put(CounterFamily.ROLLUP_RELOC_IN, d.edge, d.replica, d.relRollIn)
            drain.put(CounterFamily.LEAF_RELOC_OUT, d.edge, d.replica, checkedAdd(d.relLeafOut, d.lsp))
            drain.put(CounterFamily.ROLLUP_RELOC_OUT, d.edge, d.replica, checkedAdd(d.relRollOut, d.rsp))

            // ── the live edge: accumulate across every fenced edge in THIS move before adding
            // the standing control-plane total, so two edges re-homing onto one `t` sum.
            creditIssued[d.replica] = checkedAdd(creditIssued[d.replica] ?: 0L, d.n)
            creditLeaf[d.replica] = checkedAdd(creditLeaf[d.replica] ?: 0L, d.lsp)
            creditRollup[d.replica] = checkedAdd(creditRollup[d.replica] ?: 0L, d.rsp)
        }

        for ((r, add) in creditIssued) {
            drain.put(CounterFamily.ISSUED_RELOC_IN, liveEdge, r, checkedAdd(slot(issuedRelocIn, liveEdge, r), add))
        }
        for ((r, add) in creditLeaf) {
            drain.put(CounterFamily.LEAF_RELOC_IN, liveEdge, r, checkedAdd(slot(leafRelocIn, liveEdge, r), add))
        }
        for ((r, add) in creditRollup) {
            drain.put(CounterFamily.ROLLUP_RELOC_IN, liveEdge, r, checkedAdd(slot(rollupRelocIn, liveEdge, r), add))
        }

        // ── the hand-offs: cancel each row on the dead key and re-open it on the live one, the same
        // equal-and-opposite pair the spend families use. NOT a key move into `transfers[t]` — that
        // slot is the donor's own, written concurrently by ordinary `transfer`, and two writers on one
        // max-joined slot silently erase a side (#1691). `transferRelocIn` is control-plane-owned, so
        // the carry accumulates onto the standing total instead of colliding with a data-plane write.
        val carried = HashMap<Pair<ReplicaId, ReplicaId>, Long>()
        for (p in pending) {
            val deadPath = PathKey.of(p.edge)
            drain.putRow(
                TransferRelocation.OUT,
                deadPath,
                p.donor,
                p.to,
                checkedAdd(row(transferRelocOut, deadPath, p.donor, p.to), p.amount),
            )
            carried[p.donor to p.to] = checkedAdd(carried[p.donor to p.to] ?: 0L, p.amount)
        }
        val livePath = PathKey.of(liveEdge)
        for ((pair, add) in carried) {
            val (donor, to) = pair
            drain.putRow(
                TransferRelocation.IN,
                livePath,
                donor,
                to,
                checkedAdd(row(transferRelocIn, livePath, donor, to), add),
            )
        }
        return Relocation.Moved(drain.build())
    }

    /**
     * The donors holding a **still-uncancelled** carried row at [deadPath] that are absent from
     * [acked] — the fence's blind spot, and a refusal condition for [relocationPatch].
     *
     * Scoped to the **carried** residual, `transferRelocIn − transferRelocOut`, and to that alone:
     * a donor whose carried rows a previous move already cancelled owes nothing here. The base
     * matrix is deliberately not consulted — an unacked donor's *base* row is the documented
     * left-untouched case, already reported by [LedgerConflict.OrphanedTransferPath] because the
     * key it sits on is in `transfers`. Reading it here instead ([effRow], which is
     * `transfers + In − Out`) would spell a rule nobody would write down: *refuse on an unacked
     * base row iff this donor once held a carried row at this key.*
     *
     * ## What actually protects §5.4 (iii) is ack monotonicity, not this residual
     *
     * Stated plainly because the earlier spelling credited the residual for it, and a future reader
     * would have preserved the clause for a reason that was never true. On the **production**
     * receiver the residual is inert — provably, twice over:
     *
     *  - `FenceState.acks` only ever grows (`FenceState.acked` adds and joins; nothing removes), and
     *    a non-zero `transferRelocOut` at `(deadPath, donor)` can only have been written by an
     *    earlier [relocationPatch] whose `finals[deadPath]` contained `donor`. So `Out > 0` implies
     *    the donor acked, and acked-ness is forever: `donor !in acked` already implies `Out == 0`,
     *    which makes `In − Out > 0` true for every donor the enumeration reaches.
     *  - The production receiver is `FenceState.relocations`, which accumulates only control-plane
     *    patches, so its `transfers` is empty there in any case.
     *
     * So the second `Reconcile` of a re-homed strand cannot re-refuse whatever this clause says, and
     * the arm's non-vacuity has to be pinned on an arm where exactly one of the two predicates is
     * false — see `EntitlementLedgerReconcileTest`.
     *
     * The residual is nonetheless **kept** rather than deleted, for a reason that survives that
     * proof: it makes the refusal a statement about the state on this receiver, decidable from the
     * three matrices in this file, instead of resting on a monotonicity invariant of a collaborator
     * (`FenceState`) that nothing here reds on. [relocationPatch] is `internal` and its [acked] set
     * is supplied by the caller, so a receiver that is not a monotone `FenceState` — every direct
     * caller in the suite, and any future one — still gets the narrow rule rather than a refusal on
     * a row that owes nothing.
     */
    private fun unackedCarriedDonors(deadPath: PathKey, acked: Set<ReplicaId>): List<ReplicaId> =
        transferRelocIn[deadPath]?.keys.orEmpty()
            .filter { donor -> donor !in acked && carriedResidualTotal(deadPath, donor) > 0L }
            .sortedBy { it.value }

    /**
     * `transferRelocIn − transferRelocOut` at one `(path, donor, recipient)` cell — what an earlier
     * move carried onto this key and a later one has not yet cancelled. Deliberately **not**
     * [effRow]: the base row is not part of this question (see [unackedCarriedDonors]).
     */
    private fun carriedResidual(path: PathKey, donor: ReplicaId, recipient: ReplicaId): Long = checkedSub(
        row(transferRelocIn, path, donor, recipient),
        row(transferRelocOut, path, donor, recipient),
    )

    /**
     * [donor]'s still-uncancelled carried total at [path], summed over its recipients — the quantity
     * [unackedCarriedDonors] refuses on and the one [LedgerConflict.FrozenCarriedHandoff] reports.
     *
     * Read by **both** so the report cannot drift from the refusal it explains: an operator who sees
     * this arm and an operator who reads a `Relocation.Refused.reason` are being told about the same
     * rows. The two still differ in what they quantify over — the refusal filters by ackedness, which
     * is the caller's fence state and not derivable here, and the report filters by key liveness,
     * which the refusal's caller already knows because it fenced the key.
     *
     * Only the **positive** cells count, which is what makes it exactly the old `any { … > 0L }`
     * predicate rather than a net. A negative cell is a `transferRelocOut` observed without the
     * `transferRelocIn` it cancels — an observer-completeness break (§6.4) that
     * [LedgerConflict.NegativeEffectiveSpend]'s sibling reasoning already covers — and netting it
     * against a live positive one elsewhere would let an incomplete delivery silently retire a real
     * refusal.
     */
    private fun carriedResidualTotal(path: PathKey, donor: ReplicaId): Long =
        recipientsOf(path, donor).fold(0L) { acc, to ->
            checkedAdd(acc, maxOf(0L, carriedResidual(path, donor, to)))
        }

    /**
     * The **base** slots of [edge], by replica — the shape a `ControlCommand.QuiesceAck`
     * declares. Read on the acking peer's own complete state (for its own slot) at the moment it
     * marks [edge] locally unwritable, or over every replica for a test that models a converged view.
     * `internal` — barrier + test support.
     *
     * Production quantifies the fence over the **enrolled roster**, not over this set, so a donor
     * whose only mark on the strand is a transfer row still acks there. This converged-view spelling
     * enumerates transfer donors explicitly for the same reason (see [replicasOnEdge]): a model of
     * the fence that dropped them would under-declare exactly the rows #2366 is about.
     */
    internal fun baseFinalsOn(edge: AttachmentId): Map<ReplicaId, SlotFinals> =
        replicasOnEdge(edge).associateWith { r -> baseFinalsOn(edge, r) }

    /** [r]'s own base slots on [edge] — its `ControlCommand.QuiesceAck` payload. */
    @HeddleInternalApi
    public fun baseFinalsOn(edge: AttachmentId, r: ReplicaId): SlotFinals = SlotFinals(
        issued = slot(issued, edge, r),
        returned = slot(returned, edge, r),
        leafSpent = slot(leafSpent, edge, r),
        rollupSpent = slot(rollupSpent, edge, r),
        // The BASE row only: `transferRelocIn`/`Out` are control-plane-authored, and the ack declares
        // what the DATA plane wrote. Folding a relocation back in here would re-declare the control
        // plane's own carry as a fresh data-plane fact and move it a second time.
        transfers = transfers[PathKey.of(edge)]?.get(r)
            ?.let { row -> row.replicas().associateWith { to -> row.count(to) } }
            .orEmpty(),
    )

    /**
     * The replicas that authored any counter slot on [edge] — base or relocation — **plus** the
     * donors holding a transfer row at its path key.
     *
     * The second half is not a nicety: a peer whose entire stake in the strand is a hand-off it
     * *made* has authored no counter slot there at all (its own funding may itself have arrived by
     * transfer), so a purely slot-walking enumeration cannot see it. That is the same blind spot
     * `LedgerConflict.OrphanedTransferPath` had to enumerate around, reached from the other side.
     */
    private fun replicasOnEdge(edge: AttachmentId): Set<ReplicaId> {
        val out = HashSet<ReplicaId>()
        for (counters in allEdgeCounters()) {
            counters[edge]?.let { out += it.replicas() }
        }
        out += transfers[PathKey.of(edge)]?.keys.orEmpty()
        // …and a donor whose row at this key arrived by an EARLIER carry, which is in the relocation
        // matrix rather than the base one. Production quantifies the fence over the enrolled roster
        // and so reaches it anyway; this spelling has to reach it explicitly or a second hop drops
        // the row one generation back.
        out += transferRelocIn[PathKey.of(edge)]?.keys.orEmpty()
        return out
    }

    /** Every per-edge [GCounter] family — base and relocation — in one list. */
    private fun allEdgeCounters(): List<Map<AttachmentId, GCounter>> = listOf(
        issued, returned, leafSpent, rollupSpent,
        issuedRelocIn, leafRelocIn, leafRelocOut, rollupRelocIn, rollupRelocOut,
    )

    /**
     * Introduce root supply at [root]: credit [holder] with [amount] units under [mintId].
     * Control-plane only (design §9); the one non-conserving op and the only mutator
     * with no feasibility gate, so it never returns `null`. [mintId] MUST be unique
     * per mint act so distinct acts union rather than max-collide (design fix 4).
     *
     * [root] must be the ledger's one root: the supply is creditable only at the group it names
     * (#1751), so minting at any other group strands the units where [holdings] never reads them
     * — and [validate] reports the resulting two-rooted state as [LedgerConflict.MultipleRoots].
     */
    public fun mint(mintId: MintId, root: GroupId, holder: ReplicaId, amount: Long): Patch<EntitlementLedger> {
        require(amount >= 0L) { "mint amount must be non-negative, was $amount" }
        return Patch(of(minted = mapOf(mintId to MintRecord(root, holder, amount))))
    }

    /**
     * [r] delegates [amount] down [edge], moving authority from the parent group into
     * the child. `null` if:
     *  - [edge] is unknown or divergent;
     *  - [edge] is not [Lifecycle.ACTIVE] (prepared/closing/retired admit no new
     *    delegation — design §5.1);
     *  - the child's inbound topology is ambiguous (two live inbound edges — a
     *    [LedgerConflict.DualActiveInbound] — quarantines the contested lineage, §10.11);
     *  - [r]'s holdings at the parent are insufficient.
     *
     * Bumps `issued(edge)[r]`, and — **in this same patch** — writes the [Gauge] checkpoint for
     * the issuance that bump produces.
     *
     * ## The checkpoint is patch-atomic with the counter it folds, and that is load-bearing
     *
     * The checkpoint asserts *"at base issuance `issuedAfter`, this edge's gross position was
     * `gross(issuedAfter)`"*, stored in the gauge's ticks exactly and uncapped (#3353) —
     * computed in this peer's own view, which is the only view it
     * can honestly speak for. Riding the **same** [Patch] as the `issued` bump is what puts F1's
     * precondition outside the reachable sublattice: every reachable view is a join of published
     * patches, so no view can hold this edge's advanced counter while missing the checkpoint that
     * accounts for it. Unrepresentable, rather than merely unlikely.
     *
     * **Do not split this into two patches, and do not republish base `issued` for a schedulable
     * edge without its gauge.** Either move restores exactly the state the negative control in
     * `GaugeWriteRulesTest` shows reintroducing the full double count. That is why [drainWitness]
     * co-carries the gauge, and it is the standing constraint on any future boot-time republish of
     * authored base slots (see #1783).
     *
     * ## Seat before you delegate — this method will not do it for you
     *
     * Delegating down an edge that carries **no** gauge silently seats it at its own origin: the
     * checkpoint written here is `gross(issuedAfter)`, which for an unseated edge is
     * `issuedAfter · G`, and [seat] refuses forever afterwards because a gauge now exists. The join
     * cannot repair it either — `max` on a position that is already the minimum is a no-op. So a
     * caller driving this must seat first; [FairShareAllocator.schedule] does, and it
     * additionally refuses a gauge-absent edge as a candidate so a mid-round `Activate` cannot slip
     * through the gap.
     */
    public fun delegate(r: ReplicaId, edge: AttachmentId, amount: Long): Patch<EntitlementLedger>? {
        require(amount >= 1L) { "delegate amount must be positive, was $amount" }
        val rec = recordOf(edge) ?: return null
        if (lifecycleOf(edge) != Lifecycle.ACTIVE) return null
        // The child's live inbound must be unambiguous (exactly this edge); a contested
        // child (two active inbound) has a null lineage, so delegation across either is refused.
        if (lineageEdges(rec.child) == null) return null
        if (amount > holdings(rec.parent, r)) return null
        val lineage = lineageEdges(rec.parent) ?: return null
        val issuedAfter = checkedAdd(counterValue(issued, edge), amount)
        val bump = of(
            issued = mapOf(edge to bumpedSlot(issued, edge, r, amount)),
            gauges = mapOf(edge to checkpoint(edge, rec.weight, issuedAfter)),
        )
        return Patch(bump.piece(witness(r, lineage)))
    }

    /**
     * Seat [edge] at [front] — write its first [Gauge], keyed on **gauge absence**.
     *
     * `null` if [edge] is unknown or divergent, or if it **already carries a gauge**. That
     * predicate is the whole point of the revision. The refuted §5.2 keyed seating on
     * `effIssued == 0`, which was stale-readable (F1: a peer missing only this edge's own
     * issuance slots reads `0` and re-seats an already-served edge) *and* permanently false for a
     * relocation-receiving edge (F2: `effIssued = issued + issuedRelocIn`, so once
     * `reconcileStranded` re-homes onto a fresh edge the predicate never holds again, in any merge
     * order). Gauge absence has neither defect: it is the exact question "has anybody seated this
     * edge yet", and the relocation counters are not a term of it.
     *
     * The position written is `max(⌈front · w · G⌉, baseIssued · G)` ticks, exact and uncapped
     * (#3353), and the fold is this peer's **own observed** base issuance. Both halves matter:
     *  - the `max` means a bump can never seat an edge *behind* what its own observed service
     *    already implies, so this write has no lifetime-credit direction (§10.5);
     *  - folding the observed issuance is what makes a *stale* bump self-limiting. A peer that has
     *    seen none of this edge's service writes `(itsFront, 0)`, and the componentwise join then
     *    pairs that position with a better-informed fold and deflates it. A restarted peer's
     *    `(0, 0)` is absorbed with no effect at all.
     *
     * [front] is the parent's virtual time over the set [edge] is joining — see
     * [HeddlePolicy.front], which excludes the joiner. It is a scheduler-level read and therefore
     * passed in: the ledger holds no demand and no wake clamps, so it cannot compute a front, and
     * two peers legitimately compute different ones.
     */
    public fun seat(edge: AttachmentId, front: Rational): Patch<EntitlementLedger>? {
        val record = recordOf(edge) ?: return null
        return seatAtWide(edge, wideTicksAt(front, record.weight))
    }

    /**
     * [seat] at a [VirtualTime] front, `⌈V · w · G⌉` on the edge's own grid (design §7.1). `null`
     * as [seat] answers it, and `null` too when that seat would pass the position limit, where no
     * child lands.
     */
    public fun seat(edge: AttachmentId, front: VirtualTime): Patch<EntitlementLedger>? {
        val record = recordOf(edge) ?: return null
        val ticks = (front.ticksForWide(record.weight) as? Ticks.Fits)?.value ?: return null
        return seatAtWide(edge, ticks)
    }

    /**
     * [seat] at a position: [ticks] of [edge]'s own service, `⌈V · w · G⌉` for the front `V` a
     * scheduler read (#3353). The position written is
     * `max(ticks, baseIssued · G)`, taken in 128 bits and stored in the gauge's ticks exactly, with
     * the floor left at zero. Rounding the front up is the only rounding a seat does (design §7.2).
     * Nothing here caps it, and nothing upstream narrows it: a seat past the edge's
     * [positionCeiling] is stored past it, and a pick orders it there exactly.
     *
     * Two peers that seat one newborn at their own fronts write different positions, and the
     * join's `max` keeps the higher, the penalty side (#1752). No origin enters it (#3472).
     */
    internal fun seatAtWide(edge: AttachmentId, ticks: Int128): Patch<EntitlementLedger>? {
        if (recordOf(edge) == null) return null
        if (edge in gauges) return null
        val observed = counterValue(issued, edge)
        return Patch(of(gauges = mapOf(edge to gaugeAt(maxOf(ticks, observed.timesWide(TICKS_PER_UNIT)), observed))))
    }

    /**
     * The gauge [delegate] writes for [edge] at base issuance [issuedAfter]: the exact gross
     * position there, absolute and uncapped, at that fold ([exactGrossTicksAt]).
     *
     * Never negative, so it needs no clamp: every gauge any write stores asserts a position of at
     * least its fold's issuance in ticks (a seat takes `max(front, observed · G)`, a checkpoint
     * advances one that already did), the componentwise join keeps that, and nothing raises a fold
     * above the issuance any more (#3353). So the gross at any issuance reads at least that issuance.
     */
    private fun checkpoint(edge: AttachmentId, w: Weight, issuedAfter: Long): Gauge =
        gaugeAt(gauges[edge].exactGrossTicksAt(issuedAfter), issuedAfter)

    /**
     * [r] returns [amount] of unused entitlement up [edge], restoring the parent's
     * holdings. `null` if:
     *  - [edge] is unknown or divergent;
     *  - [edge] is **not the child's live inbound edge** — the pocket credited
     *    (`returned(edge)`) must be the same pocket the feasibility check reads
     *    (`holdings(child)`, funded by the live inbound). Without this tie, a caller
     *    could gate on a child's live pocket yet credit an unrelated (prepared/retired)
     *    edge and mint holdings from nothing (breaks conservation, design §4.3). Because
     *    [lineageEdges] follows only live (active|closing) edges, this one check also
     *    refuses release across a prepared or retired edge — they are never the live
     *    inbound — while still admitting release across a **closing** edge so it can drain;
     *  - [r]'s holdings at the child are insufficient.
     *
     * Bumps `returned(edge)[r]`.
     */
    public fun release(r: ReplicaId, edge: AttachmentId, amount: Long): Patch<EntitlementLedger>? {
        require(amount >= 1L) { "release amount must be positive, was $amount" }
        val child = recordOf(edge)?.child ?: return null
        val lineage = lineageEdges(child) ?: return null
        if (lineage.lastOrNull() != edge) return null // credited pocket must be the checked live pocket
        if (amount > holdings(child, r)) return null
        val bump = of(returned = mapOf(edge to bumpedSlot(returned, edge, r, amount)))
        return Patch(bump.piece(witness(r, lineage)))
    }

    /**
     * Move [amount] of holdings at [group] from peer [from] to peer [to] — same
     * lineage, different pocket (design §4.3, verbatim `BoundedCounter.transfer`).
     * `null` if [from]'s holdings at [group] are insufficient. Appends to [from]'s own
     * transfer row.
     */
    public fun transfer(group: GroupId, from: ReplicaId, to: ReplicaId, amount: Long): Patch<EntitlementLedger>? {
        require(from != to) { "transfer from and to must differ, both were $from" }
        require(amount >= 1L) { "transfer amount must be positive, was $amount" }
        if (amount > holdings(group, from)) return null
        val lineage = lineageEdges(group) ?: return null
        val pathKey = lineage.lastOrNull()?.let { PathKey.of(it) } ?: PathKey.ROOT
        val current = transfers[pathKey]?.get(from)?.count(to) ?: 0L
        val bump = of(transfers = mapOf(pathKey to mapOf(from to GCounter.of(to to checkedAdd(current, amount)))))
        return Patch(bump.piece(witness(from, lineage)))
    }

    /**
     * Charge [amount] of completed service by [r] at leaf [group]. `require`s [group]
     * is a leaf; `null` if [r]'s holdings there are insufficient. Charges
     * `leafSpent(inbound(group))[r]` **and** `rollupSpent(e)[r]` for every strict-prefix
     * edge `e` — one atomic patch keeping per-edge `outstanding` correct at every level
     * (design fix 1). [amount] `0` is a no-op cancel.
     *
     * The `require` does not protect conservation: [holdings] subtracts `leafSpent` and every
     * child's net inflow unconditionally, so a charge at any group stays inside what it holds. It
     * protects the policy. A group with an ACTIVE child holds entitlement for the allocator to
     * divide among its children (§7.3), and spending it at the group would bypass that split.
     * [isLeaf] says when no ACTIVE child exists; a group whose children are only prepared, closing
     * or retired is a leaf and is charged here.
     */
    public fun spend(r: ReplicaId, group: GroupId, amount: Long): Patch<EntitlementLedger>? {
        require(amount >= 0L) { "spend amount must be non-negative, was $amount" }
        require(isLeaf(group)) { "spend requires a leaf group, $group has active children" }
        if (amount == 0L) return Patch(of()) // cancel: a no-op delta
        val lineage = lineageEdges(group) ?: return null
        val f = lineage.lastOrNull() ?: return null // a root leaf has no edge to charge
        if (amount > holdings(group, r)) return null
        val prefix = lineage.dropLast(1)
        val bump = of(
            leafSpent = mapOf(f to bumpedSlot(leafSpent, f, r, amount)),
            rollupSpent = prefix.associateWith { e -> bumpedSlot(rollupSpent, e, r, amount) },
        )
        return Patch(bump.piece(witness(r, lineage)))
    }

    /**
     * The live entitlement path from the root down to [group]'s inbound edge, in root→group
     * order (empty when [group] is the root), or `null` if the lineage is **quarantined**
     * (a divergent record, two live inbound edges, no live path to the root, or a cycle —
     * see [holdings]/[validate]). A caller that must charge service against a *captured*
     * path (design §4.4) reads this **at reservation time**, while the topology is valid,
     * and later hands the captured list to [spendCaptured].
     */
    public fun lineageOf(group: GroupId): List<AttachmentId>? = lineageEdges(group)

    /**
     * Every group of [groups] whose lineage is live ([lineageOf] is not `null`), together with every
     * group on that lineage up to the root: the set a scheduler lifts a set of leaves to, so a parent
     * edge reads as wanted when some leaf below it is.
     *
     * The same answer as calling [lineageOf] on each group, without walking a shared ancestry once
     * per leaf: a walk stops at the first group an earlier one resolved. Five thousand siblings cost
     * one hop each rather than a whole walk each. Every group on one walk shares its verdict, since a
     * quarantine anywhere on a lineage quarantines everything below it.
     */
    internal fun withLiveLineages(groups: Collection<GroupId>): Set<GroupId> = liftLineages(groups, delegable = false)

    /**
     * Every group of [groups] that a delegation from the root can **end at**, together with every
     * group on its lineage up to the root: the set a scheduler lifts its waiting and eligible leaves
     * to, so a parent edge reads as wanted only when a pick down it can reach one of them.
     *
     * A group qualifies when it has an inbound edge (the root never does), it [isLeaf], and every
     * edge of its [lineageOf] is [Lifecycle.ACTIVE]: exactly the groups [delegate] can carry
     * entitlement all the way down to. It is [withLiveLineages] with a CLOSING edge no longer
     * counting as a path, and with the start required to be a leaf. That difference is the point. A
     * subtree whose only route to its leaf crosses a closing edge, or whose named group has gained an
     * ACTIVE child, has no group a descent could stop at, so it must never read as wanted: a pick down
     * it would find nothing below, and the work it could have given a sibling would be lost.
     *
     * A walk must also end AT [root], which is why [root] is required. A group with no inbound edge
     * is not necessarily the root: a reload that refuses a group's activation still activates the
     * edges beneath it, so its subtree hangs from a group with no inbound edge at all. Read as a
     * root, that group would make a leaf under it reachable, though no delegation from the real root
     * can get there, and a charge down that lineage would throw.
     */
    internal fun withDelegableLineages(groups: Collection<GroupId>, root: GroupId): Set<GroupId> =
        liftLineages(groups, delegable = true, root = root)

    /**
     * The shared walk behind [withLiveLineages] and [withDelegableLineages]. With [delegable], a start
     * must be a leaf with an inbound edge, and the one live inbound edge at each step must also be
     * ACTIVE; a group the walk reaches as an ancestor is never required to be a leaf. With a [root],
     * a walk that ends at a group with no inbound edge counts only when that group is [root]; without
     * one ([withLiveLineages]), any such group counts as a root.
     */
    private fun liftLineages(groups: Collection<GroupId>, delegable: Boolean, root: GroupId? = null): Set<GroupId> {
        val idx = index.value
        val live = HashMap<GroupId, Boolean>()
        val chain = ArrayList<GroupId>()
        val onChain = HashSet<GroupId>()
        for (start in groups) {
            if (start in live) continue
            if (delegable && (idx.inbound[start].isNullOrEmpty() || !isLeaf(start))) continue
            chain.clear()
            onChain.clear()
            var cur = start
            var verdict: Boolean
            while (true) {
                val known = live[cur]
                if (known != null) {
                    verdict = known
                    break
                }
                if (!onChain.add(cur)) { // a cycle
                    verdict = false
                    break
                }
                chain += cur
                val inboundIds = idx.inbound[cur].orEmpty()
                if (inboundIds.isEmpty()) { // reached a group with no inbound edge: the root, if no root is named
                    verdict = root == null || cur == root
                    break
                }
                // Exactly one live inbound edge, with a single record: otherwise there is no live path,
                // two live paths, or a divergent record, and every group below is quarantined with it.
                var only: AttachmentId? = null
                var count = 0
                for (e in inboundIds) {
                    if (isLiveEdge(e)) {
                        only = e
                        count++
                    }
                }
                val usable = count == 1 && only != null && (!delegable || lifecycleOf(only) == Lifecycle.ACTIVE)
                val parent = if (usable && only != null) recordOf(only)?.parent else null
                if (parent == null) {
                    verdict = false
                    break
                }
                cur = parent
            }
            for (g in chain) live[g] = verdict
        }
        val out = HashSet<GroupId>()
        for ((g, ok) in live) if (ok) out += g
        return out
    }

    /**
     * Charge [amount] of completed service by [r] against a **path captured earlier**
     * (design §4.4 / §10.4: "charge every edge of the path captured at reservation; history
     * never moves to a newer generation"). Unlike [spend], this does **not** recompute the
     * lineage or re-check `isLeaf`/holdings from the *current* topology — it charges the
     * exact [capturedPath] edges directly: `leafSpent` on the captured final edge and
     * `rollupSpent` on every captured strict-prefix edge.
     *
     * This is always valid because records are immutable and the spend counters are
     * monotone: the historical generation the work was admitted under still exists and can
     * still be charged, even if the child's lineage has since been reparented, quarantined
     * ([LedgerConflict.DualActiveInbound]), or gained a child (so the former leaf is no
     * longer `isLeaf`). Those concurrent reshapes make [spend] return `null` or throw; a
     * completion must **never** be silently dropped, so the node charges the captured path.
     *
     * `null` only for a structurally-impossible [capturedPath] (empty — a root leaf has no
     * edge to charge); the caller must surface that, never swallow it. [amount] `0` is a
     * no-op cancel; negative is rejected.
     */
    public fun spendCaptured(r: ReplicaId, capturedPath: List<AttachmentId>, amount: Long): Patch<EntitlementLedger>? {
        require(amount >= 0L) { "spendCaptured amount must be non-negative, was $amount" }
        if (amount == 0L) return Patch(of()) // cancel: a no-op delta
        val f = capturedPath.lastOrNull() ?: return null // a root leaf has no edge to charge
        val prefix = capturedPath.dropLast(1)
        val bump = of(
            leafSpent = mapOf(f to bumpedSlot(leafSpent, f, r, amount)),
            rollupSpent = prefix.associateWith { e -> bumpedSlot(rollupSpent, e, r, amount) },
        )
        return Patch(bump.piece(witness(r, capturedPath)))
    }

    /**
     * The witness a feasibility-consuming patch carries: the credit slots [actor]'s
     * holdings check read along [lineage], at their observed absolute values (max-safe,
     * so over-inclusion is harmless).
     *
     * **Scope — the honest boundary.** Safety is the *local* holdings check the mutator
     * already ran on [actor]'s own complete state; the witness only keeps [validate]
     * (a diagnostic) from false-firing under partial delivery. It covers:
     *  - [actor]'s own credit read directly by the check — `issued`/`returned`[actor] on
     *    every lineage edge, [actor]'s minted supply, and the transfer slots crediting
     *    [actor];
     *  - a **depth-1 backing** of each donor who transferred into [actor] at a level: the
     *    donor's own `issued`/`returned`[donor] at that edge (or minted, at the root), so
     *    a *single-hop* transfer-then-charge does not false-fire on a lagging replica —
     *    **except where that transfer's credit is carried rather than base**, below.
     *
     * It deliberately does **not** chase a transfer's funding transitively (Iain's call):
     * a *multi-hop* transfer-funded charge may transiently surface a false
     * [LedgerConflict.PerEdgeSafety] / [LedgerConflict.PersistentNegativeHoldings] on a
     * partially-delivered replica. That is an eventually-consistent diagnostic artifact
     * that self-heals on anti-entropy — never an authorized overspend.
     *
     * ## ⚠ Carried credit is unwitnessed, deliberately (#2594)
     *
     * This copies `transfers` and **not** `transferRelocIn`, so a recipient whose credit
     * arrived purely by a **carried hand-off** — the row a generation move brings across
     * (#2366) — spends without a witness. The single-hop guarantee above therefore covers
     * a *base* transfer only; a single-hop *carried* one falls into the same transient
     * class as the multi-hop case.
     *
     * That is the rule, not an oversight. `issuedRelocIn` is unwitnessed for exactly the
     * same reason: the relocation families are **control-plane-owned**, and copying one
     * into a data-plane patch would have the data plane republish control-plane state —
     * inverting the ownership separation the whole #1691 argument rests on. What changed
     * with #2577 is the *reachability* of the shape, never the rule.
     *
     * The consequence is bounded and is a **report-quality** one: a lagging replica whose
     * holdings are funded by carried credit can momentarily look net-negative and surface
     * a false [LedgerConflict.PerEdgeSafety] until the carrying patch arrives. It
     * self-heals on delivery, nothing is admitted that should not be, and no quantity is
     * lost — [validate] is a diagnostic, never a safety gate.
     *
     * **What would change this call:** if a lagging replica's transient
     * [LedgerConflict.PerEdgeSafety] ever becomes something a *consumer* acts on — a gate,
     * an alert, an admission decision — rather than a diagnostic a human reads, this stops
     * being adequate and becomes a correctness issue. Reopen #2594 at that point; the
     * options weighed and rejected (suppressing the shape inside [validate]; witnessing the
     * carried rows and revisiting #1691) are recorded there.
     */
    private fun witness(actor: ReplicaId, lineage: List<AttachmentId>): EntitlementLedger {
        val wIssued = HashMap<AttachmentId, GCounter>()
        val wReturned = HashMap<AttachmentId, GCounter>()
        val wMinted = HashMap<MintId, MintRecord>()
        val wTransfers = HashMap<PathKey, Map<ReplicaId, GCounter>>()

        // The actor's own credit read directly by the holdings check.
        for (e in lineage) {
            addSlot(wIssued, e, actor, slot(issued, e, actor))
            addSlot(wReturned, e, actor, slot(returned, e, actor))
        }
        for ((id, m) in minted) if (m.holder == actor) wMinted[id] = m

        // Each level names the path ending at it; the root has no edge.
        for (edge in listOf<AttachmentId?>(null) + lineage) {
            val pathKey = edge?.let { PathKey.of(it) } ?: PathKey.ROOT
            val rows = transfers[pathKey] ?: continue
            val kept = HashMap<ReplicaId, GCounter>()
            for ((donor, row) in rows) {
                if (donor == actor) {
                    kept[donor] = row // the actor's own outflow row — actor-authored, max-safe
                    continue
                }
                val credited = row.count(actor)
                if (credited <= 0L) continue
                kept[donor] = GCounter.of(actor to credited)
                // Depth-1 donor backing (see KDoc): the donor could only transfer what it
                // held, so carry the donor's own backing at this edge / root.
                if (edge == null) {
                    for ((id, m) in minted) if (m.holder == donor) wMinted[id] = m
                } else {
                    addSlot(wIssued, edge, donor, slot(issued, edge, donor))
                    addSlot(wReturned, edge, donor, slot(returned, edge, donor))
                }
            }
            if (kept.isNotEmpty()) wTransfers[pathKey] = kept
        }
        return of(minted = wMinted, issued = wIssued, returned = wReturned, transfers = wTransfers)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // validate — integrity faults surfaced from merged state (design §4.6)
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * The integrity faults derivable from this merged state, in one canonical order
     * (identical on every replica). This is an **eventually-consistent diagnostic, not
     * a safety gate** — safety is the local holdings check in the mutators. On a
     * fully-delivered state the report is exact; the per-patch witness keeps the direct
     * and single-hop **base**-transfer cases honest under partial delivery, but a
     * partially-delivered **multi-hop transfer-funded** charge — or a **carried**
     * hand-off at any depth, which [witness] does not copy (#2594) — may transiently
     * list a false conflict that self-heals on anti-entropy. The checks:
     *
     *  - [LedgerConflict.PerEdgeSafety] — sum-wise `effLeafSpent + effRollupSpent + returned
     *    > effIssued` on an edge's aggregate **effective** values (base ± relocation).
     *  - [LedgerConflict.PersistentNegativeHoldings] — a `(group, replica)` with
     *    negative derived [holdings]: the real overspend net. Quarantined lineages
     *    (holdings `0`) are excluded — they surface as [LedgerConflict.RecordDivergence].
     *  - [LedgerConflict.RecordDivergence] — two distinct records under one id.
     *  - [LedgerConflict.DualActiveInbound] — a group with two or more
     *    [Lifecycle.ACTIVE] inbound generations (§5.2, §10.11). Its lineage is
     *    quarantined (holdings `0`), so it is *excluded* from the negative-holdings
     *    check above — it surfaces here instead.
     *  - [LedgerConflict.ClosureViolation] — a [Lifecycle.RETIRED] edge with non-zero
     *    outstanding entitlement: a late delegation crossed a generation the cluster had
     *    already retired (closure dominance, §10.10).
     *  - [LedgerConflict.LineageCycle] — a group whose live inbound edges loop back to it
     *    instead of reaching a root (§5.2, §10.11). Reported once per loop member, never for
     *    a mere descendant; records are grow-only, so a loop seen on any state is real.
     *  - [LedgerConflict.ConservationViolation] — the **global** backstop:
     *    `Σ effLeafSpent > mintedTotal`, i.e. more service charged than supply ever minted
     *    (§10.1). Exact on a converged state; it never fires alone on honest partially-
     *    delivered traffic (a state missing a charge's root mint already strands a
     *    [LedgerConflict.PersistentNegativeHoldings] at the delegator). Its value is that it
     *    is derived from the raw totals, so it still catches manufactured authority when the
     *    per-lineage derivation of [holdings] is itself the thing that regressed.
     *  - [LedgerConflict.OrphanedTransferPath] — transfer rows the topology moved out from under
     *    (#2366): a [PathKey] no group's live lineage reads, whose rows no generation move carried
     *    across, still holding a non-zero balance for one of the parties. The one fault here
     *    that conservation is *structurally* blind to — `Σ_r transferNet(k, r) = 0` on every key, so
     *    abandoning a whole key is sum-preserving — and that the negative-holdings check misses
     *    because the recipient lands on `0` rather than below it.
     *  - [LedgerConflict.MultipleRoots] — supply minted at more than one root: two [bootstrap]s
     *    merged into one ledger (#1751). Keyed on the distinct roots [MintRecord] names,
     *    deliberately **not** on "more than one group has no inbound edge" — that second spelling
     *    is also the shape of an honest partially-delivered topology and would fire on healthy
     *    traffic. Alone among these it is not a delivery transient in either direction.
     *  - [LedgerConflict.FrozenCarriedHandoff] — the **donor** a blocked generation move is waiting
     *    on (#2600): a hand-off an earlier move carried onto a key nothing reads any more, still
     *    uncancelled. Alone among these it names a peer as the *cause* rather than as a party to the
     *    fault — [relocationPatch] refuses per **edge**, so one absent donor freezes every pocket at
     *    the group, and until this arm that donor existed only in a refusal string returned to the
     *    caller of a `Reconcile`. Read off `transferRelocIn − transferRelocOut`, which
     *    [relocationPatch] writes and nothing else does, so it is provenance rather than a magnitude
     *    coincidence — and so it survives the masking blind spot
     *    [LedgerConflict.OrphanedTransferPath] documents.
     *
     * **What is deliberately not reported:** a group whose only inbound edges are all
     * prepared/retired is quarantined (holdings `0`) but *silent* — that is the normal window
     * of an honest reshape, and flagging it would fire on healthy traffic. It is the standing
     * exception to §10.11's quarantine ⟺ report correspondence (see [lineageEdges]).
     *
     * **It never reads a carried [index].** The report is derived on a copy of this state whose
     * index is built from scratch, so a defect in how [piece] carries an index cannot hide from
     * the diagnostic that would show it. The build is one pass over `records`, small next to the
     * per-group, per-replica holdings loop below.
     */
    public fun validate(): List<LedgerConflict> = withFreshIndex().diagnose()

    /** These same seventeen components, with no index carried: the copy builds its own on first read. */
    private fun withFreshIndex(): EntitlementLedger = EntitlementLedger(
        records, minted, issued, returned, leafSpent, rollupSpent, transfers, lifecycle,
        issuedRelocIn, leafRelocIn, leafRelocOut, rollupRelocIn, rollupRelocOut, gauges,
        transferRelocIn, transferRelocOut, forgotten,
    )

    /** The body of [validate], run on [withFreshIndex]'s copy. */
    private fun diagnose(): List<LedgerConflict> {
        val conflicts = ArrayList<LedgerConflict>()
        for (e in allEdges()) {
            val effLeaf = effLeafSpentTotal(e)
            val effRollup = effRollupSpentTotal(e)
            val charged = checkedAdd(checkedAdd(effLeaf, effRollup), counterValue(returned, e))
            if (charged > effIssuedTotal(e)) conflicts += LedgerConflict.PerEdgeSafety(e)
            // §5.3's lower bound, reported rather than assumed (#1693 / relocation design §12.5). A
            // negative effective spend means an edge carries a relocation-out whose covering base has
            // not arrived — and it also *lowers* `charged` above, so the per-edge upper bound alone
            // would let it pass silently.
            if (effLeaf < 0L || effRollup < 0L) conflicts += LedgerConflict.NegativeEffectiveSpend(e)
            // A retired edge must have drained before retiring; non-zero outstanding
            // means entitlement crossed a generation already retired elsewhere.
            if (lifecycleOf(e) == Lifecycle.RETIRED) {
                val summary = edge(e)
                if (summary != null && summary.outstanding != 0L) conflicts += LedgerConflict.ClosureViolation(e)
            }
        }
        for ((id, recs) in records) {
            if (recs.size > 1) conflicts += LedgerConflict.RecordDivergence(id)
        }
        for (g in allGroups()) {
            if (liveInboundCount(g) >= 2) conflicts += LedgerConflict.DualActiveInbound(g)
            if (walkLineage(g).onCycle) conflicts += LedgerConflict.LineageCycle(g)
            for (r in allReplicas()) {
                if (holdings(g, r) < 0L) conflicts += LedgerConflict.PersistentNegativeHoldings(g, r)
            }
        }
        for (path in orphanedTransferPaths()) conflicts += LedgerConflict.OrphanedTransferPath(path)
        // #2600 — and the donor a blocked generation move is waiting on, named. The reports above
        // give an operator the dead generation and the frozen aggregate; this one gives the peer
        // whose ack releases it, which until now existed only in a refusal string nothing recorded.
        conflicts += frozenCarriedHandoffs()
        // Two bootstraps in one ledger (#1751). Read off `minted` alone: a group is not a mint root
        // merely because its inbound edge is still in flight, so this cannot false-fire on the
        // partially-delivered topology a topology-keyed predicate would report.
        val roots = mintedRoots()
        if (roots.size > 1) conflicts += LedgerConflict.MultipleRoots(roots)
        // Nothing here reads `forgotten`: a forgotten edge's checks ran when it was forgotten, since
        // nothing is left to check after, and a negative fold cannot be built ([ForgottenEdges]).
        // The global backstop, last: totals read straight off the components, so it survives a
        // regression in the per-lineage derivation the checks above all depend on.
        val spentTotal = leafSpentTotal()
        val supplyTotal = mintedTotal()
        if (spentTotal > supplyTotal) {
            conflicts += LedgerConflict.ConservationViolation(spentTotal, supplyTotal)
        }
        return conflicts.sorted()
    }

    /**
     * The path keys carrying transfer rows that no group's live lineage reads any more, sorted —
     * the derivation behind [LedgerConflict.OrphanedTransferPath] (issue #2366). Its clauses, why
     * each is load-bearing, why clause 2 is a *necessary condition* rather than a carry-detector,
     * and why the dangling-key arm fires on two of them, are all in that type's KDoc; this is where
     * they are evaluated.
     *
     * **Enumerated over the rows themselves, never over an edge's counter slots.** The whole point
     * of the defect is a recipient who *only* holds transferred credit: it has no slot on the edge,
     * so [replicasOnEdge] — which walks the counter families — does not contain it, and an
     * enumeration built from that set would silently drop exactly the party the report exists for.
     *
     * **…and over `transferRelocIn`'s keys as well as `transfers`'.** After a move, a carried row
     * lives at the live key in `transferRelocIn` and *nowhere* in `transfers` — the carry
     * deliberately never writes the donor-owned base slot (#1691). So once that key is itself
     * retired, a key whose entire credit arrived by carry is invisible to an enumeration over the
     * base matrix alone, and the second-hop abandonment goes unreported. `donorsAt` /
     * `recipientsOf` / `effRow` already read all three matrices, so the parties and the magnitudes
     * come out right once the key is a candidate. `transferRelocOut`'s keys are deliberately *not*
     * candidates: that matrix only ever cancels, so a key it alone names holds no credit to strand
     * and would only manufacture a negative-`effRow` transient under partial delivery.
     */
    private fun orphanedTransferPaths(): List<PathKey> {
        val candidates = transfers.keys + transferRelocIn.keys
        if (candidates.isEmpty()) return emptyList()
        val edgeByPath = allEdges().associateBy { PathKey.of(it) }
        val out = ArrayList<PathKey>()
        for (path in candidates) {
            // The root path has no final edge, so no reshape can move it: it is live on every state.
            if (path == PathKey.ROOT) continue
            val parties = HashSet<ReplicaId>()
            for (donor in donorsAt(path)) { parties += donor; parties += recipientsOf(path, donor) }
            val edge = edgeByPath[path]
            if (edge == null) {
                // Names no generation this ledger knows: unreadable by construction, so clause 1 has
                // no liveness question to ask and clause 2 has no live key to compare against. Clause
                // 3 keeps the half that is still derivable without an edge — rows that cancel cost
                // nobody anything here exactly as they do on a known-but-dead key, and the two arms
                // must not disagree about that.
                if (parties.any { transferNet(path, it) != 0L }) out += path
                continue
            }
            // Unknown or divergent record ⇒ the lineage is quarantined and [RecordDivergence] owns
            // it; `null` lineage ⇒ the honest-reshape window, the standing silent exception.
            val child = recordOf(edge)?.child ?: continue
            val live = lineageEdges(child) ?: continue
            // `child` is [edge]'s own recorded child, so the walk's first hop always finds an inbound
            // edge and the list is never empty. `last()` rather than a `lastOrNull()` fallback: a
            // fallback here would have to invent [PathKey.ROOT], telling the reader that a group
            // holding an inbound edge might read the root key — the precise confusion the ROOT skip
            // above exists to prevent. If the invariant ever stops holding, throw rather than compare
            // against a wrong key.
            val livePath = PathKey.of(live.last())
            if (livePath == path) continue // still the key `holdings` reads at this group
            if (liveKeyCoversRows(path, livePath)) continue
            if (parties.any { r -> transferNet(path, r) != 0L && strandedOn(edge, r) != 0L }) out += path
        }
        return out.sorted()
    }

    /**
     * The hand-offs an earlier generation move **carried** onto a key nothing reads any more and no
     * later move has carried onward — the derivation behind [LedgerConflict.FrozenCarriedHandoff]
     * (issue #2600). Its clauses, what clears it and why it needs no consequence test are in that
     * type's KDoc; this is where they are evaluated.
     *
     * **Enumerated over `transferRelocIn` alone**, unlike [orphanedTransferPaths] which also walks
     * `transfers`. That is the whole discrimination: a base row at a dead key is the documented
     * left-untouched case and blocks nothing, while a carried row blocks the *entire* edge for every
     * peer standing at the group. Reading both would report a departed donor for a state that
     * [relocationPatch] moves without complaint — the rule its own KDoc explicitly disclaims.
     *
     * The residual is read through [carriedResidualTotal], the same helper [unackedCarriedDonors]
     * refuses on, so the report and the refusal cannot come to disagree about which rows are still
     * owed. What they do not share is the ack filter: ackedness is the caller's fence state and is
     * not derivable from a merged ledger, so this report is the strictly wider one — it also stands
     * in the honest window between a generation retiring and the `Reconcile` that re-homes it.
     */
    private fun frozenCarriedHandoffs(): List<LedgerConflict.FrozenCarriedHandoff> {
        if (transferRelocIn.isEmpty()) return emptyList()
        val edgeByPath = allEdges().associateBy { PathKey.of(it) }
        val out = ArrayList<LedgerConflict.FrozenCarriedHandoff>()
        for ((path, donors) in transferRelocIn) {
            // A key naming no generation this ledger knows — [PathKey.ROOT] among them, since the
            // root path has no final edge — has no move to block. `orphanedTransferPaths` owns that
            // state, on the half of its clause 3 that survives without an edge.
            val edge = edgeByPath[path] ?: continue
            // Unknown or divergent record ⇒ quarantined, and [LedgerConflict.RecordDivergence] owns
            // it; `null` lineage ⇒ the honest-reshape window, the standing silent exception (§10.11).
            val child = recordOf(edge)?.child ?: continue
            val live = lineageEdges(child) ?: continue
            if (PathKey.of(live.last()) == path) continue // still the key `holdings` reads here
            for (donor in donors.keys) {
                val carried = carriedResidualTotal(path, donor)
                if (carried > 0L) out += LedgerConflict.FrozenCarriedHandoff(path, donor, carried)
            }
        }
        // Sorted here as well as in [validate], so the helper does not rest on a caller's sort to
        // answer the question its two map walks invite: `transferRelocIn` and its inner donor map are
        // hash-ordered, and that order is not stable across platforms.
        return out.sorted()
    }

    /**
     * True when every `(donor, recipient)` cumulative at [deadPath] is matched or exceeded at
     * [livePath].
     *
     * **This is a magnitude test, not a provenance test, and the state cannot support a provenance
     * test.** [transfer] accumulates onto the very same `(path, donor, recipient)` slot this compares,
     * so "the move carried these rows across" and "the same pair transferred at least as much again,
     * independently, at the live key" are *byte-identical* states. What the check therefore delivers
     * is a **necessary condition for abandonment** — if the live key already covers the dead one, no
     * assertion about the *pair's* totals is available to make — never evidence that a carry happened.
     *
     * The consequence is a real, permanent blind spot: a later ordinary transfer between the same two
     * peers at the live key **masks** an orphan report that had been firing, and rows are grow-only so
     * the live cumulative never falls back to unmask it. `aLaterTransferBetweenTheSamePairMasksTheReport`
     * pins it. Closing it needs provenance the lattice does not carry; if the eventual #2366 fix
     * re-keys `transfers` by group (option 3) the whole question disappears with the key.
     *
     * Compared **per pair** rather than on the net, so a move that carried only some of the rows
     * still reports.
     *
     * Read at **effective** magnitudes on both sides (base ± relocation), because that is what
     * [holdings] reads: after a [relocationPatch] carry the live key's credit is in
     * `transferRelocIn`, and a base-only comparison would call a correctly carried row uncovered.
     * The dead side is effective too, so a row already cancelled by `transferRelocOut` compares as
     * the zero it now is rather than the magnitude it once was.
     */
    private fun liveKeyCoversRows(deadPath: PathKey, livePath: PathKey): Boolean =
        donorsAt(deadPath).all { donor ->
            recipientsOf(deadPath, donor).all { recipient ->
                effRow(deadPath, donor, recipient) <= effRow(livePath, donor, recipient)
            }
        }

    /**
     * What [r] would still hold at [edge] if it were live — the **inbound half** of the [holdings]
     * derivation, `netInflow + transferNet − effLeafSpent`, evaluated on a generation nothing reads
     * any more. The group-level `childEdges` subtraction is deliberately absent: it does not move
     * when the inbound generation is replaced, so it is not part of what a move must carry.
     *
     * Zero on a generation whose books closed honestly before it died, whatever it once carried.
     */
    private fun strandedOn(edge: AttachmentId, r: ReplicaId): Long = checkedSub(
        checkedAdd(netInflow(edge, r), transferNet(PathKey.of(edge), r)),
        effLeafSpentSlot(edge, r),
    )

    /**
     * The number of **live** ([Lifecycle.ACTIVE] or [Lifecycle.CLOSING]) inbound edges
     * into [group] — `≥ 2` is a fork. This is deliberately the *same* predicate
     * [lineageEdges] quarantines on, so a quarantined child (holdings `0`, undrainable)
     * always has a matching [LedgerConflict.DualActiveInbound] report (invariant §10.11:
     * quarantine ⟺ explicit report). Counting only ACTIVE would leave an ACTIVE+CLOSING
     * fork silently quarantined with an empty `validate()`.
     */
    private fun liveInboundCount(group: GroupId): Int =
        index.value.inbound[group].orEmpty().count { isLiveEdge(it) }

    // ─────────────────────────────────────────────────────────────────────────
    // Forgetting — a single writer's compaction, not a join (#3192, design §5.5)
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * This ledger without [edges]: each one's slots dropped from the sixteen lattice components, and
     * what they added up to folded into `forgotten`, so every reader that counted the edge still
     * answers as it did. `null` when any edge in [edges] is not forgettable ([forgetRefusal]), in which
     * case nothing is forgotten.
     *
     * A RETIRED edge folds its `effIssued − returned` per replica into its parent's outflow, which
     * [holdings] subtracts, its effective leaf spend per replica into the folded leaf spend, which
     * [leafSpentTotal] counts, and its generation into the forgotten floor, which the generation
     * floor reads. A PREPARED edge never carried anything, so it folds nothing but its generation.
     * That it will never activate is the caller's precondition, not something this checks. A later
     * activation of the forgotten id is not silent: [activate] finds no record and refuses it, and an
     * activation delta built elsewhere and pieced in names an id at or below the forgotten floor, so
     * [piece] throws at the resurrection guard. A later [prepare] of any id at or below that floor,
     * the forgotten one included, returns `null`, so the refusal comes where the prepare is asked
     * rather than as a throw from the guard when its patch is pieced.
     *
     * Either way its parent gets a row in the folded outflow, empty when nothing netted, and that
     * row is what keeps the parent counting as having child edges ([hasChildEdges]), as it did while
     * the edge was held, so no reader of that question sees the forget either.
     *
     * **A group goes once everything beneath it has.** An edge into a group whose child edges are
     * all forgotten, so that only its row says it had any, is forgotten with every other inbound
     * edge of that group in the same call, or not at all ([foldsAsGroup]), and the group's row goes
     * with them. Its own net inflow and leaf spend fold into its parent's row as a leaf's do. Nothing
     * read the dropped row any more: with no live inbound edge the group's [holdings] are `0`, and
     * its books closed, the inflow across its edges equal to what its row says left for its children.
     *
     * **Not a join.** Every other mutator only adds to the lattice; this removes slots, so the result
     * is not above `this`, and it breaks §10 invariant 2. It is one writer's act: `LocalHeddle` is its
     * only caller, a replicated ledger never forgets, and [piece] refuses what a second writer would
     * produce (see [joinForgotten]).
     *
     * What it rests on: [validate] can no longer see a forgotten edge, so its [LedgerConflict.PerEdgeSafety],
     * [LedgerConflict.NegativeEffectiveSpend] and [LedgerConflict.ClosureViolation] are checked here
     * instead, and an edge that would fail one is refused.
     */
    internal fun forget(edges: Collection<AttachmentId>): EntitlementLedger? {
        val doomed = edges.toSet()
        if (doomed.isEmpty()) return this
        val replicas = allReplicas()
        if (doomed.any { forgetRefusal(it, replicas) != null }) return null

        // A group forgotten whole: every inbound edge of it, and its row, go together.
        val wholeGroups = doomed.mapNotNullTo(HashSet()) { e -> recordOf(e)?.child?.takeIf { foldsAsGroup(it) } }
        if (wholeGroups.any { g -> inboundEdges(g).any { it !in doomed } }) return null
        val outflow = forgotten.outflow.mapValuesTo(HashMap()) { (_, row) -> HashMap(row) }
        val leafSpend = HashMap(forgotten.leafSpend)
        var floor = forgotten.generationFloor
        for (e in doomed) {
            floor = maxOf(floor, checkNotNull(generationOf(e)) { "a forgettable edge is in the topology grammar" })
            val record = checkNotNull(recordOf(e)) { "a forgettable edge has one record" }
            val row = outflow.getOrPut(record.parent) { HashMap() }
            if (lifecycleOf(e) != Lifecycle.RETIRED) continue
            for (r in replicasOnEdge(e)) {
                val net = netInflow(e, r)
                if (net != 0L) row[r] = checkedAdd(row[r] ?: 0L, net)
                val spend = effLeafSpentSlot(e, r)
                if (spend != 0L) leafSpend[r] = checkedAdd(leafSpend[r] ?: 0L, spend)
            }
        }
        for (g in wholeGroups) outflow.remove(g)
        fun <V> Map<AttachmentId, V>.without(): Map<AttachmentId, V> =
            if (keys.none { it in doomed }) this else filterKeys { it !in doomed }
        return EntitlementLedger(
            records = records.without(),
            minted = minted,
            issued = issued.without(),
            returned = returned.without(),
            leafSpent = leafSpent.without(),
            rollupSpent = rollupSpent.without(),
            transfers = transfers,
            lifecycle = lifecycle.without(),
            issuedRelocIn = issuedRelocIn.without(),
            leafRelocIn = leafRelocIn.without(),
            leafRelocOut = leafRelocOut.without(),
            rollupRelocIn = rollupRelocIn.without(),
            rollupRelocOut = rollupRelocOut.without(),
            gauges = gauges.without(),
            transferRelocIn = transferRelocIn,
            transferRelocOut = transferRelocOut,
            forgotten = ForgottenEdges(outflow, leafSpend, floor),
        )
    }

    /**
     * Why [forget] would refuse [edge], or `null` when it may be forgotten. All of these must hold
     * (design §5.5):
     * - its id is in the topology grammar, so it has a generation: the floor is the only thing that
     *   stops a forgotten edge coming back in a later [piece], and an id without one is below no floor;
     * - one record names it, and it is RETIRED, or PREPARED with no counter and no gauge;
     * - its child has no child edges in any lifecycle, forgotten ones included, so leaves go first;
     *   or every child edge its child had is forgotten, and the child is dead and its books closed
     *   as a group ([groupRefusal]), when the edge goes with every other inbound edge of that
     *   child ([forget], [forgettable]);
     * - no transfer row, base or relocation, sits at its path;
     * - for a RETIRED edge, its books closed: charged plus returned within issued, no negative
     *   effective spend in total or in any replica's fold, nothing outstanding, and, for a leaf's
     *   edge, nothing stranded on it for any replica (what [relocationPatch] would move) and its
     *   child holding nothing for any replica. A group's edge skips those last two: it carried what
     *   its children spent, so it strands that by construction, and a dead group's holdings read
     *   `0` whatever its books say. The group's balance, across all its inbound edges, is
     *   [groupRefusal]'s instead.
     *
     * Whether an open lease's path crosses the edge is the engine's question, not the ledger's; with
     * nothing outstanding, no lease is charging it.
     */
    internal fun forgetRefusal(edge: AttachmentId): ForgetRefusal? = forgetRefusal(edge, allReplicas())

    /**
     * The edges among [candidates] that [forget] would take, in their order: each one's
     * [forgetRefusal] is `null`. Reads [allReplicas], a pass over every edge, once for all of them
     * rather than once each.
     */
    internal fun forgettable(candidates: Collection<AttachmentId>): List<AttachmentId> {
        if (candidates.isEmpty()) return emptyList()
        val replicas = allReplicas()
        val passing = candidates.filter { forgetRefusal(it, replicas) == null }
        // A group is forgotten whole or not at all: drop its edges unless every one passed.
        val passed = passing.toHashSet()
        return passing.filter { e ->
            val child = recordOf(e)?.child ?: return@filter false
            !foldsAsGroup(child) || inboundEdges(child).all { it in passed }
        }
    }

    /**
     * Whether an edge into [group] is forgotten as a group's edge rather than a leaf's: every child
     * edge [group] had is forgotten, so only its row in the folded outflow says it had any.
     */
    private fun foldsAsGroup(group: GroupId): Boolean = group in forgotten.outflow && childEdges(group).isEmpty()

    /**
     * Why [group], whose children are all forgotten ([foldsAsGroup]), cannot be forgotten too, or
     * `null` when it can: [ForgetRefusal.GROUP_LIVE] while an inbound edge of it is live, and
     * [ForgetRefusal.GROUP_STRANDED] unless, for every replica, what its inbound edges still account
     * for at it ([strandedOn], summed) is exactly what its row says it handed down. That is its
     * [holdings] reading `0`, were the inflow still credited; the live-lineage form reads `0` for a
     * dead group whatever its books say, so this is the check that means something. Units stranded
     * there stay for a re-attach's reconcile to move onto the group's new edge.
     */
    private fun groupRefusal(group: GroupId, replicas: Set<ReplicaId>): ForgetRefusal? {
        val inbound = inboundEdges(group)
        if (inbound.any { isLiveEdge(it) }) return ForgetRefusal.GROUP_LIVE
        val row = forgotten.outflow[group].orEmpty()
        val retired = inbound.filter { lifecycleOf(it) == Lifecycle.RETIRED }
        val closes = (replicas + row.keys).all { r ->
            val held = WideSum()
            for (e in retired) held.add(strandedOn(e, r))
            held.sub(row[r] ?: 0L)
            held.toInt128() == Int128.ZERO
        }
        return if (closes) null else ForgetRefusal.GROUP_STRANDED
    }

    /**
     * The edges a [forget] could take at all: those whose lifecycle is RETIRED or PREPARED,
     * sorted. One pass over the lifecycle register, which reads no counter.
     */
    internal fun quiescedEdges(): List<AttachmentId> =
        lifecycle.entries.filter { it.value == Lifecycle.RETIRED || it.value == Lifecycle.PREPARED }.map { it.key }.sorted()

    /** [forgetRefusal] with [allReplicas] already read, as [replicas]. */
    private fun forgetRefusal(edge: AttachmentId, replicas: Set<ReplicaId>): ForgetRefusal? {
        if (!isKnown(edge)) return ForgetRefusal.UNKNOWN
        if (generationOf(edge) == null) return ForgetRefusal.NOT_IN_GRAMMAR
        val record = recordOf(edge) ?: return ForgetRefusal.NOT_ONE_RECORD
        val lifecycle = lifecycleOf(edge)
        if (lifecycle != Lifecycle.RETIRED && lifecycle != Lifecycle.PREPARED) return ForgetRefusal.LIVE
        val asGroup = foldsAsGroup(record.child)
        if (asGroup) groupRefusal(record.child, replicas)?.let { return it }
        if (!asGroup && hasChildEdges(record.child)) return ForgetRefusal.CHILD_HAS_CHILD_EDGES
        val path = PathKey.of(edge)
        if (transferMatrices().any { path in it }) return ForgetRefusal.TRANSFER_ROWS
        if (lifecycle == Lifecycle.PREPARED) {
            return if (carriesHistory(edge)) ForgetRefusal.PREPARED_CARRIES_HISTORY else null
        }
        val effLeaf = effLeafSpentTotal(edge)
        val effRollup = effRollupSpentTotal(edge)
        if (checkedAdd(checkedAdd(effLeaf, effRollup), counterValue(returned, edge)) > effIssuedTotal(edge)) {
            return ForgetRefusal.PER_EDGE_SAFETY
        }
        if (effLeaf < 0L || effRollup < 0L) return ForgetRefusal.NEGATIVE_EFFECTIVE_SPEND
        val replicas = replicasOnEdge(edge)
        if (replicas.any { netInflow(edge, it) < 0L || effLeafSpentSlot(edge, it) < 0L }) return ForgetRefusal.NEGATIVE_FOLD
        if (edge(edge)?.outstanding != 0L) return ForgetRefusal.OUTSTANDING
        // A group's edge carried what its children spent, so it strands it: the group's books are
        // checked whole, across its inbound edges, by [groupRefusal].
        if (asGroup) return null
        if (replicas.any { strandedOn(edge, it) != 0L }) return ForgetRefusal.STRANDED
        if (replicas.any { holdings(record.child, it) != 0L }) return ForgetRefusal.CHILD_HOLDS
        return null
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Enumeration + test-support accessors (internal — used by validate and tests)
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Whether this state's index is built, by a read or carried over by [piece]. Test support: it
     * lets a property test count the histories in which a carry was actually taken.
     */
    internal fun isIndexBuilt(): Boolean = index.isInitialized()

    /** The record set under [id] (empty if unknown) — [HeddleInternalApi], test support. */
    internal fun recordsOf(id: AttachmentId): Set<AttachmentRecord> = records[id] ?: emptySet()

    /** Whether every mint record is at [root]; true for a ledger with none. Allocates nothing. */
    internal fun mintedOnlyAt(root: GroupId): Boolean = minted.values.all { it.root == root }

    /** The [MintRecord] under [id], or `null` when there is none. */
    internal fun mintRecord(id: MintId): MintRecord? = minted[id]

    /** Every [MintId] this ledger holds a record under. */
    internal fun mintIds(): Set<MintId> = minted.keys

    /** The highest topology-grammar generation over [allEdges], and how many edges carry it; from the index. */
    internal fun generationTop(): GenerationTop = index.value.generationTop

    /** Every edge any of whose records names [child] as its child, in any lifecycle, sorted; from the index. */
    internal fun inboundEdges(child: GroupId): List<AttachmentId> = index.value.inbound[child].orEmpty()

    /** Every edge any of whose records names [parent] as its parent, in any lifecycle, sorted; from the index. */
    internal fun childEdgesOf(parent: GroupId): List<AttachmentId> = childEdges(parent)

    /**
     * Whether any edge, in any lifecycle, names [group] as its parent: the edges [holdings] subtracts
     * from [group]. Deliberately not [isLeaf], whose meaning is a scheduling question (#3191).
     */
    internal fun hasChildEdges(group: GroupId): Boolean = childEdges(group).isNotEmpty() || group in forgotten.outflow

    /** The highest generation any edge this ledger has forgotten carried, or `-1`: part of the generation floor. */
    internal fun forgottenGenerationFloor(): Long = forgotten.generationFloor

    /**
     * Whether this ledger has forgotten anything: `true` once a retired edge has been folded away
     * into the ledger's forgotten totals, `false` while every edge it ever held is still kept whole.
     *
     * Forgetting removes slots, so it is not a join: it is one writer's act, and only a [LocalHeddle]
     * does it. A replicated ledger never forgets, so a ledger arriving from a peer with this `true` is
     * foreign or corrupt, and `:kuilt-heddle` refuses one at decode.
     */
    public fun hasForgotten(): Boolean = !forgotten.isEmpty()

    /**
     * Every edge id a record, a lifecycle or a counter mentions. **Not gauges:** an edge carried only
     * by a [Gauge], as a seat's patch is, is not here; [namedEdges] adds it. The readers that keep
     * this narrower set read only what a gauge-only edge has none of, records and counters, or must
     * agree with [mentions] and the index's generation top, which read the same three sources (#3911).
     */
    internal fun allEdges(): Set<AttachmentId> =
        records.keys + lifecycle.keys + allEdgeCounters().flatMapTo(HashSet()) { it.keys }

    /**
     * Every edge this ledger, read as a delta, writes: [allEdges] and the edges it carries a [Gauge]
     * for. Piecing it into any ledger leaves every other edge's record, lifecycle, [EdgeSummary],
     * gauge and base issuance as they were, which is what lets a cache keyed on those revisit only
     * these (heddle-design §7.3, *Kept in step by identity*). [allEdges] alone misses a seat, whose
     * patch is a gauge and nothing else.
     */
    internal fun namedEdges(): Set<AttachmentId> = allEdges() + gauges.keys

    /**
     * The **live inbound** edges of [child] — every non-divergent edge whose record targets [child]
     * and whose lifecycle is [Lifecycle.ACTIVE] or [Lifecycle.CLOSING] (a still-draining closing edge
     * counts; it can carry entitlement). Sorted by id so every peer folds the same order.
     *
     * This is [LedgerConflict.DualActiveInbound]'s predicate over the non-divergent edges. The conflict
     * counts every live edge in the inbound index, a divergent edge included, so such an edge counts
     * toward it without being listed here. The **H5 control plane**
     * reads it *before* applying an `activate` proposal so the log's serialization can refuse the
     * loser of two overlapping reshapes as a structured conflict — instead of letting both apply and
     * quarantine the lineage (design §9, §5.2, §10.11).
     *
     * A healthy ledger answers at most one edge for any child. Empty for a child nothing feeds, or one
     * fed only by edges still [Lifecycle.PREPARED] or already [Lifecycle.RETIRED].
     */
    public fun liveInboundEdges(child: GroupId): List<AttachmentId> =
        index.value.inbound[child].orEmpty().filter { e ->
            recordOf(e)?.child == child &&
                lifecycleOf(e).let { it == Lifecycle.ACTIVE || it == Lifecycle.CLOSING }
        }

    /**
     * The **RETIRED inbound** edges of [child] — every non-divergent edge whose record targets [child]
     * and whose lifecycle is [Lifecycle.RETIRED]. These are the edges a raced advisory-retire may have
     * stranded budget on ([reconcileStranded]); the **H5 control plane** reads it on its log-pure
     * projection to gate a reconciliation witness (§9 #3, §5.4). [HeddleInternalApi] — control-plane + test support.
     */
    @HeddleInternalApi
    public fun retiredInboundEdges(child: GroupId): List<AttachmentId> =
        index.value.inbound[child].orEmpty().filter { recordOf(it)?.child == child && lifecycleOf(it) == Lifecycle.RETIRED }

    /** The edge ids carrying a base `issued` slot — the control plane's reconciliation witness-shape gate. */
    @HeddleInternalApi
    public fun issuedEdges(): Set<AttachmentId> = issued.keys

    /** The edge ids carrying a `returned` slot — the control plane's reconciliation witness-shape gate. */
    internal fun returnedEdges(): Set<AttachmentId> = returned.keys

    /** The edge ids carrying an `issuedRelocIn` slot — where a re-home's credit legally lands. */
    @HeddleInternalApi
    public fun issuedRelocInEdges(): Set<AttachmentId> = issuedRelocIn.keys

    /**
     * The donors holding a transfer row at [edge]'s path key — the rows a generation move off [edge]
     * would abandon (#2366). Empty for an edge nobody has handed entitlement across.
     * `internal` — the [relocationPatch] precondition reads the same map; test support.
     */
    internal fun transferDonorsOn(edge: AttachmentId): Set<ReplicaId> =
        transfers[PathKey.of(edge)]?.keys ?: emptySet()

    /** The donor rows recorded at [path] (empty if none) — [HeddleInternalApi], test support. */
    @HeddleInternalApi
    public fun transfersAt(path: PathKey): Map<ReplicaId, GCounter> = transfers[path] ?: emptyMap()

    /**
     * The donors an earlier move carried a row *onto* [edge] for — exactly the set
     * [unackedCarriedDonors] enumerates, before either of its filters. [HeddleInternalApi], test support: an
     * arm asserting that a donor was or was not *refused* has to establish first that the
     * enumeration reaches it at all, or it proves nothing about the filters.
     */
    internal fun carriedDonorsOn(edge: AttachmentId): Set<ReplicaId> =
        transferRelocIn[PathKey.of(edge)]?.keys ?: emptySet()

    /**
     * `transferRelocIn − transferRelocOut` for one hand-off at [edge] — the residual
     * [unackedCarriedDonors] filters on. [HeddleInternalApi], test support.
     */
    @HeddleInternalApi
    public fun carriedResidualOn(edge: AttachmentId, donor: ReplicaId, to: ReplicaId): Long =
        carriedResidual(PathKey.of(edge), donor, to)

    /** Every group named as a parent or child by any (singleton or divergent) record, or as the parent of a forgotten edge. */
    internal fun allGroups(): Set<GroupId> =
        records.values.flatten().flatMapTo(HashSet()) { listOf(it.parent, it.child) } + forgotten.outflow.keys

    /** Every replica that authored a slot, holds a mint, or sent/received a transfer. */
    internal fun allReplicas(): Set<ReplicaId> {
        val out = HashSet<ReplicaId>()
        for (m in minted.values) out += m.holder
        for (map in allEdgeCounters()) {
            for (counter in map.values) out += counter.replicas()
        }
        for (rows in transfers.values) {
            for ((donor, row) in rows) { out += donor; out += row.replicas() }
        }
        out += forgotten.replicas()
        return out
    }

    /** Total minted supply. */
    @HeddleInternalApi
    public fun mintedTotal(): Long = minted.values.fold(0L) { acc, m -> checkedAdd(acc, m.amount) }

    /**
     * The distinct groups supply has been minted at, sorted by id: the roots of the trees this
     * ledger funds. One on a healthy ledger, and empty before the first mint. More than one is the
     * [LedgerConflict.MultipleRoots] fault (#1751), so a caller about to mint can ask it first rather
     * than learn of the fault afterwards.
     *
     * A zero-amount record counts: it is still evidence of a mint act on a second tree, and
     * excluding it would make the report depend on an amount the fault has nothing to do with.
     */
    public fun mintedRoots(): List<GroupId> = minted.values.mapTo(HashSet()) { it.root }.sorted()

    /**
     * Total service charged where an edge is a path's final edge (the conservation term), at
     * **effective** values — a relocation moves leaf spend between edges in equal and opposite
     * amounts, so this sum is invariant under any move. The leaf spend of every forgotten edge is
     * in it too, folded, so it is invariant under forgetting as well.
     */
    @HeddleInternalApi
    public fun leafSpentTotal(): Long =
        allEdges().fold(forgotten.leafSpend.values.fold(0L, ::checkedAdd)) { acc, e -> checkedAdd(acc, effLeafSpentTotal(e)) }

    /** [r]'s effective issuance across [edge] — `issued + issuedRelocIn`. [HeddleInternalApi], test support. */
    @HeddleInternalApi
    public fun effectiveIssued(edge: AttachmentId, r: ReplicaId): Long = effIssuedSlot(edge, r)

    /**
     * The raw **stored** slot value of one counter [family] at `(edge, r)`. Every family is grow-only,
     * so this value never falls under [piece] — the property the lattice rests on, and the one the
     * derived effective reads deliberately do not have. [HeddleInternalApi], test support.
     */
    @HeddleInternalApi
    public fun storedSlot(family: CounterFamily, edge: AttachmentId, r: ReplicaId): Long =
        slot(counterMap(family), edge, r)

    private fun counterMap(family: CounterFamily): Map<AttachmentId, GCounter> = when (family) {
        CounterFamily.ISSUED -> issued
        CounterFamily.RETURNED -> returned
        CounterFamily.LEAF_SPENT -> leafSpent
        CounterFamily.ROLLUP_SPENT -> rollupSpent
        CounterFamily.ISSUED_RELOC_IN -> issuedRelocIn
        CounterFamily.LEAF_RELOC_IN -> leafRelocIn
        CounterFamily.LEAF_RELOC_OUT -> leafRelocOut
        CounterFamily.ROLLUP_RELOC_IN -> rollupRelocIn
        CounterFamily.ROLLUP_RELOC_OUT -> rollupRelocOut
    }

    /**
     * The sub-ledger restricted to [id]'s own components (plus its path's transfer
     * rows). Pins the projection homomorphism (design §10.8): restriction to an
     * edge's components commutes with [piece]. [HeddleInternalApi] — test support.
     */
    @HeddleInternalApi
    public fun projectEdge(id: AttachmentId): EntitlementLedger = of(
        records = records[id]?.let { mapOf(id to it) } ?: emptyMap(),
        issued = issued[id]?.let { mapOf(id to it) } ?: emptyMap(),
        returned = returned[id]?.let { mapOf(id to it) } ?: emptyMap(),
        leafSpent = leafSpent[id]?.let { mapOf(id to it) } ?: emptyMap(),
        rollupSpent = rollupSpent[id]?.let { mapOf(id to it) } ?: emptyMap(),
        transfers = transfers[PathKey.of(id)]?.let { mapOf(PathKey.of(id) to it) } ?: emptyMap(),
        transferRelocIn = transferRelocIn[PathKey.of(id)]?.let { mapOf(PathKey.of(id) to it) } ?: emptyMap(),
        transferRelocOut = transferRelocOut[PathKey.of(id)]?.let { mapOf(PathKey.of(id) to it) } ?: emptyMap(),
        lifecycle = lifecycle[id]?.let { mapOf(id to it) } ?: emptyMap(),
        issuedRelocIn = issuedRelocIn[id]?.let { mapOf(id to it) } ?: emptyMap(),
        leafRelocIn = leafRelocIn[id]?.let { mapOf(id to it) } ?: emptyMap(),
        leafRelocOut = leafRelocOut[id]?.let { mapOf(id to it) } ?: emptyMap(),
        rollupRelocIn = rollupRelocIn[id]?.let { mapOf(id to it) } ?: emptyMap(),
        rollupRelocOut = rollupRelocOut[id]?.let { mapOf(id to it) } ?: emptyMap(),
        gauges = gauges[id]?.let { mapOf(id to it) } ?: emptyMap(),
    )

    /**
     * This state with every [Gauge] entry removed and all sixteen other components untouched.
     *
     * `internal` — and it exists for exactly one caller: the **negative control** that splits a
     * [delegate] patch so its counters travel without their checkpoint, and thereby demonstrates
     * that the same-patch rule in [delegate] is load-bearing rather than stylistic. Without a way
     * to express that split the rule would be an unenforced convention, and the next refactor
     * would delete it with a green suite.
     *
     * Nothing in production may call this. Publishing a patch built this way is precisely the
     * F1 double count.
     */
    internal fun withoutGauges(): EntitlementLedger = EntitlementLedger(
        records, minted, issued, returned, leafSpent, rollupSpent, transfers, lifecycle,
        issuedRelocIn, leafRelocIn, leafRelocOut, rollupRelocIn, rollupRelocOut, gauges = emptyMap(),
        transferRelocIn = transferRelocIn, transferRelocOut = transferRelocOut, forgotten = forgotten,
    )

    /**
     * Structural equality over **every** lattice component.
     *
     * This is not a convenience: it is load-bearing for replication. `Quilter` gates every write
     * path on it — `MutableStateFlow.update` stores nothing when `old == new`, and anti-entropy
     * both heals and pushes back only on `merged != current`. A component omitted here is therefore
     * a component whose patches are **silently discarded**, on the authoring node and on every
     * receiver, unrecoverably: a delta touching only that component compares equal to the state it
     * would have changed, so it is neither applied nor re-requested.
     *
     * `EntitlementLedgerComponentTest` walks every component and reds if one stops being observable
     * through `equals`/`hashCode`/`toString`; its JVM arm derives the component set by reflection,
     * so a new constructor parameter fails there rather than going quietly unobservable (as
     * `transferRelocIn`/`transferRelocOut` did, #2366).
     */
    override fun equals(other: Any?): Boolean =
        other is EntitlementLedger &&
            records == other.records &&
            minted == other.minted &&
            issued == other.issued &&
            returned == other.returned &&
            leafSpent == other.leafSpent &&
            rollupSpent == other.rollupSpent &&
            transfers == other.transfers &&
            lifecycle == other.lifecycle &&
            issuedRelocIn == other.issuedRelocIn &&
            leafRelocIn == other.leafRelocIn &&
            leafRelocOut == other.leafRelocOut &&
            rollupRelocIn == other.rollupRelocIn &&
            rollupRelocOut == other.rollupRelocOut &&
            gauges == other.gauges &&
            transferRelocIn == other.transferRelocIn &&
            transferRelocOut == other.transferRelocOut &&
            forgotten == other.forgotten

    override fun hashCode(): Int {
        var h = records.hashCode()
        h = 31 * h + minted.hashCode()
        h = 31 * h + issued.hashCode()
        h = 31 * h + returned.hashCode()
        h = 31 * h + leafSpent.hashCode()
        h = 31 * h + rollupSpent.hashCode()
        h = 31 * h + transfers.hashCode()
        h = 31 * h + lifecycle.hashCode()
        h = 31 * h + issuedRelocIn.hashCode()
        h = 31 * h + leafRelocIn.hashCode()
        h = 31 * h + leafRelocOut.hashCode()
        h = 31 * h + rollupRelocIn.hashCode()
        h = 31 * h + rollupRelocOut.hashCode()
        h = 31 * h + gauges.hashCode()
        h = 31 * h + transferRelocIn.hashCode()
        h = 31 * h + transferRelocOut.hashCode()
        h = 31 * h + forgotten.hashCode()
        return h
    }

    override fun toString(): String =
        "EntitlementLedger(records=$records, minted=$minted, issued=$issued, " +
            "returned=$returned, leafSpent=$leafSpent, rollupSpent=$rollupSpent, " +
            "transfers=$transfers, lifecycle=$lifecycle, issuedRelocIn=$issuedRelocIn, " +
            "leafRelocIn=$leafRelocIn, leafRelocOut=$leafRelocOut, " +
            "rollupRelocIn=$rollupRelocIn, rollupRelocOut=$rollupRelocOut, gauges=$gauges, " +
            "transferRelocIn=$transferRelocIn, transferRelocOut=$transferRelocOut, forgotten=$forgotten)"

    /**
     * The derived topology [index] holds. Every list is sorted by [AttachmentId] and every map is
     * read-only once built; an [EdgeIndex] is shared between ledger states, never copied.
     *
     * @property children every edge any of whose records names the group as parent, retired included.
     * @property inbound every edge any of whose records names the group as child.
     * @property unretired the [children] whose lifecycle is not [Lifecycle.RETIRED].
     * @property retiredOutflow per parent and replica, `Σ effIssued − returned` over the retired
     *   [children], exact. Zero entries are absent.
     * @property generationTop the highest topology-grammar generation over [allEdges], retired edges
     *   included, and how many edges carry it: the floor [Topology.diff] and
     *   [Topology.attach] number new edges above, read here without a pass over every edge.
     */
    private class EdgeIndex(
        val children: Map<GroupId, List<AttachmentId>>,
        val inbound: Map<GroupId, List<AttachmentId>>,
        val unretired: Map<GroupId, List<AttachmentId>>,
        val retiredOutflow: Map<GroupId, Map<ReplicaId, Int128>>,
        val generationTop: GenerationTop,
    )

    public companion object {
        /** The empty ledger: no topology, no supply, no accounting. The lattice bottom. */
        public val ZERO: EntitlementLedger =
            EntitlementLedger(emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap())

        /**
         * A ledger seeded with root supply for one **mint act**: each
         * `(replica, amount)` in [mint] becomes a [MintRecord] credited to that
         * replica, keyed by a [MintId] unique to this act.
         *
         * [nonce] identifies the mint act and MUST be distinct across independent
         * acts (a fresh value per commit; a sequence number, a Raft log index, a
         * UUID). This is load-bearing, not decoration: mints are keyed so that two
         * *distinct* acts crediting the same holder **union** rather than
         * max-collide into one lost mint (design fix 4). The same act observed on
         * two peers carries the same [nonce], so it converges to one entry. No edges
         * yet — the topology is grown by the mutators (a later phase). Every amount
         * must be non-negative.
         *
         * [root] names the tree this supply belongs to, and every [MintRecord] carries it (#1751),
         * so the supply is creditable at [root] and nowhere else. A ledger should still have
         * **exactly one bootstrap** — merging two leaves two rootless groups, each holding its own
         * supply, which [validate] reports as [LedgerConflict.MultipleRoots] — but the merge no
         * longer double-counts either one. See the "One root per ledger" section of the class KDoc.
         */
        public fun bootstrap(root: GroupId, mint: Map<ReplicaId, Long>, nonce: String): EntitlementLedger {
            val minted = mint.entries.associate { (holder, amount) ->
                MintId("${root.value}#$nonce#${holder.value}") to MintRecord(root, holder, amount)
            }
            return EntitlementLedger(
                records = emptyMap(),
                minted = minted,
                issued = emptyMap(),
                returned = emptyMap(),
                leafSpent = emptyMap(),
                rollupSpent = emptyMap(),
                transfers = emptyMap(),
            )
        }

        /**
         * Directly assemble a ledger from its components. `internal` — the public
         * way to build a non-trivial ledger is via the mutators (a later phase);
         * this exists so this phase's lattice-law tests can construct arbitrary
         * states of the still-inert lattice.
         *
         * The three `forgotten…` parameters assemble the seventeenth component, the fold of the
         * edges a ledger has forgotten (`ForgottenEdges`): `forgottenOutflow` per parent and
         * replica, `forgottenLeafSpend` per replica, and `forgottenGenerationFloor`, `-1` for none.
         * A ledger with no fold cannot take one: its [EntitlementLedger.piece] throws on any operand
         * that carries a fold, and a ledger with a fold takes only an operand holding the same fold
         * or none. So the lattice-law generators leave them at their defaults. A negative fold
         * cannot be built: a negative outflow or leaf spend, or a floor below `-1`, throws
         * [IllegalArgumentException].
         */
        @HeddleInternalApi
        @OptIn(ExperimentalVersionOverloading::class)
        public fun of(
            records: Map<AttachmentId, Set<AttachmentRecord>> = emptyMap(),
            minted: Map<MintId, MintRecord> = emptyMap(),
            issued: Map<AttachmentId, GCounter> = emptyMap(),
            returned: Map<AttachmentId, GCounter> = emptyMap(),
            leafSpent: Map<AttachmentId, GCounter> = emptyMap(),
            rollupSpent: Map<AttachmentId, GCounter> = emptyMap(),
            transfers: Map<PathKey, Map<ReplicaId, GCounter>> = emptyMap(),
            lifecycle: Map<AttachmentId, Lifecycle> = emptyMap(),
            issuedRelocIn: Map<AttachmentId, GCounter> = emptyMap(),
            leafRelocIn: Map<AttachmentId, GCounter> = emptyMap(),
            leafRelocOut: Map<AttachmentId, GCounter> = emptyMap(),
            rollupRelocIn: Map<AttachmentId, GCounter> = emptyMap(),
            rollupRelocOut: Map<AttachmentId, GCounter> = emptyMap(),
            gauges: Map<AttachmentId, Gauge> = emptyMap(),
            transferRelocIn: Map<PathKey, Map<ReplicaId, GCounter>> = emptyMap(),
            transferRelocOut: Map<PathKey, Map<ReplicaId, GCounter>> = emptyMap(),
            @IntroducedAt("0.7.5") forgottenOutflow: Map<GroupId, Map<ReplicaId, Long>> = emptyMap(),
            @IntroducedAt("0.7.5") forgottenLeafSpend: Map<ReplicaId, Long> = emptyMap(),
            @IntroducedAt("0.7.5") forgottenGenerationFloor: Long = -1L,
            @IntroducedAt("0.7.5") origins: Map<GroupId, Int128> = emptyMap(),
        ): EntitlementLedger =
            EntitlementLedger(
                records, minted, issued, returned, leafSpent, rollupSpent, transfers, lifecycle,
                issuedRelocIn, leafRelocIn, leafRelocOut, rollupRelocIn, rollupRelocOut,
                withOriginsTranslated(gauges, records, origins),
                transferRelocIn, transferRelocOut,
                ForgottenEdges(forgottenOutflow, forgottenLeafSpend, forgottenGenerationFloor),
            )

        /**
         * [gauges] as positions with no origin, given the [origins] a 0.7.5 ledger held per parent
         * (design §7.1, "0.7.6 reads format 1 by translating"). 0.7.5 picked on
         * `stored − ⌊O · w · G⌋`, so each gauge under a parent with an origin `O` puts the share
         * back rounded up: `stored − ⌊O · w · G⌋ + ⌈O · w · G⌉`. A child whose grid `O` is whole on
         * keeps its stored position, and any other moves up one tick, once: penalty, never credit
         * (§10.5). An edge with no gauge has no position, and an edge with no single record no
         * weight, so neither moves.
         */
        private fun withOriginsTranslated(
            gauges: Map<AttachmentId, Gauge>,
            records: Map<AttachmentId, Set<AttachmentRecord>>,
            origins: Map<GroupId, Int128>,
        ): Map<AttachmentId, Gauge> {
            if (origins.values.all { it == Int128.ZERO }) return gauges
            return gauges.mapValues { (id, gauge) ->
                val record = records[id]?.singleOrNull() ?: return@mapValues gauge
                val origin = origins[record.parent] ?: return@mapValues gauge
                val lift = originTicks(origin, record.weight, Rounding.CEILING) - originTicks(origin, record.weight)
                if (lift == Int128.ZERO) gauge else gaugeAt(gauge.ticks + lift, gauge.folded)
            }
        }
    }
}

/**
 * The outcome of one [EntitlementLedger] lineage walk: the root→group edge list, or `null`
 * when the lineage is quarantined, plus whether the walked group lies **on** a topology cycle.
 */
private class LineageWalk(val edges: List<AttachmentId>?, val onCycle: Boolean) {
    companion object {
        /** Quarantined for a non-cycle reason (divergent record, dual live inbound, no live path). */
        val QUARANTINED: LineageWalk = LineageWalk(edges = null, onCycle = false)
    }
}

/**
 * The nine per-edge [GCounter] families of [EntitlementLedger] — four base, five relocation.
 * Names one family for [EntitlementLedger.storedSlot], whose contract is that **every** family is
 * grow-only: no `piece` on any state may lower a stored slot. [HeddleInternalApi] — test + derivation support.
 */
@HeddleInternalApi
public enum class CounterFamily {
    ISSUED,
    RETURNED,
    LEAF_SPENT,
    ROLLUP_SPENT,
    ISSUED_RELOC_IN,
    LEAF_RELOC_IN,
    LEAF_RELOC_OUT,
    ROLLUP_RELOC_IN,
    ROLLUP_RELOC_OUT,
}

/**
 * The overflow-checked aggregate of one [GCounter]: `Σ_r counter[r]`, folded through
 * [checkedAdd] so an overflow throws this module's own [ArithmeticException].
 *
 * [GCounter.value] also refuses a sum that does not fit, since #3318, and [GCounter.inc] refuses
 * an overflowing slot; this fold predates both and keeps the module's own failure. Before #3318
 * `value` was a bare `Long` sum that **wrapped**, which is what this guards. Every *honest* state reaching
 * this module is mint-bounded, so no sum of real slots can approach [Long.MAX_VALUE]; but an
 * adversarial or corrupted **deserialized** state carries whatever slot values the wire said,
 * and a silent wrap there would hand [EntitlementLedger.validate] and [EntitlementLedger.edge]
 * a negative aggregate that reads as *less* charged than nothing. §10.12 says arithmetic that
 * would exceed `Long` fails deterministically and never wraps; routing every aggregate read
 * through here is what makes that true of a state this module did not itself construct.
 */
private fun checkedCounterValue(counter: GCounter): Long =
    counter.replicas().fold(0L) { acc, r -> checkedAdd(acc, counter.count(r)) }

private fun counterValue(counters: Map<AttachmentId, GCounter>, id: AttachmentId): Long =
    counters[id]?.let(::checkedCounterValue) ?: 0L

/** The single `(id, r)` slot value, or 0. */
private fun slot(counters: Map<AttachmentId, GCounter>, id: AttachmentId, r: ReplicaId): Long =
    counters[id]?.count(r) ?: 0L

/** A `GCounter` carrying just the `(id, r)` slot bumped to its new absolute value (overflow-checked). */
private fun bumpedSlot(counters: Map<AttachmentId, GCounter>, id: AttachmentId, r: ReplicaId, by: Long): GCounter =
    GCounter.of(r to checkedAdd(slot(counters, id, r), by))

/** Merge a single `(edge, r) = value` slot into a witness accumulator (skips non-positive). */
private fun addSlot(acc: HashMap<AttachmentId, GCounter>, edge: AttachmentId, r: ReplicaId, value: Long) {
    if (value <= 0L) return
    val one = GCounter.of(r to value)
    acc[edge] = acc[edge]?.piece(one) ?: one
}

/**
 * One `(fenced edge, replica)` slot of a relocation derivation, carried from the deriving pass to
 * the building pass so the two agree by construction.
 *
 * The split exists because the `n ≥ sp` precondition is a property of **all** of one replica's
 * fenced edges together, not of each edge alone (#1895) — so every slot has to be derived before
 * any of them can be drained. Holding the derived values rather than recomputing them in the second
 * pass is deliberate: two copies of this arithmetic could drift, and it is conservation-critical.
 *
 * Construct it with **named arguments**: nine of the twelve parameters are bare `Long`s, so a
 * transposed `relLeafOut`/`relRollOut` or `lsp`/`rsp` compiles clean and silently mis-drains — the
 * one drift vector carrying the values instead of recomputing them does not already close.
 *
 * @property n `iss - ret`, this slot's cover — what the edge can fund.
 * @property lsp the slot's effective leaf spend.
 * @property rsp the slot's effective roll-up spend.
 */
private data class DrainedSlot(
    val edge: AttachmentId,
    val replica: ReplicaId,
    val acked: SlotFinals,
    val relIssIn: Long,
    val relLeafIn: Long,
    val relRollIn: Long,
    val relLeafOut: Long,
    val relRollOut: Long,
    val iss: Long,
    val n: Long,
    val lsp: Long,
    val rsp: Long,
)

/**
 * Accumulates `(family, edge, replica) → absolute value` writes into one [EntitlementLedger] delta.
 *
 * The relocation derivation writes across all nine per-edge counter families at once, and a
 * hand-rolled nine-map accumulator at each call site is where a family gets silently forgotten.
 * Non-positive values are skipped (a zero slot is the lattice bottom — shipping it says nothing);
 * repeated writes to one slot join by max, matching the wire semantics exactly.
 */
private class EdgePatchBuilder {
    private val families = HashMap<CounterFamily, HashMap<AttachmentId, GCounter>>()
    private val rows = HashMap<TransferRelocation, HashMap<PathKey, MutableMap<ReplicaId, GCounter>>>()

    fun put(family: CounterFamily, edge: AttachmentId, r: ReplicaId, value: Long) {
        if (value <= 0L) return
        addSlot(families.getOrPut(family) { HashMap() }, edge, r, value)
    }

    /** One `(path, donor, recipient)` cell of a transfer relocation matrix, at its absolute value. */
    fun putRow(half: TransferRelocation, path: PathKey, donor: ReplicaId, to: ReplicaId, value: Long) {
        if (value <= 0L) return
        val matrix = rows.getOrPut(half) { HashMap() }.getOrPut(path) { HashMap() }
        matrix[donor] = (matrix[donor] ?: GCounter.ZERO).piece(GCounter.of(to to value))
    }

    private fun of(family: CounterFamily): Map<AttachmentId, GCounter> = families[family] ?: emptyMap()

    private fun rowsOf(half: TransferRelocation): Map<PathKey, Map<ReplicaId, GCounter>> =
        rows[half] ?: emptyMap()

    fun build(): EntitlementLedger = EntitlementLedger.of(
        issued = of(CounterFamily.ISSUED),
        returned = of(CounterFamily.RETURNED),
        leafSpent = of(CounterFamily.LEAF_SPENT),
        rollupSpent = of(CounterFamily.ROLLUP_SPENT),
        issuedRelocIn = of(CounterFamily.ISSUED_RELOC_IN),
        leafRelocIn = of(CounterFamily.LEAF_RELOC_IN),
        leafRelocOut = of(CounterFamily.LEAF_RELOC_OUT),
        rollupRelocIn = of(CounterFamily.ROLLUP_RELOC_IN),
        rollupRelocOut = of(CounterFamily.ROLLUP_RELOC_OUT),
        transferRelocIn = rowsOf(TransferRelocation.IN),
        transferRelocOut = rowsOf(TransferRelocation.OUT),
    )
}

/**
 * The two transfer **relocation** matrices of [EntitlementLedger], as [EdgePatchBuilder.putRow]'s
 * selector. Named rather than a `Boolean`, for the same reason [CounterFamily] is: the two halves
 * are equal and opposite, so a transposed selector produces a perfectly well-formed patch that
 * cancels the live key and credits the dead one — silent, sum-preserving, and exactly the class of
 * defect this pair exists to make impossible.
 */
private enum class TransferRelocation {
    /** The live key's credit. */
    IN,

    /** The dead key's cancellation. */
    OUT,
}

/**
 * One hand-off a generation move still owes: [amount] of `donor → to` declared final on [edge] and
 * not yet cancelled there by `transferRelocOut`. `private` — [EntitlementLedger.relocationPatch]'s
 * pass-0 scratch, the transfer analogue of `DrainedSlot`.
 */
private class PendingRow(
    val edge: AttachmentId,
    val donor: ReplicaId,
    val to: ReplicaId,
    val amount: Long,
)

/** This map with each group's [adds] merged into its sorted list; `this` itself when there are none. */
private fun Map<GroupId, List<AttachmentId>>.withSortedAdds(
    adds: Map<GroupId, List<AttachmentId>>,
): Map<GroupId, List<AttachmentId>> {
    if (adds.isEmpty()) return this
    val out = HashMap<GroupId, List<AttachmentId>>(this)
    for ((group, added) in adds) out[group] = mergeSorted(this[group].orEmpty(), added)
    return out
}

/** [sorted] and [added] as one sorted list. [added] need not be sorted and must not overlap [sorted]. */
private fun mergeSorted(sorted: List<AttachmentId>, added: List<AttachmentId>): List<AttachmentId> {
    if (added.isEmpty()) return sorted
    val extra = added.sorted()
    val out = ArrayList<AttachmentId>(sorted.size + extra.size)
    var i = 0
    var j = 0
    while (i < sorted.size && j < extra.size) {
        if (sorted[i] <= extra[j]) out.add(sorted[i++]) else out.add(extra[j++])
    }
    while (i < sorted.size) out.add(sorted[i++])
    while (j < extra.size) out.add(extra[j++])
    return out
}

/**
 * [prior] with these per-group, per-replica deltas applied, zero entries dropped. Returns [prior]
 * itself when every delta nets to zero, so an unchanged fold is shared rather than copied.
 */
private fun Map<GroupId, Map<ReplicaId, WideSum>>.settle(
    prior: Map<GroupId, Map<ReplicaId, Int128>>,
): Map<GroupId, Map<ReplicaId, Int128>> {
    var out: HashMap<GroupId, Map<ReplicaId, Int128>>? = null
    for ((group, deltas) in this) {
        val before = prior[group].orEmpty()
        var row: HashMap<ReplicaId, Int128>? = null
        for ((r, d) in deltas) {
            val change = d.toInt128()
            if (change == Int128.ZERO) continue
            val target = row ?: HashMap(before)
            row = target
            val next = (target[r] ?: Int128.ZERO) + change
            if (next == Int128.ZERO) target.remove(r) else target[r] = next
        }
        if (row == null) continue
        val target = out ?: HashMap(prior)
        out = target
        if (row.isEmpty()) target.remove(group) else target[group] = row
    }
    return out ?: prior
}

/**
 * [mergeValues], except that an empty side returns the other side itself rather than a copy of it.
 * Sound only because a ledger never mutates a map once it holds it.
 */
private inline fun <K, V> Map<K, V>.joinValues(other: Map<K, V>, combine: (mine: V, theirs: V) -> V): Map<K, V> =
    when {
        other.isEmpty() -> this
        isEmpty() -> other
        else -> mergeValues(other, combine)
    }

private fun Map<AttachmentId, GCounter>.mergeEdgeCounters(
    other: Map<AttachmentId, GCounter>,
): Map<AttachmentId, GCounter> = joinValues(other) { mine, theirs -> mine.piece(theirs) }

private fun Map<ReplicaId, GCounter>.mergeRows(
    other: Map<ReplicaId, GCounter>,
): Map<ReplicaId, GCounter> = joinValues(other) { mine, theirs -> mine.piece(theirs) }
