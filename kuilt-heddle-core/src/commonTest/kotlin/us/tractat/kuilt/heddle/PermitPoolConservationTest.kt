package us.tractat.kuilt.heddle

import us.tractat.kuilt.crdt.ReplicaId
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The ceiling holds across a partition: the work in flight, summed over every peer, never exceeds
 * the permits in force in the join of every peer's view.
 *
 * Three peers each keep their own view of one pool and their own count of reservations in use, and
 * a seeded history interleaves reserving (only while [PermitPool.hasFree]), completing, lending,
 * burning, a governed raise that reaches each peer at its own time, gossip between two peers on the
 * same side, and partitions that split and heal the three. No peer ever restarts, which is the one
 * case the type does not cover (#1782, ruled in #3813).
 *
 * Each history must reach its rigs: a reservation refused at the ceiling, a lend refused only
 * because the lender's permits were in use, a lend written to a peer on the other side of a partition, and a step
 * where the work in flight sat exactly at the ceiling. A fixture that never reaches the ceiling
 * would pass the bound by never testing it, so it reds instead. Draws walk the sorted [peers] list.
 */
class PermitPoolConservationTest {

    private val peers = listOf("p1", "p2", "p3").map(::ReplicaId)

    private class Rigs {
        var refusedAtCeiling = 0
        var lendRefusedForInUse = 0
        var atCeiling = 0
        var crossedPartitionLends = 0
    }

    @Test
    fun workInFlightNeverExceedsTheCeilingInForce() {
        repeat(HISTORIES) { history -> runHistory(SEED + history) }
    }

    private fun runHistory(seed: Int) {
        val rnd = Random(seed)
        val rigs = Rigs()
        // A static split of 3 permits, 2/1/0, as #3813's partition test sets it.
        val bootstrap = PermitPool.granted(mapOf(peers[0] to 2L, peers[1] to 1L))
        val views = peers.associateWith { bootstrap }.toMutableMap()
        val inUse = peers.associateWith { 0L }.toMutableMap()
        // A governed raise, one permit to the third peer, applied by each peer when it gets there.
        val raise = PermitPool.granted(mapOf(peers[0] to 2L, peers[1] to 1L, peers[2] to 1L))
        val raised = peers.associateWith { false }.toMutableMap()
        // The side each peer is on; one side while healed.
        val side = peers.associateWith { 0 }.toMutableMap()

        repeat(STEPS) { step ->
            val r = peers[rnd.nextInt(peers.size)]
            val view = views.getValue(r)
            when (rnd.nextInt(10)) {
                0, 1, 2 -> if (view.hasFree(r, inUse.getValue(r))) {
                    inUse[r] = inUse.getValue(r) + 1
                } else {
                    rigs.refusedAtCeiling++
                }
                3, 4 -> if (inUse.getValue(r) > 0) inUse[r] = inUse.getValue(r) - 1
                5 -> {
                    val others = peers.filter { it != r }
                    val to = others[rnd.nextInt(others.size)]
                    val patch = view.lend(r, to, amount = 1L, inUse = inUse.getValue(r))
                    if (patch == null) {
                        if (view.allowance(r) >= 1L) rigs.lendRefusedForInUse++
                    } else {
                        views[r] = view.piece(patch.delta)
                        if (side.getValue(to) != side.getValue(r)) rigs.crossedPartitionLends++
                    }
                }
                6 -> view.burn(r, amount = 1L, inUse = inUse.getValue(r))?.let { views[r] = view.piece(it.delta) }
                7 -> if (!raised.getValue(r)) {
                    views[r] = view.piece(raise)
                    raised[r] = true
                }
                8 -> {
                    // Gossip from r to a peer on its side.
                    val reachable = peers.filter { it != r && side.getValue(it) == side.getValue(r) }
                    if (reachable.isNotEmpty()) {
                        val to = reachable[rnd.nextInt(reachable.size)]
                        views[to] = views.getValue(to).piece(views.getValue(r))
                    }
                }
                else -> if (side.values.all { it == 0 }) {
                    peers.forEach { side[it] = rnd.nextInt(2) }
                } else {
                    peers.forEach { side[it] = 0 }
                }
            }
            assertBound(views, inUse, rigs, "seed $seed, step $step")
        }

        assertTrue(
            rigs.refusedAtCeiling > 0 && rigs.lendRefusedForInUse > 0 &&
                rigs.atCeiling > 0 && rigs.crossedPartitionLends > 0,
            "seed $seed: a rig never fired — refusedAtCeiling=${rigs.refusedAtCeiling} " +
                "lendRefusedForInUse=${rigs.lendRefusedForInUse} atCeiling=${rigs.atCeiling} " +
                "crossedPartitionLends=${rigs.crossedPartitionLends}",
        )
    }

    private fun assertBound(
        views: Map<ReplicaId, PermitPool>,
        inUse: Map<ReplicaId, Long>,
        rigs: Rigs,
        where: String,
    ) {
        val join = peers.map(views::getValue).reduce { acc, v -> acc.piece(v) }
        val inFlight = peers.sumOf(inUse::getValue)
        assertTrue(inFlight <= join.inForce, "$where: $inFlight in flight against ${join.inForce} in force")
        (views.values + join).forEach { v ->
            assertEquals(v.inForce, peers.sumOf(v::allowance), "$where: the allowances do not sum to the ceiling in $v")
        }
        peers.forEach { p ->
            assertTrue(join.allowance(p) >= inUse.getValue(p), "$where: $p runs more than it holds in the join")
        }
        if (inFlight == join.inForce) rigs.atCeiling++
    }

    private companion object {
        const val SEED = 0x3813
        const val HISTORIES = 40
        const val STEPS = 300
    }
}
