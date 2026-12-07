package us.tractat.kuilt.heddle

import kotlin.test.Test
import kotlin.time.TimeSource

/**
 * #3975 throwaway, compiles only from f4fd0392ad (#3908) on: the same small-tree cycle as
 * W3975SmallTreeBench, run alternately with the indexed pick on and with `readsIndex = false` (the
 * scanning twin, which never indexes a parent). Answers whether a linear path for small trees would
 * win back the pre-#3908 cost. Never committed to `src/`.
 */
class W3975ScanTwinBench {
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

    private fun oneRepeat(tree: Tree, readsIndex: Boolean): Long {
        val (heddle, booted) = LocalHeddle.fromTopology(tree.topology, LocalPolicy(defaultReservation = 1L), epoch = 0L)
        check(booted.refusals.isEmpty())
        heddle.allocator.readsIndex = readsIndex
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
    fun indexedVersusScan() {
        val trees = listOf(flat(3), flat(5), flat(8), nested(2, 4))
        val warm = TimeSource.Monotonic.markNow()
        while (warm.elapsedNow().inWholeMilliseconds < WARMUP_MS) trees.forEach { oneRepeat(it, true); oneRepeat(it, false) }
        for (tree in trees) {
            val indexed = ArrayList<Double>()
            val scan = ArrayList<Double>()
            repeat(REPEATS) {
                indexed += oneRepeat(tree, true).toDouble() / CYCLES
                scan += oneRepeat(tree, false).toDouble() / CYCLES
            }
            for ((label, xs) in listOf("indexed" to indexed.sorted(), "scan" to scan.sorted())) {
                fun q(p: Double) = xs[((xs.size - 1) * p).toInt()]
                println(
                    "W3975twin ${tree.name} $label cycles=$CYCLES repeats=$REPEATS ns/cycle median=${q(0.5).toLong()} " +
                        "p25=${q(0.25).toLong()} p75=${q(0.75).toLong()} min=${xs.first().toLong()} max=${xs.last().toLong()}",
                )
            }
        }
    }

    private companion object {
        const val CYCLES = 5_000
        const val REPEATS = 15
        const val WARMUP_MS = 3_000L
    }
}
