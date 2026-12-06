package us.tractat.kuilt.heddle

/**
 * Why each leaf is waiting, for one waiting set, eligible set and reservation: the next pick played
 * once, answered leaf by leaf with [explain]. A table that shows a reason beside every waiting
 * group takes one line and looks each row up, rather than asking the engine once per row, which
 * plays the whole pick again for every row.
 *
 * Each answer is the one [LocalHeddleView.explain] gives for that leaf on the same arguments,
 * reason for reason: the line only shares between rows the work that does not depend on the leaf.
 * That is the pick itself: the throwaway engine, the ceiling filter, the supply check, the demand
 * views and the descent. Each is done once, the first time a row needs it, so a line whose rows
 * are all `NotWaiting` plays no pick at all. What is left per row is the leaf's own lineage: its
 * checks, and at the level where it leaves the descent, its own position there. Each level's
 * fronts are read once, by the first row that leaves the descent at that level.
 *
 * A step that throws throws for every row that reaches it, as it would for a separate `explain` per
 * row: nothing a failed step left behind is read by the next row, which plays the step again.
 *
 * Get one from [LocalHeddle.waitLine] or [LocalHeddleView.waitLine]. It is a value: it keeps
 * what it read when it was taken, so it answers the same however the engine moves on, and any
 * number of threads may read it at once.
 *
 * @sample us.tractat.kuilt.heddle.sampleWaitLine
 */
