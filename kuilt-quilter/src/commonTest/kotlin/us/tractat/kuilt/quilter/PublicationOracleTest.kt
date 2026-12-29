package us.tractat.kuilt.quilter

import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.VersionVector
import us.tractat.kuilt.crdt.piece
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

    private fun GCounter.bump(replica: ReplicaId): GCounter = piece(inc(replica, 1L))

    private fun view(version: Long, state: GCounter) =
        View(version, state, VersionVector.EMPTY, CutFrontier.EMPTY, 0L, emptySet())

    @Test
    fun aLaterViewOnTheChainPasses() {
        val one = GCounter.ZERO.bump(a)
        checkPublishIsTheJoin(view(1L, one), view(2L, one.bump(b)))
    }

    @Test
    fun aViewOffTheChainFails() {
        assertFailsWith<AssertionError> {
            checkPublishIsTheJoin(view(1L, GCounter.ZERO.bump(a)), view(2L, GCounter.ZERO.bump(b)))
        }
    }
}
