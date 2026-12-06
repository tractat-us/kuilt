package us.tractat.kuilt.heddle

import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.math.Int128
import us.tractat.kuilt.math.Rounding
import us.tractat.kuilt.math.mulDiv
import us.tractat.kuilt.math.plusOrNull
import us.tractat.kuilt.math.timesOrNull
import us.tractat.kuilt.math.timesWide

/**
 * Where a [FairShareAllocator] reads the ledger and lands its writes.
 *
 * In `:kuilt-heddle` this is the replicator that keeps the ledger converged across peers. For a
 * single process it can be as small as a `var` holding the latest [EntitlementLedger].
 */
public interface LedgerCell {
    /** The ledger as it stands now. */
    public val current: EntitlementLedger

    /**
     * Run [transform] against the ledger **as it stands at the moment of writing** and apply the
     * patch it returns, or change nothing when it returns `null`. Reading and writing are one step:
     * no other write may land between them, because the allocator decides each grant on exactly
     * the state that grant lands on.
     *
     * @return whether a patch was applied.
     */
    public fun mutateOrSkip(transform: (EntitlementLedger) -> Patch<EntitlementLedger>?): Boolean
}

/** No child edge is held at a ceiling: what every caller outside a ceiling-aware engine passes. */
internal val NOT_HELD: (AttachmentId) -> Boolean = { false }

/**
 * One peer's fair-share scheduler: it hands this peer's holdings at a parent down to the children
 * that want them, one quantum at a time, in the order [HeddlePolicy] picks (design §7.3).
 *
 * It needs no network. Give it a [LedgerCell] and the current demand, and [schedule] runs
 * allocation rounds until nothing more can move. `HeddleNode` is this plus replication, a demand
 * board and reservations.
 *
 * ## What it remembers between calls
 *
 * The §10.6 wake clamps this peer has computed, and the demanding state each was derived from
 * (design §7.2; issue #1695). Beside them, each parent's **net-service clock**, and where it stood
 * when this peer saw each child stop asking, which is what moves a child that comes back (#3376).
 * All of it is **scheduler-local**: never replicated, never in the ledger. A divergent offset
 * reorders one peer's grants but can never create entitlement.
 *
 * The demanding state is what makes the clamp an *edge* detector rather than a level one: `false`
 * means this peer has seen the child not competing, so the next round in which it competes is a
 * wake. An id that is *absent* has never been observed, and a seated one found competing is a wake
 * too, the restart rule (design §7.2, #3472): a first sighting says nothing about how long the
 * child idled, so this peer clamps it to the front, at the cost of its lag, once. That is every
 * child of a restarted `HeddleNode`, and a child another peer seated and ran. Seating a genuinely
 * new generation is the seat bump's job ([schedule]), not the clamp's.
 *
 * ## Two histories a first sighting cannot tell apart
 *
 * A clamped waker lands past the front by what its edge still has outstanding (#3721), so the
 * grants it holds stay counted as its service. What a first sighting cannot know is what the
 * child's siblings were doing when those grants were made. Take a child at `L + 8` holding 8, the
 * front, and a sibling at `L` holding nothing, both first seen asking. That ledger arises two ways:
 *
 * - The sibling was competing when the 8 was granted. An allocator that watched leaves a gap of 8.
 * - The sibling was idle when it was granted. An allocator that watched leaves a gap of 0.
 *
 * This one watched neither, and lands them 8 apart: the front child past itself by its 8, the
 * sibling at the front. That is right for the first history. In the second, the idle sibling
 * keeps up to the front child's outstanding of lag it should have forfeited. Clamping the front
 * child by less would credit the holder its unspent grants instead, the #3238 defect, and is ruled
 * out (#3721). So a clamp still never lowers a position, and forgives a waker only history, but it
 * can leave a sibling lag that kept memory would have taken: at most the outstanding of the child
 * it is clamped beside.
 *
 * That memory is a value too: [memory] exports it as an [AllocatorMemory] and the secondary
 * constructor takes one back, so a single-process caller can persist it beside its ledger, and can
 * ask "who would go next" of a throwaway allocator built over a copy without moving this one.
 *
 * ## Two ways to drive it
 *
 * - [schedule] runs grants until nothing more can move, against one [Demand] view, and writes them
 *   through a [LedgerCell]. That is the replicated node's shape: it tops children up to a target.
 * - [pickChild] makes **one** pick on a ledger value, with the seat and wake step reading one view
 *   (who is *waiting*) and the pick reading another (who is *eligible* for this slot). That is a
 *   lease's shape: a slot that only some children can run on must not make the others look idle,
 *   or the next time they are eligible they would be clamped as wakers they never were.
 *
 * ## Thread-safety
 *
 * **Not thread-safe.** That state is plain mutable maps, so one allocator belongs to one peer and
 * is called by one thread at a time. `HeddleNode` calls it only under its own lock.
 *
 * @param self the replica whose holdings this allocator delegates.
 * @param policy the quantum and sleeper credit the policy runs with.
 * @sample us.tractat.kuilt.heddle.sampleFairShareAllocator
 */