public class WaitLine internal constructor(
    private val root: GroupId,
    private val ledger: EntitlementLedger,
    private val leasable: Leasable,
    /** How many leases are open beneath each capped group: the counts the ceiling checks read. */
    private val openBeneath: Map<GroupId, Int>,
    private val waiting: Set<GroupId>,
    private val eligible: Set<GroupId>,
    private val reservation: Long,
    /**
     * A new throwaway engine over the state the line was taken from, with its own wake memory, on
     * every call. The descent moves that memory, so a descent played again needs a new one.
     */
    trial: () -> LocalHeddle,
) {

    /**
     * The pick's supply, played the first time a row reaches it. A lazy is the lock: the default
     * mode is synchronized, so concurrent rows play it once and read the same value. A lazy whose
     * initializer throws runs it again on the next read, which is why each run takes a new trial.
     */
    private val supplied: Supplied by lazy { Supplied(trial, waiting, eligible, reservation) }

    /**
     * Why [leaf] is not, or is, what the next [LocalHeddle.acquire] on this line's arguments picks:
     * exactly [LocalHeddleView.explain]'s answer for it. Changes nothing, not even the wake memory.
     *
     * @throws ArithmeticException as [LocalHeddleView.explain] does, for this leaf alone: the rest
     *   of a table still reads.
     * @sample us.tractat.kuilt.heddle.sampleWaitLine
     */
    public fun explain(leaf: GroupId): WaitExplanation {
        if (leaf !in waiting) return WaitExplanation.NotWaiting
        if (leaf !in eligible) return WaitExplanation.NotEligible
        if (!ledger.canEndAt(leaf, root, leasable)) return WaitExplanation.NoLiveLineage(leaf)
        ledger.ceilingOver(leaf, openBeneath, leasable)?.let { return it }
        val supplied = supplied
        // The pick drops every other capped leaf from the eligible set only, and keeps it waiting
        // (#3835). This one is not capped, by the check above against the same counts the trial
        // starts from, so it is still eligible.
        check(leaf in supplied.eligibleNow) { "${leaf.value} is below every ceiling, yet the pick drops it" }
        val funded = when (val supply = supplied.supply) {
            is Supply.Funded -> supply
            Supply.Short -> return WaitExplanation.SupplyExhausted
            Supply.Exhausted -> return WaitExplanation.LifetimeExhausted(root)
        }
        val base = funded.base
        val lineage = checkNotNull(base.lineageOf(leaf)) { "${leaf.value} can be reached but has no lineage" }
        // A full edge on the leaf's own lineage: no acquire leases it again (#3475).
        lineage.firstOrNull { !pickFits(base.effectiveIssuance(it), reservation) }?.let { full ->
            return WaitExplanation.LifetimeExhausted(checkNotNull(base.record(full)) { "lineage edge ${full.value} has no record" }.parent)
        }

        val picked = funded.picked
        val descent = picked.descent
        // A pick that chose a full lane elsewhere: the acquire stalls there, whoever else is waiting.
        if (descent is LocalHeddle.Descent.Exhausted) return WaitExplanation.LifetimeExhausted(descent.parent)
        // An eligible leaf the pick can end at, with the root funded: the root's pick has a candidate
        // in the leaf's own top edge, and every pick below goes toward an eligible leaf.
        check(descent is LocalHeddle.Descent.Reached) { "no pick reached any leaf, though ${leaf.value} is eligible and reachable" }
        if (descent.leaf == leaf) return WaitExplanation.WouldBePickedNext
        // Every group above the leaf on its lineage has an active child, so the pick cannot have
        // stopped there: it left the lineage at some level.
        val level = checkNotNull(lineage.indices.firstOrNull { it >= descent.levels.size || descent.levels[it].edge != lineage[it] }) {
            "the pick went past ${leaf.value}, an eligible leaf on its own path"
        }
        check(level < descent.levels.size) { "the pick stopped above ${leaf.value}, at a group with an active child" }
        val at = descent.levels[level]
        val reads = picked.levels[level]
        // The trial's wake memory has moved on below this level, but each level writes only its own
        // children's entries, so what it holds for this level's children is what this level read.
        val nextChild = checkNotNull(base.record(at.edge)) { "picked edge ${at.edge.value} has no record" }.child
        val side = checkNotNull(reads.children[lineage[level]]) { "${lineage[level].value} is not an active child of ${at.parent.value}" }
        @Suppress("DEPRECATION")
        return WaitExplanation.BehindAtLevel(
            parent = at.parent,
            nextChild = nextChild,
            leafSide = effectiveVirtualServiceOf(side) to effectiveVirtualTimeOf(side),
            front = reads.front,
            eligibleFront = reads.eligibleFront,
        )
    }

    /** The pick's inputs, on a [trial] of their own: the eligible set below every ceiling, and whether the root can fund [reservation]. */
    private class Supplied(trial: () -> LocalHeddle, waiting: Set<GroupId>, eligible: Set<GroupId>, reservation: Long) {
        val eligibleNow: Set<GroupId>

        /** [LocalHeddle.fundedBase], which reads the trial and writes nothing, so it is taken at once. */
        val supply: Supply

        init {
            // Neither read writes to the engine, so what they return holds for any trial over the same state.
            val engine = trial()
            val eligibleNow = engine.belowCeilings(eligible)
            this.eligibleNow = eligibleNow
            // The raw waiting set: a capped group stays demanding at its parent (#3835).
            supply = when (val funded = engine.fundedBase(reservation)) {
                is LocalHeddle.Supply.Funded -> Supply.Funded(trial, funded.ledger, waiting, eligibleNow, reservation)
                LocalHeddle.Supply.Short -> Supply.Short
                LocalHeddle.Supply.Exhausted -> Supply.Exhausted
            }
        }
    }

    /** [LocalHeddle.Supply], with the descent only a funded root can play. */
    private sealed interface Supply {
        data object Short : Supply

        data object Exhausted : Supply

        /** The root can fund the pick, on [base]. */
        class Funded(
            private val trial: () -> LocalHeddle,
            val base: EntitlementLedger,
            private val waiting: Set<GroupId>,
            private val eligibleNow: Set<GroupId>,
            private val reservation: Long,
        ) : Supply {
            /**
             * The descent, played the first time a row with room on its own lineage needs it, so in
             * the order [LocalHeddleView.explain] plays it, on a trial nothing else has touched. A
             * descent moves the trial's wake memory level by level, so one that throws part-way
             * leaves the levels above it seated and clamped; the lazy then plays it again on the
             * next read, and a new trial is what keeps that from reading the half-played one. After
             * a descent that returns, nothing writes to its trial.
             */
            val picked: Picked by lazy {
                val engine = trial()
                val demands = engine.demands(base, waiting, eligibleNow, reservation)
                Picked(engine.allocator, demands, engine.descend(base, demands, eligibleNow, reservation))
            }
        }
    }

    /** One played [descent], with what each of its levels reads for a row that leaves the descent there. */
    private class Picked(allocator: FairShareAllocator, demands: LocalHeddle.Demands, val descent: LocalHeddle.Descent) {
        /** One per level of a descent that reached a leaf; a descent that stopped short is answered before any row reads a level. */
        val levels: List<LevelReads> = when (descent) {
            is LocalHeddle.Descent.Reached -> descent.levels.map { LevelReads(allocator, it, demands) }
            is LocalHeddle.Descent.Refused, is LocalHeddle.Descent.Exhausted -> emptyList()
        }
    }

    /**
     * What a row that leaves the descent at [level] reads there, each read once by the first such
     * row: its parent's children, and the two fronts. Each is its own lazy over reads that write
     * nothing, so a read that throws reads the same state again on the next row and throws again:
     * it throws for every row that reaches it and for no row that does not, as a separate call would.
     */
    private class LevelReads(allocator: FairShareAllocator, level: LocalHeddle.Level, demands: LocalHeddle.Demands) {
        private val noChildren = { "${level.parent.value} has no active children, though a pick was made there" }

        val children: Map<AttachmentId, PolicyEdge> by lazy { allocator.effectiveEdges(level.seated, level.parent) }

        @Suppress("DEPRECATION")
        val front: Pair<Rational, VirtualTime?> by lazy {
            checkNotNull(allocator.virtualTime(level.seated, level.parent, demands.waiting), noChildren) to
                allocator.virtualTimeWide(level.seated, level.parent, demands.waiting)
        }

        // Over the children the pick saw as candidates: every one is seated by now, and each is
        // granted the whole reservation, so the set the pick averaged is exactly the set `eligible` wants.
        @Suppress("DEPRECATION")
        val eligibleFront: Pair<Rational, VirtualTime?> by lazy {
            checkNotNull(allocator.virtualTime(level.seated, level.parent, demands.eligible), noChildren) to
                allocator.virtualTimeWide(level.seated, level.parent, demands.eligible)
        }
    }
}
