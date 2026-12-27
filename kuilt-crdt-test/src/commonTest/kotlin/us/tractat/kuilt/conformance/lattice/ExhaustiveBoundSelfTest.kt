package us.tractat.kuilt.conformance.lattice

import kotlinx.serialization.Serializable
import us.tractat.kuilt.crdt.MovableTree
import us.tractat.kuilt.crdt.Quilted
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A test of the **harness**, not of a type: [LatticeLawHarness.runExhaustiveSmall] must be able to
 * spell every critical shape a binding declares (#2151).
 *
 * The search's length limit falls as the alphabet widens, and a search that is too short to contain
 * the binding's critical shape passes, faster than before.
 */
internal class ExhaustiveBoundSelfTest {

    /**
     * [MovableTreeConvergenceTest]'s own alphabet, over a tree whose join is wrong only once an add
     * has followed a move. That takes four steps, so a search of three-step words cannot see it.
     */
    @Test
    fun theMovableTreeSearchFindsAFaultOnlyTheFourStepShapeShows() {
        val failure = assertFailsWith<IllegalStateException> { forgetfulTreeHarness().runExhaustiveSmall() }
        assertAll(
            { assertContains(failure.message.orEmpty(), "MINIMAL COUNTEREXAMPLE") },
            { assertContains(failure.message.orEmpty(), "length          4\n") },
        )
    }

    /** `MovableTree`'s four ops, up to four steps: 4 + 16 + 64 + 256 words. */
    @Test
    fun theMovableTreeSearchCoversEveryWordOfFourSteps() {
        assertEquals(340, MovableTreeConvergenceTest().newHarness().runExhaustiveSmall())
    }

    /** The control for the test above: under the shared budget the same fault goes unseen. */
    @Test
    fun aDeclaredShortSearchRunsAndMissesTheFault() {
        val short = forgetfulTreeHarness { exhaustiveSearchStopsShort("self-test") }
        assertAll(
            { assertEquals(84, short.runExhaustiveSmall()) },
            { assertContains(short.describeExhaustiveBound(), "DECLARED EXCEPTION") },
            { assertContains(short.describeExhaustiveBound(), "self-test") },
        )
    }

    @Test
    fun aSearchTooShortForACriticalShapeIsRefused() {
        val refused = assertFailsWith<IllegalStateException> { forgetfulTreeHarness {}.runExhaustiveSmall() }
        assertAll(
            { assertContains(refused.message.orEmpty(), "cannot spell critical shape") },
            { assertContains(refused.message.orEmpty(), "triples needed  36560") },
        )
    }

    /** The shape [defaultCriticalShapes] derives is held to the same rule as a declared one. */
    @Test
    fun aSeventhOpThatDropsTheSearchBelowTheDefaultShapeIsRefused() {
        assertAll(
            { assertEquals(258, countingHarness(ops = 6).runExhaustiveSmall()) },
            { assertFailsWith<IllegalStateException> { countingHarness(ops = 7).runExhaustiveSmall() } },
        )
    }

    /** A shape longer than the usual four ops lengthens the search when the budget covers it. */
    @Test
    fun aFiveStepShapeLengthensAnAffordableSearch() {
        val fiveSteps = countingHarness(ops = 2) { criticalShapes(listOf(listOf("op0", "op1", "op0", "op1", "op0"))) }
        assertEquals(62, fiveSteps.runExhaustiveSmall())
    }

    @Test
    fun anExceptionTheSearchNoLongerNeedsIsRefused() {
        val stale = countingHarness(ops = 2) { exhaustiveSearchStopsShort("not true") }
        val refused = assertFailsWith<IllegalStateException> { stale.runExhaustiveSmall() }
        assertContains(refused.message.orEmpty(), "Delete the declaration")
    }

    /** [ops] ops over a counter, of which the last is called a retirement so a default shape exists. */
    private fun countingHarness(ops: Int, declare: LatticeAlphabet<IntMax>.() -> Unit = {}): LatticeLawHarness<IntMax> =
        LatticeLawHarness(
            initial = IntMax(0),
            serializer = IntMax.serializer(),
            alphabet = {
                repeat(ops) { i ->
                    op("op$i", if (i == ops - 1) OpKind.RETIRE else OpKind.ASSERT) { state, _, _ -> IntMax(state.value + 1) }
                }
                declare()
            },
        )

    private fun forgetfulTreeHarness(
        declareBound: LatticeAlphabet<ForgetfulTree>.(budget: Int) -> Unit = { exhaustiveTripleBudget(it) },
    ): LatticeLawHarness<ForgetfulTree> {
        val real = MovableTreeConvergenceTest().newHarness()
        return LatticeLawHarness(
            initial = ForgetfulTree(real.initial),
            serializer = ForgetfulTree.serializer(),
            alphabet = {
                ops(real.alphabet.map { it.overForgetfulTree() })
                criticalShapes(real.criticalShapes)
                declareBound(real.exhaustiveTripleBudget)
            },
        )
    }

    private fun LatticeOp<MovableTree<String>>.overForgetfulTree() =
        LatticeOp<ForgetfulTree>(name, kind) { state, replicaIndex, random ->
            state.after(kind, apply(state.tree, replicaIndex, random))
        }
}

/**
 * A [MovableTree] with a planted fault: a state that has seen no move drops, whole, any state in
 * which an add followed a move. Every other join is the real one.
 */
@Serializable
internal data class ForgetfulTree(
    val tree: MovableTree<String>,
    val moved: Boolean = false,
    val addedAfterMove: Boolean = false,
) : Quilted<ForgetfulTree> {

    fun after(kind: OpKind, next: MovableTree<String>): ForgetfulTree = when {
        next == tree -> this
        kind == OpKind.RETIRE -> copy(tree = next, moved = true)
        else -> copy(tree = next, addedAfterMove = moved)
    }

    override fun piece(other: ForgetfulTree): ForgetfulTree =
        if (other.addedAfterMove && !moved) {
            this
        } else {
            ForgetfulTree(
                tree = tree.piece(other.tree),
                moved = moved || other.moved,
                addedAfterMove = addedAfterMove || other.addedAfterMove,
            )
        }
}