public class FairShareAllocator(
    private val self: ReplicaId,
    private val policy: PolicyConfig,
) {
    /**
     * The wake clamps this peer computed, wide, in ticks of each edge's own grid (#3353). A zero
     * offset is absent: an edge reads an absent one as zero, so storing it would spell one state
     * two ways. [AllocatorMemory] refuses one, so a loaded memory holds none, and every write
     * goes through [writeWakeOffset].
     */
    private var wakeOffsets = Slots<AttachmentId, Int128>()
    private var demandingObserved = Slots<AttachmentId, Boolean>()

    /**
     * Each parent's net-service clock (#3376): how far its asking children's kept service has moved
     * them, in [CLOCK_TICKS_PER_UNIT] ticks to a unit of virtual time. Signed, since a round whose
     * refunds outweigh its grants runs it backward. Only ever read as a difference against
     * [departures].
     */
    private var clocks = Slots<GroupId, Int128>()

    /** Each child's `baseIssued − returned` when its parent's clock last ran: what the next run measures from. */
    private var served = Slots<AttachmentId, Long>()

    /** Where its parent's clock stood when this peer saw a child stop asking, until it asks again. */
    private var departures = Slots<AttachmentId, Int128>()

    /** How far each child's shifts so far have run past its parent's clock, under one tick ([shiftOf]). */
    private var shiftRemainders = Slots<AttachmentId, ShiftRemainder>()

    /** [demandingObserved]'s ids by the parent they sit under, so a step reads one level of it, not the tree (#3199). */
    private var observedUnder = ObservedIndex()

    /**
     * Whether this is a trial ([trial]): its maps are layers over another allocator's, and the
     * observations it makes or drops reach [observedUnder] only when [commit] lands them, since that
     * index is the other allocator's. One write does reach the shared index from inside a trial,
     * refused trials included: [ObservedIndex.under] places ids loaded from an [AllocatorMemory]
     * under the parent their records name. That is harmless: an edge's record names one parent for
     * as long as the ledger holds it, so the placement is the one any later read would make.
     */
    private var isTrial = false

    /** This allocator's memory as an index reads a child ([ChildView]): its wake offset, and whether it was last seen asking. */
    private val view: ChildView = object : ChildView {
        override fun offsetTicks(id: AttachmentId): Int128 = wakeOffsets[id] ?: Int128.ZERO

        override fun asking(id: AttachmentId): Boolean = demandingObserved[id] == true
    }

    /**
     * The ledger value this allocator last pieced, with an index of each parent an indexed pick has
     * read (heddle-design §7.3, #3199). A cache: [IndexedLedger.indexAt] answers only for the very
     * value it carries, so a ledger that reached a pick some other way is read by the scan, never
     * through a stale index. Persistent, so a [fork] or a [trial] shares it.
     */
    private var carrier: IndexedLedger = IndexedLedger.of(EntitlementLedger.ZERO, view)

    /**
     * Whether a pick may read [carrier]: `false` only in the scanning twin a test compares an
     * indexed engine against. Carried to every [fork] and [trial].
     */
    internal var readsIndex: Boolean = true

    /**
     * What the index did for this allocator and every fork of it, or `null`, which counts nothing.
     * `null` unless a test installs one. An installed tally is shared, not copied, so the test reads
     * it across `atomically`'s forks; it is unguarded, so only a single-threaded test installs one.
     * A production engine has none, because a [LocalHeddleView] or a [WaitLine] forks the
     * allocator on a reader's thread while the writer's thread is picking (#3908's review).
     */
    internal var indexTally: IndexTally? = null

    /** Count into [indexTally], when a test installed one. */
    private inline fun tally(count: IndexTally.() -> Unit) {
        indexTally?.count()
    }

    /**
     * An allocator that resumes from [memory], as if it were the allocator [memory] was exported
     * from. Building one over a copy of a live allocator's [FairShareAllocator.memory] gives a
     * throwaway that picks exactly as the live one would next.
     */
    public constructor(self: ReplicaId, policy: PolicyConfig, memory: AllocatorMemory) : this(self, policy) {
        wakeOffsets.putAll(memory.wakeOffsets)
        demandingObserved.putAll(memory.demandingObserved)
        clocks.putAll(memory.clocks)
        served.putAll(memory.served)
        departures.putAll(memory.departures)
        shiftRemainders.putAll(memory.shiftRemainders)
        // A memory does not say which parent an edge sits under; the first step that reads it finds out.
        observedUnder.load(memory.demandingObserved.keys)
    }

    /**
     * What this allocator remembers right now, as an immutable value with its maps in key order.
     * A copy: later calls on this allocator do not change it. Costs one sort of each map, so read
     * it to persist or to preview, not on every pick.
     */
    public val memory: AllocatorMemory
        get() = AllocatorMemory(
            wakeOffsets = wakeOffsets.inKeyOrder(),
            demandingObserved = demandingObserved.inKeyOrder(),
            clocks = clocks.inKeyOrder(),
            served = served.inKeyOrder(),
            departures = departures.inKeyOrder(),
            shiftRemainders = shiftRemainders.inKeyOrder(),
        )

    /**
     * An allocator that remembers exactly what this one does, and that later calls on either leave
     * the other alone: [memory] without the sort, for a caller that copies on every call.
     */
    internal fun fork(): FairShareAllocator = FairShareAllocator(self, policy).also {
        it.wakeOffsets = wakeOffsets.copy()
        it.demandingObserved = demandingObserved.copy()
        it.clocks = clocks.copy()
        it.served = served.copy()
        it.departures = departures.copy()
        it.shiftRemainders = shiftRemainders.copy()
        it.observedUnder = observedUnder.copy()
        it.adoptIndexOf(this)
    }

    /** Take [other]'s carrier, read through this allocator's own view, its switch and its tally. */
    private fun adoptIndexOf(other: FairShareAllocator) {
        carrier = other.carrier.over(view)
        readsIndex = other.readsIndex
        indexTally = other.indexTally
    }

    /**
     * An allocator that reads what this one remembers and writes only layers over it (#3199): a
     * step tried on it costs what the step writes, not what the memory holds, and [commit] lands
     * the writes here. Until then this allocator is unchanged, so a demand view that reads it reads
     * the memory as it stood before the step, as it did when the trial was a whole [fork].
     */
    private fun trial(): FairShareAllocator = FairShareAllocator(self, policy).also {
        check(!isTrial) { "a trial is taken over an allocator, not over another trial" }
        it.wakeOffsets = wakeOffsets.layer()
        it.demandingObserved = demandingObserved.layer()
        it.clocks = clocks.layer()
        it.served = served.layer()
        it.departures = departures.layer()
        it.shiftRemainders = shiftRemainders.layer()
        it.observedUnder = observedUnder
        it.isTrial = true
        it.adoptIndexOf(this)
    }

    /** Land [trial]'s writes, a step at [parent], on this allocator: every observation it made or dropped is of a child of [parent]. */
    private fun commit(trial: FairShareAllocator, parent: GroupId) {
        trial.wakeOffsets.commit()
        trial.clocks.commit()
        trial.served.commit()
        trial.departures.commit()
        trial.shiftRemainders.commit()
        trial.demandingObserved.commit { edge, kept -> if (kept) observedUnder.place(parent, edge) else observedUnder.drop(parent, edge) }
        // The trial refreshed its carrier at every write it made, so its index is this memory's now.
        carrier = trial.carrier.over(view)
    }

    /**
     * [delta] pieced into [ledger]: through [carrier] when [ledger] is the value it carries, so the
     * index moves with it and the next pick on the result reads it, and as a plain
     * [EntitlementLedger.piece] otherwise. The one way a ledger an indexed pick will read is moved
     * on (#3199). A change that leaves 128 bits in the index drops the index, never the call: the
     * next pick on the result builds it again or scans.
     */
    internal fun piece(ledger: EntitlementLedger, delta: EntitlementLedger): EntitlementLedger {
        if (ledger !== carrier.ledger) return ledger.piece(delta)
        carrier = try {
            carrier.advance(delta)
        } catch (_: ArithmeticException) {
            tally { dropped++ }
            IndexedLedger.of(ledger.piece(delta), view)
        }
        return carrier.ledger
    }

    /**
     * Each indexed parent's index set against one built from nothing over the same ledger and this
     * memory, and what differs: the invariants of the kept one, then its children and its classes'
     * sums, which a rebuilt tree has in another shape but must agree on. Empty when the two agree. A
     * check for tests, as [ParentIndex.checkInvariants] is.
     */
    internal fun indexDrift(): List<String> = buildList {
        val parents = carrier.indexedParents()
        val fresh = parents.fold(IndexedLedger.of(carrier.ledger, view)) { c, p -> c.indexing(p) }
        for (p in parents) {
            val kept = checkNotNull(carrier.indexAt(p, carrier.ledger)) { "${p.value} is indexed and reads no index" }
            val built = checkNotNull(fresh.indexAt(p, fresh.ledger)) { "${p.value} was rebuilt and reads no index" }
            kept.checkInvariants().forEach { add("${p.value}: $it") }
            if (kept.children() != built.children()) add("${p.value}: kept ${kept.children()}, rebuilt ${built.children()}")
            val keptSums = kept.classes.map { it.weight to it.tree.sums }
            val builtSums = built.classes.map { it.weight to it.tree.sums }
            if (keptSums != builtSums) add("${p.value}: class sums kept $keptSums, rebuilt $builtSums")
        }
    }

    /** How many parents [carrier] indexes: what [indexDrift] compares. */
    internal fun indexedParentCount(): Int = carrier.indexedParents().size

    /** The carrier as it stands, for a probe that times one advance of it without moving this allocator. */
    internal val indexCarrier: IndexedLedger get() = carrier

    /** Re-place [edge] in [carrier] after a write to its offset or its observation: the one hook both writers call. */
    private fun refresh(edge: AttachmentId) {
        carrier = try {
            carrier.refresh(edge)
        } catch (_: ArithmeticException) {
            tally { dropped++ }
            IndexedLedger.of(carrier.ledger, view)
        }
    }

    /**
     * Drop everything this allocator remembers about [edges]: the ones its ledger has just
     * forgotten ([EntitlementLedger.forget], design §5.5). [forgetDepartedChildren] cannot do it
     * later, since it finds an edge's parent through the edge's record, which forgetting removes,
     * so without this a forgotten edge's entries would stay for good.
     */
    internal fun forget(edges: Set<AttachmentId>) {
        wakeOffsets.removeAll(edges)
        demandingObserved.removeAll(edges)
        served.removeAll(edges)
        departures.removeAll(edges)
        shiftRemainders.removeAll(edges)
        observedUnder.forget(edges)
        for (edge in edges.sorted()) refresh(edge)
    }

    /** Record that [edge], a child of [parent], was last seen demanding or not; nothing is written when that is already so. */
    private fun observe(parent: GroupId, edge: AttachmentId, demanding: Boolean) {
        if (demandingObserved[edge] != demanding) {
            demandingObserved[edge] = demanding
            refresh(edge)
        }
        if (!isTrial) observedUnder.place(parent, edge)
    }

    /** The demanding state [edge] was last observed in, or `null` when it has never been observed. */
    internal fun lastObservedDemanding(edge: AttachmentId): Boolean? = demandingObserved[edge]

    /**
     * Run allocation rounds at [parent] until nothing more can be delegated: build the policy
     * input from the active children, their [EdgeSummary]s and the current [demand], then apply
     * each [HeddlePolicy.pick] grant to the ledger before the next round (design §7.3). A bad local
     * decision only misplaces entitlement — it can never create any, so partitioned peers may
     * schedule divergently and still converge on heal.
     *
     * Before the first pick it seats the newborns and clamps the wakers against one front over the
     * set neither of them is in (§7.2, §10.6, #1752), so a joiner meets the front it is rejoining
     * rather than one it helped set.
     *
     * Two states stop it, and neither throws. Active children whose weights fail
     * [weightsFitTheBudget] stop it before the seat step, since the replicated ledger can merge such
     * a set from writes that each fit (#3353). And a grant that would carry the effective issuance
     * of the edge it picked past the lifetime watermark, `Long.MAX_VALUE` less
     * [LocalHeddle.LIFETIME_HEADROOM], stops it after the pick, on this peer's view (#3475). A full
     * edge that is picked stalls its parent rather than being skipped for a sibling, as in
     * [LocalHeddle.acquire]. No position stops it: a pick orders the full 128-bit position, and a
     * position only ever counts up from the edge's start (#3472).
     *
     * Peers that grant one edge before their writes merge each check their own view, so the merged
     * issuance can pass the watermark: the headroom absorbs unmerged grants on one edge totalling at
     * most [LocalHeddle.LIFETIME_HEADROOM], 16,384 of [LocalHeddle.MAX_RESERVATION]. A grant is
     * bounded by the quantum and holdings, not by that, so the bound is the total. Past `Long` the
     * sum throws when read, never wraps.
     *
     * ## A refused or empty call writes nothing
     *
     * The seat step and the first pick run together, on a [fork] of this allocator, inside **one**
     * [LedgerCell.mutateOrSkip] (#3353):
     * - the first round **refused** at the weight budget or the lifetime limit: no patch, and the
     *   fork is dropped, so no seat, no clamp and no observation is kept;
     * - the first pick found **nothing** to grant: no patch either, so the seats are dropped with
     *   it, but the fork's wake memory is kept, since it observed who was waiting. That is what
     *   [LocalHeddle] does, and it means an idle call writes nothing to a replicated ledger;
     * - the first pick **granted**: the seats and the delegation land as one patch, and the fork is
     *   kept.
     *
     * The fork is adopted only once the write step has returned, so a cell that throws while writing
     * leaves this allocator as it was. Each later round is its own write, as before: a refusal there,
     * or a throw from the cell or the policy in round `k > 1`, keeps rounds `1..k−1`, which have
     * already landed.
     *
     * @param earmarked units this peer has reserved at [parent] as a leaf. They are subtracted from
     *   the holdings it may delegate: a later completion charges its captured path without a gate,
     *   relying on the earmark to have kept the units, so delegating them would overspend (design
     *   §10.1, §10.7).
     * @param demand the current appetite of one child edge, [Demand.NONE] for an edge that wants
     *   nothing. Asked once per active child each time the policy input is built, so it should
     *   answer from live state rather than a copy taken before the call.
     * @return [AllocationOutcome.Delegated] with the count of grants applied this call, even when a
     *   refusal stopped it after them; otherwise [AllocationOutcome.WeightBudget] when [parent]'s
     *   children cannot be ordered, [AllocationOutcome.LifetimeExhausted] when the first grant would
     *   pass the lifetime watermark, and [AllocationOutcome.NothingToDelegate] when it simply had
     *   nothing to grant.
     * @throws IllegalStateException when this allocator was built from an [AllocatorMemory] no
     *   allocator wrote, one holding a child's shift remainder at a denominator other than its
     *   weight's (#3416 review), and that child returns: a remainder is always on its edge's own
     *   grid, since a reweight is a new edge.
     */
    public fun schedule(
        parent: GroupId,
        ledger: LedgerCell,
        earmarked: Long,
        demand: (AttachmentId) -> Demand,
    ): AllocationOutcome {
        var first: FirstRound? = null
        ledger.mutateOrSkip { s ->
            val round = firstRound(fork(), s, parent, earmarked, demand)
            first = round
            (round as? FirstRound.Granted)?.patch
        }
        when (val opened = checkNotNull(first) { "the cell's write step never ran its transform" }) {
            FirstRound.OverBudget -> return AllocationOutcome.WeightBudget(parent)
            FirstRound.LifetimeExhausted -> return AllocationOutcome.LifetimeExhausted(parent)
            is FirstRound.Empty -> {
                adoptMemoryOf(opened.fork)
                return AllocationOutcome.NothingToDelegate
            }
            is FirstRound.Granted -> adoptMemoryOf(opened.fork)
        }
        var grants = 1
        while (grants < MAX_ROUNDS_PER_CALL) {
            // One pick, inside the cell's write step, on the state the grant lands on. Nothing
            // delegable ⇒ mutateOrSkip writes nothing and answers false (#2090). Peeking on
            // `ledger.current` first would run the policy twice per grant, the peek deciding
            // against a state an inbound write may already have moved past.
            val applied = ledger.mutateOrSkip { s ->
                // Again on each round's state: a merge between two rounds can bring the set over.
                if (!childWeightsFit(s, parent)) return@mutateOrSkip null
                // One build serves the round (#3199): marking departures writes the clock, what each
                // child kept and who was asking, and no field a PolicyEdge reads.
                val edges = policyEdges(s, parent, demand)
                // Before each pick, on the state it lands on: the clock over the last grant, and any
                // child that grant filled seen leaving at it, not at the next call (#3416 review).
                markDepartures(parent, edges)
                // A merge between rounds can carry the load past the limit; the next call's first round names it.
                if (!stepFits(parent, edges)) return@mutateOrSkip null
                val grant = pickOne(s, parent, earmarked) { edges } ?: return@mutateOrSkip null
                // A full edge stops the call here; the next call's first round names it (#3475).
                if (!grantFits(s, grant)) return@mutateOrSkip null
                s.delegate(self, grant.attachment, grant.amount)
            }
            if (!applied) break
            grants++
        }
        // Progress first: a refusal in a later round follows a grant, so this call reports the
        // grants, and the next call meets the refusal in its first round and names it.
        return AllocationOutcome.Delegated(grants)
    }

    /** Whether [grant] fits the lifetime limit on [s]: its edge's effective issuance stays at or below the watermark (#3475). */
    private fun grantFits(s: EntitlementLedger, grant: Grant): Boolean = pickFits(s.effectiveIssuance(grant.attachment), grant.amount)

    /** Whether [parent]'s active children in [s] fit [weightsFitTheBudget], so a pick there can be computed. */
    private fun childWeightsFit(s: EntitlementLedger, parent: GroupId): Boolean =
        weightsFitTheBudget(s.activeChildren(parent).mapNotNull { s.record(it.attachment)?.weight })

    /**
     * Take [fork]'s wake memory as this allocator's own: the half of a first round that is not in
     * the ledger. [fork] is a [fork] that is dropped once adopted, so its maps are taken, not copied.
     */
    private fun adoptMemoryOf(fork: FairShareAllocator) {
        wakeOffsets = fork.wakeOffsets
        demandingObserved = fork.demandingObserved
        clocks = fork.clocks
        served = fork.served
        departures = fork.departures
        shiftRemainders = fork.shiftRemainders
        observedUnder = fork.observedUnder
        carrier = fork.carrier.over(view)
    }

    /**
     * Whether [edge] wakes: demanding now, and last observed not demanding. Or, never observed at
     * all, seated and demanding: the restart rule (design §7.2, #3472). This allocator did not
     * watch the gap before it first saw the child, so it gives it no credit for it, wherever the
     * child stands. Clamping it costs it its lag, once, and past the front by what it holds, so a
     * child that is itself the front pays its own outstanding again: the penalty side (§10.6). What
     * that leaves its siblings is the class KDoc's *Two histories*: a sibling can keep lag it
     * should have forfeited, up to that outstanding.
     */
    private fun isWaker(edge: PolicyEdge): Boolean {
        if (!HeddlePolicy.isDemanding(edge)) return false
        return when (demandingObserved[edge.record.id]) {
            false -> true
            true -> false
            null -> edge.gauge != null
        }
    }

    /**
     * [schedule]'s first round on [fork], against the one ledger value [s]: the seat step and the
     * first pick. Nothing is written; the caller lands [FirstRound.Granted.patch] and adopts the fork.
     */
    private fun firstRound(
        fork: FairShareAllocator,
        s: EntitlementLedger,
        parent: GroupId,
        earmarked: Long,
        demand: (AttachmentId) -> Demand,
    ): FirstRound {
        // Before the seat step, which already multiplies by a weight: a replicated ledger can hold a
        // set no single write would have admitted (#3353), and a pick over it throws.
        if (!fork.childWeightsFit(s, parent)) return FirstRound.OverBudget
        val cell = ValueCell(s, fork::piece)
        // A step past the position limit refuses the whole call, as a full lifetime counter does (design §7.1).
        // No engine on this path declares a ceiling, so no child is held ([boundHeld]).
        val landing = fork.settleJoiners(parent, cell, demand, held = NOT_HELD) as? Landing.Kept ?: return FirstRound.LifetimeExhausted
        // The pick reads the edges the step left, not a second build of them (#3199).
        val picked = fork.pickOne(cell.current, parent, earmarked) { landing.edges }
        // After the pick, on this peer's view, before anything is written (#3475).
        if (picked != null && !grantFits(cell.current, picked)) return FirstRound.LifetimeExhausted
        val delegated = picked?.let { grant ->
            cell.mutateOrSkip { it.delegate(fork.self, grant.attachment, grant.amount) }
        } ?: false
        if (!delegated) return FirstRound.Empty(fork)
        val written = checkNotNull(cell.written) { "a delegation that landed wrote nothing" }
        return FirstRound.Granted(fork, Patch(written))
    }

    /** How [schedule]'s first round ended. Each arm carries exactly what the caller acts on. */
    private sealed interface FirstRound {
        /**
         * [parent]'s children fail [weightsFitTheBudget], the one refusal: write nothing, and drop the
         * fork with everything it observed.
         */
        data object OverBudget : FirstRound

        /**
         * The first grant would carry its edge's effective issuance past the lifetime watermark
         * (#3475): write nothing, and drop the fork, as for [OverBudget].
         */
        data object LifetimeExhausted : FirstRound

        /** Nothing to grant: write nothing, but keep [fork]'s wake memory, which saw who was waiting. */
        class Empty(val fork: FairShareAllocator) : FirstRound

        /** A grant: land [patch], the seats with the delegation, and keep [fork]. */
        class Granted(val fork: FairShareAllocator, val patch: Patch<EntitlementLedger>) : FirstRound
    }

    /**
     * Make **one** pick at [parent]: seat the newborns and clamp the wakers exactly as [schedule]
     * does, reading [waiting], then choose one child among those [eligible] wants, on the seated
     * state. Nothing is delegated: the caller delegates [ChildPick.grant] on [ChildPick.ledger],
     * which every child of [parent] is already seated on, so that delegation cannot hand a newborn
     * the lifetime credit an unseated delegation would (#1752).
     *
     * The two views are separate because a lease is for one slot. A child that is waiting but
     * cannot run on this slot is still competing: it must count toward the front a newborn is
     * seated at, and it must be observed as demanding, so that when a slot it *can* run on comes
     * up it is not clamped as a waker. Feeding [eligible] to the wake step instead would forfeit
     * the turn of every child that merely could not run on the last few slots.
     *
     * The size of the grant is whatever [eligible]'s [Demand.maximumUsefulGrant] says, trimmed as
     * [HeddlePolicy.pick] trims it, so a lease's reservation rides there and the allocator's own
     * [PolicyConfig.quantum] can be left unbounded. The deadline is then `ev + reservation / w`.
     *
     * The wake memory advances whether or not a child is picked: a pick that finds nothing still
     * observed who was waiting. The returned ledger is a new value; [ledger] is not changed.
     *
     * It clamps a waker past the front by its edge's [EdgeSummary.outstanding], what was delegated
     * down it and is neither spent nor handed back, as every engine's wake step does (#3721). So a
     * caller that composes this with delegations of its own still in flight is not forgiven that
     * work, and a refund of it lowers the waker from there.
     *
     * @param waiting each child edge's appetite for the seat and wake step: [Demand.NONE] for a
     *   child that wants no service at all.
     * @param eligible each child edge's appetite for this pick: [Demand.NONE] for a child that
     *   cannot take this grant. A child [eligible] wants should also be one [waiting] wants.
     * @return the seated ledger and the grant, or `null` when no child can be granted anything:
     *   none is eligible, none is seated, [parent] holds nothing, or the seat and wake step there
     *   would pass the position limit ([pickChildStep] tells that one apart).
     */
    public fun pickChild(
        parent: GroupId,
        ledger: EntitlementLedger,
        waiting: (AttachmentId) -> Demand,
        eligible: (AttachmentId) -> Demand,
    ): ChildPick? = (pickChildStep(parent, ledger, waiting, PickView.Each(eligible), held = NOT_HELD) as? ChildStep.Picked)?.pick

    /**
     * [pickChild], with the third answer it folds into `null`: the seat and wake step at [parent]
     * did not fit the [POSITION_LIMIT] (design §7.1), so nothing was seated, clamped or observed
     * there. [LocalHeddle] answers that as `LifetimeExhausted(parent)`.
     *
     * With [PickView.Waiting] the pick reads [parent]'s index (heddle-design §7.3, #3199): built at
     * the first such pick on a ledger this allocator did not piece, and kept in step after that by
     * [piece] and by the writers of the wake memory. Where the index cannot answer exactly, the pick
     * scans, and [indexTally] counts why. The step before the pick scans either way.
     */
    internal fun pickChildStep(
        parent: GroupId,
        ledger: EntitlementLedger,
        waiting: (AttachmentId) -> Demand,
        pick: PickView,
        held: (AttachmentId) -> Boolean,
    ): ChildStep {
        if (pick is PickView.Waiting && readsIndex) indexAhead(parent, ledger)
        val cell = ValueCell(ledger, ::piece)
        val landing = settleJoiners(parent, cell, waiting, held) as? Landing.Kept ?: return ChildStep.PastLimit
        val seated = cell.current
        val grant = when (pick) {
            // The edges the step left, read with [eligible]'s demand: the one build of this level (#3199).
            is PickView.Each -> pickOne(seated, parent, earmarked = 0L) { landing.edges.map { it.withDemand(pick.eligible(it.record.id)) } }
            // The step's edges already carry the waiting view, which is the pick's.
            is PickView.Waiting -> when (val read = indexedPick(seated, parent, pick.grant)) {
                is IndexRead.Exact -> read.value
                IndexRead.Scan -> pickOne(seated, parent, earmarked = 0L) { landing.edges }
            }
        } ?: return ChildStep.NoPick
        return ChildStep.Picked(ChildPick(seated, grant))
    }

    /**
     * Make [carrier] carry [ledger] with [parent] indexed, before the step that leads to an indexed
     * pick: a carrier holding some other value is replaced by one over [ledger], and an unindexed
     * parent is indexed with one sort. Each is counted in [indexTally], since neither should happen
     * on a warm engine's second pick. A build that leaves 128 bits leaves [parent] unindexed, and the
     * pick scans.
     */
    private fun indexAhead(parent: GroupId, ledger: EntitlementLedger) {
        if (ledger !== carrier.ledger) {
            tally { reseeded++ }
            carrier = IndexedLedger.of(ledger, view)
        }
        if (carrier.indexes(parent)) return
        tally { built++ }
        carrier = try {
            carrier.indexing(parent)
        } catch (_: ArithmeticException) {
            tally { dropped++ }
            carrier
        }
    }

    /**
     * The pick at [parent] read from its index on [seated], every candidate asking for [grant], or
     * `null` when the index cannot answer exactly and the caller scans. A pick of nothing is not
     * `null` here: it never reaches the caller, since a parent with no candidate has a mean of none
     * and the scan then answers the same nothing.
     *
     * The scan's candidates are the seated children with a positive trimmed quantum
     * ([HeddlePolicy.pick]); the index's are the seated children last seen asking. They are one set
     * when the step just observed every child under the pick's own demand ([PickView.Waiting]) and no
     * quantum trims to zero: the quantum and the cap are positive, and the holdings are checked
     * here. And every candidate's quantum is one value, `min(quantum, grant, holdings,
     * MAX_RESERVATION)`, unless a per-child cap or a child's own need trims it: a cap reads each
     * child's outstanding, and a need trims only within a grant of `Long.MAX_VALUE`
     * ([ParentIndex.nearTop]). Either one scans.
     */
    private fun indexedPick(seated: EntitlementLedger, parent: GroupId, grant: Long): IndexRead<Grant?> {
        if (!readsIndex) return IndexRead.Scan
        val index = carrier.indexAt(parent, seated)
        val declined = when {
            index == null -> "not indexed"
            policy.perChildOutstandingCap != Long.MAX_VALUE -> "a per-child cap"
            index.nearTop > 0 -> "a child near the top"
            else -> null
        }
        if (index == null || declined != null) return scanned(declined ?: "not indexed")
        val holdings = seated.holdings(parent, self)
        val read = if (holdings <= 0L) {
            IndexRead.Exact(null)
        } else {
            val quantum = minOf(policy.quantum, grant, holdings, LocalHeddle.MAX_RESERVATION)
            when (val mean = index.mean()) {
                IndexRead.Scan -> IndexRead.Scan
                is IndexRead.Exact -> mean.value?.let { v ->
                    when (val picked = index.pick(v, quantum)) {
                        IndexRead.Scan -> IndexRead.Scan
                        is IndexRead.Exact -> IndexRead.Exact(Grant(checkNotNull(picked.value) { "a mean over candidates picked none" }, quantum))
                    }
                } ?: IndexRead.Exact(null)
            }
        }
        if (read is IndexRead.Scan) return scanned("past the guard")
        tally { indexed++ }
        return read
    }

    private fun scanned(why: String): IndexRead.Scan {
        tally { scanned[why] = (scanned[why] ?: 0) + 1 }
        return IndexRead.Scan
    }

    /** What the pick at a parent reads besides the step's waiting view. */
    internal sealed interface PickView {
        /** Each child's appetite for this pick, which may be narrower than its waiting view: the scan. */
        class Each(val eligible: (AttachmentId) -> Demand) : PickView

        /**
         * The waiting view itself, in which every child that asks wants [grant] in one go, toward a
         * target the grant cannot reach unless its outstanding is within [grant] of `Long.MAX_VALUE`:
         * `LocalHeddle.wanted`'s shape. The index may answer it.
         */
        class Waiting(val grant: Long) : PickView {
            init {
                require(grant > 0L) { "a pick's grant must be positive, was $grant" }
            }
        }
    }

    /** What [pickChildStep] found at a parent. */
    internal sealed interface ChildStep {
        /** The step landed and a child was picked. */
        class Picked(val pick: ChildPick) : ChildStep

        /** The step landed and no child could be granted anything. */
        data object NoPick : ChildStep

        /** The step did not fit the [POSITION_LIMIT]: nothing was written. */
        data object PastLimit : ChildStep
    }

    /**
     * The step [pickChild] takes before it picks, and nothing more: seat the newborns and clamp the
     * wakers at [parent], reading [waiting], and observe who was waiting. For a delegation that is
     * not a pick but must leave the wake memory as the pick would have ([LocalHeddle.admit] with a
     * waiting set, #3320). A seat or a clamp is exact and wide wherever it lands. Returns the seated
     * ledger; [ledger] is not changed. A step past the [POSITION_LIMIT] observes nothing and returns
     * [ledger] as it was: a charging call is never refused for it (design §7.1).
     */
    internal fun settle(
        parent: GroupId,
        ledger: EntitlementLedger,
        waiting: (AttachmentId) -> Demand,
        held: (AttachmentId) -> Boolean,
    ): EntitlementLedger {
        val cell = ValueCell(ledger, ::piece)
        settleJoiners(parent, cell, waiting, held)
        return cell.current
    }

    /**
     * Where the step a pick arriving at [parent] takes ([settle]) would leave each of [parent]'s
     * active children in [ledger]: its effective position, wake clamp included, in ticks on its own
     * grid. Changes nothing, on this allocator or in [ledger]. The read [ShareLine] takes at every
     * competing parent of a tree at once.
     *
     * The step at a parent reads and writes only its children's entries and its own clock, so it
     * runs here on a copy of just those ([scopedTo]): a line over a tree of `n` edges copies each
     * entry once, where a copy of the whole memory per parent cost `n²` (on the JVM, 2,000 groups
     * of three lanes took 1.6 s that way and 24 ms this one). Leaving out the entries of children
     * that have left changes nothing a present child reads; the step would only forget them.
     *
     * [Placement.Refused] when the children's weights fail [weightsFitTheBudget], so no pick there
     * can be computed, or the step would pass the [POSITION_LIMIT].
     */
    internal fun place(
        parent: GroupId,
        ledger: EntitlementLedger,
        waiting: (AttachmentId) -> Demand,
    ): Placement {
        if (!childWeightsFit(ledger, parent)) return Placement.Refused
        val step = scopedTo(parent, ledger.activeChildren(parent).map { it.attachment })
        val cell = ValueCell(ledger, step::piece)
        // A line counts a group at its ceiling as not competing at all, so none is held here.
        val edges = (step.settleJoiners(parent, cell, waiting, held = NOT_HELD) as? Landing.Kept ?: return Placement.Refused).edges
        return Placement.Placed(
            positions = edges.associate { it.record.id to HeddlePolicy.effectiveTicksWide(it) },
            forgiven = edges.associate { it.record.id to forgivenTicks(it) },
            committed = edges.associate { it.record.id to checkedSub(it.baseIssued, it.summary.returned) },
        )
    }

    /**
     * What the scheduler has forgiven [edge], in ticks of its own service: the seat jump its
     * [Gauge] carries, `ticks − folded · G` (where its seat put it past the service it had), plus
     * the wake offset this allocator holds for it (its clamps and its returns). An unseated edge has
     * jumped nothing. Each part is non-negative, so the sum is: a seat writes `max(front, observed · G)`
     * at the fold `observed`, and a checkpoint advances position and fold together.
     */
    private fun forgivenTicks(edge: PolicyEdge): Int128 {
        val jump = edge.gauge?.let { it.ticks - it.folded.timesWide(TICKS_PER_UNIT) } ?: Int128.ZERO
        return jump + edge.offsetTicks
    }

    /**
     * An allocator that remembers what this one does about [children], [parent]'s active children,
     * and [parent]'s clock, and nothing else: all the step at [parent] reads.
     */
    private fun scopedTo(parent: GroupId, children: List<AttachmentId>): FairShareAllocator = FairShareAllocator(self, policy).also { s ->
        for (edge in children) {
            wakeOffsets[edge]?.let { s.wakeOffsets[edge] = it }
            demandingObserved[edge]?.let { s.observe(parent, edge, it) }
            served[edge]?.let { s.served[edge] = it }
            departures[edge]?.let { s.departures[edge] = it }
            shiftRemainders[edge]?.let { s.shiftRemainders[edge] = it }
        }
        clocks[parent]?.let { s.clocks[parent] = it }
    }

    /** What [place] found at a parent: each active child's position after the step, or that no step could be taken. */
    internal sealed interface Placement {
        /**
         * The step landed: each active child's effective position, by its edge, in ticks on its own
         * grid, the part of it the scheduler [forgiven] ([forgivenTicks]), and the edge's base
         * [committed] service in units, `baseIssued − returned`. A position is `committed · G` plus
         * what was forgiven it. All three come from the one set of [PolicyEdge]s the step left, so
         * a reader of the three never mixes two reads of the ledger.
         */
        class Placed(
            val positions: Map<AttachmentId, Int128>,
            val forgiven: Map<AttachmentId, Int128>,
            val committed: Map<AttachmentId, Long>,
        ) : Placement

        /** The weights fail the budget, or the step would pass the [POSITION_LIMIT]. */
        data object Refused : Placement
    }

    /**
     * Seat every unseated active child of [parent] in [ledger], at the joiners' front ([joinFront])
     * with the unseated as the joiners, **without** observing anything: the wake memory is left
     * exactly as it was. For a delegation that is not a pick, which must still never cross an
     * unseated edge, and which has no fresh view of who is waiting to observe. Returns [ledger]
     * itself when nothing under [parent] is unseated.
     */
    internal fun seatUnseated(
        parent: GroupId,
        ledger: EntitlementLedger,
        demand: (AttachmentId) -> Demand,
    ): EntitlementLedger {
        val edges = policyEdges(ledger, parent, demand)
        val unseated = edges.filter { it.gauge == null }.mapTo(HashSet()) { it.record.id }
        if (unseated.isEmpty()) return ledger
        val front = joinFront(edges, joiners = unseated)
        val seats = seatPatch(ledger, unseated, front)
        if (seats !is Seats.Fit) return ledger
        val patch = seats.patch ?: return ledger
        val seated = piece(ledger, patch.delta)
        // The seats are landings too: kept only if the parent's load still fits (design §7.1).
        return if (loadFitsAt(seated, parent, demand)) seated else ledger
    }

    /**
     * [parent]'s **current virtual time** `V` in [ledger] — this allocator's front (design §7.2;
     * issue #1688). `null` when [parent] has no active children in [ledger], and `null` too when
     * their weights fail [weightsFitTheBudget], where no front can be computed and [schedule]
     * answers [AllocationOutcome.WeightBudget] (#3353).
     *
     * A **diagnostic**: it depends on [demand] and on this allocator's non-replicated wake clamps,
     * so two peers legitimately read different values at the same instant.
     */
    @Deprecated("A Rational read sticks at the ceiling once nothing rebases (design §7.1); read virtualTimeWide(ledger, parent, demand), a VirtualTime, instead.", ReplaceWith("virtualTimeWide(ledger, parent, demand)"))
    public fun virtualTime(
        ledger: EntitlementLedger,
        parent: GroupId,
        demand: (AttachmentId) -> Demand,
    ): Rational? =
        if (childWeightsFit(ledger, parent)) heldFront(policyEdges(ledger, parent, demand)) else null

    /**
     * [virtualTime] as a [VirtualTime], exact and never held (design §7.1): the demanding
     * children's weighted mean, or the furthest-ahead child when none is demanding. `null` as
     * [virtualTime] answers it, and over a merged load whose sum leaves 128 bits.
     */
    public fun virtualTimeWide(
        ledger: EntitlementLedger,
        parent: GroupId,
        demand: (AttachmentId) -> Demand,
    ): VirtualTime? =
        if (childWeightsFit(ledger, parent)) HeddlePolicy.frontWide(policyEdges(ledger, parent, demand)) else null

    /**
     * [HeddlePolicy.front] over [edges], each position read inside its window, for a diagnostic
     * (#3353), as the public reads hold it ([inWindow]): a child a `cancel` walked back past its
     * floor reads at the floor, the penalty side, and one past its ceiling at the ceiling, so the
     * front cannot throw on how far a child has climbed. `null` when [edges] is empty.
     *
     * It reads the held positions directly. Holding an edge by lowering its wake offset, as this
     * once did, makes a negative offset, which [PolicyEdge] refuses: a child past its ceiling then
     * threw out of every read of its parent's front, and with no rebase that is every busy parent.
     */
    private fun heldFront(edges: List<PolicyEdge>): Rational? {
        if (edges.isEmpty()) return null
        val demanding = edges.filter { HeddlePolicy.isDemanding(it) }
        if (demanding.isEmpty()) return edges.maxOf { readVirtual(HeddlePolicy.effectiveTicksWide(it), it.record.weight) }
        val held = demanding.map { Int128.of(inWindow(HeddlePolicy.effectiveTicksWide(it), it.record.weight)) }
        // The exact mean of children held at their ceilings need not reduce into a `Long` Rational
        // (#3523 review): the deprecated read then saturates on the penalty side, at the furthest
        // held child, rather than throw. The wide read, virtualTimeWide, stays exact.
        return try {
            VirtualTime.mean(held, demanding.map { it.record.weight }).toRational()
        } catch (_: ArithmeticException) {
            demanding.maxOf { readVirtual(HeddlePolicy.effectiveTicksWide(it), it.record.weight) }
        }
    }

    /**
     * Every active child of [parent] as a pick there would read it in [ledger], by its edge, with
     * this allocator's stored wake clamp: what [effectiveVirtualServiceOf] and
     * [effectiveVirtualTimeOf] read one child from. One pass over the children, so a caller asking
     * about many of them reads the parent once. A diagnostic, like [virtualTime]: it observes
     * nothing.
     */
    internal fun effectiveEdges(ledger: EntitlementLedger, parent: GroupId): Map<AttachmentId, PolicyEdge> =
        policyEdges(ledger, parent, demand = { Demand.NONE }).associateBy { it.record.id }

    /**
     * [edge]'s effective virtual service as a pick at [parent] would read it in [ledger]: its
     * [HeddlePolicy.virtualService] plus this allocator's stored wake clamp. `null` when [edge] is
     * not an active child of [parent]. A diagnostic, like [virtualTime]: it observes nothing.
     */
    internal fun effectiveVirtualService(ledger: EntitlementLedger, parent: GroupId, edge: AttachmentId): Rational? =
        policyEdges(ledger, parent, demand = { Demand.NONE }).firstOrNull { it.record.id == edge }?.let(::effectiveVirtualServiceOf)

    /** [effectiveVirtualService] as a [VirtualTime], exact and never held. */
    internal fun effectiveVirtualTime(ledger: EntitlementLedger, parent: GroupId, edge: AttachmentId): VirtualTime? =
        policyEdges(ledger, parent, demand = { Demand.NONE }).firstOrNull { it.record.id == edge }?.let(::effectiveVirtualTimeOf)

    /**
     * How far [parent] has climbed: the highest effective position among its active children in
     * [ledger], each divided by its own position ceiling, the largest position a `Long` could hold
     * on that child's grid. A plain ratio with no unit, `0.0` at the start and `1.0` at the ceiling.
     *
     * Nothing rebases a parent back down (#3472), so a busy parent passes `1.0` in time. Past it the
     * deprecated `Rational` virtual-time reads saturate at the ceiling; no pick is affected, since a
     * pick orders the full 128-bit position. `0.0` when [parent] has no active children.
     *
     * A diagnostic, read from this allocator's wake clamps, so it is this peer's reading and not a
     * replicated value. A caller sharing the allocator must hold whatever lock guards it.
     */
    public fun peakPositionFraction(ledger: EntitlementLedger, parent: GroupId): Double =
        policyEdges(ledger, parent, demand = { Demand.NONE }).maxOfOrNull { edge ->
        HeddlePolicy.effectiveTicksWide(edge).toDouble() / positionCeiling(edge.record.weight).toDouble()
    } ?: 0.0

    /**
     * Build the policy input at [parent] from [s] and run one [HeddlePolicy.pick].
     *
     * **An unseated edge is not a candidate** (issue #1752). [settleJoiners] seats every active
     * child before the first pick, but it and each pick are separate writes, and nothing stops a
     * remote `Activate` from putting a fresh, gauge-absent edge into [s] partway through the loop.
     * Such an edge reads `ev = baseIssued / w = 0`, which makes it maximally eligible; and if it
     * won, [EntitlementLedger.delegate] would write its checkpoint at that origin,
     * [EntitlementLedger.seat] would then refuse it forever (a gauge exists), and the componentwise
     * join could never lift a position that is already the minimum. One merge landing at the wrong
     * instant would hand a child permanent lifetime credit. Deferring it to the next [schedule]
     * costs one round and cannot.
     */
    private fun pickOne(
        s: EntitlementLedger,
        parent: GroupId,
        earmarked: Long,
        edgesIn: () -> List<PolicyEdge>,
    ): Grant? {
        val localHoldings = s.holdings(parent, self) - earmarked
        if (localHoldings <= 0L) return null
        val edges = edgesIn().filter { it.gauge != null }
        if (edges.isEmpty()) return null
        return HeddlePolicy.pick(edges, policy, localHoldings)
    }

    /** [this] edge with [demand] as its appetite: the same edge when that is the one it already reads. */
    private fun PolicyEdge.withDemand(demand: Demand): PolicyEdge = if (demand == this.demand) this else copy(demand = demand)

    /**
     * The policy's view of [parent]'s active children in [s]: each edge's immutable record, its
     * parent-facing summary, its demand, and this peer's stored §10.6 wake clamp. An edge whose
     * record has diverged is dropped — the policy refuses inconsistent inputs rather than schedule
     * against them.
     *
     * Its [PolicyEdge.baseIssued] is the **base** issuance, the [Gauge]'s fold axis, and not the
     * effective [EdgeSummary.issued] that relocation credit raises: reading the effective value
     * would make a relocation-receiving edge appear to have consumed its whole re-homed strand the
     * instant it arrived (issue #1752, F2).
     */
    private fun policyEdges(
        s: EntitlementLedger,
        parent: GroupId,
        demand: (AttachmentId) -> Demand,
    ): List<PolicyEdge> {
        return s.activeChildren(parent).mapNotNull { summary ->
            policyEdgeOf(s, summary, demand, wakeOffsets[summary.attachment] ?: Int128.ZERO)
        }
    }

    /**
     * Seat the **newborns** and clamp the **wakers** under [parent] — the two kinds of joiner —
     * against a single front, [joinFront]. A waker this peer saw stop asking is a **returner**: it
     * is moved by how far its parent's net-service clock ran while it was away ([runClock],
     * [moveReturners], #3376) rather than clamped. It is counted in the front the others are seated
     * at or clamped to, where it lands ([landed], #3446): that is where it competes from, so it is
     * not reading from further back the way the joiners below are.
     *
     * **One front, one exclusion set, and that is the whole point** (issue #1752). Both joiners are
     * measured against "where the competing set is right now", and each is, in its own way, reading
     * from further back than that: a newborn carries no [Gauge] and so reads from its own origin,
     * the furthest back anything can read, while a waker is still carrying the stale virtual service
     * it slept on and this round's clamp has not been computed yet. Leave *either* in the mean and
     * it drags the front down to meet itself; leave both in and they average each other's staleness
     * and both bank the difference. Seating them in two passes over two fronts is the same defect
     * wearing a schedule: with a runner at `ev = 200` and a waker at `0`, a seat-then-clamp order
     * seats a newborn at `100` and then clamps the waker to `mean(200, 100) = 150`, when both belong
     * at `200`. The newborn's share of that is **permanent** — it is frozen into the [Gauge]'s
     * position, which the join only ever ratchets up — which is exactly the §10.5 lifetime credit
     * the seat exists to deny.
     *
     * A cohort of newborns with nobody else at the parent is seated level, at the furthest-ahead
     * origin among them, which for fresh edges is zero. That is not a guess:
     * [EntitlementLedger.seat] stores `max(front, baseIssued / w)`, so a front at an edge's own
     * origin seats it exactly where it already reads, pinning it without moving it. Pinning is the
     * point — it stops a sibling that happens to be served first from becoming the front the
     * *others* are then seated behind, which is how a cohort of newborns would otherwise be split by
     * nothing but pick order. And if this view is merely stale rather than genuinely empty, the
     * componentwise join repairs it: a better-informed peer's higher position wins the `max`, so the
     * low reading is absorbed rather than frozen.
     *
     * Publishes at most one patch.
     *
     * **It is kept only if it fits the [POSITION_LIMIT]** (design §7.1). The step is worked out on a
     * [trial] and a copy of the ledger value, and committed only when every value it formed stayed
     * in 128 bits, the parent's load after it is at most the limit, and its clock is within the
     * limit of zero. Otherwise it answers [Landing.PastLimit] and writes nothing at [parent], the
     * wake memory included. The trial holds only what the step writes (#3199): a fork of the whole
     * memory, taken here once, cost every edge of the tree on every pick at every level.
     */
    private fun settleJoiners(
        parent: GroupId,
        ledger: ValueCell,
        demand: (AttachmentId) -> Demand,
        held: (AttachmentId) -> Boolean,
    ): Landing {
        val trial = trial()
        // The trial pieces the seats through its own carrier, so the value it lands is the one that carrier holds.
        val cell = ValueCell(ledger.current, trial::piece)
        val edges = try {
            trial.landJoiners(parent, cell, demand, held)?.takeIf { trial.stepFits(parent, it) }
        } catch (_: ArithmeticException) {
            // A value the step formed left 128 bits: past the limit, refused rather than thrown.
            null
        }
        if (edges == null) return Landing.PastLimit
        ledger.land(cell)
        commit(trial, parent)
        return Landing.Kept(edges)
    }

    /** Where a seat and wake step at a parent stands against the [POSITION_LIMIT]. */
    internal sealed interface Landing {
        /**
         * Kept: it fits, and it was written. [edges] are the parent's children as the step left
         * them, seats and clamps included, read with the step's demand: what a build of them on the
         * seated ledger would answer, without the build.
         */
        class Kept(val edges: List<PolicyEdge>) : Landing

        /** Past the limit: nothing was written. */
        data object PastLimit : Landing
    }

    /**
     * Whether [parent]'s state, [edges] as this allocator reads them, is one a pick may take its
     * step in: the load of their effective positions at most the [POSITION_LIMIT], and its clock
     * within the limit of zero. A load that cannot be formed at all, which only a merged or restored
     * state can hold, does not fit.
     */
    private fun stepFits(parent: GroupId, edges: List<PolicyEdge>): Boolean {
        val clock = clocks[parent] ?: Int128.ZERO
        if (clock > POSITION_LIMIT || clock < Int128.ZERO - POSITION_LIMIT) return false
        return try {
            loadFits(edges.asSequence().map(HeddlePolicy::effectiveTicksWide))
        } catch (_: ArithmeticException) {
            false
        }
    }

    /**
     * Whether [edge], active in [s], could be seated level with the furthest-ahead of its seated
     * siblings and leave its parent's load within the [POSITION_LIMIT] (design §7.1). Every sibling
     * not yet seated is counted where it will be seated too, at that same front on its own grid, so
     * two joiners that each fit alone but not together are told apart: the second is refused. The
     * same test a pick's step runs, asked early, for [LocalHeddle.apply]; it is not the guarantee,
     * which is the step's own.
     */
    internal fun seatFitsBesideFurthest(s: EntitlementLedger, edge: AttachmentId): Boolean = try {
        val record = checkNotNull(s.record(edge)) { "an activated edge ${edge.value} has no record" }
        val siblings = policyEdges(s, record.parent) { Demand.NONE }.filter { it.record.id != edge }
        val (seated, joining) = siblings.partition { it.gauge != null }
        if (seated.isEmpty()) {
            true
        } else {
            val top = seated.maxWith { x, y ->
                compareVirtualWide(HeddlePolicy.effectiveTicksWide(x), x.record.weight, HeddlePolicy.effectiveTicksWide(y), y.record.weight)
            }
            val front = VirtualTime.of(HeddlePolicy.effectiveTicksWide(top), top.record.weight)
            val landings = (joining.map { it.record.weight } + record.weight).map { front.ticksForWide(it) }
            landings.all { it is Ticks.Fits } &&
                loadFits(seated.asSequence().map(HeddlePolicy::effectiveTicksWide) + landings.asSequence().map { (it as Ticks.Fits).value })
        }
    } catch (_: ArithmeticException) {
        false
    }

    /** Whether the load of [parent]'s active children in [s] fits the [POSITION_LIMIT]. */
    private fun loadFitsAt(s: EntitlementLedger, parent: GroupId, demand: (AttachmentId) -> Demand): Boolean =
        try {
            loadFits(policyEdges(s, parent, demand).asSequence().map(HeddlePolicy::effectiveTicksWide))
        } catch (_: ArithmeticException) {
            false
        }

    /**
     * [settleJoiners]' step itself, on this allocator: [parent]'s children as the step leaves
     * them, or `null` when a landing it formed was past the limit.
     *
     * The children are built once, before the step, and only the joiners are read again after it
     * (#3199): a seat writes a joiner's gauge and nothing else of its edge, a clamp or a return its
     * wake offset and nothing else, and no other child's edge moves. Reading the pick's edges from
     * the list built before the seats would leave every newborn unseated, which a pick skips.
     */
    private fun landJoiners(
        parent: GroupId,
        ledger: LedgerCell,
        demand: (AttachmentId) -> Demand,
        held: (AttachmentId) -> Boolean,
    ): List<PolicyEdge>? {
        val edges = policyEdges(ledger.current, parent, demand)
        forgetDepartedChildren(edges, ledger.current, parent)
        if (edges.isEmpty()) {
            clocks.remove(parent)
            return edges
        }

        val clock = markDepartures(parent, edges)
        val unseated = edges.filter { it.gauge == null }.mapTo(HashSet()) { it.record.id }
        val wakers = edges.filter { isWaker(it) }.mapTo(HashSet()) { it.record.id }
        // A waker this peer saw leave comes back by the clock; one it never saw leave is clamped.
        val returners = returnersAmong(wakers)
        val joiners = HashSet(unseated).apply { addAll(wakers) }
        if (joiners.isNotEmpty()) {
            val shifts = edges.filter { it.record.id in returners }.associate { it.record.id to shiftOf(it, clock) }
            // A returner is counted in the front where it lands, not left out as a joiner (#3446).
            val front = joinFront(landed(edges, shifts), joiners - returners)
            if (unseated.isNotEmpty()) {
                val seats = seatPatch(ledger.current, unseated, front)
                if (seats !is Seats.Fit) return null
                seats.patch?.let { patch -> ledger.mutateOrSkip { patch } }
            }
            // An unseated waker is a newborn: its seat puts it at the front, and a clamp would count
            // the front twice (#3454 review).
            if (!clampWakers(edges, wakers - returners - unseated, front)) return null
            moveReturners(edges, shifts)
        }
        for (edge in edges) observe(parent, edge.record.id, HeddlePolicy.isDemanding(edge))
        if (joiners.isEmpty()) return boundHeld(edges, held)
        val seated = ledger.current
        return boundHeld(
            edges.map { edge ->
                val id = edge.record.id
                if (id !in joiners) edge else edge.copy(gauge = seated.gauge(id), offsetTicks = wakeOffsets[id] ?: Int128.ZERO)
            },
            held,
        )
    }

    /**
     * Bound how far each **held** child of [edges] trails its siblings (design §10.6, #3835), and
     * answer [edges] as that leaves them, or `null` when a front formed for it would pass the
     * position limit.
     *
     * A held child is one [held] names: demanding, with every leaf beneath it that waits beneath a
     * group at its concurrency ceiling. It stays demanding at this parent, so it is never seen
     * leaving while its leases run, and it falls behind its siblings for as long as the ceiling
     * binds: that is what hands it back the slot its own lease frees. Unbounded, the gap is paid
     * out in a burst whenever the ceiling stops binding, however it stops: a ceiling raised, a pool
     * that shrinks below it, a heavier sibling arriving. So at every step it is kept no further
     * behind [joinFront]'s front over the children that are not held than its [lagBound]: moved
     * forward to there, never back, by its wake offset alone.
     *
     * The bound is EEVDF's on `vlag`: a task keeps at most about one request of lag. Here that is
     * one grant ([Demand.maximumUsefulGrant], the reservation a pick asks for), the sleeper credit,
     * and the child's own outstanding, its work in flight under the ceiling, whose cost lands when
     * the work completes; without that slack a capped job charged as it completes put the child
     * back ahead of its siblings' jobs still in flight, and its freed slot went to them.
     *
     * When every demanding child is held, the front is [joinFront]'s unified rule: the furthest
     * ahead of all of them, the idle children included, so a sibling that is idle now, and will come
     * back by the clock keeping its distance, still bounds it. An unseated child is left to its
     * seat, which already puts it at the front.
     *
     * An offset this writes is on a child observed asking, so its next stop stamps a departure and
     * its next wake is a return by the clock, which only adds to the offset: the invariant
     * [clampWakers] writes rather than joins under still holds.
     */
    private fun boundHeld(edges: List<PolicyEdge>, held: (AttachmentId) -> Boolean): List<PolicyEdge>? {
        val holding = edges.filter { it.gauge != null && HeddlePolicy.isDemanding(it) && held(it.record.id) }
        if (holding.isEmpty()) return edges
        val front = joinFront(edges, holding.mapTo(HashSet()) { it.record.id })
        val lifted = HashMap<AttachmentId, Int128>()
        for (edge in holding) {
            val frontTicks = when (val ticks = front.ticksForWide(edge.record.weight)) {
                is Ticks.Fits -> ticks.value
                Ticks.PastLimit -> return null
            }
            val lift = HeddlePolicy.clampTicks(frontTicks = frontTicks, rawTicks = HeddlePolicy.effectiveTicksWide(edge), sleeperCredit = lagBound(edge))
            if (lift == Int128.ZERO) continue
            val offset = edge.offsetTicks + lift
            writeWakeOffset(edge.record.id, offset)
            lifted[edge.record.id] = offset
        }
        return if (lifted.isEmpty()) edges else edges.map { edge -> lifted[edge.record.id]?.let { edge.copy(offsetTicks = it) } ?: edge }
    }

    /**
     * How far, in service units, a held child may trail the front ([boundHeld]): its outstanding,
     * one grant and the sleeper credit, saturating at `Long.MAX_VALUE`, which only bounds less.
     */
    private fun lagBound(edge: PolicyEdge): Long = lagBound(edge, edge.demand.maximumUsefulGrant)

    /** [lagBound] with [grant] as the one grant. */
    private fun lagBound(edge: PolicyEdge, grant: Long): Long {
        val inFlight = maxOf(edge.summary.outstanding, 0L)
        return inFlight.plusOrNull(grant)?.plusOrNull(policy.sleeperCredit) ?: Long.MAX_VALUE
    }

    /**
     * [boundHeld] for each of [edges] once more, after a lease beneath them closed with a refund
     * (design §10.6, #3835): each was held at its parent while the lease ran, and the refund of the
     * lease's unused reservation, [grant], has just lowered its position. Closed, the lease may leave
     * it below its ceiling and so held no longer, so no later step bounds it, and the refund is lag
     * it would keep: a lane reserving 50 for jobs of 3 banked 47 a job and, once its ceiling stopped
     * binding, held `b` off three times as long as with no ceiling at all.
     *
     * The front is [joinFront]'s, read with this allocator's last view of who was asking: nothing is
     * observed, since a refund charges nothing. The bound is [lagBound]'s with [grant] as the one
     * grant. Each edge only moves forward, by its wake offset, and one whose front is past the
     * position limit on its grid, or that has no seat, is left alone.
     */
    internal fun boundAfterRefund(ledger: EntitlementLedger, edges: List<AttachmentId>, grant: Long) {
        for (id in edges) {
            val parent = ledger.record(id)?.parent ?: continue
            val children = policyEdges(ledger, parent) { Demand.NONE }.map { child ->
                if (demandingObserved[child.record.id] != true) {
                    child
                } else {
                    child.copy(demand = Demand(targetOutstanding = maxOf(child.summary.outstanding, 0L).plusOrNull(1L) ?: Long.MAX_VALUE, maximumUsefulGrant = grant))
                }
            }
            val edge = children.firstOrNull { it.record.id == id && it.gauge != null } ?: continue
            val front = joinFront(children, setOf(id))
            val frontTicks = (front.ticksForWide(edge.record.weight) as? Ticks.Fits)?.value ?: continue
            val lift = HeddlePolicy.clampTicks(frontTicks = frontTicks, rawTicks = HeddlePolicy.effectiveTicksWide(edge), sleeperCredit = lagBound(edge, grant))
            if (lift != Int128.ZERO) writeWakeOffset(id, edge.offsetTicks + lift)
        }
    }

    /**
     * The front every one of [joiners] is seated at or clamped to (design §7.2, #3353).
     *
     * - **Some child that is not joining is demanding:** the weighted mean over those children
     *   ([HeddlePolicy.frontTime] over the demanding non-joiners). The joiners come level with the
     *   set they are about to compete in, and none of them is averaged into it.
     * - **Otherwise**, the UNIFIED rule: the furthest-ahead child at the parent, counting idle
     *   children, the joiners themselves, and each newborn at its own origin. There is no competing
     *   set to come level with, so everyone joining starts level with whoever has had the most.
     *   This can cost a joiner a turn, and never moves one back. But [clampWakers] lands the
     *   furthest-ahead child past itself by what it holds, so a sibling clamped to it keeps up to
     *   that much lag, which it may have owed (the class KDoc's *Two histories*).
     *
     * It replaces three older rules: the maximum over the idle non-joiners alone, a `null` front
     * when only joiners were left, and raising a front to the newborns' origins whenever newborns
     * joined beside wakers. The first let a waker come back level with an idle bystander far behind
     * its sibling: with `a` at 100 and `b` at 0 both waking beside `c` idle at 10, `b` was clamped
     * to 10 and took 95 of the next 100.
     *
     * The third is gone from the competing case too: a newborn beside demanding runners is seated
     * level with them, never raised to its own origin.
     *
     * Either way the front is wide and exact (#3353): a child past its ceiling moves it exactly as
     * far as it should, and the pick that follows orders it exactly.
     */
    internal fun joinFront(edges: List<PolicyEdge>, joiners: Set<AttachmentId>): VirtualTime {
        val competing = edges.filter { it.record.id !in joiners && HeddlePolicy.isDemanding(it) }
        if (competing.isNotEmpty()) {
            return checkNotNull(HeddlePolicy.frontTime(competing)) { "a non-empty demanding set has a front" }
        }
        val top = edges.maxWith { a, b ->
            compareVirtualWide(HeddlePolicy.effectiveTicksWide(a), a.record.weight, HeddlePolicy.effectiveTicksWide(b), b.record.weight)
        }
        return VirtualTime.of(HeddlePolicy.effectiveTicksWide(top), top.record.weight)
    }

    /**
     * One patch seating each of [unseated] at [front], each on its own grid, `⌈V · w · G⌉`, wide
     * and exact (#3353). [EntitlementLedger.seatAtWide] refuses an edge that already carries a
     * gauge, so an id whose seat arrived between the front being read and this patch being built is
     * simply skipped rather than re-seated.
     *
     * The seats are gathered into one gauge map and assembled once. Joining them one at a time
     * copied the growing patch on every seat, which made a cohort of `n` newborns cost `n²` (5,000
     * of them took 4.9 s on a Kotlin/Native debug build, #3173).
     */
    private fun seatPatch(
        s: EntitlementLedger,
        unseated: Set<AttachmentId>,
        front: VirtualTime,
    ): Seats {
        val gauges = LinkedHashMap<AttachmentId, Gauge>()
        for (id in unseated.sorted()) {
            val record = s.record(id) ?: continue
            // On the newborn's own grid (#3353); a seat past the position limit is not made (design §7.1).
            val absolute = when (val ticks = front.ticksForWide(record.weight)) {
                is Ticks.Fits -> ticks.value
                Ticks.PastLimit -> return Seats.PastLimit
            }
            val seat = s.seatAtWide(id, absolute) ?: continue
            gauges[id] = checkNotNull(seat.delta.gauge(id)) { "a seat patch for ${id.value} carries no gauge" }
        }
        return Seats.Fit(if (gauges.isEmpty()) null else Patch(EntitlementLedger.of(gauges = gauges)))
    }

    /** [seatPatch]'s answer: the seats, `null` when none was needed, or a seat past the limit. */
    private sealed interface Seats {
        class Fit(val patch: Patch<EntitlementLedger>?) : Seats

        data object PastLimit : Seats
    }

    /**
     * Forget the clamp state of edges that have left [parent]'s active set: every id observed under
     * [parent], by its record in [s], that is not among [edges]. Entries for other parents are
     * untouched, and not read either: [observedUnder] names [parent]'s ids, so this scans one level
     * of the tree rather than all of it (#3199).
     */
    private fun forgetDepartedChildren(edges: List<PolicyEdge>, s: EntitlementLedger, parent: GroupId) {
        val observed = observedUnder.under(parent, s)
        if (observed.isEmpty()) return
        // Each id in [edges] is distinct, so when every observed id is among them none has left,
        // and the usual call ends here without building a set of [edges].
        if (edges.count { it.record.id in observed } == observed.size) return
        val present = edges.mapTo(HashSet()) { it.record.id }
        val departed = observed.filterTo(HashSet()) { id ->
            id !in present && id in demandingObserved && s.record(id)?.parent == parent
        }
        for (id in departed) {
            // Only ever on a trial ([settleJoiners]): the index learns of the drop when [commit] lands it.
            demandingObserved.remove(id)
            wakeOffsets.remove(id)
            served.remove(id)
            departures.remove(id)
            shiftRemainders.remove(id)
            refresh(id)
        }
    }

    /** Whether this peer last saw [edge] asking, and it is seated: a child its parent's clock counts. */
    private fun wasAsking(edge: PolicyEdge): Boolean = demandingObserved[edge.record.id] == true && edge.gauge != null

    /**
     * The **returners** among [wakers]: the wakers ([isWaker]) this peer saw stop asking, so each
     * holds a departure against its parent's clock. A returner comes back moved by that clock
     * ([moveReturners]); every other waker is clamped ([clampWakers]) (#3376).
     */
    private fun returnersAmong(wakers: Set<AttachmentId>): Set<AttachmentId> = wakers.filterTo(HashSet()) { it in departures }

    /**
     * Run [parent]'s clock over [edges] ([runClock]), then mark every child this peer last saw asking
     * that no longer is as gone at the clock it returns: a departure, and an observation that it is
     * not asking (#3376). [settleJoiners] calls it at a call's entry and [schedule] before each later
     * pick, so a child that a grant fills is seen leaving at that grant, and its siblings' grants
     * after it run the clock at their weight alone (#3416 review). A departure is the clock's reading
     * when this peer saw the child stop, so seeing it sooner changes only what it is measured from.
     *
     * Only the demand→idle edge is observed here. A child that asks again partway through a call is
     * left for the next call's entry, where [settleJoiners] moves it.
     */
    private fun markDepartures(parent: GroupId, edges: List<PolicyEdge>): Int128 {
        // Read once: running the clock writes the clock and what each child kept, not who was asking.
        val asking = edges.filter(::wasAsking)
        val clock = runClock(parent, edges, asking)
        for (edge in asking) {
            if (HeddlePolicy.isDemanding(edge)) continue
            departures[edge.record.id] = clock
            observe(parent, edge.record.id, demanding = false)
        }
        return clock
    }

    /**
     * Run [parent]'s net-service clock over what its children kept since it last ran, and return
     * where it stands now (design §7.2, #3376): [clockStep] over the children this peer last saw
     * asking ([wasAsking]), and then each child's `baseIssued − returned` recorded in [served] as
     * what the next run measures from. A child that was not asking adds nothing, its own refunds
     * included: those already lower its own position, and counting them here too would credit it
     * twice.
     *
     * Each step is rounded up, so the clock runs fast by under one of its ticks a run, and a
     * returner is moved that sliver further: the penalty side. A shift is a distance, so no position
     * enters it.
     */
    private fun runClock(parent: GroupId, edges: List<PolicyEdge>, asking: List<PolicyEdge>): Int128 {
        val step = clockStep(parent, asking) { served[it] }
        for (edge in edges) {
            val kept = checkedSub(edge.baseIssued, edge.summary.returned)
            // Written only when it moved, so a trial holds what the step changed, not every child (#3199).
            if (served[edge.record.id] != kept) served[edge.record.id] = kept
        }
        val before = clocks[parent] ?: Int128.ZERO
        if (step == Int128.ZERO) return before
        return (before + step).also { clocks[parent] = it }
    }

    /**
     * A returner's shift ([shiftOf]): the [ticks] it moves forward on its own grid, and the
     * [remainder] those ticks ran past its parent's clock, for its next return to take off; `null`
     * when the shift landed exactly.
     */
    private class Shift(val ticks: Int128, val remainder: ShiftRemainder?)

    /**
     * [edges] with each child that [shifts] names moved by its shift: where every returner will
     * stand once [moveReturners] lands, for [joinFront] to count it there (#3446). A shifted
     * position is not stale in the sense of #1752, which is about a joiner reading from further back
     * than it will compete: a returner competes from exactly here, as far ahead of or behind its
     * siblings as it left, so leaving it out of the front seated a newborn or clamped a waker
     * against a set that did not include a child it was about to compete with.
     */
    private fun landed(edges: List<PolicyEdge>, shifts: Map<AttachmentId, Shift>): List<PolicyEdge> =
        if (shifts.isEmpty()) {
            edges
        } else {
            edges.map { edge -> shifts[edge.record.id]?.let { edge.copy(offsetTicks = edge.offsetTicks + it.ticks) } ?: edge }
        }

    /**
     * How far [edge] comes back moved (#3376, #3416 review): the clock's run from its departure to
     * [clock] on its own grid, less what its earlier shifts already ran past the clock, rounded up
     * to a whole tick and never below zero.
     *
     * On a grid of weight `n / d` the run is `(clock − left) · n / (CLOCK_GRID · d)` ticks, which is
     * a fraction in general. The carried remainder `r` comes off it, the result rounds up, and what
     * the rounding added, `⌈run − r⌉ − (run − r)`, is carried to the next return. So a child's
     * shifts add up to its runs plus its last remainder, which is in `[0, 1)` tick: never credit, and
     * nothing builds up however often it returns.
     *
     * Two simpler rules each drift. The difference of the two ends, each read on the grid rounded
     * up, errs by where those ends fall between ticks, and that does not telescope: a repeating
     * pattern of bursts locks the ends into one phase, so the error comes back the same every
     * return and adds up, toward credit as readily as penalty. Up to a seventh of a tick a return
     * was found toward credit, which §10.5 forbids. One ceiling of each run never credits, but it
     * rounds every return up, about half a tick a return, measured on `BurstLagTest`'s 3:1 rigs as
     * 66 units of a fair 75 to the light child over 300 bursts.
     *
     * A run that went backward, refunds outweighing grants while the child was away, moves it by
     * nothing, since a shift only ever gives a turn up. Its remainder is still carried, so what that
     * drops is the backward run alone, the penalty side.
     *
     * A carried remainder is always on [edge]'s own grid: an edge's weight is part of its record,
     * so a reweight is a new edge, which starts with no remainder. The denominator a remainder
     * carries is therefore checked here, never compared, and one taken at another denominator is a
     * memory no allocator wrote.
     */
    private fun shiftOf(edge: PolicyEdge, clock: Int128): Shift {
        val id = edge.record.id
        val left = checkNotNull(departures[id]) { "a returner with no departure: ${id.value}" }
        val w = edge.record.weight
        val d = w.denominator
        val carried = shiftRemainders[id]?.also { r ->
            check(r.denominator == d) { "a shift remainder on ${id.value} was taken at denominator ${r.denominator}, not its weight's $d" }
        }?.numerator ?: Int128.ZERO
        // The run times the weight's numerator, in units of 1 / K of a tick with K = CLOCK_GRID · d,
        // less the carry. It is never formed whole: run · n can leave 128 bits long before the shift
        // it stands for nears the position limit, which refused a return sooner than design §7.1
        // allows. So it is split as q · K + r, q by one 192-bit mulDiv and r by modular arithmetic,
        // and only the shift and its remainder, each a fraction of the run, are formed.
        // K fits a Long for every weight the budget accepts (denominators at most 30,719).
        val k = checkedMul(CLOCK_GRID, d)
        val run = clock - left
        val q = wide(mulDiv(run, w.numerator, k, Rounding.FLOOR), clock, w)
        val r = productMod(run, w.numerator, k)
        val c = checkNotNull(carried.toLongOrNull()) { "a shift remainder on ${id.value} past its grid: $carried" }
        // run · n − c = q · K + (r − c), with r − c in (−K, K): the shift is ⌈that / K⌉.
        val extra = r - c
        val ticks = if (extra > 0L) q + Int128.of(1L) else q
        // What the shift ran past the clock, `ticks · K − (run · n − c)`, in [0, K).
        val past = if (extra > 0L) k - extra else -extra
        val remainder = if (past == 0L) null else ShiftRemainder(Int128.of(past), d)
        return Shift(maxOf(Int128.ZERO, ticks), remainder)
    }

    /** [value], or an [ArithmeticException] naming the clock read when it overflowed 128 bits. */
    private fun wide(value: Int128?, clock: Int128, w: Weight): Int128 =
        value ?: throw ArithmeticException("Int128 overflow: a clock of $clock read at weight $w")

    /**
     * Move each returner [shifts] names forward by its shift, carry its remainder, and clear its
     * departure (#3376). The shift adds to the wake offset it already carries, so it only ever gives
     * a turn up.
     */
    private fun moveReturners(edges: List<PolicyEdge>, shifts: Map<AttachmentId, Shift>) {
        for (edge in edges) {
            val id = edge.record.id
            val shift = shifts[id] ?: continue
            writeWakeOffset(id, edge.offsetTicks + shift.ticks)
            departures.remove(id)
            val remainder = shift.remainder
            if (remainder == null) shiftRemainders.remove(id) else shiftRemainders[id] = remainder
        }
    }

    /**
     * Enforce §10.6 — "no unlimited idle credit" — for [edges] (issue #1695).
     *
     * Every child that this peer has previously observed **not** competing and that competes now
     * has crossed the idle→demand edge the design §7.2 clamp is defined on. [settleJoiners] hands
     * this only the **seated** wakers it holds no departure for, the ones it never saw stop asking: a
     * child it first saw idle. An unseated waker is a newborn, and its seat is what puts it at the
     * front; clamped as well, it would count the front twice, and land near double it once an empty
     * first round had dropped the seat that call wrote and kept the clamp (#3454 review). A waker it
     * saw stop comes back by its parent's clock instead ([moveReturners],
     * #3376), which keeps the lag a short burst leaves where the clamp would forgive it. Each waker
     * here is clamped forward to [HeddlePolicy.front] — the front of the set it is rejoining — so it
     * re-enters level with the children that kept running instead of spending the whole idle
     * interval in one burst. The clamp is a *forward* offset only: it can never advance a child's
     * turn, only give one up.
     *
     * All wakers are excluded from the front together, not just each from its own: two siblings
     * waking in the same round would otherwise average each other's stale virtual service into
     * the front and both keep the credit. When no child outside the joiners is demanding, the front
     * is the furthest-ahead child at the parent, the joiners and the idle children included
     * ([joinFront], §7.2), so the wakers are clamped level with each other, with any newborn, and
     * with the child that has had the most: the bound that can only ever give a turn up.
     *
     * **The clamp is written, not joined with an offset already stored, because there is none**
     * (#1714, #3416 review). #1714 was a second wake refunding the first one's clamp: the front is a
     * weighted mean over whoever competes *now*, so a child clamped once, run and asleep again could
     * re-wake beside a starved sibling into a lower front, and a replaced offset handed back the
     * credit the first clamp took. A `max` join with the stored offset fixed it. The invariant that
     * now makes the join `max(0, computed) = computed` is: **no waker handed here holds an offset.**
     * It rests on three facts. An offset is only ever written on a seated child: a clamp skips an
     * unseated one, and a return needs a departure, which [markDepartures] stamps only on a child
     * with a gauge. A gauge, once a child has one, stays until the edge is forgotten. And the call
     * that writes an offset ends seeing the child asking, a memory an empty first round keeps along
     * with the offset. So that child's next stop stamps a departure, and its next wake is a return by
     * the clock ([moveReturners]), which only adds to the offset. A departure clears only on that
     * return, which sees the child asking again, or with the edge forgotten, which drops the offset
     * too. A refused first round keeps none of it. A waker holding an offset and no departure is a
     * memory no allocator writes: the snapshots v0.7.4 wrote carried one, and this release does not
     * read them (#3353).
     *
     * Two things lower a stored offset, and neither returns a turn. An edge is forgotten when it
     * leaves the active set, which [EntitlementLedger.activate][EntitlementLedger.activate] makes
     * permanent (closure dominance, §10.10), so a cleared clamp can never come back to an edge that
     * will compete again. Nothing else rewrites one: no rebase moves a parent's positions (#3472).
     * A clamp is the front less the raw position at the wake, so for a child that idled long it is
     * large; it is wide, so it can be, without nearing any ceiling.
     *
     * The two edges are sampled at different moments. **Idle→demand** is seen at a [schedule]
     * call's entry, before any grant lands, and only there. **Demand→idle** is seen there and again
     * before each later pick of the call ([markDepartures]), so a child that a grant fills is seen
     * leaving at that grant. That second sample makes no spurious clamp: it stamps a departure, so
     * the child comes back by the clock, and a child that stops and asks again with no grant
     * between moves by exactly nothing (#3416 review).
     *
     * **§10.6 is therefore enforced only modulo that sampling** (issue #1715). §7.2 defines the
     * clamp on an idle→demand *event* this peer has actually observed, and a window that opens and
     * closes between two samples is not seen. Single-peer, a child that stops partway through a
     * call is seen at the grant that stopped it, and an idle interval between calls is seen at the
     * next entry that observes: a pick, or a `LocalHeddle` charging call, which observes its waiting
     * set, with the leaf it charges counted waiting, before its charge lands (#3471). So a sibling
     * that idled through the charge is seen leaving before the charge moves its parent's clock, and
     * does not bank it; that holds when the charge is an overrun on the charged leaf's last job too.
     * Two windows escape. One is multi-peer: a child may
     * idle and re-demand between this peer's rounds while *another* peer's grants advance its
     * siblings, so this peer sees demanding→demanding and moves nothing. Accepted by design: the
     * resulting catch-up burst is capped by this peer's holdings and the §8.2 caps, any peer that
     * did observe the window acts on it independently, and wake memory is scheduler-local anyway,
     * so divergence between peers is already tolerated. The other is a child that stops and asks
     * again within one call, which needs a merge to lower its outstanding mid-call: it competes
     * from where it stands, and at the next entry it is moved by the clock's whole run since it
     * stopped on top of the grants it took meanwhile, which is the penalty side.
     *
     * **A waker is clamped to the front plus its edge's outstanding** (#3238, #3721): what was
     * delegated down the edge and is neither spent nor handed back. Its raw position already counts
     * that, since a position counts what was issued down an edge, spent or not. Clamped to the front
     * alone, it would be forgiven it with the rest of its history. Then whatever it hands back, the
     * unused part of a lease's reservation or all of it on a cancel, would come back as credit, and
     * whatever it spends would be free: on a restart without its memory, a `LocalHeddle`'s `a` with
     * a lease reserving 8 and costing 1 took 14 of the next 20 picks beside `b`, where the memory
     * gave it 10, and a `HeddleNode`'s `a` holding 8 unspent took 10 where the memory gave it 6.
     * Counting it past the front keeps the work in flight as the waker's own service, so a refund
     * lowers it from there, as it would have without the clamp. The clamp still forgives only idle
     * history, and never lowers a position: the target is never below the front, since a negative
     * outstanding, which [EdgeSummary] allows transiently, counts as zero. It does not promise a
     * sibling no turn: a sibling clamped beside a waker that holds grants keeps up to that waker's
     * outstanding of lag, which a scheduler that watched might have taken (the class KDoc's *Two
     * histories*, and `FairShareAllocatorTest`'s holdings-intact first observation).
     *
     * In a `LocalHeddle` every delegation is one lease's reservation, so the outstanding is exactly
     * what the open leases beneath the edge reserve (`OpenReservationOutstandingPropertyTest`).
     */
    private fun clampWakers(
        edges: List<PolicyEdge>,
        wakers: Set<AttachmentId>,
        front: VirtualTime,
    ): Boolean {
        for (edge in edges) {
            if (edge.record.id !in wakers) continue
            val weight = edge.record.weight
            // Wide, both sides (#3353): a waker idle for long sits far below its siblings, and a
            // clamp narrowed before it is taken would leave it there.
            val raw = HeddlePolicy.rawTicks(edge)
            val frontTicks = when (val ticks = front.ticksForWide(weight)) {
                is Ticks.Fits -> ticks.value
                Ticks.PastLimit -> return false
            }
            // A position counts its own service in ticks of TICKS_PER_UNIT, so the outstanding lands there as is.
            val target = frontTicks + maxOf(0L, edge.summary.outstanding).timesWide(TICKS_PER_UNIT)
            val computed = HeddlePolicy.clampTicks(frontTicks = target, rawTicks = raw, sleeperCredit = policy.sleeperCredit)
            // Written, not joined: a seated waker with no departure holds no offset (see above).
            // Both sides are on the waker's grid, and the result is stored on it, so a stored offset
            // never carries a front's denominator into the next one (#3313).
            writeWakeOffset(edge.record.id, computed)
        }
        return true
    }

    /** Store [offset] as [edge]'s wake offset, or drop the entry when it is zero, the value an absent one reads as. */
    private fun writeWakeOffset(edge: AttachmentId, offset: Int128) {
        if (offset == Int128.ZERO) wakeOffsets.remove(edge) else wakeOffsets[edge] = offset
        refresh(edge)
    }

    /**
     * A [LedgerCell] over a value, for [pickChild] and [schedule]'s first round: one caller, no other
     * writer. [written] joins every delta it applied, `null` until the first, so the writes land
     * elsewhere as one patch.
     */
    private class ValueCell(
        override var current: EntitlementLedger,
        /** How a delta is pieced in: an allocator's [FairShareAllocator.piece], so its index moves with the value. */
        private val piece: (EntitlementLedger, EntitlementLedger) -> EntitlementLedger,
    ) : LedgerCell {
        var written: EntitlementLedger? = null
            private set

        override fun mutateOrSkip(transform: (EntitlementLedger) -> Patch<EntitlementLedger>?): Boolean {
            val patch = transform(current) ?: return false
            current = piece(current, patch.delta)
            written = written?.piece(patch.delta) ?: patch.delta
            return true
        }

        /** Take [step]'s result as this cell's: its value as it stands, and what it wrote joined to what this cell has. */
        fun land(step: ValueCell) {
            val delta = step.written ?: return
            current = step.current
            written = written?.piece(delta) ?: delta
        }
    }

    private companion object {
        /** A backstop against a policy that never runs dry; one call never applies more grants. */
        const val MAX_ROUNDS_PER_CALL: Int = 100_000

        /** Clock ticks to a unit of virtual time: a child's [TICKS_PER_UNIT], times [CLOCK_GRID]. */
        const val CLOCK_TICKS_PER_UNIT: Long = TICKS_PER_UNIT * CLOCK_GRID

        /**
         * How far [parent]'s clock runs over what [asking] kept since [served] recorded it: the sum of
         * their `baseIssued − returned` since then over their total weight, in clock ticks, rounded
         * up. Zero when none was asking or none kept anything. A pure function of its inputs; the
         * caller decides who was asking ([wasAsking]) and records the new [served].
         */
        fun clockStep(parent: GroupId, asking: List<PolicyEdge>, served: (AttachmentId) -> Long?): Int128 {
            if (asking.isEmpty()) return Int128.ZERO
            var kept = 0L
            for (edge in asking) {
                val last = served(edge.record.id) ?: continue
                kept = checkedAdd(kept, checkedSub(checkedSub(edge.baseIssued, edge.summary.returned), last))
            }
            if (kept == 0L) return Int128.ZERO
            // kept / Σw = kept · L / S, with Σw = S / L over the common denominator L.
            val weights = asking.map { it.record.weight }
            val l = weights.fold(1L) { acc, w -> checkedMul(acc / gcdOf(acc, w.denominator), w.denominator) }
            val sum = weights.fold(0L) { acc, w -> checkedAdd(acc, checkedMul(w.numerator, l / w.denominator)) }
            return mulDiv(kept.timesWide(CLOCK_TICKS_PER_UNIT), l, sum, Rounding.CEILING)
                ?: throw ArithmeticException("Int128 overflow: a clock step of $kept units at ${parent.value}")
        }
    }
}

