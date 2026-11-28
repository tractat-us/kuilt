package us.tractat.kuilt.heddle

import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * [FairShareAllocator.schedule], pinned call by call against a trace recorded from the engine before
 * #3199, as [AllocatorOracleTest] pins the pick. [LocalHeddle] never calls `schedule`, so that oracle
 * cannot see the three things #3199 changed only on this path: the first round's pick reading the
 * edges its step left, the first round's wake memory adopted by taking the fork's maps and its index
 * of observations by parent, and the later rounds' limit check over one build of the edges.
 *
 * A history is one ledger, a root over two groups over a few lanes each, and one allocator driven
 * against it directly: mints at the root, demand that comes and goes, newborn lanes, closed ones,
 * releases and spends, schedules at every parent, and restarts that build the allocator again from
 * its exported [AllocatorMemory]. After every call it compares the call's answer, a digest of the
 * allocator's memory and a digest of the ledger with [ALLOCATOR_SCHEDULE_ORACLE_TRACE].
 *
 * The trace is [trace]'s output on the engine at the merge base of #3199's PR. Regenerate both oracle
 * fixtures only for a change that is *meant* to move a pick, with `AllocatorOracleRecorder`, and say
 * in the PR which change the diff records. Every draw is from a `List` this file built, never from a
 * hash-ordered view, so a seed walks one trajectory on every target. [Tally]'s floors keep a drifted
 * generator from passing on a trace that exercises nothing.
 */
class AllocatorScheduleOracleTest {

    @Test
    fun everyScheduleMatchesTheRecordedEngine() {
        val tally = Tally()
        assertEquals(SEEDS, ALLOCATOR_SCHEDULE_ORACLE_TRACE.size, "one recorded trace per seed")
        for (seed in 0 until SEEDS) {
            val expected = ALLOCATOR_SCHEDULE_ORACLE_TRACE[seed].trim().lines()
            val actual = trace(seed, tally)
            assertEquals(expected.size, actual.size, "seed $seed: line count")
            for (i in expected.indices) {
                if (expected[i] != actual[i]) fail("seed $seed diverged at line $i:\n  recorded ${expected[i]}\n  now      ${actual[i]}")
            }
        }
        println("SCHEDULE-ORACLE $tally")
        assertAll(
            { assertEquals(SEEDS * STEPS, tally.calls, "calls replayed") },
            // Floors sit about a fifth below the counts recorded: delegated 155 (125 granting twice or more),
            // empty with a memory change 110, at the root 187, at a group 345, seats 152, forgets 59,
            // born 102, closed 111, releases 24, spends 24, restarts 102.
            { assertTrue(tally.delegated >= FLOOR_DELEGATED, "schedules that delegated ${tally.delegated}") },
            { assertTrue(tally.laterRounds >= FLOOR_LATER_ROUNDS, "schedules that granted twice or more ${tally.laterRounds}") },
            { assertTrue(tally.emptyWithMemory >= FLOOR_EMPTY_WITH_MEMORY, "empty schedules that kept a memory change ${tally.emptyWithMemory}") },
            { assertTrue(tally.rootSchedules >= FLOOR_ROOT, "schedules at the root ${tally.rootSchedules}") },
            { assertTrue(tally.groupSchedules >= FLOOR_GROUP, "schedules at a group ${tally.groupSchedules}") },
            { assertTrue(tally.seats >= FLOOR_SEATS, "edges seated ${tally.seats}") },
            { assertTrue(tally.forgets >= FLOOR_FORGETS, "observations forgotten ${tally.forgets}") },
            { assertTrue(tally.borns >= FLOOR_BORNS, "lanes born ${tally.borns}") },
            { assertTrue(tally.closes >= FLOOR_CLOSES, "lanes closed ${tally.closes}") },
            { assertTrue(tally.releases >= FLOOR_RELEASES, "releases ${tally.releases}") },
            { assertTrue(tally.spends >= FLOOR_SPENDS, "spends ${tally.spends}") },
            { assertTrue(tally.restarts >= FLOOR_RESTARTS, "restarts from a memory ${tally.restarts}") },
        )
    }

