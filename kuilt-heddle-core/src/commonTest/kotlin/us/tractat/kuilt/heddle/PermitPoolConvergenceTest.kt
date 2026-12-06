package us.tractat.kuilt.heddle

import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.ReplicaId
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The delta path against a reference that never touches [PermitPool].
 *
 * A history of grants, lends and burns is decided by [Reference], a plain model of the rows in maps
 * with its own arithmetic. Each step is also made on one authoring pool, and the pool must agree
 * with the model on whether it is allowed. The patches are then delivered to three replicas, each in
 * its own shuffled order with duplicates, and every replica must read exactly the model's allowance
 * for every peer and its ceiling in force. A reference spelled through [PermitPool.piece] would
 * assert `x == x`; this one is a second construction.
 */
class PermitPoolConvergenceTest {

    private val peers = listOf("a", "b", "c", "d").map(::ReplicaId)

    /** The rows as plain maps, joined by hand: grants by max, lends and burns by sum. */
    private class Reference(peers: List<ReplicaId>) {
        val granted = peers.associateWith { 0L }.toMutableMap()
        val lent = HashMap<Pair<ReplicaId, ReplicaId>, Long>()
        val burned = peers.associateWith { 0L }.toMutableMap()

        fun allowance(r: ReplicaId): Long =
            granted.getValue(r) +
                lent.entries.filter { it.key.second == r }.sumOf { it.value } -
                lent.entries.filter { it.key.first == r }.sumOf { it.value } -
                burned.getValue(r)

        val inForce: Long get() = granted.values.sum() - burned.values.sum()
    }

    @Test
    fun everyReplicaReadsTheReferenceWhateverTheDeliveryOrder() {
        var refusalsAgreed = 0
        var lends = 0
        var burns = 0
        var raises = 0
        repeat(HISTORIES) { history ->
            val rnd = Random(SEED + history)
            val ref = Reference(peers)
            var authoring = PermitPool.EMPTY
            val patches = ArrayList<PermitPool>()

            fun deliver(patch: PermitPool) {
                authoring = authoring.piece(patch)
                patches += patch
            }

            repeat(STEPS) {
                val r = peers[rnd.nextInt(peers.size)]
                when (rnd.nextInt(4)) {
                    0 -> {
                        // A raise: absolute totals, never below what the model has.
                        val totals = peers.associateWith { p ->
                            ref.granted.getValue(p) + if (rnd.nextBoolean()) rnd.nextLong(0L, 4L) else 0L
                        }
                        totals.forEach { (p, t) -> ref.granted[p] = maxOf(ref.granted.getValue(p), t) }
                        deliver(PermitPool.granted(totals))
                        raises++
                    }
                    1, 2 -> {
                        val others = peers.filter { it != r }
                        val to = others[rnd.nextInt(others.size)]
                        val amount = rnd.nextLong(1L, 4L)
                        val patch = authoring.lend(r, to, amount, inUse = 0L)
                        if (ref.allowance(r) >= amount) {
                            ref.lent[r to to] = (ref.lent[r to to] ?: 0L) + amount
                            deliver(assertNotNull(patch, "the model allows $r to lend $amount; the pool refused").delta)
                            lends++
                        } else {
                            assertNull(patch, "the model refuses $r a lend of $amount; the pool allowed it")
                            refusalsAgreed++
                        }
                    }
                    else -> {
                        val amount = rnd.nextLong(1L, 3L)
                        val patch: Patch<PermitPool>? = authoring.burn(r, amount, inUse = 0L)
                        if (ref.allowance(r) >= amount) {
                            ref.burned[r] = ref.burned.getValue(r) + amount
                            deliver(assertNotNull(patch, "the model allows $r to burn $amount; the pool refused").delta)
                            burns++
                        } else {
                            assertNull(patch, "the model refuses $r a burn of $amount; the pool allowed it")
                            refusalsAgreed++
                        }
                    }
                }
            }

            val replicas = List(3) {
                val withDuplicates = patches + patches.filter { rnd.nextInt(3) == 0 }
                withDuplicates.shuffled(rnd).fold(PermitPool.EMPTY) { acc, p -> acc.piece(p) }
            }
            replicas.forEachIndexed { i, replica ->
                peers.forEach { p ->
                    assertEquals(ref.allowance(p), replica.allowance(p), "history $history, replica $i, allowance($p)")
                }
                assertEquals(ref.inForce, replica.inForce, "history $history, replica $i, inForce")
            }
            assertEquals(1, replicas.toSet().size, "history $history: the replicas did not converge")
        }
        // Each arm of the history must have run, or the agreement above covers nothing.
        assertTrue(
            raises > 0 && lends > 0 && burns > 0 && refusalsAgreed > 0,
            "rigs: raises=$raises lends=$lends burns=$burns refusals=$refusalsAgreed",
        )
    }

    private companion object {
        const val SEED = 0x9E2A1
        const val HISTORIES = 30
        const val STEPS = 60
    }
}