/**
 * One map of a [FairShareAllocator]'s wake memory. A base holds its entries; a [layer] holds only
 * what was written over another and reads the rest from it, so a trial step costs what it writes,
 * not what the memory holds (#3199), and [commit] lands those writes on the map below. Values are
 * never `null`: absence is the only empty state, as in the map it replaces.
 */
private class Slots<K : Comparable<K>, V : Any> private constructor(private val below: Slots<K, V>?) {
    constructor() : this(null)

    /** A base's entries, or a layer's writes, where [Removed] marks a key the layer removed. */
    private val own = HashMap<K, Any>()

    operator fun get(key: K): V? {
        // A layer a step has not written to yet, the usual case, costs one lookup, not two.
        if (below != null && own.isEmpty()) return below[key]
        val mine = own[key] ?: return below?.get(key)
        @Suppress("UNCHECKED_CAST")
        return if (mine === Removed) null else mine as V
    }

    operator fun contains(key: K): Boolean = get(key) != null

    operator fun set(key: K, value: V) {
        own[key] = value
    }

    fun remove(key: K) {
        if (below == null) own.remove(key) else own[key] = Removed
    }

    /** A layer over this map: reads through to it, writes nothing to it until [commit]. */
    fun layer(): Slots<K, V> {
        check(below == null) { "a layer is taken over a base" }
        return Slots(this)
    }