    /** The trace of one seed's history: one line per call, each `<step> <call> mem=<digest> led=<digest>`. */
    internal fun trace(seed: Int, tally: Tally): List<String> {
        val r = Random(seed)
        val root = GroupId("p")
        val groups = listOf(GroupId("p/g0"), GroupId("p/g1"))
        val top = groups.map { edgeOf(root, it, 1L + r.nextInt(3)) }
        val lanes = ArrayList<AttachmentRecord>()
        fun newLane(): AttachmentRecord {
            val g = groups[r.nextInt(groups.size)]
            return edgeOf(g, GroupId("${g.value}/l${lanes.size}"), 1L + r.nextInt(4))
        }
        repeat(4 + r.nextInt(6)) { lanes += newLane() }
        val cell = Cell(shapedLedger(root, top + lanes))
        val policy = PolicyConfig(quantum = 1L + r.nextInt(3))
        var alloc = FairShareAllocator(LOCAL, policy)
        // Looked up by key only, never walked, so its hash order never reaches a draw.
        val wants = HashMap<AttachmentId, Demand>()
        for (e in top) wants[e.id] = Demand(1_000_000L, 2L)
        for (e in lanes) if (r.nextBoolean()) wants[e.id] = Demand(3L + r.nextInt(8), 1L + r.nextInt(3))
        val parents = listOf(root) + groups
        val lines = ArrayList<String>()
        repeat(STEPS) { step ->
            tally.calls++
            val all = top + lanes
            val memBefore = alloc.memory
            val ledgerBefore = cell.current
            val what = when (r.nextInt(14)) {
                0, 1 -> "mint ${cell.apply(cell.current.mint(MintId("m$seed-$step"), root, LOCAL, 1L + r.nextInt(6)))}"
                2, 3 -> {
                    val e = all[r.nextInt(all.size)]
                    if (wants.remove(e.id) == null) wants[e.id] = Demand(3L + r.nextInt(8), 1L + r.nextInt(3))
                    "toggle ${e.id.value}"
                }
                4 -> {
                    val n = newLane()
                    lanes += n
                    val born = cell.apply(cell.current.prepare(n)) && cell.apply(cell.current.activate(n.id))
                    if (born) tally.borns++
                    if (r.nextBoolean()) wants[n.id] = Demand(4L, 1L)
                    "born ${n.id.value} $born"
                }
                5 -> {
                    val e = lanes[r.nextInt(lanes.size)]
                    val closed = cell.apply(cell.current.close(e.id))
                    if (closed) tally.closes++
                    "close ${e.id.value} $closed"
                }
                6 -> {
                    val e = lanes[r.nextInt(lanes.size)]
                    val held = cell.current.holdings(e.child, LOCAL)
                    val released = held > 0 && cell.apply(cell.current.release(LOCAL, e.id, 1L + r.nextInt(held.toInt())))
                    if (released) tally.releases++
                    "release ${e.id.value} $released"
                }
                7 -> {
                    val e = lanes[r.nextInt(lanes.size)]
                    val held = cell.current.holdings(e.child, LOCAL)
                    val spent = held > 0 && cell.apply(cell.current.spend(LOCAL, e.child, 1L + r.nextInt(held.toInt())))
                    if (spent) tally.spends++
                    "spend ${e.id.value} $spent"
                }
                8 -> {
                    alloc = FairShareAllocator(LOCAL, policy, alloc.memory)
                    tally.restarts++
                    "restart"
                }
                else -> {
                    val p = parents[r.nextInt(parents.size)]
                    if (p == root) tally.rootSchedules++ else tally.groupSchedules++
                    val out = alloc.schedule(p, cell, earmarked = 0L) { wants[it] ?: Demand.NONE }
                    tally.count(out, memBefore, alloc.memory)
                    "schedule ${p.value} ${spell(out)}"
                }
            }
            val l = cell.current
            tally.seats += l.allEdges().count { l.gauge(it) != null && ledgerBefore.gauge(it) == null }
            val led = l.allEdges().sorted().joinToString(",") { "${it.value}:${l.lifecycle(it)}:${l.baseIssuance(it)}:${l.gauge(it)?.ticks}:${l.gauge(it)?.folded}" }
            lines += "$step $what mem=${oracleDigest(renderMemory(alloc.memory))} led=${oracleDigest(led)}"
        }
        return lines
    }

    /** A [LedgerCell] over one ledger value, as a replica's would be with no peer writing. */
    private class Cell(override var current: EntitlementLedger) : LedgerCell {
        override fun mutateOrSkip(transform: (EntitlementLedger) -> Patch<EntitlementLedger>?): Boolean =
            apply(transform(current))

        fun apply(patch: Patch<EntitlementLedger>?): Boolean {
            if (patch == null) return false
            current = current.piece(patch.delta)
            return true
        }
    }

    internal class Tally {
        var calls = 0
        var delegated = 0
        var laterRounds = 0
        var emptyWithMemory = 0
        var rootSchedules = 0
        var groupSchedules = 0
        var seats = 0
        var forgets = 0
        var borns = 0
        var closes = 0
        var releases = 0
        var spends = 0
        var restarts = 0

        /** What one schedule did, read off its answer and the memory either side of it. */
        fun count(out: AllocationOutcome, before: AllocatorMemory, after: AllocatorMemory) {
            if (out is AllocationOutcome.Delegated) {
                delegated++
                if (out.grants >= 2) laterRounds++
            }
            if (out == AllocationOutcome.NothingToDelegate && before != after) emptyWithMemory++
            forgets += before.demandingObserved.keys.count { it !in after.demandingObserved }
        }

        override fun toString(): String =
            "calls=$calls delegated=$delegated laterRounds=$laterRounds emptyWithMemory=$emptyWithMemory " +
                "rootSchedules=$rootSchedules groupSchedules=$groupSchedules seats=$seats forgets=$forgets " +
                "borns=$borns closes=$closes releases=$releases spends=$spends restarts=$restarts"
    }

    /** An [AllocationOutcome], short, and spelled by hand so no target's `toString` reaches the trace. */
    private fun spell(out: AllocationOutcome): String = when (out) {
        is AllocationOutcome.Delegated -> "delegated ${out.grants}"
        AllocationOutcome.NothingToDelegate -> "nothing"
        is AllocationOutcome.LifetimeExhausted -> "lifetime ${out.parent.value}"
        is AllocationOutcome.WeightBudget -> "budget ${out.parent.value}"
    }

    internal companion object {
        const val SEEDS = 12
        const val STEPS = 120
        const val FLOOR_DELEGATED = 125
        const val FLOOR_LATER_ROUNDS = 100
        const val FLOOR_EMPTY_WITH_MEMORY = 88
        const val FLOOR_ROOT = 150
        const val FLOOR_GROUP = 275
        const val FLOOR_SEATS = 120
        const val FLOOR_FORGETS = 47
        const val FLOOR_BORNS = 80
        const val FLOOR_CLOSES = 88
        const val FLOOR_RELEASES = 19
        const val FLOOR_SPENDS = 19
        const val FLOOR_RESTARTS = 80
    }
}
