package us.tractat.kuilt.heddle

import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A [WaitLine] answers every leaf exactly as a single [LocalHeddleView.explain] would (#3836), so a
 * table of reasons can play the pick once instead of once per row.
 *
 * The reference is the single-leaf `explain` as it stood before the line existed, kept here
 * verbatim ([reference]) and built from a snapshot's parts, so it shares neither the line's lazies
 * nor its sharing of one trial between rows. Each history is checked three ways: a snapshot view's
 * line, the same view's single `explain` (which is now built on a line), and an engine's line taken
 * before the engine moves on, read after. Rows are read in a seeded random order, so no row's answer
 * can lean on which row forced the pick first.
 *
 * The reference names the arm each answer came from, and every arm is counted, so the property
 * cannot pass on histories that never reach one. The lifetime arms are rigged rather than run up:
 * [pump] fills one edge to the watermark, and [rootExhausted] runs a root's minted supply past it.
 */
class WaitLineEquivalenceTest {

    private val policy = LocalPolicy(defaultReservation = 1L)

    /** A tree with a lane, a group two deep, a template group, and a ceiling now and then on each. */
    private fun tree(rng: Random): Topology {
        fun cap(): Long? = if (rng.nextInt(3) == 0) 1L + rng.nextInt(2) else null
        fun weight(): Weight = Weight.of(1L + rng.nextInt(3), 1L + rng.nextInt(2))
        return draft("pool") {
            lane("a", weight(), cap())
            group("g", weight(), cap()) {
                lane("x", weight(), cap())
                lane("y", weight())
                group("h", weight()) { lane("z", weight(), cap()) }
            }
            group("users", weight(), cap()) { template(weight(), cap()) }
        }
    }

    private class Counts {
        val arms = HashMap<String, Int>()
        var rows = 0
        var lines = 0

        fun saw(arm: String) {
            arms[arm] = (arms[arm] ?: 0) + 1
        }
    }

    @Test
    fun everyRowIsWhatOneExplainSays() {
        val counts = Counts()
        for (seed in 0 until SEEDS) {
            val rng = Random(seed)
            val topology = tree(rng)
            val h = LocalHeddle.bootWhole(topology, policy, epoch = 0L)
            // One seed in four reconciles no capacity, so the root runs short.
            if (seed % 4 != 0) h.reconcileCapacity(1L + rng.nextInt(4))
            val users = ArrayList<String>()
            repeat(STEPS) { step ->
                act(h, users, rng, step)
                if (step % CHECK_EVERY == 0) askEveryRow(h, topology, rng, counts, "seed $seed step $step")
            }
        }
        report(counts, rootExhaustedExpected = false)
    }

    @Test
    fun aRootPastItsLifetimeIsWhatOneExplainSays() {
        val counts = Counts()
        val rng = Random(3836)
        val topology = tree(rng)
        askEveryRow(rootExhausted(topology), topology, rng, counts, "the root past its watermark")
        println("WAIT-LINE-ROOT rows=${counts.rows} " + ARMS.joinToString(" ") { "$it=${counts.arms[it] ?: 0}" })
        assertTrue((counts.arms["rootExhausted"] ?: 0) > 0, "the rig: the root's mint is past the watermark: ${counts.arms}")
    }

    /**
     * A descent that throws fails every row that reaches it, as a separate `explain` per row would,
     * and never hands a later row an answer read off the half-played trial the throw left behind:
     * the levels above the throw seated and clamped their children before it.
     *
     * The rig throws from the first pick of each trial it is handed, and from no later pick of that
     * trial. That is the shape of a throw the trial's own state decides: a row that replayed the
     * descent on the trial the first row dirtied would get past it, and answer.
     */
    @Test
    fun aDescentThatThrowsFailsEveryRowThatReachesIt() {
        val tree = draft("pool") {
            lane("heavy", Weight.of(2))
            lane("light")
        }
        val h = LocalHeddle.bootWhole(tree, policy, epoch = 0L).also { it.reconcileCapacity(2L) }
        val rows = listOf(tree.groupId("heavy"), tree.groupId("light"))
        val queued = rows.toSet()
        val snapshot = h.persist()
        val leasable = Leasable.ByTopology(snapshot.lastApplied)
        val openBeneath = ledgerOpenBeneath(snapshot, leasable)
        var fired = 0
        val line = WaitLine(snapshot.root, snapshot.ledger, leasable, openBeneath, queued, queued, reservation = 1L) {
            var firstPick = true
            trialOf(snapshot, leasable, openBeneath).withAfterPickForTest {
                if (firstPick) {
                    firstPick = false
                    fired++
                    throw IllegalStateException("rigged: the descent throws")
                }
            }
        }
        val first = assertFailsWith<IllegalStateException> { line.explain(rows[0]) }
        val second = assertFailsWith<IllegalStateException> { line.explain(rows[1]) }
        assertAll(
            { assertEquals("rigged: the descent throws", first.message) },
            { assertEquals("rigged: the descent throws", second.message) },
            { assertEquals(2, fired, "the rig fired once per row, on a trial of its own") },
        )
    }

    private fun ledgerOpenBeneath(snapshot: LocalHeddleSnapshot, leasable: Leasable): Map<GroupId, Int> =
        snapshot.ledger.openBeneath(snapshot.open.asSequence().map { it.path }, leasable)

    /** A throwaway engine over [snapshot], as [LocalHeddleSnapshot.view] would play a question on. */
    private fun trialOf(snapshot: LocalHeddleSnapshot, leasable: Leasable, openBeneath: Map<GroupId, Int>): LocalHeddle =
        LocalHeddle.scratch(
            snapshot.root,
            policy,
            snapshot.epoch,
            snapshot.ledger,
            FairShareAllocator(LocalHeddle.SELF, LocalHeddle.policyConfig(policy), snapshot.allocatorMemory),
            leasable,
            Capacity.sized(snapshot.totalSlots, policy),
            openBeneath,
        )

    /** One random step of a history: attach a user, acquire, complete, cancel, extend, reweight, close or open an edge, or fill one. */
    private fun act(h: LocalHeddle, users: MutableList<String>, rng: Random, step: Int) {
        val open = h.snapshot().leases
        val leaves = leavesOf(h)
        val waiting = leaves.filter { rng.nextBoolean() }.toSet()
        when (val draw = rng.nextInt(20)) {
            0, 1 -> if (users.size < 6) {
                val name = "u${users.size}"
                users += name
                h.attach(listOf("users"), name, generation = 1L + step)
            }
            2 -> reshape(h, rng)
            3 -> if (rng.nextInt(4) == 0) pump(h, leaves, rng)
            // A reload over the same shape with new weights and ceilings: reweighted edges drain.
            4 -> h.apply(tree(rng), generation = 1L + step)
            in 5..11 -> if (open.size < 4) h.acquire(waiting, waiting.filter { rng.nextInt(3) != 0 }.toSet(), step.toLong(), 1L + rng.nextInt(3))
            else -> if (open.isNotEmpty()) {
                val lease = open[rng.nextInt(open.size)].id
                when (draw % 3) {
                    0 -> h.cancel(lease)
                    1 -> h.extend(lease, 1L + rng.nextInt(2), waiting)
                    else -> h.complete(lease, rng.nextInt(5).toLong(), waiting)
                }
            }
        }
    }

    /** Every group the ledger names, sorted, plus one it does not. */
    private fun leavesOf(h: LocalHeddle): List<GroupId> = groupsOf(h.snapshot().ledger) + GroupId("pool/nowhere")

    /** Ask every row three ways, in a random order, and compare each with [reference]. */
    private fun askEveryRow(h: LocalHeddle, topology: Topology, rng: Random, counts: Counts, at: String) {
        val rows = leavesOf(h)
        val waiting = rows.filter { rng.nextInt(4) != 0 }.toSet()
        val eligible = waiting.filter { rng.nextInt(3) != 0 }.toSet()
        val reservation = 1L + rng.nextInt(3)
        val snapshot = h.persist()
        val view = snapshot.view(policy)
        val viewLine = view.waitLine(waiting, eligible, reservation)
        // Handed sets the caller then empties: the line keeps its own copy.
        val handedWaiting = HashSet(waiting)
        val handedEligible = HashSet(eligible)
        val engineLine = h.waitLine(handedWaiting, handedEligible, reservation)
        handedWaiting.clear()
        handedEligible.clear()
        val expected = rows.associateWith { row -> answer { reference(snapshot, row, waiting, eligible, reservation) } }
        // The engine moves on before its line is read, wake memory and books alike: the line must
        // not follow it. One leaf at a time runs while every row is seen waiting, so the rest go
        // idle and wake, and the wake memory moves under every parent the runs pass through.
        val movedOn = h.snapshot().allocatorMemory
        h.acquire(waiting, eligible, startedAt = 0L, reservation = reservation)
        repeat(3) {
            val one = setOf(rows[rng.nextInt(rows.size)])
            val out = h.acquire(one, one, startedAt = 0L)
            if (out is AcquireOutcome.Acquired) h.complete(out.lease.id, actualCost = 1L + rng.nextInt(3), waiting = rows.toSet())
        }
        if (h.snapshot().allocatorMemory != movedOn) counts.saw("wakeMemoryMoved")
        counts.lines++
        for (row in rows.shuffled(rng)) {
            val (want, arm) = expected.getValue(row)
            counts.saw(arm)
            counts.rows++
            val where = "${row.value} at $at (waiting $waiting, eligible $eligible, reservation $reservation, ${topology.root})"
            for ((label, got) in listOf(
                "view line" to answer { viewLine.explain(row) to "" },
                "view explain" to answer { view.explain(row, waiting, eligible, reservation) to "" },
                "engine line" to answer { engineLine.explain(row) to "" },
            )) {
                if (got.first != want) fail("$label answered ${got.first}, single explain $want: $where")
            }
        }
    }

    /**
     * An answer as a comparable string: the explanation with its wide fields, which `equals` leaves
     * out, or the arithmetic failure `explain` documents. Paired with the arm that gave it.
     */
    private fun answer(block: () -> Pair<WaitExplanation, String>): Pair<String, String> {
        val (why, arm) = try {
            block()
        } catch (failure: ArithmeticException) {
            return "throws $failure" to "throws"
        }
        val wide = (why as? WaitExplanation.BehindAtLevel)?.let { " ${it.leafSideVirtualServiceWide} ${it.frontWide} ${it.eligibleFrontWide}" }.orEmpty()
        return "$why$wide" to arm
    }

    private fun report(counts: Counts, rootExhaustedExpected: Boolean) {
        println("WAIT-LINE lines=${counts.lines} rows=${counts.rows} " + ARMS.joinToString(" ") { "$it=${counts.arms[it] ?: 0}" })
        val expectedArms = ARMS.filter { it != "throws" && (rootExhaustedExpected || it != "rootExhausted") }
        assertAll(
            { assertTrue(counts.lines >= SEEDS * STEPS / CHECK_EVERY / 2, "lines asked: ${counts.lines}") },
            { assertEquals(emptyList(), expectedArms.filter { (counts.arms[it] ?: 0) == 0 }, "every arm reached: ${counts.arms}") },
        )
    }

    /** Close a random ACTIVE edge (two times in three) or activate a random PREPARED one. */
    private fun reshape(h: LocalHeddle, rng: Random) {
        val l = h.snapshot().ledger
        val activating = rng.nextInt(3) == 0
        val from = if (activating) Lifecycle.PREPARED else Lifecycle.ACTIVE
        val pool = l.allEdges().sorted().filter { l.lifecycle(it) == from }
        if (pool.isEmpty()) return
        val edge = pool[rng.nextInt(pool.size)]
        h.reshapeForTest { if (activating) it.piece(checkNotNull(it.activate(edge)).delta) else it.piece(checkNotNull(it.close(edge)).delta) }
    }

    /**
     * Fill the last edge of one leaf's lineage to within a reservation or two of the watermark,
     * leaving every holding as it was: a chunk is delegated down and handed straight back until the
     * edge reads that much, as `LocalHeddleLifetimeTest` rigs it.
     */
    private fun pump(h: LocalHeddle, leaves: List<GroupId>, rng: Random) {
        val l = h.snapshot().ledger
        val lineages = leaves.mapNotNull { l.lineageOf(it)?.takeIf { path -> path.isNotEmpty() && path.all { e -> l.lifecycle(e) == Lifecycle.ACTIVE } } }
        if (lineages.isEmpty()) return
        val path = lineages[rng.nextInt(lineages.size)]
        val edge = path.last()
        var remaining = LIFETIME_WATERMARK - rng.nextInt(3) - l.effectiveIssuance(edge)
        if (remaining <= 0L) return
        val held = l.holdings(h.root, LOCAL)
        if (held < CHUNK) h.mintSupply(CHUNK - held)
        h.reshapeForTest { start ->
            var local = start
            fun step(patch: Patch<EntitlementLedger>?) {
                local = local.piece(checkNotNull(patch) { "the rig: a pump step was refused" }.delta)
            }
            for (upper in path.dropLast(1)) step(local.delegate(LOCAL, upper, CHUNK))
            while (remaining > 0L) {
                val amount = minOf(CHUNK, remaining)
                step(local.delegate(LOCAL, edge, amount))
                step(local.release(LOCAL, edge, amount))
                remaining -= amount
            }
            for (upper in path.dropLast(1).asReversed()) step(local.release(LOCAL, upper, CHUNK))
            local
        }
    }

    /**
     * An engine whose root has minted to one unit past room for a reservation, over two epochs since
     * no one epoch's mint reaches the watermark, as `LocalHeddleLifetimeTest` rigs it, with nothing
     * held at the root so a pick must mint.
     */
    private fun rootExhausted(topology: Topology): LocalHeddle {
        val target = LIFETIME_WATERMARK - policy.defaultReservation + 1L
        val lanes = topology.groupId("a") to topology.groupId("g", "x")
        val first = LocalHeddle.bootWhole(topology, policy, epoch = 1L).apply { reconcileCapacity(1L) }
        first.mintSupply(1L)
        first.spendHeld(lanes.first, first.snapshot().ledger.holdings(first.root, LOCAL))
        first.spendAway(lanes, target / 2 - first.minted())
        val second = LocalHeddle.restore(first.persist(), policy, epoch = 2L)
        second.spendAway(lanes, target - second.minted())
        return second
    }

    private fun LocalHeddle.minted(): Long = snapshot().ledger.mintedSupply(root, LOCAL)

    /** Mint [amount] at the root and spend it, half at each of [lanes], so the minted supply grows and nothing else is held. */
    private fun LocalHeddle.spendAway(lanes: Pair<GroupId, GroupId>, amount: Long) {
        if (amount <= 0L) return
        mintSupply(amount)
        spendHeld(lanes.first, amount / 2)
        spendHeld(lanes.second, amount - amount / 2)
    }

    private fun LocalHeddle.spendHeld(lane: GroupId, amount: Long) {
        if (amount == 0L) return
        reshapeForTest { start ->
            var l = start
            val path = checkNotNull(l.lineageOf(lane))
            for (edge in path) l = l.piece(checkNotNull(l.delegate(LOCAL, edge, amount)) { "the rig: delegate" }.delta)
            l.piece(checkNotNull(l.spendCaptured(LOCAL, path, amount)) { "the rig: spend" }.delta)
        }
    }

    /**
     * `LocalHeddleView.explain` as it stood before [WaitLine] (#3836), with one fresh trial per row,
     * but for where it reads its state, a snapshot's parts as [LocalHeddleSnapshot.view] builds them,
     * the arm it names, and #3835's ceiling filter, which drops a capped leaf from the eligible set
     * only and keeps it waiting.
     */
    private fun reference(
        snapshot: LocalHeddleSnapshot,
        leaf: GroupId,
        waiting: Set<GroupId>,
        eligible: Set<GroupId>,
        reservation: Long,
    ): Pair<WaitExplanation, String> {
        val root = snapshot.root
        val ledger = snapshot.ledger
        val leasable = Leasable.ByTopology(snapshot.lastApplied)
        val openBeneath = ledger.openBeneath(snapshot.open.asSequence().map { it.path }, leasable)
        if (leaf !in waiting) return WaitExplanation.NotWaiting to "notWaiting"
        if (leaf !in eligible) return WaitExplanation.NotEligible to "notEligible"
        if (!ledger.canEndAt(leaf, root, leasable)) return WaitExplanation.NoLiveLineage(leaf) to "noLiveLineage"
        ledger.ceilingOver(leaf, openBeneath, leasable)?.let { return it to "atCeiling" }
        val trial = LocalHeddle.scratch(
            root,
            policy,
            snapshot.epoch,
            ledger,
            FairShareAllocator(LocalHeddle.SELF, LocalHeddle.policyConfig(policy), snapshot.allocatorMemory),
            leasable,
            Capacity.sized(snapshot.totalSlots, policy),
            openBeneath,
        )
        val eligibleNow = trial.belowCeilings(eligible)
        check(leaf in eligibleNow) { "${leaf.value} is below every ceiling, yet the pick drops it" }
        val base = when (val supply = trial.fundedBase(reservation)) {
            is LocalHeddle.Supply.Funded -> supply.ledger
            LocalHeddle.Supply.Short -> return WaitExplanation.SupplyExhausted to "supplyShort"
            LocalHeddle.Supply.Exhausted -> return WaitExplanation.LifetimeExhausted(root) to "rootExhausted"
        }
        val lineage = checkNotNull(base.lineageOf(leaf)) { "${leaf.value} can be reached but has no lineage" }
        lineage.firstOrNull { !pickFits(base.effectiveIssuance(it), reservation) }?.let { full ->
            return WaitExplanation.LifetimeExhausted(checkNotNull(base.record(full)) { "lineage edge ${full.value} has no record" }.parent) to "ownLineageFull"
        }

        val demands = trial.demands(base, waiting, eligibleNow, reservation)
        val descent = trial.descend(base, demands, eligibleNow, reservation)
        if (descent is LocalHeddle.Descent.Exhausted) return WaitExplanation.LifetimeExhausted(descent.parent) to "descentExhausted"
        check(descent is LocalHeddle.Descent.Reached) { "no pick reached any leaf, though ${leaf.value} is eligible and reachable" }
        if (descent.leaf == leaf) return WaitExplanation.WouldBePickedNext to "picked"
        val level = checkNotNull(lineage.indices.firstOrNull { it >= descent.levels.size || descent.levels[it].edge != lineage[it] }) {
            "the pick went past ${leaf.value}, an eligible leaf on its own path"
        }
        check(level < descent.levels.size) { "the pick stopped above ${leaf.value}, at a group with an active child" }
        val at = descent.levels[level]
        val side = lineage[level]
        val noChildren = { "${at.parent.value} has no active children, though a pick was made there" }
        @Suppress("DEPRECATION")
        return WaitExplanation.BehindAtLevel(
            parent = at.parent,
            nextChild = checkNotNull(base.record(at.edge)) { "picked edge ${at.edge.value} has no record" }.child,
            leafSide = checkNotNull(trial.allocator.effectiveVirtualService(at.seated, at.parent, side)) {
                "${side.value} is not an active child of ${at.parent.value}"
            } to checkNotNull(trial.allocator.effectiveVirtualTime(at.seated, at.parent, side)),
            front = checkNotNull(trial.allocator.virtualTime(at.seated, at.parent, demands.waiting), noChildren) to
                trial.allocator.virtualTimeWide(at.seated, at.parent, demands.waiting),
            eligibleFront = checkNotNull(trial.allocator.virtualTime(at.seated, at.parent, demands.eligible), noChildren) to
                trial.allocator.virtualTimeWide(at.seated, at.parent, demands.eligible),
        ) to (if (at.parent == root) "behindAtRoot" else "behindBelowRoot")
    }

    private companion object {
        const val SEEDS = 30
        const val STEPS = 60
        const val CHECK_EVERY = 3

        /** The most a [pump] step moves at once: small enough for a parent to hold, large enough to need few steps. */
        const val CHUNK: Long = 1L shl 60

        val ARMS = listOf(
            "notWaiting", "notEligible", "noLiveLineage", "atCeiling", "supplyShort", "rootExhausted",
            "ownLineageFull", "descentExhausted", "picked", "behindAtRoot", "behindBelowRoot", "throws", "wakeMemoryMoved",
        )
    }
}