    /** Land this layer's writes on the map below, calling [landed] for each key with whether it is now present. */
    fun commit(landed: (K, Boolean) -> Unit = { _, _ -> }) {
        val base = checkNotNull(below) { "only a layer commits" }
        for ((key, value) in own) {
            val kept = value !== Removed
            @Suppress("UNCHECKED_CAST")
            if (kept) base[key] = value as V else base.remove(key)
            landed(key, kept)
        }
        own.clear()
    }

    fun putAll(entries: Map<K, V>) {
        requireBase()
        own.putAll(entries)
    }

    fun removeAll(keys: Set<K>) {
        requireBase()
        own.keys.removeAll(keys)
    }

    /** The entries in key order, a copy. */
    fun inKeyOrder(): Map<K, V> {
        requireBase()
        @Suppress("UNCHECKED_CAST")
        return own.entries.sortedBy { it.key }.associate { it.key to it.value as V }
    }

    fun copy(): Slots<K, V> {
        requireBase()
        return Slots<K, V>().also { it.own.putAll(own) }
    }

    private fun requireBase() = check(below == null) { "a bulk operation on a layer" }

    /** What a layer holds for a key it removed. */
    private object Removed
}

/**
 * Which of a [FairShareAllocator]'s observed edges sit under each parent (#3199), so the step at
 * one parent finds the children that left it by reading that parent's, not the whole tree's.
 *
 * Every id the allocator has observed is under exactly one parent here, the parent of the edge it
 * was observed on, or [unplaced] when it came from an [AllocatorMemory], which does not say. An
 * edge's record names one parent for as long as the ledger holds it (a second, conflicting record
 * makes it divergent, which reads as no record), so the parent an id was placed under is the one a
 * read of its record would name. [under] places the unplaced ids whose records the ledger holds.
 */
