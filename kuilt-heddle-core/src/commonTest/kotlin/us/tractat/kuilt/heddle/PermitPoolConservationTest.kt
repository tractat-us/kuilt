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
 * a seeded history interleaves reserving (only while [PermitPool.hasFree]), completing, lending, a
 * governed raise that reaches each peer at its own time, gossip, rounds of anti-entropy within one
 * side, and partitions that cut one peer off and heal. A lowering by one opens the first time its
 * proposer is full, so its burn is first refused for permits in use and paid only once one frees;
 * opened at the start it would land at once on an idle peer, and a burn that ignored `inUse` would
 * pass (#3864's review). The bound is checked after the burn and again after the step's own op, since
 * a `complete` in the same step would hide an overrun the burn caused. No peer ever restarts, which
 * is the one case the type does not cover (#1782, ruled in #3813).
 *
 * Each history must reach its rigs: a reservation refused at the ceiling, a lend and a burn each
 * refused only because the writer's permits were in use, a lend written to a peer across a
 * partition, a step where the work in flight sat exactly at the ceiling, and the raise applied by
 * every peer. And the debt must be paid as a lowered ceiling, not merely a patch returned: the final
 * join holds [LOWERED_CEILING] in force. A fixture that never reaches the ceiling would pass the
 * bound by never testing it, so it reds instead. Draws walk the sorted [peers] list.
 */
class PermitPoolConservationTest {

    private val peers = listOf("p1", "p2", "p3").map(::ReplicaId)

    private class Rigs {
        var refusedAtCeiling = 0
        var lendRefusedForInUse = 0
        var burnRefusedForInUse = 0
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
        // A lowering by one, proposed by the first peer, which alone owes it (#3813's ruling). It
        // opens the first time that peer is full, so its burn has to wait for a permit to free.
        var lowered = false
        var debt = 0L
        // The side each peer is on; one side while healed.
        val side = peers.associateWith { 0 }.toMutableMap()

        repeat(STEPS) { step ->
            val r = peers[rnd.nextInt(peers.size)]
            if (r == peers[0] && !lowered && inUse.getValue(r) > 0 && !views.getValue(r).hasFree(r, inUse.getValue(r))) {
                lowered = true
                debt = 1L
            }
            // A peer that owes burns a permit as soon as one is free, before it reserves or lends.
            if (r == peers[0] && debt > 0L) {
                val owing = views.getValue(r)
                val patch = owing.burn(r, amount = 1L, inUse = inUse.getValue(r))
                if (patch == null) {
                    if (owing.allowance(r) >= 1L) rigs.burnRefusedForInUse++
                } else {
                    views[r] = owing.piece(patch.delta)
                    debt--
                }
                assertBound(views, inUse, rigs = null, "seed $seed, step $step, after the burn")
            }
            val view = views.getValue(r)
            when (rnd.nextInt(13)) {
                0, 1, 2, 3 -> if (view.hasFree(r, inUse.getValue(r))) {
                    inUse[r] = inUse.getValue(r) + 1
                } else {
                    rigs.refusedAtCeiling++
                }
                4, 5, 6 -> if (inUse.getValue(r) > 0) inUse[r] = inUse.getValue(r) - 1
                7, 8 -> {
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
                9 -> if (!raised.getValue(r)) {
                    views[r] = view.piece(raise)
                    raised[r] = true
                }
                10 -> {
                    // Gossip from r to one peer on its side.
                    val reachable = peers.filter { it != r && side.getValue(it) == side.getValue(r) }
                    if (reachable.isNotEmpty()) {
                        val to = reachable[rnd.nextInt(reachable.size)]
                        views[to] = views.getValue(to).piece(views.getValue(r))
                    }
                }
                11 -> {
                    // A round of anti-entropy on r's side: everyone there reaches the same view.
                    val onSide = peers.filter { side.getValue(it) == side.getValue(r) }
                    val synced = onSide.map(views::getValue).reduce { acc, v -> acc.piece(v) }
                    onSide.forEach { views[it] = synced }
                }
                else -> if (side.values.all { it == 0 }) {
                    // Cut one peer off from the other two.
                    side[peers[rnd.nextInt(peers.size)]] = 1
                } else {
                    peers.forEach { side[it] = 0 }
                }
            }
            assertBound(views, inUse, rigs, "seed $seed, step $step")
        }

        assertTrue(
            rigs.refusedAtCeiling > 0 && rigs.lendRefusedForInUse > 0 && rigs.burnRefusedForInUse > 0 &&
                rigs.atCeiling > 0 && rigs.crossedPartitionLends > 0 && lowered && debt == 0L &&
                raised.values.all { it },
            "seed $seed: a rig never fired — lowered=$lowered debt=$debt raised=$raised " +
                "refusedAtCeiling=${rigs.refusedAtCeiling} lendRefusedForInUse=${rigs.lendRefusedForInUse} " +
                "burnRefusedForInUse=${rigs.burnRefusedForInUse} atCeiling=${rigs.atCeiling} " +
                "crossedPartitionLends=${rigs.crossedPartitionLends}",
        )
        // Paid as a ceiling, not as a patch: three granted, one raised, one burned.
        val join = peers.map(views::getValue).reduce { acc, v -> acc.piece(v) }
        assertEquals(LOWERED_CEILING, join.inForce, "seed $seed: the lowering did not lower the ceiling in force")
    }

    private fun assertBound(
        views: Map<ReplicaId, PermitPool>,
        inUse: Map<ReplicaId, Long>,
        rigs: Rigs?,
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
        if (rigs != null && inFlight == join.inForce) rigs.atCeiling++
    }

    private companion object {
        const val SEED = 0x3813
        const val HISTORIES = 40
        const val STEPS = 1_000
        const val LOWERED_CEILING = 3L
    }
}
