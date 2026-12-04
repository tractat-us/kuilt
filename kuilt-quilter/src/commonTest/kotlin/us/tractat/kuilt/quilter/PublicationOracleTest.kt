package us.tractat.kuilt.quilter

import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.VersionVector
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The positive control for #4128's publication oracle, which every [Quilter] built on a test
 * dispatcher runs at each publication: it passes a later view on the same chain and refuses one
 * that is not, so a green suite means the oracle held, not that it could not fire.
 */
class PublicationOracleTest {
    private val a = ReplicaId("a")
    private val b = ReplicaId("b")

    private fun view(version: Long, state: GCounter) =
        View(version, state, VersionVector.EMPTY, CutFrontier.EMPTY, 0L)

    @Test
    fun aLaterViewOnTheChainPasses() {
        val one = GCounter.ZERO.inc(a, 1L)
        checkPublishIsTheJoin(view(1L, one), view(2L, one.inc(b, 1L)))
    }

    @Test
    fun aViewOffTheChainFails() {
        assertFailsWith<AssertionError> {
            checkPublishIsTheJoin(view(1L, GCounter.ZERO.inc(a, 1L)), view(2L, GCounter.ZERO.inc(b, 1L)))
        }
    }
}