private class ObservedIndex {
    private val byParent = HashMap<GroupId, HashSet<AttachmentId>>()
    private val unplaced = HashSet<AttachmentId>()

    fun place(parent: GroupId, edge: AttachmentId) {
        if (unplaced.isNotEmpty()) unplaced.remove(edge)
        byParent.getOrPut(parent) { HashSet() }.add(edge)
    }

    fun drop(parent: GroupId, edge: AttachmentId) {
        unplaced.remove(edge)
        val under = byParent[parent] ?: return
        under.remove(edge)
        if (under.isEmpty()) byParent.remove(parent)
    }

    fun load(edges: Collection<AttachmentId>) {
        unplaced.addAll(edges)
    }

    /** Drop [edges] wherever they sit: their records are gone, so their parents cannot be read. */
    fun forget(edges: Set<AttachmentId>) {
        unplaced.removeAll(edges)
        val emptied = ArrayList<GroupId>()
        for ((parent, under) in byParent) {
            under.removeAll(edges)
            if (under.isEmpty()) emptied += parent
        }
        for (parent in emptied) byParent.remove(parent)
    }

    /**
     * The ids observed under [parent], once every unplaced id whose record [s] holds is placed. An
     * id [s] holds no record for stays unplaced, as it is under no parent [s] can name. A view:
     * read it before the index changes.
     */
    fun under(parent: GroupId, s: EntitlementLedger): Set<AttachmentId> {
        if (unplaced.isNotEmpty()) {
            val found = unplaced.mapNotNull { edge -> s.record(edge)?.let { edge to it.parent } }
            for ((edge, at) in found) place(at, edge)
        }
        return byParent[parent].orEmpty()
    }

