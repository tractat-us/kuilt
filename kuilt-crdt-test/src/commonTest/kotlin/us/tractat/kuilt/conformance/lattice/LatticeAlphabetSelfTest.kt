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
