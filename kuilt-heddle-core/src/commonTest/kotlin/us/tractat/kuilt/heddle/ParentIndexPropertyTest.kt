package us.tractat.kuilt.heddle

import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.math.Int128
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * [ParentIndex]'s reads against the scan they replace (#3199): [VirtualTime.mean] over the
 * candidates, `FairShareAllocator.joinFront`, [loadFits] and [HeddlePolicy.pick], each run on the
 * same children as [PolicyEdge]s after every step of a random history. After every step the index
 * is also rebuilt from nothing and compared class by class ([CandidateTree.checkInvariants] plus the
 * roots' sums and heads), so a drift the reads happen not to show still reds.
 *
 * Every seeded draw indexes a list the test keeps sorted by id, so a seed walks the same history on
 * every target.
 *
 * Three positive controls, each a read written the wrong way over the same index, must red the same
 * harness: a class head picked without its eligibility check, deadlines compared across classes by
 * position alone, and the classes' candidate sums added with a bare `Int128` `+` instead of through
 * [PositionSums.plus].
 */
class ParentIndexPropertyTest {

    @Test
    fun readsMatchTheScanThroughRandomHistories() {
        val tally = runHistories(IndexReads)
        // The rig fired: every arm a control below depends on was reached.
        assertAll(
            { assertTrue(tally.meansCompared > SEEDS * STEPS / 2, "means compared: ${tally.meansCompared}") },
            { assertTrue(tally.picksCompared > SEEDS * STEPS / 4, "picks compared: ${tally.picksCompared}") },
            { assertTrue(tally.picksWithAnIneligibleHead > 100, "picks with an ineligible class head: ${tally.picksWithAnIneligibleHead}") },
            { assertTrue(tally.picksAcrossClasses > 100, "picks between heads of different classes: ${tally.picksAcrossClasses}") },
            { assertTrue(tally.scansAnswered > 100, "reads past the guard: ${tally.scansAnswered}") },
            { assertTrue(tally.fallbackFronts > 100, "joiners' fronts with nobody competing: ${tally.fallbackFronts}") },
            { assertTrue(tally.meansThatThrew > 0, "means the scan's fold threw on: ${tally.meansThatThrew}") },
            { assertTrue(tally.nonCandidateJoiners > SEEDS * STEPS / 4, "fronts naming a joiner that is not a candidate: ${tally.nonCandidateJoiners}") },
        )
    }

    /**
     * Two class heads whose deadlines tie exactly break by id, as the scan's do: `z` at weight 1 and
     * `a` at weight 2 both reach virtual time `G` with a grant of 1, so `a` wins on its id. No random
     * history builds an exact tie across classes, so this case is what pins the tie-break.
     */
    @Test
    fun aDeadlineTieAcrossClassesBreaksById() {
        val children = listOf(
            child("z", Weight.ONE, Int128.ZERO),
            child("a", Weight.of(2L), Int128.of(TICKS_PER_UNIT)),
            child("m", Weight.ONE, Int128.of(100L * TICKS_PER_UNIT)),
        )
        val edges = children.map { it.edge(1L) }
        val index = ParentIndex.of(children.map { it.indexed(1L) })
        val mean = (index.mean() as IndexRead.Exact).value
        val scan = HeddlePolicy.pick(edges, PolicyConfig(quantum = Long.MAX_VALUE), Long.MAX_VALUE)?.attachment
        assertAll(
            { assertEquals(AttachmentId("a"), scan, "the rig: the scan breaks the tie by id") },
            { assertEquals(scan, (index.pick(checkNotNull(mean), 1L) as IndexRead.Exact).value) },
        )
    }

    @Test
    fun aHeadPickedWithoutItsEligibilityCheckReds() {
        val red = assertFailsWith<AssertionError> { runHistories(HeadWithoutEligibility) }
        assertTrue("pick" in red.message.orEmpty(), "red on the wrong read: ${red.message}")
    }

    @Test
    fun deadlinesComparedAcrossClassesByPositionAloneRed() {
        val red = assertFailsWith<AssertionError> { runHistories(DeadlineByPosition) }
        assertTrue("pick" in red.message.orEmpty(), "red on the wrong read: ${red.message}")
    }

    @Test
    fun classSumsAddedWithABarePlusRed() {
        val red = assertFailsWith<AssertionError> { runHistories(BareClassSum) }
        assertTrue("past the guard" in red.message.orEmpty(), "red on the wrong read: ${red.message}")
    }

    /** The three reads the harness checks, so a control can replace one. */
    private interface Reads {
        fun mean(index: ParentIndex): IndexRead<VirtualTime?> = index.mean()
        fun joinFront(index: ParentIndex, joiners: Set<AttachmentId>): IndexRead<VirtualTime> = index.joinFront(joiners)
        fun pick(index: ParentIndex, v: VirtualTime, quantum: Long): IndexRead<AttachmentId?> = index.pick(v, quantum)
    }

    private object IndexReads : Reads

    private object HeadWithoutEligibility : Reads {
        override fun pick(index: ParentIndex, v: VirtualTime, quantum: Long): IndexRead<AttachmentId?> {
            val step = Int128.of(ticksOf(quantum))
            val heads = index.classes.mapNotNull { c -> c.tree.firstCandidate()?.let { c.weight to it } }
            val best = heads.minWithOrNull { (wa, a), (wb, b) ->
                compareVirtualWide(a.key.position + step, wa, b.key.position + step, wb).takeIf { it != 0 } ?: a.key.id.compareTo(b.key.id)
            }
            return IndexRead.Exact(best?.second?.key?.id)
        }
    }

    private object DeadlineByPosition : Reads {
        override fun pick(index: ParentIndex, v: VirtualTime, quantum: Long): IndexRead<AttachmentId?> {
            val step = Int128.of(ticksOf(quantum))
            val eligible = index.classes.mapNotNull { c ->
                c.tree.firstCandidate()?.takeIf { v.admits(it.key.position, c.weight) }
            }
            return IndexRead.Exact(eligible.minWithOrNull(compareBy<CandidateEntry> { it.key.position + step }.thenBy { it.key.id })?.key?.id)
        }
    }

    private object BareClassSum : Reads {
        override fun mean(index: ParentIndex): IndexRead<VirtualTime?> {
            val counts = index.classes.map { it.weight to it.tree.sums.candidates }
            if (counts.all { it.second == 0 }) return IndexRead.Exact(null)
            var sum = Int128.ZERO
            for (c in index.classes) {
                val positions = c.tree.sums.positions as? PositionSums.Bounded ?: return IndexRead.Scan
                sum += positions.candidatePositions
            }
            return IndexRead.Exact(ParentIndex.meanOf(counts, sum))
        }
    }

    private class Tally {
        var meansCompared = 0
        var meansThatThrew = 0
        var picksCompared = 0
        var picksWithAnIneligibleHead = 0
        var picksAcrossClasses = 0
        var scansAnswered = 0
        var fallbackFronts = 0
        var nonCandidateJoiners = 0
    }

    private enum class Regime(val weights: List<Weight>) {
        ONE_CLASS(listOf(Weight.ONE)),
        FEW(listOf(Weight.ONE, Weight.of(2L), Weight.of(3L, 2L))),
        MANY((1L..9L).map { Weight.of(it) } + listOf(Weight.of(1L, 3L), Weight.of(5L, 7L))),
        WIDE(listOf(Weight.ONE, Weight.of(3L), Weight.of(3L, 2L))),
    }

    /** One child as the test holds it: everything a [PolicyEdge] is built from. */
    private data class Child(
        val id: AttachmentId,
        val weight: Weight,
        val seated: Boolean,
        val ticks: Int128,
        val offset: Int128,
        val returned: Long,
        val demanding: Boolean,
        val clocked: Boolean,
    ) {
        fun edge(quantum: Long): PolicyEdge = PolicyEdge(
            record = AttachmentRecord(id, PARENT, GroupId("g-${id.value}"), weight),
            // Nothing outstanding, so a demanding child's quantum is exactly [quantum].
            summary = EdgeSummary(id, issued = returned, returned = returned, spent = 0L),
            demand = if (demanding) Demand(quantum, quantum) else Demand.NONE,
            gauge = if (seated) gaugeAt(ticks, folded = returned) else null,
            baseIssued = returned,
            offsetTicks = offset,
        )

        fun indexed(quantum: Long): IndexedChild = IndexedChild.of(edge(quantum), clocked)
    }

    private fun child(id: String, weight: Weight, ticks: Int128): Child =
        Child(AttachmentId(id), weight, seated = true, ticks = ticks, offset = Int128.ZERO, returned = 0L, demanding = true, clocked = true)

    private fun runHistories(reads: Reads): Tally {
        val tally = Tally()
        for (seed in 0 until SEEDS) {
            val regime = Regime.entries[seed % Regime.entries.size]
            runHistory(Random(seed), regime, seed, reads, tally)
        }
        return tally
    }

    private fun runHistory(random: Random, regime: Regime, seed: Int, reads: Reads, tally: Tally) {
        val quantum = QUANTA[seed % QUANTA.size]
        val model = mutableListOf<Child>()
        var index = ParentIndex.EMPTY
        repeat(STEPS) { step ->
            val before = index
            val beforeChildren = model.map { it.indexed(quantum) }
            val roll = random.nextInt(100)
            when {
                model.isEmpty() || roll < 35 -> {
                    val id = AttachmentId("c${random.nextInt(IDS).toString().padStart(2, '0')}")
                    val at = model.indexOfFirst { it.id == id }
                    val child = freshChild(random, regime, id)
                    if (at >= 0) model[at] = child else model.add(child)
                    index = index.put(child.indexed(quantum))
                }
                roll < 50 -> {
                    val gone = model.removeAt(random.nextInt(model.size))
                    index = index.remove(gone.id)
                }
                else -> {
                    val at = random.nextInt(model.size)
                    val from = model[at]
                    val to = when (random.nextInt(5)) {
                        0 -> from.copy(demanding = !from.demanding)
                        1 -> from.copy(seated = !from.seated)
                        2 -> from.copy(clocked = !from.clocked)
                        3 -> from.copy(weight = regime.weights[random.nextInt(regime.weights.size)])
                        else -> from.copy(ticks = ticks(random, regime))
                    }
                    model[at] = to
                    index = index.put(to.indexed(quantum))
                }
            }
            model.sortBy { it.id }
            val context = "seed $seed ($regime, quantum $quantum), step $step"
            assertEquals(beforeChildren, before.childrenInIdOrder(), "$context: an older index changed")
            assertRebuilds(model, index, quantum, context)
            compareReads(random, model, index, quantum, reads, tally, context)
        }
    }

    private fun ParentIndex.childrenInIdOrder(): List<IndexedChild> =
        classes.flatMap { c -> c.tree.entries().map { IndexedChild(c.weight, it) } }.sortedBy { it.id }

    /** The rebuild check: the kept index against one built from nothing, class by class. */
    private fun assertRebuilds(model: List<Child>, index: ParentIndex, quantum: Long, context: String) {
        val rebuilt = ParentIndex.of(model.map { it.indexed(quantum) })
        assertEquals(emptyList(), index.checkInvariants(), "$context: index invariants")
        assertEquals(emptyList(), rebuilt.checkInvariants(), "$context: rebuilt index invariants")
        assertEquals(rebuilt.classes.map { it.weight }, index.classes.map { it.weight }, "$context: classes")
        assertEquals(model.size, index.size, "$context: size")
        for ((kept, fresh) in index.classes.zip(rebuilt.classes)) {
            val at = "$context, class ${kept.weight}"
            assertEquals(emptyList(), kept.tree.checkInvariants(), "$at: invariants")
            assertEquals(emptyList(), fresh.tree.checkInvariants(), "$at: rebuilt invariants")
            assertEquals(fresh.tree.sums, kept.tree.sums, "$at: sums")
            assertEquals(fresh.tree.firstCandidate(), kept.tree.firstCandidate(), "$at: first candidate")
            assertEquals(fresh.tree.lastCandidate(), kept.tree.lastCandidate(), "$at: last candidate")
            assertEquals(fresh.tree.last(), kept.tree.last(), "$at: last")
            assertTrue(kept.tree.size > 0, "$at: an empty class was kept")
        }
        for (child in model) assertEquals(child.indexed(quantum), index[child.id], "$context: ${child.id.value} by id")
    }

    private fun compareReads(random: Random, model: List<Child>, index: ParentIndex, quantum: Long, reads: Reads, tally: Tally, context: String) {
        val edges = model.map { it.edge(quantum) }
        val positions = edges.map { HeddlePolicy.effectiveTicksWide(it) }
        val pastGuard = !loadAtMostGuard(positions)
        val candidates = edges.filter { it.gauge != null && HeddlePolicy.isDemanding(it) }

        assertEquals(loadFits(positions.asSequence()), index.loadFits(), "$context: loadFits")

        // The mean over the candidates: the pick's V.
        val scanMean = outcome { if (candidates.isEmpty()) null else VirtualTime.mean(candidates.map(HeddlePolicy::effectiveTicksWide), candidates.map { it.record.weight }) }
        val indexMean = outcome { reads.mean(index) }
        tally.meansCompared++
        if (scanMean is Outcome.Threw) tally.meansThatThrew++
        val mean = assertAgrees(scanMean, indexMean, answerable = candidates.isEmpty() || !pastGuard, tally, "$context: mean")

        // The joiners' front: every unseated child, a few seated candidates, and a few seated
        // children that are not candidates. The scan is handed all of them; so is the index, which
        // must leave out the terms of the candidates alone.
        val seatedCandidates = candidates.map { it.record.id }
        val joining = seatedCandidates.filter { random.nextInt(3) == 0 }
        val idle = edges.filter { it.gauge != null && !HeddlePolicy.isDemanding(it) }.map { it.record.id }
        val joiners = (edges.filter { it.gauge == null }.map { it.record.id } + joining + idle.filter { random.nextBoolean() }).toSet()
        val competing = seatedCandidates.size > joining.size
        if (joiners.size > joining.size) tally.nonCandidateJoiners++
        if (!competing) tally.fallbackFronts++
        if (model.isNotEmpty()) {
            val scanFront = outcome { ALLOCATOR.joinFront(edges, joiners) }
            val indexFront = outcome { reads.joinFront(index, joiners) }
            assertAgrees(scanFront, indexFront, answerable = !competing || !pastGuard, tally, "$context: joiners' front")
        }

        // The pick, on the mean, when every candidate asks for [quantum].
        if (mean != null && loadFits(positions.asSequence())) {
            val scanPick = HeddlePolicy.pick(edges.filter { it.gauge != null }, PolicyConfig(quantum = Long.MAX_VALUE), Long.MAX_VALUE)?.attachment
            val indexPick = reads.pick(index, mean, quantum)
            check(indexPick is IndexRead.Exact) { "$context: the pick answered Scan on a load within the limit" }
            assertEquals(scanPick, indexPick.value, "$context: pick")
            tally.picksCompared++
            val heads = index.classes.mapNotNull { c -> c.tree.firstCandidate()?.let { c.weight to it } }
            if (heads.any { (w, head) -> !mean.admits(head.key.position, w) }) tally.picksWithAnIneligibleHead++
            if (heads.count { (w, head) -> mean.admits(head.key.position, w) } > 1) tally.picksAcrossClasses++
        }
    }

    private sealed interface Outcome<out T> {
        data class Value<T>(val value: T) : Outcome<T>

        data object Threw : Outcome<Nothing>
    }

    private fun <T> outcome(block: () -> T): Outcome<T> = try {
        Outcome.Value(block())
    } catch (_: ArithmeticException) {
        Outcome.Threw
    }

    /**
     * The index's answer against the scan's: [answerable] when the index must answer, the load being
     * within the guard or no mean needing it; there it must give the scan's value, or throw where
     * the scan throws. Past the guard it must answer [IndexRead.Scan], and nothing else. Returns the
     * agreed value, or `null`.
     */
    private fun <T : Any> assertAgrees(
        scan: Outcome<T?>,
        index: Outcome<IndexRead<T?>>,
        answerable: Boolean,
        tally: Tally,
        context: String,
    ): T? {
        if (!answerable) {
            assertEquals<Any>(Outcome.Value(IndexRead.Scan), index, "$context: answered on a load past the guard")
            tally.scansAnswered++
            return null
        }
        return when (index) {
            Outcome.Threw -> {
                assertEquals<Any>(Outcome.Threw, scan, "$context: the index threw where the scan did not")
                null
            }
            is Outcome.Value -> {
                val read = index.value
                check(read is IndexRead.Exact) { "$context: answered Scan on a load within the guard" }
                assertEquals<Any>(Outcome.Value(read.value), scan, "$context: value")
                read.value
            }
        }
    }

    private fun loadAtMostGuard(positions: List<Int128>): Boolean {
        var load = Int128.ZERO
        for (p in positions) {
            if (p == INT128_MIN) return false
            val size = if (p < Int128.ZERO) Int128.ZERO - p else p
            if (size > LOAD_GUARD - load) return false
            load += size
        }
        return true
    }

    private fun freshChild(random: Random, regime: Regime, id: AttachmentId): Child = Child(
        id = id,
        weight = regime.weights[random.nextInt(regime.weights.size)],
        seated = random.nextInt(5) != 0,
        ticks = ticks(random, regime),
        offset = if (random.nextBoolean()) Int128.ZERO else Int128.of(random.nextLong(0L, 200L)),
        returned = if (random.nextInt(4) == 0) random.nextLong(0L, 50L) else 0L,
        demanding = random.nextInt(4) != 0,
        clocked = random.nextBoolean(),
    )

    private fun ticks(random: Random, regime: Regime): Int128 = when (regime) {
        Regime.WIDE -> when (random.nextInt(3)) {
            // Near 2¹²⁵: a few of these pass the guard together, each class alone may not.
            0 -> Int128.fromTwosComplement(random.nextLong(1L shl 60, Long.MAX_VALUE), random.nextLong())
            1 -> Int128.fromTwosComplement(random.nextLong(0L, 1L shl 61), random.nextLong())
            else -> Int128.of(random.nextLong(0L, 5_000L))
        }
        else -> Int128.of(random.nextLong(0L, 5_000L))
    }

    private companion object {
        const val SEEDS = 48
        const val STEPS = 120
        const val IDS = 40
        val QUANTA = longArrayOf(1L, 7L, 1_000L)
        val PARENT = GroupId("p")
        val ALLOCATOR = FairShareAllocator(ReplicaId("r"), PolicyConfig(quantum = 1L))
        val INT128_MIN: Int128 = Int128.fromTwosComplement(Long.MIN_VALUE, 0L)
    }
}
