package us.tractat.kuilt.heddle

import us.tractat.kuilt.crdt.ReplicaId
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [PermitPool.piece] is a join: idempotent, commutative and associative, and any order of the same
 * states reaches one value. Random pools are built through the public surface (a grant, then lends
 * and burns), so every pool drawn is one a peer could hold. Draws walk the sorted [replicas] list,
 * never a map or set view, so a seed walks the same trajectory on every target.
 */
class PermitPoolLawsTest {

    private val replicas = listOf("r1", "r2", "r3", "r4").map(::ReplicaId)

    /**
     * A pool a peer could hold: a grant per replica, then a few lends and burns. Grants are drawn
     * per pool, so two pools disagree on them and the join has a max to take; lends and burns draw
     * small amounts against large grants, so most succeed and the rows are populated.
     */
    private fun randomPool(rnd: Random): PermitPool {
        var pool = PermitPool.granted(replicas.associateWith { rnd.nextLong(0L, 50L) })
        repeat(rnd.nextInt(0, 8)) {
            val from = replicas[rnd.nextInt(replicas.size)]
            val patch = if (rnd.nextBoolean()) {
                val others = replicas.filter { it != from }
                pool.lend(from, others[rnd.nextInt(others.size)], amount = rnd.nextLong(1L, 6L), inUse = 0L)
            } else {
                pool.burn(from, amount = rnd.nextLong(1L, 4L), inUse = 0L)
            }
            if (patch != null) pool = pool.piece(patch.delta)
        }
        return pool
    }

    @Test
    fun pieceIsIdempotent() {
        val rnd = Random(0x1DE)
        repeat(ITERATIONS) {
            val a = randomPool(rnd)
            assertEquals(a, a.piece(a))
        }
    }

    @Test
    fun pieceIsCommutative() {
        val rnd = Random(0xC0)
        repeat(ITERATIONS) {
            val a = randomPool(rnd)
            val b = randomPool(rnd)
            assertEquals(a.piece(b), b.piece(a))
        }
    }

    @Test
    fun pieceIsAssociative() {
        val rnd = Random(0xA550C)
        repeat(ITERATIONS) {
            val a = randomPool(rnd)
            val b = randomPool(rnd)
            val c = randomPool(rnd)
            assertEquals(a.piece(b).piece(c), a.piece(b.piece(c)))
        }
    }

    @Test
    fun applyingTheSameSetInAnyOrderConverges() {
        val rnd = Random(0xC04E5CE)
        repeat(ITERATIONS) {
            val states = List(rnd.nextInt(2, 6)) { randomPool(rnd) }
            val canonical = states.reduce { acc, s -> acc.piece(s) }
            repeat(4) {
                assertEquals(canonical, states.shuffled(rnd).reduce { acc, s -> acc.piece(s) })
            }
        }
    }

    @Test
    fun mergingWithEmptyIsIdentity() {
        val rnd = Random(0x2E20)
        repeat(ITERATIONS) {
            val a = randomPool(rnd)
            assertEquals(a, a.piece(PermitPool.EMPTY))
            assertEquals(a, PermitPool.EMPTY.piece(a))
        }
    }

    private companion object {
        const val ITERATIONS = 200
    }
}