    fun copy(): ObservedIndex = ObservedIndex().also { copy ->
        for ((parent, under) in byParent) copy.byParent[parent] = HashSet(under)
        copy.unplaced.addAll(unplaced)
    }
}

/**
 * What one [FairShareAllocator.schedule] call did at a parent: delegated something, found nothing to
 * delegate, or stopped because the parent cannot be ordered at all or its pick met the lifetime limit.
 *
 * The empty answers are separate arms because they clear differently. [NothingToDelegate] is
 * the ordinary answer, and it clears by itself once holdings or demand arrive. [WeightBudget] is a
 * property of the parent's children, and it lasts until those change. [LifetimeExhausted] lasts
 * while the full edge is picked.
 */
public sealed interface AllocationOutcome {

    /**
     * [grants] allocation rounds landed, each a delegation down the tree. Always positive: zero
     * grants is [NothingToDelegate], never `Delegated(0)`. A call that granted and then met a
     * refusal answers this, and the next call answers the refusal.
     */
    public data class Delegated(public val grants: Int) : AllocationOutcome {
        init {
            require(grants > 0) { "Delegated needs at least one grant, was $grants; zero is NothingToDelegate" }
        }
    }

    /**
     * The allocator ran and delegated nothing: it found no holdings to move toward any demand, no
     * child wants anything, or no child is seated yet.
     */
    public data object NothingToDelegate : AllocationOutcome

