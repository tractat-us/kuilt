package us.tractat.kuilt.heddle

import kotlin.test.Test
import kotlin.time.TimeSource

/**
 * #3975 throwaway timing harness: ns per `acquire` + `complete` cycle on small trees. Copied into
 * `kuilt-heddle-core/src/commonTest/` at each bisect point and removed again; never committed to `src/`.
 *
 * Each repeat builds a fresh engine and runs [CYCLES] cycles with one lease in flight, every leaf
 * waiting and eligible, so every point does the same work from the same state. Repeats run until
 * [WARMUP_MS] have passed (discarded), then [REPEATS] are timed per tree.
 */
class W3975SmallTreeBench {
    private class Tree(val name: String, val topology: Topology, val leaves: Set<GroupId>)

    private fun flat(n: Int): Tree {
        val t = Topology("pool", (0 until n).map { Topology.Lane("l$it", Weight.of((it % 3 + 1).toLong())) })
        return Tree("flat$n", t, (0 until n).map { t.groupId("l$it") }.toSet())
    }

    private fun nested(groups: Int, lanes: Int): Tree {
        val t = Topology(
            "pool",
            (0 until groups).map { g ->
                Topology.Group("g$g", Weight.of((g + 1).toLong()), (0 until lanes).map { Topology.Lane("l$it", Weight.of((it % 2 + 1).toLong())) })
            },
        )
        val leaves = (0 until groups).flatMap { g -> (0 until lanes).map { t.groupId("g$g", "l$it") } }.toSet()
        return Tree("nested${groups}x$lanes", t, leaves)
    }

    private fun oneRepeat(tree: Tree): Long {
        val (heddle, booted) = LocalHeddle.fromTopology(tree.topology, LocalPolicy(defaultReservation = 1L), epoch = 0L)
        check(booted.refusals.isEmpty())
        heddle.reconcileCapacity(totalSlots = 4L)
        val all = tree.leaves
        val mark = TimeSource.Monotonic.markNow()
        for (i in 0 until CYCLES) {
            val out = heddle.acquire(all, all, startedAt = i.toLong())
            check(out is AcquireOutcome.Acquired) { "cycle $i: $out" }
            check(heddle.complete(out.lease.id, actualCost = 1L, waiting = all) is LeaseOutcome.Done)
        }
        return mark.elapsedNow().inWholeNanoseconds
    }

    @Test
    fun smallTrees() {
        val trees = listOf(flat(3), flat(5), flat(8), nested(2, 4))
        // Warm every tree's code path before timing any.
        val warm = TimeSource.Monotonic.markNow()
        while (warm.elapsedNow().inWholeMilliseconds < WARMUP_MS) trees.forEach { oneRepeat(it) }
        for (tree in trees) {
            val perCycle = (0 until REPEATS).map { oneRepeat(tree).toDouble() / CYCLES }.sorted()
            fun q(p: Double) = perCycle[((perCycle.size - 1) * p).toInt()]
            println(
                "W3975 ${tree.name} cycles=$CYCLES repeats=$REPEATS ns/cycle median=${q(0.5).toLong()} " +
                    "p25=${q(0.25).toLong()} p75=${q(0.75).toLong()} min=${perCycle.first().toLong()} max=${perCycle.last().toLong()}",
            )
        }
    }

    private companion object {
        const val CYCLES = 5_000
        const val REPEATS = 15
        const val WARMUP_MS = 3_000L
    }
}
