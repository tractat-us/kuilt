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
        val failure = assertFailsWith<AssertionError> { forgetfulTreeHarness().runExhaustiveSmall() }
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

    private fun forgetfulTreeHarness(): LatticeLawHarness<ForgetfulTree> {
        val real = MovableTreeConvergenceTest().newHarness()
        return LatticeLawHarness(
            initial = ForgetfulTree(real.initial),
            serializer = ForgetfulTree.serializer(),
            alphabet = {
                ops(real.alphabet.map { it.overForgetfulTree() })
                criticalShapes(real.criticalShapes)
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
