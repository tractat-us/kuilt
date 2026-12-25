package us.tractat.kuilt.conformance.lattice

import us.tractat.kuilt.crdt.PNCounter
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.piece
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A test of [LatticeAlphabet], the builder a binding declares its ops in, and not of any type. */
internal class LatticeAlphabetSelfTest {

    private fun replica(index: Int) = ReplicaId("R$index")

    /**
     * Eight ops, declared the way a binding declares them: untyped lambdas, `S` never written out.
     */
    private fun eightOpHarness() = LatticeLawHarness(
        initial = PNCounter.ZERO,
        alphabet = {
            op("inc-1", OpKind.ASSERT) { state, r, _ -> state.piece(state.increment(replica(r), 1L)) }
            op("inc-2", OpKind.ASSERT) { state, r, _ -> state.piece(state.increment(replica(r), 2L)) }
            op("inc-3", OpKind.ASSERT) { state, r, _ -> state.piece(state.increment(replica(r), 3L)) }
            op("inc-any", OpKind.ASSERT) { state, r, random -> state.piece(state.increment(replica(r), random.nextLong(1L, 9L))) }
            op("dec-1", OpKind.ASSERT) { state, r, _ -> state.piece(state.decrement(replica(r), 1L)) }
            op("dec-2", OpKind.ASSERT) { state, r, _ -> state.piece(state.decrement(replica(r), 2L)) }
            op("dec-3", OpKind.ASSERT) { state, r, _ -> state.piece(state.decrement(replica(r), 3L)) }
            op("dec-any", OpKind.ASSERT) { state, r, random -> state.piece(state.decrement(replica(r), random.nextLong(1L, 9L))) }
        },
        floors = VacuityFloors.NOTHING_TO_RETIRE,
        serializer = PNCounter.serializer(),
    )

    @Test
    fun anEightOpBindingKeepsEveryOpInDeclarationOrder() {
        val harness = eightOpHarness()
        assertEquals(
            listOf("inc-1", "inc-2", "inc-3", "inc-any", "dec-1", "dec-2", "dec-3", "dec-any"),
            harness.alphabet.map { it.name },
        )
        harness.runSeeds(0L..3L)
    }

    /** Two lists cannot both be the binding's critical shapes, so the second is refused, not merged. */
    @Test
    fun aSecondCriticalShapesCallIsRefused() {
        val first = listOf(listOf("inc", "inc"))
        val second = listOf(listOf("inc"))
        fun harness(vararg shapes: List<List<String>>) = LatticeLawHarness(
            initial = PNCounter.ZERO,
            alphabet = {
                op("inc", OpKind.ASSERT) { state, r, _ -> state.piece(state.increment(replica(r), 1L)) }
                shapes.forEach { criticalShapes(it) }
            },
            serializer = PNCounter.serializer(),
        )
        val refused = assertFailsWith<IllegalStateException> { harness(first, second) }
        assertAll(
            { assertContains(refused.message.orEmpty(), "declared once") },
            { assertContains(refused.message.orEmpty(), second.toString()) },
            // The control: one call is accepted, so the refusal is of the second call.
            { assertEquals(first, harness(first).criticalShapes) },
        )
    }
}
