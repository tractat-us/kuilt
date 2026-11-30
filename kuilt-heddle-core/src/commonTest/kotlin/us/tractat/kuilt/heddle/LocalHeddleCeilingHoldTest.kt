package us.tractat.kuilt.heddle

import us.tractat.kuilt.heddle.Topology.Group
import us.tractat.kuilt.heddle.Topology.Lane
import us.tractat.kuilt.test.assertAll
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A group whose own ceiling binds holds its ceiling for as long as it has work waiting (#3835).
 *
 * Every rig here keeps every leaf waiting, refills every free slot each tick, and gives each leaf a
 * fixed job length that differs between the leaves, so a capped group's slot frees while its
 * siblings' are still running. With equal lengths every slot frees at once and the shortfall
 * vanishes, so the lengths are the knob that switches the property on.
 */
class LocalHeddleCeilingHoldTest {

    /**
     * What a run did: each lease's start tick and leaf, in the order they opened, and the slot-ticks
     * each leaf held over the [measured] ticks from the run's `measureFrom` on.
     */
    private class Run(val picks: List<Pair<Long, GroupId>>, val held: Map<GroupId, Long>, val slots: Long, val measured: Long) {
        fun fraction(leaves: Collection<GroupId>): Double = leaves.sumOf { held[it] ?: 0L }.toDouble() / (slots * measured)
    }

    /**
     * Run [topology] on [slots] slots for [ticks] ticks: at each tick close every lease whose job has
     * run its length, charging that length, then open leases until every slot is busy. Every leaf in
     * [lengths] waits throughout. Open leases are kept in the order they opened, so nothing walked
     * here is hash-ordered. At each tick [changes] names, the topology it maps to is applied before
     * anything closes, and service is counted from [measureFrom] on.
     */
    private fun run(
        topology: Topology,
        slots: Long,
        ticks: Long,
        lengths: Map<GroupId, Long>,
        reservation: Long = 1L,
        changes: Map<Long, Topology> = emptyMap(),
        measureFrom: Long = 0L,
    ): Run {
        val h = LocalHeddle.bootWhole(topology, LocalPolicy(defaultReservation = reservation), epoch = 0L).also { it.reconcileCapacity(slots) }
        val waiting = lengths.keys
        val open = ArrayList<Pair<Lease, Long>>()
        val picks = ArrayList<Pair<Long, GroupId>>()
        val held = HashMap<GroupId, Long>()
        for (t in 0L until ticks) {
            changes[t]?.let { check(h.apply(it, generation = t).refusals.isEmpty()) }
            open.filter { it.second == t }.forEach { (lease, _) ->
                check(h.complete(lease.id, lengths.getValue(lease.leaf), waiting) is LeaseOutcome.Done)
            }
            open.removeAll { it.second == t }
            while (open.size < slots) {
                val lease = assertIs<AcquireOutcome.Acquired>(h.acquire(waiting, waiting, startedAt = t), "a free slot at tick $t").lease
                picks += t to lease.leaf
                open += lease to t + lengths.getValue(lease.leaf)
            }
            if (t >= measureFrom) for ((lease, _) in open) held[lease.leaf] = (held[lease.leaf] ?: 0L) + 1L
        }
        return Run(picks, held, slots, ticks - measureFrom)
    }

    /** `root → {a: 3, cap 1; b: 1}` on 2 slots, `a`'s jobs 3 ticks and `b`'s 2: the issue's smallest reproduction. */
    private val pair = Topology("root", listOf(Lane("a", Weight.of(3), maxConcurrent = 1L), Lane("b")))
    private val a = pair.groupId("a")
    private val b = pair.groupId("b")

    /**
     * `a`'s weighted share is 1.5 slots, so its ceiling of 1 binds and it should hold its one slot
     * the whole run: half the service. Counted idle at the root while it ran, it came back a
     * reservation ahead of `b` and handed its freed slot to `b` (`t3 b`), and got about 0.428.
     */
    @Test
    fun aLaneAtItsCeilingHoldsItsSlot() {
        val r = run(pair, slots = 2L, ticks = 2_000L, lengths = mapOf(a to 3L, b to 2L))
        assertAll(
            { assertEquals(listOf(0L to a, 0L to b, 2L to b, 3L to a, 4L to b), r.picks.take(5), "a takes its freed slot back at t3") },
            { assertTrue(abs(r.fraction(listOf(a)) - 0.5) < 0.002, "a holds its ceiling: ${r.fraction(listOf(a))}") },
        )
    }

    /**
     * Held at the ceiling, `a` banks no credit (design §10.6): when the ceiling is removed after a
     * thousand ticks it takes its weighted 1.5 slots of 2, not both slots while `b` waits out the
     * lag it would otherwise have built, about two thirds of a tick of `b`'s service every tick.
     */
    @Test
    fun aCeilingRemovedReleasesNoBurst() {
        val uncapped = Topology("root", listOf(Lane("a", Weight.of(3)), Lane("b")))
        val lengths = mapOf(a to 3L, b to 2L)
        val r = run(pair, slots = 2L, ticks = 1_060L, lengths = lengths, changes = mapOf(1_000L to uncapped), measureFrom = 1_000L)
        val after = r.picks.filter { it.first >= 1_000L }
        assertAll(
            { assertTrue(r.picks.count { it.first < 1_000L && it.second == a } > 300, "the rig: a held its ceiling for the capped stretch") },
            { assertTrue(after.take(4).any { it.second == b }, "b is picked within four picks of the removal: ${after.take(8)}") },
            { assertTrue(abs(r.fraction(listOf(a)) - 0.75) < 0.05, "a takes its weighted share, no burst: ${r.fraction(listOf(a))}") },
        )
    }

    /**
     * The control: with no ceiling and `a` waiting but not eligible while its one job runs, the pick
     * already gives `a` its slot back. The ceiling should behave the same.
     */
    @Test
    fun theControlWaitingButNotEligibleHoldsItsSlotWithNoCeiling() {
        val t = Topology("root", listOf(Lane("a", Weight.of(3)), Lane("b")))
        val la = t.groupId("a")
        val lb = t.groupId("b")
        val h = LocalHeddle.bootWhole(t, LocalPolicy(defaultReservation = 1L), epoch = 0L).also { it.reconcileCapacity(2L) }
        val lengths = mapOf(la to 3L, lb to 2L)
        val waiting = lengths.keys
        val open = ArrayList<Pair<Lease, Long>>()
        val heldA = (0L until 2_000L).sumOf { tick ->
            open.filter { it.second == tick }.forEach { (lease, _) -> check(h.complete(lease.id, lengths.getValue(lease.leaf), waiting) is LeaseOutcome.Done) }
            open.removeAll { it.second == tick }
            while (open.size < 2) {
                val eligible = if (open.any { it.first.leaf == la }) setOf(lb) else waiting
                val lease = assertIs<AcquireOutcome.Acquired>(h.acquire(waiting, eligible, startedAt = tick)).lease
                open += lease to tick + lengths.getValue(lease.leaf)
            }
            open.count { it.first.leaf == la }.toLong()
        }
        val fraction = heldA.toDouble() / 4_000.0
        assertTrue(abs(fraction - 0.5) < 0.002, "the control: a holds its one slot: $fraction")
    }

    /**
     * A ceiling at the top level, in a 4-slot, 6-leaf tree: `capped` (cap 1) is owed `4/3` slots by
     * weight, so water-filling gives it its one slot, a quarter of the service.
     *
     * Held at its ceiling it trails its siblings by at most its work in flight and one reservation
     * (design §10.6). A job's cost beyond its reservation lands only as the job completes, past what
     * that bound can see, so it reaches the quarter exactly once the reservation is 2 for jobs of 3
     * and 5 ticks, and falls a little short at 1, still well above the 0.18 it got counted idle.
     */
    @Test
    fun aTopLevelGroupAtItsCeilingHoldsItsShare() {
        val t = Topology(
            "root",
            listOf(
                Group("capped", Weight.ONE, listOf(Lane("x"), Lane("y")), maxConcurrent = 1L),
                Group("d", Weight.ONE, listOf(Lane("x"), Lane("y"))),
                Group("e", Weight.ONE, listOf(Lane("x"), Lane("y"))),
            ),
        )
        val capped = listOf(t.groupId("capped", "x"), t.groupId("capped", "y"))
        val lengths = mapOf(
            capped[0] to 3L, capped[1] to 5L,
            t.groupId("d", "x") to 2L, t.groupId("d", "y") to 4L,
            t.groupId("e", "x") to 3L, t.groupId("e", "y") to 2L,
        )
        val sized = run(t, slots = 4L, ticks = 3_000L, lengths = lengths, reservation = 2L).fraction(capped)
        val under = run(t, slots = 4L, ticks = 3_000L, lengths = lengths, reservation = 1L).fraction(capped)
        assertAll(
            { assertTrue(abs(sized - 0.25) < 0.005, "capped holds its one slot of four: $sized") },
            { assertTrue(under > 0.23, "reserving a third of a job, it falls short by no more than its overruns: $under") },
        )
    }

    /**
     * Every child of `g` at its own ceiling: `g` is owed 3 of 6 slots by weight and its two lanes,
     * each capped at 1, can use 2 of them, so water-filling gives `g` a third of the service. Counted
     * idle at the root whenever both lanes ran, `g` fell short one level up.
     */
    @Test
    fun aGroupWhoseEveryChildIsAtItsCeilingHoldsItsShare() {
        val t = Topology(
            "root",
            listOf(
                Group("g", Weight.ONE, listOf(Lane("x", maxConcurrent = 1L), Lane("y", maxConcurrent = 1L))),
                Lane("h"),
            ),
        )
        val g = listOf(t.groupId("g", "x"), t.groupId("g", "y"))
        val lengths = mapOf(g[0] to 3L, g[1] to 5L, t.groupId("h") to 2L)
        val r = run(t, slots = 6L, ticks = 3_000L, lengths = lengths)
        assertAll(
            { assertTrue(abs(r.fraction(g) - 1.0 / 3.0) < 0.005, "g holds both its lanes' ceilings: ${r.fraction(g)}") },
            { assertTrue(abs(r.fraction(g.take(1)) - 1.0 / 6.0) < 0.005, "x holds its one slot: ${r.fraction(g.take(1))}") },
        )
    }
}