    /**
     * The pick at [parent] chose an edge whose effective issuance the grant would carry past the
     * lifetime watermark, `Long.MAX_VALUE` less [LocalHeddle.LIFETIME_HEADROOM], on this peer's view
     * (#3475). Nothing was written. It lasts while that edge is picked: a refusal moves no
     * position, so a full edge that is next in line stalls its parent, as in [LocalHeddle.acquire].
     */
    public data class LifetimeExhausted(public val parent: GroupId) : AllocationOutcome

    /**
     * [parent]'s active children carry weights that fail [weightsFitTheBudget]: a product a pick
     * forms leaves `Long`, so no pick there can be computed, or the set is too fine for one full
     * lease (#3353). Nothing was written. A replicated ledger can hold such a set
     * however carefully each write was checked: two peers can each activate a child that fits on its
     * own view, and the merge of the two does not fit.
     */
    public data class WeightBudget(public val parent: GroupId) : AllocationOutcome
}

/**
 * One [FairShareAllocator.pickChild] result: the [grant] to delegate, and the [ledger] it must be
 * delegated on, in which every active child of the parent is seated.
 *
 * @property ledger the input ledger with the newborns seated; nothing has been delegated yet.
 * @property grant the child edge picked and the trimmed amount the policy would grant it.
 */
