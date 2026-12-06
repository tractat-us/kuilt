package us.tractat.kuilt.heddle

import us.tractat.kuilt.heddle.Topology.Lane
import us.tractat.kuilt.test.assertAll
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What a group falls behind by while it holds its ceiling is bounded (design §10.6, #3835): however
 * the ceiling stops binding, the group comes back near its siblings, with no burst of every slot.
 *
 * Each rig holds `a` at its ceiling for a thousand ticks, long enough that an unbounded lag would
 * starve `b` for hundreds of ticks, then stops the ceiling binding a different way: fewer slots, a
 * new sibling, every ceiling lifted at once, or a lift while the sibling is idle. The targets are
 * the weighted shares once the ceiling no longer binds, and every one is what `main` gave before
 * #3835, when a capped group counted idle and so banked nothing.
 */
class LocalHeddleCeilingLagBoundTest {

    private class Run(val picks: List<Pair<Long, GroupId>>, val held: Map<GroupId, Long>, val slotTicks: Long) {
        fun fraction(leaf: GroupId): Double = (held[leaf] ?: 0L).toDouble() / slotTicks

        /** How many ticks after [from] [leaf] is first picked, or `null` when it never is. */
        fun firstPickAfter(leaf: GroupId, from: Long): Long? = picks.firstOrNull { it.first > from && it.second == leaf }?.first?.minus(from)

        /** The longest run of consecutive picks of [leaf] from tick [from] on. */
        fun longestRun(leaf: GroupId, from: Long): Int =
            picks.filter { it.first >= from }.fold(0 to 0) { (best, run), (_, picked) -> if (picked == leaf) maxOf(best, run + 1) to run + 1 else best to 0 }.first
    }

    /**
     * Run [topology] for [ticks] ticks: at each tick apply what [changes] names, close every lease
     * whose job has run its length, then open leases while fewer than [slotsAt] are open. Every leaf
     * in [waitingAt] waits. Slot-ticks are counted over `[measureFrom, measureTo)`. Open leases are
     * kept in the order they opened, so nothing walked here is hash-ordered.
     */
    private fun run(
        topology: Topology,
        ticks: Long,
        lengths: Map<GroupId, Long>,
        slotsAt: (Long) -> Long,
        waitingAt: (Long) -> Set<GroupId> = { lengths.keys },
        changes: Map<Long, Topology> = emptyMap(),
        measureFrom: Long = 0L,
        measureTo: Long = ticks,
        reservation: Long = 1L,
    ): Run {
        val h = LocalHeddle.bootWhole(topology, LocalPolicy(defaultReservation = reservation), epoch = 0L).also { it.reconcileCapacity(4L) }
        val open = ArrayList<Pair<Lease, Long>>()
        val picks = ArrayList<Pair<Long, GroupId>>()
        val held = HashMap<GroupId, Long>()
        var slotTicks = 0L
        for (t in 0L until ticks) {
            changes[t]?.let { check(h.apply(it, generation = t).refusals.isEmpty()) }
            val waiting = waitingAt(t)
            open.filter { it.second == t }.forEach { (lease, _) -> check(h.complete(lease.id, lengths.getValue(lease.leaf), waiting) is LeaseOutcome.Done) }
            open.removeAll { it.second == t }
            while (open.size < slotsAt(t)) {
                val out = h.acquire(waiting, waiting, startedAt = t)
                if (out !is AcquireOutcome.Acquired) break
                picks += t to out.lease.leaf
                open += out.lease to t + lengths.getValue(out.lease.leaf)
            }
            if (t in measureFrom until measureTo) {
                slotTicks += open.size
                for ((lease, _) in open) held[lease.leaf] = (held[lease.leaf] ?: 0L) + 1L
            }
        }
        return Run(picks, held, slotTicks)
    }

    /** `root → {a: 3, cap 1; b: 1}`, `a`'s jobs 3 ticks and `b`'s 2: the issue's pair. */
    private val pair = Topology("root", listOf(Lane("a", Weight.of(3), maxConcurrent = 1L), Lane("b")))
    private val uncapped = Topology("root", listOf(Lane("a", Weight.of(3)), Lane("b")))
    private val a = pair.groupId("a")
    private val b = pair.groupId("b")
    private val lengths = mapOf(a to 3L, b to 2L)

    private fun near(actual: Double, target: Double, what: String): () -> Unit = { assertTrue(abs(actual - target) < 0.05, "$what: $actual against $target") }

    /** The pool shrinks to one slot with the ceiling unchanged: `a`'s 0.75 share no longer reaches its ceiling of 1. */
    @Test
    fun theSlotsShrinkingUnderTheCeilingReleasesNoBurst() {
        val r = run(pair, 1_600L, lengths, slotsAt = { if (it < 1_000L) 2L else 1L }, measureFrom = 1_000L)
        val firstB = r.picks.firstOrNull { it.first > 1_000L && it.second == b }?.first
        assertAll(
            near(r.fraction(a), 0.75, "a"),
            near(r.fraction(b), 0.25, "b"),
            { assertTrue(firstB != null && firstB <= 1_020L, "b is picked within 20 ticks of the shrink, at $firstB") },
        )
    }

    /**
     * `a` reserves 50 for jobs that cost 3, so each of its leases hands 47 back as it completes.
     * Held at its ceiling for a thousand ticks, then the pool shrinks to one slot: `a` releases no
     * bigger burst than the same pair with no ceiling at all, where a reservation that large already
     * gives it about 50 ticks before `b`'s first pick. The control is that uncapped pair, run beside
     * it, since the burst a reservation of 50 makes is the scheduler's, not the ceiling's. Before
     * the refund was bounded, `b` waited 155 ticks and `a` ran 51 picks in a row.
     */
    @Test
    fun aGroupReservingFarMoreThanItCostsReleasesNoBiggerBurstThanNoCeiling() {
        fun shrink(topology: Topology) = run(topology, 1_600L, lengths, slotsAt = { if (it < 1_000L) 2L else 1L }, measureFrom = 1_000L, reservation = 50L)
        val capped = shrink(pair)
        val free = shrink(uncapped)
        val (cappedFirst, freeFirst) = capped.firstPickAfter(b, 1_000L) to free.firstPickAfter(b, 1_000L)
        assertAll(
            { assertTrue(freeFirst != null && freeFirst >= 40L, "the control: no ceiling, a reservation of 50 already holds b off, until +$freeFirst") },
            { assertTrue(cappedFirst != null && freeFirst != null && cappedFirst <= freeFirst + 10L, "b is first picked at +$cappedFirst, against +$freeFirst with no ceiling") },
            { assertTrue(capped.longestRun(a, 1_000L) <= free.longestRun(a, 1_000L) + 4, "a's longest run ${capped.longestRun(a, 1_000L)}, against ${free.longestRun(a, 1_000L)}") },
            // Each refund past the bound is forgiven, so `a` lands a little under its weighted 0.75, the
            // penalty side, where the uncapped pair's refunds carry it a little over.
            { assertTrue(capped.fraction(a) in 0.70..0.75, "a ${capped.fraction(a)}, against its 0.75, and ${free.fraction(a)} with no ceiling") },
        )
    }

    /** A heavy sibling joins with `a`'s ceiling unchanged: `a`'s share falls to 0.75 of a slot, below its ceiling. */
    @Test
    fun aSiblingJoiningUnderTheCeilingReleasesNoBurst() {
        val bigger = Topology("root", listOf(Lane("a", Weight.of(3), maxConcurrent = 1L), Lane("b"), Lane("c", Weight.of(4))))
        val c = bigger.groupId("c")
        val r = run(
            pair, 1_600L, lengths + (c to 2L), slotsAt = { 2L },
            waitingAt = { if (it < 1_000L) setOf(a, b) else setOf(a, b, c) },
            changes = mapOf(1_000L to bigger), measureFrom = 1_000L,
        )
        assertAll(near(r.fraction(a), 0.375, "a"), near(r.fraction(b), 0.125, "b"), near(r.fraction(c), 0.5, "c"))
    }

    /** Both lanes capped, both ceilings lifted in one reload: no sibling is left outside the release to measure against. */
    @Test
    fun everyCeilingLiftedAtOnceReleasesNoBurst() {
        val both = Topology("root", listOf(Lane("a", Weight.of(3), maxConcurrent = 1L), Lane("b", maxConcurrent = 2L)))
        val r = run(both, 1_060L, lengths, slotsAt = { 2L }, changes = mapOf(1_000L to uncapped), measureFrom = 1_000L)
        assertAll(near(r.fraction(a), 0.75, "a"))
    }

    /** The ceiling is lifted while `b` is idle, so `b` is seen asking by nobody at the lift and returns later by the clock. */
    @Test
    fun aCeilingLiftedWhileTheSiblingIsIdleReleasesNoBurst() {
        val r = run(
            pair, 1_080L, lengths, slotsAt = { 2L },
            waitingAt = { if (it in 1_000L until 1_010L) setOf(a) else setOf(a, b) },
            changes = mapOf(1_005L to uncapped), measureFrom = 1_020L,
        )
        assertAll(near(r.fraction(a), 0.75, "a"))
    }

    /**
     * The pre-#3835 rig as it stood: `a` (cap 2) holds two leases through 20 picks that `b` and `c`
     * share, and each of its jobs is charged 1 when it ends, however long it held its slot. Its
     * reported cost leaves it 18 behind, and it holds its ceiling the whole stretch, so a catch-up
     * is the lag the bound is for. Held, it trails `b` and `c` by at most its one open lease and one
     * reservation, 2, so after the wake it runs at most four picks in a row, against nine with the lag
     * unbounded, and then rotates with them.
     */
    @Test
    fun aGroupHeldLongAndChargedLittleTakesNoBurst() {
        val t = Topology("root", listOf(Lane("a", maxConcurrent = 2L), Lane("b"), Lane("c")))
        val (la, lb, lc) = listOf("a", "b", "c").map { t.groupId(it) }
        val all = setOf(la, lb, lc)
        val h = LocalHeddle.bootWhole(t, LocalPolicy(defaultReservation = 1L), epoch = 0L).also { it.reconcileCapacity(4L) }
        val held = List(2) { assertIs<AcquireOutcome.Acquired>(h.acquire(all, setOf(la), startedAt = 0L)).lease }
        val whileCapped = List(20) {
            val lease = assertIs<AcquireOutcome.Acquired>(h.acquire(all, all, startedAt = 0L)).lease
            check(h.complete(lease.id, 1L, waiting = emptySet()) is LeaseOutcome.Done)
            lease.leaf
        }
        check(h.complete(held[0].id, 1L, waiting = emptySet()) is LeaseOutcome.Done)
        val afterWake = List(12) {
            val lease = assertIs<AcquireOutcome.Acquired>(h.acquire(all, all, startedAt = 0L)).lease
            check(h.complete(lease.id, 1L, waiting = emptySet()) is LeaseOutcome.Done)
            lease.leaf
        }
        val longestRun = afterWake.fold(0 to 0) { (best, run), leaf -> if (leaf == la) maxOf(best, run + 1) to run + 1 else best to 0 }.first
        assertAll(
            { assertTrue(whileCapped.none { it == la } && whileCapped.count { it == lb } == 10, "the rig: b and c share the capped stretch: $whileCapped") },
            { assertTrue(afterWake.count { it == la } <= 6, "a takes at most its 4 of 12 and the bound's 2: $afterWake") },
            { assertTrue(longestRun <= 4, "a runs at most four in a row: $afterWake") },
        )
    }
}
