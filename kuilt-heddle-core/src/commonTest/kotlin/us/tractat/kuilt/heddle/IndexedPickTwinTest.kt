package us.tractat.kuilt.heddle

import kotlinx.serialization.json.Json
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.heddle.Topology.Group
import us.tractat.kuilt.heddle.Topology.Lane
import us.tractat.kuilt.heddle.Topology.Node
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The indexed pick against the scan it replaces (#3199, heddle-design §7.3 *The oracle*). Each seeded
 * history drives two [LocalHeddle]s in step: one whose allocator reads its per-parent index, and a
 * twin held to the scan by [FairShareAllocator.readsIndex]. After every call the two must answer
 * the same, persist the same snapshot byte for byte and remember the same [AllocatorMemory]. And
 * the indexed engine's index must equal one built from nothing over the same ledger and memory
 * ([FairShareAllocator.indexDrift]), so a drift no pick happens to show still reds.
 *
 * The histories mix acquires whose eligible set is the waiting set, which the index answers, with
 * narrower ones, which scan; completes, cancels, shrinks, extends and admits; leaves that sleep and
 * wake between calls; reweights and lanes added and removed by a reload; preview picks; and
 * restarts from a persisted snapshot. Wide groups carry up to two dozen lanes, in one weight class
 * or several. Every draw is from a list this file built and sorted, so a seed walks one trajectory
 * on every target.
 *
 * [warmEngineNeverRebuildsItsIndex] is the zero-fallback check: on a warm engine every pick whose
 * eligible set is the waiting set reads the index, and no call between two picks leaves the index
 * on a ledger the next pick does not get.
 */
class IndexedPickTwinTest {

    @Test
    fun theIndexedEnginePicksAsTheScanDoes() {
        val tally = Tally()
        val index = IndexTally()
        for (seed in 0 until SEEDS) Twin(Random(seed), seed, index).run(tally)
        println("INDEXED-PICK-TWIN $tally index[$index]")
        assertAll(
            { assertEquals(SEEDS * STEPS, tally.calls, "calls compared") },
            // The rig fired: the index answered picks, in one class and across several, and the twin also scanned.
            { assertTrue(index.indexed >= SEEDS * STEPS / 5, "picks the index answered: ${index.indexed}") },
            { assertTrue(tally.acquired >= SEEDS * STEPS / 5, "acquires that leased: ${tally.acquired}") },
            { assertTrue(tally.narrower >= SEEDS * 5, "acquires with a narrower eligible set: ${tally.narrower}") },
            { assertTrue(tally.multiClassPicks >= SEEDS * 5, "indexed picks under a parent of several weights: ${tally.multiClassPicks}") },
            { assertTrue(tally.restarts >= SEEDS, "restarts: ${tally.restarts}") },
            { assertTrue(tally.reloads >= SEEDS, "reloads: ${tally.reloads}") },
            { assertTrue(tally.parentsChecked >= SEEDS * STEPS, "indexes checked against a rebuild: ${tally.parentsChecked}") },
        )
    }

    @Test
    fun warmEngineNeverRebuildsItsIndex() {
        val lanes = (0 until 40).map { k -> Lane("l${k.toString().padStart(2, '0')}", WEIGHTS[k % WEIGHTS.size]) }
        val topology = Topology("root", listOf(Group("w", Weight.ONE, lanes), Lane("solo", Weight.of(2L))))
        val h = LocalHeddle.bootWhole(topology, POLICY, epoch = 0L).also { it.reconcileCapacity(8L) }
        val leaves = (lanes.map { topology.groupId("w", it.name) } + topology.groupId("solo")).sorted()
        val r = Random(7)
        val waiting = leaves.filter { r.nextInt(4) != 0 }.toMutableSet()
        // Warm: acquire until both parents a pick passes, the root and the wide group, are indexed.
        var warming = 0
        while (h.allocator.indexedParentCount() < 2 && warming < 20) {
            assertTrue(h.acquire(waiting, waiting, startedAt = 0L) is AcquireOutcome.Acquired, "warming acquire $warming")
            warming++
        }
        assertEquals(2, h.allocator.indexedParentCount(), "the rig: both parents indexed after $warming warming acquires")
        val tally = IndexTally()
        h.allocator.indexTally = tally
        var picks = 0
        repeat(WARM_CALLS) { call ->
            val leaf = leaves[r.nextInt(leaves.size)]
            if (leaf in waiting && waiting.size > 1) waiting.remove(leaf) else waiting.add(leaf)
            val open = h.snapshot().leases.sortedBy { it.id }
            when (r.nextInt(6)) {
                0, 1, 2 -> if (h.acquire(waiting, waiting, startedAt = call + 1L, reservation = 1L + r.nextInt(3)) is AcquireOutcome.Acquired) picks++
                3 -> open.firstOrNull()?.let { h.complete(it.id, actualCost = r.nextInt(4).toLong(), waiting = waiting) }
                4 -> open.lastOrNull()?.let { h.extend(it.id, 1L, waiting = waiting) }
                else -> open.firstOrNull()?.let { h.cancel(it.id) }
            }
        }
        assertAll(
            { assertTrue(picks >= WARM_CALLS / 4, "the rig: warm acquires that leased $picks") },
            // Two levels a lease: the root, then the wide group or the lone lane.
            { assertTrue(tally.indexed >= picks, "picks the index answered ${tally.indexed} of $picks acquires") },
            { assertEquals(0, tally.reseeded, "picks that met a ledger the index was not on: $tally") },
            { assertEquals(0, tally.built, "parents indexed from nothing on a warm engine: $tally") },
            { assertEquals(emptyMap(), tally.scanned.toMap(), "picks the index declined: $tally") },
            { assertEquals(emptyList(), h.allocator.indexDrift(), "the warm index against a rebuild") },
        )
    }

    /**
     * A production engine counts nothing a fork could share. A [WaitLine] or a [LocalHeddleView]
     * forks the allocator on a reader's thread while the writer's thread picks, and a fork takes its
     * parent's [IndexTally] by reference, so a tally on an engine nobody instrumented would be one
     * unguarded map written from two threads (#3908's review).
     */
    @Test
    fun anEngineNobodyInstrumentedSharesNoTallyWithItsForks() {
        val lanes = (0 until 4).map { k -> Lane("l$k", WEIGHTS[k % WEIGHTS.size]) }
        val topology = Topology("root", listOf(Group("w", Weight.ONE, lanes)))
        val h = LocalHeddle.bootWhole(topology, POLICY, epoch = 0L).also { it.reconcileCapacity(8L) }
        val waiting = lanes.map { topology.groupId("w", it.name) }.toSet()
        repeat(3) { assertTrue(h.acquire(waiting, waiting, startedAt = it.toLong()) is AcquireOutcome.Acquired, "acquire $it") }
        assertAll(
            { assertEquals(2, h.allocator.indexedParentCount(), "the rig: the picks went through the index") },
            { assertNull(h.allocator.indexTally, "the engine's tally") },
            { assertNull(h.allocator.fork().indexTally, "a fork's tally") },
        )
    }

    /**
     * A child whose own need trims its grant is left to the scan. The index orders every candidate
     * by one grant, and a child within a grant of `Long.MAX_VALUE` outstanding wants less than that.
     * One writer's ledger cannot get there, since a child's outstanding and its parent's holdings are
     * both out of one inflow, so two other replicas each fill a child to one below the top here, and
     * this one holds 10 at the root. The scan grants 1, what each child still has room for; an index
     * that answered would grant 3.
     */
    @Test
    fun aChildWhoseNeedTrimsItsGrantIsReadByTheScan() {
        val root = GroupId("root")
        val records = listOf("a", "b").map { AttachmentRecord(AttachmentId("root>$it"), root, GroupId("root/$it"), Weight.ONE) }
        var l = EntitlementLedger.ZERO
        for (r in records) l = l.piece(checkNotNull(l.prepare(r)).delta)
        for (r in records) l = l.piece(checkNotNull(l.activate(r.id)).delta)
        for ((k, r) in records.withIndex()) {
            val writer = ReplicaId("R$k")
            l = l.piece(l.mint(MintId("m$k"), root, writer, Long.MAX_VALUE - 1L).delta)
            l = l.piece(checkNotNull(l.delegate(writer, r.id, Long.MAX_VALUE - 1L)).delta)
        }
        l = l.piece(l.mint(MintId("mine"), root, LocalHeddle.SELF, 10L).delta)
        val ledger = l
        val waiting: (AttachmentId) -> Demand = { LocalHeddle.wanted(ledger.edge(it)?.outstanding ?: 0L, 3L) }
        fun pickOn(allocator: FairShareAllocator): Grant? =
            (allocator.pickChildStep(root, ledger, waiting, FairShareAllocator.PickView.Waiting(3L), NOT_HELD) as? FairShareAllocator.ChildStep.Picked)?.pick?.grant
        val tally = IndexTally()
        val indexed = FairShareAllocator(LocalHeddle.SELF, LocalHeddle.policyConfig(POLICY)).also { it.indexTally = tally }
        val scan = FairShareAllocator(LocalHeddle.SELF, LocalHeddle.policyConfig(POLICY)).also { it.readsIndex = false }
        val expected = pickOn(scan)
        assertAll(
            { assertEquals(1L, expected?.amount, "the rig: the scan trims the grant to the child's need") },
            { assertEquals(expected, pickOn(indexed), "the indexed engine's pick") },
            { assertEquals(mapOf("a child near the top" to 1), tally.scanned.toMap(), "why the index declined: $tally") },
        )
    }

    // ── one seed's history, on both engines ─────────────────────────────────────────────────────

    private inner class Twin(private val r: Random, private val seed: Int, private val index: IndexTally) {
        var topology = randomTree(r)
        var indexed = LocalHeddle.bootWhole(topology, POLICY, epoch = 0L)
        var scan = LocalHeddle.bootWhole(topology, POLICY, epoch = 0L)
        val waiting = HashSet<GroupId>()
        var epoch = 0L
        var startedAt = 0L

        init {
            val capacity = 2L + r.nextInt(5)
            indexed.reconcileCapacity(capacity)
            scan.reconcileCapacity(capacity)
            wire()
            waiting += leaves().filter { r.nextBoolean() }
        }

        /** The scan twin reads no index; the indexed engine counts into the shared tally. Again after every restart. */
        private fun wire() {
            scan.allocator.readsIndex = false
            indexed.allocator.indexTally = index
        }

        fun leaves(): List<GroupId> = lanePaths(topology.children, emptyList()).map { topology.groupId(*it.toTypedArray()) }.sorted()

        fun run(tally: Tally) {
            repeat(STEPS) { step ->
                tally.calls++
                val leaves = leaves()
                waiting.retainAll(leaves.toSet())
                repeat(r.nextInt(3)) {
                    val leaf = leaves[r.nextInt(leaves.size)]
                    if (leaf in waiting) waiting.remove(leaf) else waiting.add(leaf)
                }
                val before = index.indexed
                val call = step(tally)
                if (index.indexed > before && call.multiClass) tally.multiClassPicks++
                val context = "seed $seed, step $step, ${call.name}"
                assertEquals(call.scan, call.indexed, "$context: the two engines answered differently")
                assertEquals(persisted(scan), persisted(indexed), "$context: the snapshots differ")
                val drift = indexed.allocator.indexDrift()
                if (drift.isNotEmpty()) fail("$context: the index drifted from a rebuild:\n  ${drift.joinToString("\n  ")}")
                tally.parentsChecked += indexed.allocator.indexedParentCount()
            }
        }

        private fun step(tally: Tally): Call {
            val open = scan.snapshot().leases.sortedBy { it.id }
            val now = waiting.toHashSet()
            return when (r.nextInt(100)) {
                in 0 until 45 -> {
                    val wanted = waiting.sorted()
                    if (wanted.isEmpty()) return Call("acquire none", "", "")
                    val narrower = r.nextInt(4) == 0
                    val eligible = if (narrower) wanted.filter { r.nextBoolean() }.ifEmpty { wanted.take(1) }.toSet() else now
                    if (narrower) tally.narrower++
                    val reservation = 1L + r.nextInt(4)
                    val out = both { it.acquire(now, eligible, startedAt = startedAt, reservation = reservation).toString() }
                    startedAt++
                    if (out.first.startsWith("Acquired")) tally.acquired++
                    Call("acquire", out.first, out.second, multiClass = multiClassUnderWaiting())
                }
                in 45 until 63 -> lease(open, "complete") { h, l -> h.complete(l.id, actualCost = 2L, waiting = now).toString() }
                in 63 until 68 -> lease(open, "cancel") { h, l -> h.cancel(l.id).toString() }
                in 68 until 73 -> lease(open.filter { it.reserved >= 2L }, "shrink") { h, l -> h.shrink(l.id, l.reserved - 1L).toString() }
                in 73 until 78 -> lease(open, "extend") { h, l -> h.extend(l.id, 1L + seed % 3, waiting = now).toString() }
                in 78 until 83 -> {
                    val wanted = waiting.sorted()
                    if (wanted.isEmpty()) return Call("admit none", "", "")
                    val leaf = wanted[r.nextInt(wanted.size)]
                    val out = both { it.admit(leaf, now, startedAt = startedAt, reservation = 2L).toString() }
                    startedAt++
                    Call("admit", out.first, out.second)
                }
                in 83 until 89 -> {
                    val to = mutate(topology, r)
                    val generation = r.nextLong(0, 3)
                    val out = both { h -> h.apply(to, generation).let { "applied=${it.applied.size} refusals=${it.refusals.size}" } }
                    topology = to
                    tally.reloads++
                    Call("reload", out.first, out.second)
                }
                in 89 until 94 -> {
                    val wanted = waiting.sorted()
                    if (wanted.isEmpty()) return Call("preview none", "", "")
                    val counts = wanted.associateWith { 1 + it.value.length % 3 }
                    val sizes = List(1 + r.nextInt(4)) { 1L + r.nextInt(3) }
                    val out = both { h -> h.previewPicks(counts, wanted.toSet(), sizes).joinToString(",") { it.value } }
                    Call("preview", out.first, out.second)
                }
                else -> {
                    epoch++
                    scan = restarted(scan)
                    indexed = restarted(indexed)
                    wire()
                    tally.restarts++
                    Call("restart", "", "")
                }
            }
        }

        private fun lease(open: List<Lease>, name: String, call: (LocalHeddle, Lease) -> String): Call {
            if (open.isEmpty()) return Call("$name none", "", "")
            val lease = open[r.nextInt(open.size)]
            val out = both { call(it, lease) }
            return Call(name, out.first, out.second)
        }

        /** [call] on the scan twin, then on the indexed engine. */
        private fun both(call: (LocalHeddle) -> String): Pair<String, String> = call(scan) to call(indexed)

        /** Whether some parent a pick may pass holds active children of more than one weight. */
        private fun multiClassUnderWaiting(): Boolean {
            val l = indexed.snapshot().ledger
            return groupPaths(topology.children, emptyList()).any { path ->
                l.activeChildren(topology.groupId(*path.toTypedArray())).mapNotNull { l.record(it.attachment)?.weight }.distinct().size > 1
            } || l.activeChildren(topology.groupId()).mapNotNull { l.record(it.attachment)?.weight }.distinct().size > 1
        }

        private fun restarted(h: LocalHeddle): LocalHeddle {
            val text = Json.encodeToString(LocalHeddleSnapshot.serializer(), h.persist())
            val snapshot = (LocalHeddle.decode(text, Json) as? RestoreResult.Restored)?.snapshot ?: fail("a persisted snapshot did not decode")
            return LocalHeddle.restore(snapshot, POLICY, epoch)
        }

        private fun persisted(h: LocalHeddle): String = Json.encodeToString(LocalHeddleSnapshot.serializer(), h.persist())
    }

    private class Call(val name: String, val scan: String, val indexed: String, val multiClass: Boolean = false)

    private class Tally {
        var calls = 0
        var acquired = 0
        var narrower = 0
        var multiClassPicks = 0
        var restarts = 0
        var reloads = 0
        var parentsChecked = 0

        override fun toString(): String =
            "calls=$calls acquired=$acquired narrower=$narrower multiClassPicks=$multiClassPicks restarts=$restarts " +
                "reloads=$reloads parentsChecked=$parentsChecked"
    }

    // ── generators ──────────────────────────────────────────────────────────────────────────────

    /**
     * A wide group of 6 to 24 lanes, in one weight class or several; a narrow group, two deep; and a
     * lone lane. Half the trees cap the narrow group at one lease, so a group held at its ceiling has
     * its offset moved by the bound alone, with no observation to move it too (#3835): the one write
     * of an offset nothing else re-places.
     */
    private fun randomTree(r: Random): Topology {
        val weights = if (r.nextBoolean()) listOf(Weight.ONE) else WEIGHTS
        val wide = (0 until 6 + r.nextInt(19)).map { k -> Lane("l${k.toString().padStart(2, '0')}", weights[r.nextInt(weights.size)]) }
        val inner = Group("y", Weight.of(2L), listOf(Lane("p", Weight.ONE), Lane("q", Weight.of(3L))))
        val deep = Group("d", Weight.of(1L + r.nextInt(3)), listOf(Lane("x", Weight.ONE), inner), maxConcurrent = if (r.nextBoolean()) 1L else null)
        return Topology("root", listOf(Group("w", Weight.of(1L + r.nextInt(3)), wide), deep, Lane("solo", Weight.ONE)))
    }

    /** A reweight of one lane of the wide group, or a lane added to it or taken from it. */
    private fun mutate(t: Topology, r: Random): Topology {
        val wide = t.children.first { it.name == "w" } as Group
        val lanes = wide.children.sortedBy { it.name }
        val changed = when (r.nextInt(4)) {
            0, 1 -> {
                val k = r.nextInt(lanes.size)
                lanes.mapIndexed { i, n -> if (i == k) (n as Lane).copy(weight = WEIGHTS[r.nextInt(WEIGHTS.size)]) else n }
            }
            2 -> if (lanes.size > 2) lanes - lanes[r.nextInt(lanes.size)] else lanes
            else -> {
                val taken = lanes.map { it.name }.toSet()
                val free = (0 until 30).map { "l${it.toString().padStart(2, '0')}" }.filter { it !in taken }
                if (free.isEmpty()) lanes else lanes + Lane(free[r.nextInt(free.size)], WEIGHTS[r.nextInt(WEIGHTS.size)])
            }
        }
        return Topology(t.root, t.children.map { if (it.name == "w") wide.copy(children = changed) else it })
    }

    private fun lanePaths(nodes: List<Node>, prefix: List<String>): List<List<String>> =
        nodes.flatMap { node -> if (node is Group) lanePaths(node.children, prefix + node.name) else listOf(prefix + node.name) }

    private fun groupPaths(nodes: List<Node>, prefix: List<String>): List<List<String>> =
        nodes.filterIsInstance<Group>().flatMap { g -> listOf(prefix + g.name) + groupPaths(g.children, prefix + g.name) }

    private companion object {
        const val SEEDS = 24
        const val STEPS = 120
        const val WARM_CALLS = 300
        val POLICY = LocalPolicy(defaultReservation = 2L)
        val WEIGHTS: List<Weight> = listOf(Weight.ONE, Weight.of(2L), Weight.of(3L, 2L))
    }
}