public data class ChildPick(
    public val ledger: EntitlementLedger,
    public val grant: Grant,
)

/**
 * Clock ticks to one tick of a weight-1 child's grid: the least common multiple of 1 to 16. A clock
 * step divides by the asking children's total weight, so this makes a step exact for every total
 * whose factors divide it. Not every total: one with a prime factor above 13, or a prime power past
 * the clock's own grid's, `16 · CLOCK_GRID` (27, say), rounds each step up by under one clock tick,
 * the penalty side. A shift read on a
 * child's grid is a whole number of its ticks, and the fraction it rounds up by is carried to its
 * next return ([ShiftRemainder]), so a child's shifts never run more than one tick past the clock.
 */
internal const val CLOCK_GRID: Long = 720_720L

/**
 * [edge]'s effective virtual service as a pick at its parent reads it: its
 * [HeddlePolicy.virtualService] plus the wake clamp it was read with
 * ([FairShareAllocator.effectiveEdges]), held inside its window.
 */
internal fun effectiveVirtualServiceOf(edge: PolicyEdge): Rational = readVirtual(HeddlePolicy.effectiveTicksWide(edge), edge.record.weight)

/** [effectiveVirtualServiceOf] as a [VirtualTime], exact and never held. */
internal fun effectiveVirtualTimeOf(edge: PolicyEdge): VirtualTime = VirtualTime.of(HeddlePolicy.effectiveTicksWide(edge), edge.record.weight)

/**
 * The policy's view of one active child, [summary]'s edge in [s], with [demand] and [offsetTicks]:
 * the one place a [PolicyEdge] is built from a ledger, shared by the allocator's scan and the
 * [IndexedLedger] that keeps an index of the same children. `null` when the edge's record has
 * diverged, which the policy refuses rather than schedules against; [demand] is asked only after
 * that check, so a caller's view is never asked about an edge no pick reads.
 */
internal fun policyEdgeOf(s: EntitlementLedger, summary: EdgeSummary, demand: (AttachmentId) -> Demand, offsetTicks: Int128): PolicyEdge? {
    val record = s.record(summary.attachment) ?: return null
    return PolicyEdge(
        record = record,
        summary = summary,
        demand = demand(summary.attachment),
        gauge = s.gauge(summary.attachment),
        baseIssued = s.baseIssuance(summary.attachment),
        offsetTicks = offsetTicks,
    )
}

/**
 * What the index did for an allocator and every fork of it (#3199), for the twin and the warm-path
 * tests. [reseeded] counts indexed picks that met a ledger the carrier did not hold, and [built] the
 * parents indexed from nothing; on a warm engine neither moves after the first pick. [dropped]
 * counts indexes a value past 128 bits threw away. [scanned] counts the indexed picks the index
 * declined, by why.
 * Installed only by a test, through [FairShareAllocator.indexTally].
 */
internal class IndexTally {
    var indexed: Int = 0
    var reseeded: Int = 0
    var built: Int = 0
    var dropped: Int = 0
    val scanned: MutableMap<String, Int> = HashMap()

    override fun toString(): String =
        "indexed=$indexed reseeded=$reseeded built=$built dropped=$dropped " +
            "scanned=${scanned.entries.sortedBy { it.key }.joinToString { "${it.key}:${it.value}" }}"
}

