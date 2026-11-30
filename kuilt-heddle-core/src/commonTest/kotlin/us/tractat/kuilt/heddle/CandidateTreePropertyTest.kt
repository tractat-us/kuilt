package us.tractat.kuilt.heddle

import us.tractat.kuilt.math.Int128
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * [CandidateTree] against a sorted list (#3199). Every seeded draw picks from that list, which the
 * test keeps in key order, so a seed walks the same history on every target.
 */
class CandidateTreePropertyTest {

    @Test
    fun matchesASortedListThroughRandomHistories() {
        var guardCrossings = 0
        for (seed in 0 until SEEDS) {
            val regime = Regime.entries[seed % Regime.entries.size]
            guardCrossings += runHistory(Random(seed), regime, seed)
        }
        // The wide regime must actually take the load past the guard, or the Beyond arm went untested.
        assertTrue(guardCrossings > SEEDS, "the load crossed the guard only $guardCrossings times")
    }

    @Test
    fun theLoadAtTheGuardIsReadAndOnePastItIsNot() {
        val max = Int128.fromTwosComplement(Long.MAX_VALUE, -1L)
        val atGuard = CandidateTree.EMPTY
            .insert(entry(max - Int128.of(1L), "a", candidate = true))
            .insert(entry(Int128.of(1L), "b", candidate = false))
        val pastGuard = atGuard.insert(entry(Int128.of(-1L), "c", candidate = false))
        val minAlone = CandidateTree.EMPTY.insert(entry(Int128.fromTwosComplement(Long.MIN_VALUE, 0L), "d", candidate = true))
        assertAll(
            { assertEquals(PositionSums.Bounded(max, max - Int128.of(1L)), atGuard.sums.positions) },
            { assertEquals(PositionSums.Beyond, pastGuard.sums.positions) },
            { assertEquals(PositionSums.Beyond, minAlone.sums.positions) },
            { assertEquals(atGuard.sums, pastGuard.remove(CandidateKey(Int128.of(-1L), AttachmentId("c"))).sums) },
        )
    }

    @Test
    fun refusesADuplicateKeyAndAMissingOne() {
        val tree = CandidateTree.EMPTY.insert(entry(Int128.of(3L), "a", candidate = true))
        assertAll(
            { assertFailsWith<IllegalArgumentException> { tree.insert(entry(Int128.of(3L), "a", candidate = false)) } },
            { assertFailsWith<IllegalArgumentException> { tree.remove(CandidateKey(Int128.of(4L), AttachmentId("a"))) } },
            { assertFailsWith<IllegalArgumentException> { CandidateTree.of(listOf(tree.entries()[0], tree.entries()[0])) } },
        )
    }

    private enum class Regime { TIES, LONGS, WIDE }

    /** One history; returns how many steps ended with the load past the guard. */
    private fun runHistory(random: Random, regime: Regime, seed: Int): Int {
        val model = mutableListOf<CandidateEntry>()
        var tree = CandidateTree.EMPTY
        var beyond = 0
        repeat(STEPS) { step ->
            val before = tree
            val beforeEntries = model.toList()
            val roll = random.nextInt(100)
            when {
                model.isEmpty() || roll < 40 -> {
                    val e = freshEntry(random, regime, model)
                    if (e != null) {
                        tree = tree.insert(e)
                        model.add(e)
                    }
                }
                roll < 60 -> {
                    val gone = model.removeAt(random.nextInt(model.size))
                    tree = tree.remove(gone.key)
                }
                else -> {
                    val index = random.nextInt(model.size)
                    val from = model[index]
                    // Half the replacements keep the key and change only the flags; half move the child.
                    val key = if (roll < 80) from.key else CandidateKey(position(random, regime), from.key.id)
                    val to = CandidateEntry(key, random.nextBoolean(), random.nextBoolean())
                    if (key == from.key || model.none { it.key == key }) {
                        tree = tree.replace(from.key, to)
                        model.removeAt(index)
                        model.add(to)
                    }
                }
            }
            model.sortBy { it.key }
            val context = "seed $seed ($regime), step $step"
            assertMatches(model, tree, context)
            assertEquals(beforeEntries, before.entries(), "$context: an older version changed")
            if (tree.sums.positions == PositionSums.Beyond) beyond++
        }
        assertMatches(model, CandidateTree.of(model.asReversed()), "seed $seed: of()")
        return beyond
    }

    private fun assertMatches(model: List<CandidateEntry>, tree: CandidateTree, context: String) {
        assertEquals(emptyList(), tree.checkInvariants(), "$context: invariants")
        val candidates = model.filter { it.candidate }
        assertEquals(model, tree.entries(), "$context: entries")
        assertEquals(referenceSums(model), tree.sums, "$context: sums")
        assertEquals(candidates.firstOrNull(), tree.firstCandidate(), "$context: first candidate")
        assertEquals(candidates.lastOrNull(), tree.lastCandidate(), "$context: last candidate")
        assertEquals(model.lastOrNull(), tree.last(), "$context: last")
        assertTrue(model.size >= fewestNodes(tree.height), "$context: height ${tree.height} for ${model.size}")
        model.forEach { assertEquals(it, tree.get(it.key), "$context: get ${it.key}") }
    }

    /**
     * The sums by a left fold over the sorted list, the scan's way: a running load that stops at the
     * guard, and `Σp` only while it has not. Built without [PositionSums.plus], so a wrong combine reds.
     */
    private fun referenceSums(model: List<CandidateEntry>): SubtreeSums {
        val max = Int128.fromTwosComplement(Long.MAX_VALUE, -1L)
        var load = Int128.ZERO
        var sum = Int128.ZERO
        var bounded = true
        for (e in model) {
            val p = e.key.position
            if (p == Int128.fromTwosComplement(Long.MIN_VALUE, 0L)) {
                bounded = false
                break
            }
            val size = if (p < Int128.ZERO) Int128.ZERO - p else p
            if (size > max - load) {
                bounded = false
                break
            }
            load += size
            if (e.candidate) sum += p
        }
        return SubtreeSums(
            model.size,
            model.count { it.candidate },
            model.count { it.clocked },
            if (bounded) PositionSums.Bounded(load, sum) else PositionSums.Beyond,
        )
    }

    /** The fewest nodes an AVL tree of [height] can hold: `N(h) = N(h − 1) + N(h − 2) + 1`. */
    private fun fewestNodes(height: Int): Int {
        var a = 0 // N(0)
        var b = 1 // N(1)
        if (height == 0) return 0
        repeat(height - 1) {
            val next = a + b + 1
            a = b
            b = next
        }
        return b
    }

    private fun freshEntry(random: Random, regime: Regime, model: List<CandidateEntry>): CandidateEntry? {
        val key = CandidateKey(position(random, regime), AttachmentId("c${random.nextInt(IDS).toString().padStart(2, '0')}"))
        if (model.any { it.key == key }) return null
        return CandidateEntry(key, random.nextBoolean(), random.nextBoolean())
    }

    private fun position(random: Random, regime: Regime): Int128 = when (regime) {
        Regime.TIES -> Int128.of(random.nextLong(-4L, 5L))
        Regime.LONGS -> Int128.of(random.nextLong())
        Regime.WIDE -> when (random.nextInt(4)) {
            0 -> Int128.fromTwosComplement(Long.MIN_VALUE, 0L)
            1 -> Int128.fromTwosComplement(Long.MAX_VALUE, -1L)
            2 -> Int128.fromTwosComplement(random.nextLong(), random.nextLong())
            else -> Int128.of(random.nextLong(-4L, 5L))
        }
    }

    private fun entry(position: Int128, id: String, candidate: Boolean): CandidateEntry =
        CandidateEntry(CandidateKey(position, AttachmentId(id)), candidate, clocked = candidate)

    private companion object {
        const val SEEDS = 60
        const val STEPS = 150
        const val IDS = 40
    }
}
