package us.tractat.kuilt.heddle

import kotlin.random.Random

/**
 * Random histories a [ShareLine] is asked of: random trees of depth up to three, two or three
 * children a node, with fractional weights; leases acquired, extended, completed under, at and over
 * what they reserved, and cancelled; the waiting set moving so children idle, wake and return; and
 * a reload now and then that reweights one group, so an edge can carry relocation credit.
 *
 * Every seeded draw walks a `List` this file built, never a `Set` or a map view, so a seed walks
 * the same history on every target.
 */
internal object ShareLineHistories {

    const val SEEDS = 60
    private const val STEPS = 80
    private const val CHECK_EVERY = 5

    /**
     * One line asked of a history: the engine, its [ledger], the [competing] set the waiting set
     * lifts to, the [view] a pick's step reads over it, the [parents] the line places, sorted, and
     * the [line] itself.
     */
    class Asked(
        val h: LocalHeddle,
        val ledger: EntitlementLedger,
        val competing: Set<GroupId>,
        val view: (AttachmentId) -> Demand,
        val parents: List<GroupId>,
        val line: ShareLine,
    ) {
        /** [parent]'s active children that compete, by their records, in id order. */
        fun competingBeneath(parent: GroupId): List<AttachmentRecord> =
            ledger.activeChildren(parent).mapNotNull { ledger.record(it.attachment) }.filter { it.child in competing }
    }

    /**
     * Each of [SEEDS] histories, seeded `seed + salt`, with a line asked every [CHECK_EVERY] steps
     * over a drawn waiting set.
     */
    fun forEachLine(salt: Int, check: (Asked) -> Unit) {
        for (seed in 0 until SEEDS) {
            val rng = Random(seed + salt)
            history(seed, rng) { h, leaves ->
                val waiting = leaves.filter { rng.nextInt(3) != 0 }.toSet()
                val ledger = h.snapshot().ledger
                val competing = ledger.reachable(waiting, h.root, Leasable.ByTopology(h.persist().lastApplied))
                val parents = groupsOf(ledger).filter { g -> ledger.activeChildren(g).any { ledger.record(it.attachment)?.child in competing } }
                check(Asked(h, ledger, competing, LocalHeddle.waitingOver(ledger, competing), parents, h.shareLine(waiting)))
            }
        }
    }

    fun sum(values: List<Rational>): Rational = values.fold(Rational.ZERO, Rational::plus)

    /** One group or lane of a generated tree: a lane when it has no [children]. */
    private class Spec(val name: String, val weight: Weight, val children: List<Spec>) {
        fun node(): Topology.Node =
            if (children.isEmpty()) Topology.Lane(name, weight) else Topology.Group(name, weight, children.map { it.node() })

        /** Every path from here down, this one first, in the order written. */
        fun paths(prefix: List<String>): List<List<String>> =
            listOf(prefix + name) + children.flatMap { it.paths(prefix + name) }

        /** This node with the one at [path] (relative to here) given [weight]. */
        fun reweighted(path: List<String>, weight: Weight): Spec = when {
            path.size == 1 -> Spec(name, weight, children)
            else -> Spec(name, this.weight, children.map { if (it.name == path[1]) it.reweighted(path.drop(1), weight) else it })
        }
    }

    private fun weight(rng: Random): Weight = Weight.of(1L + rng.nextInt(4), 1L + rng.nextInt(3))

    private fun specs(rng: Random, depth: Int): List<Spec> = List(2 + rng.nextInt(2)) { i ->
        val children = if (depth < 3 && rng.nextInt(2) == 0) specs(rng, depth + 1) else emptyList()
        Spec("n$i", weight(rng), children)
    }

    private fun topologyOf(specs: List<Spec>): Topology = Topology("root", specs.map { it.node() })

    /**
     * A random history on an engine over a generated tree, calling [observe] every [CHECK_EVERY]
     * steps with the engine and its leaves. One seed in three runs with a sleeper credit, so a
     * clamp can leave a waker short of the front.
     */
    private fun history(seed: Int, rng: Random, observe: (LocalHeddle, List<GroupId>) -> Unit) {
        var specs = specs(rng, depth = 1)
        val start = topologyOf(specs)
        val policy = LocalPolicy(defaultReservation = 1L, sleeperCredit = if (seed % 3 == 0) 1L + rng.nextInt(3) else 0L)
        val h = LocalHeddle.bootWhole(start, policy, epoch = 0L)
        h.reconcileCapacity(1L + rng.nextInt(4))
        val paths = specs.flatMap { it.paths(emptyList()) }
        val leaves = paths.filter { path -> paths.none { it.size == path.size + 1 && it.take(path.size) == path } }
            .map { start.groupId(*it.toTypedArray()) }
        var generation = 0L
        repeat(STEPS) { step ->
            val open = h.snapshot().leases
            val waiting = leaves.filter { rng.nextBoolean() }.toSet()
            when {
                rng.nextInt(12) == 0 -> {
                    val path = paths[rng.nextInt(paths.size)]
                    specs = specs.map { if (it.name == path[0]) it.reweighted(path, weight(rng)) else it }
                    h.apply(topologyOf(specs), generation = ++generation)
                }
                open.size < 2 || rng.nextInt(3) == 0 ->
                    h.acquire(waiting, waiting.filter { rng.nextInt(3) != 0 }.toSet(), step.toLong(), 1L + rng.nextInt(4))
                rng.nextInt(5) == 0 -> h.extend(open[rng.nextInt(open.size)].id, 1L + rng.nextInt(3), waiting)
                rng.nextInt(6) == 0 -> h.cancel(open[rng.nextInt(open.size)].id)
                else -> h.complete(open[rng.nextInt(open.size)].id, rng.nextInt(7).toLong(), waiting)
            }
            if (step % CHECK_EVERY == CHECK_EVERY - 1) observe(h, leaves)
        }
    }
}
