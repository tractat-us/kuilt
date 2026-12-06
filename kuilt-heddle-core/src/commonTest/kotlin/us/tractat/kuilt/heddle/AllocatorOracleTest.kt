package us.tractat.kuilt.heddle

import kotlinx.serialization.json.Json
import us.tractat.kuilt.heddle.Topology.ChildTemplate
import us.tractat.kuilt.heddle.Topology.Group
import us.tractat.kuilt.heddle.Topology.Lane
import us.tractat.kuilt.heddle.Topology.Node
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The allocator's behaviour, pinned call by call against a trace recorded from the engine before
 * #3199 made the pick cheaper. That work may change what a pick costs and nothing else: not a pick,
 * not a byte of the wake memory, not a byte of a snapshot. So this replays seeded histories on a
 * [LocalHeddle] and compares, after every call, what the call answered, a digest of the allocator's
 * [AllocatorMemory] and a digest of the whole persisted snapshot, with [ALLOCATOR_ORACLE_TRACE].
 *
 * A history mixes every call that runs the allocator's step: acquires over a waiting set that
 * leaves fall out of and come back into (sleeps and wakes, some with a lease still open beneath the
 * waker), completes, cancels, shrinks and extends, reloads that reweight, add and remove lanes,
 * attaches and detaches of runtime children under a template, share-line reads, preview picks, and
 * restarts from a persisted snapshot, which load the memory back through [AllocatorMemory]. Trees
 * nest up to three deep, and some groups are wide, with up to nine lanes.
 *
 * The trace is the output of [trace] on the engine at the commit that adds this file. To regenerate
 * it after a change that is *meant* to move a pick, run `AllocatorOracleRecorder`, which writes this
 * fixture and [AllocatorScheduleOracleTest]'s, and say in the PR which change the diff records. Every
 * draw is from a `List` this file built
 * and sorted, never from a hash-ordered view, so a seed walks one trajectory on every target.
 *
 * [Tally] counts what the histories reached, and the test asserts floors under those counts, so a
 * generator that drifted to histories with no seat, clamp, return or forget reds rather than
 * passing on a trace that exercises nothing.
 */
class AllocatorOracleTest {

    @Test
    fun everyCallMatchesTheRecordedEngine() {
        val tally = Tally()
        assertEquals(SEEDS, ALLOCATOR_ORACLE_TRACE.size, "one recorded trace per seed")
        for (seed in 0 until SEEDS) {
            val expected = ALLOCATOR_ORACLE_TRACE[seed].trim().lines()
            val actual = trace(seed, tally)
            assertEquals(expected.size, actual.size, "seed $seed: line count")
            for (i in expected.indices) {
                if (expected[i] != actual[i]) fail("seed $seed diverged at line $i:\n  recorded ${expected[i]}\n  now      ${actual[i]}")
            }
        }
        println("ALLOCATOR-ORACLE $tally")
        assertAll(
            { assertEquals(SEEDS * STEPS, tally.calls, "calls replayed") },
            // Floors sit about a fifth below the counts recorded: picks 756, seats 376, clamps 568 (375 with work
            // in flight), wakes with a lease open 245, departures 598, returns 486, forgets 91, restarts 86,
            // reloads 105, attaches 38, share lines 63, deep picks 200, wide picks 221.
            { assertTrue(tally.picks >= 600, "acquires that picked ${tally.picks}") },
            { assertTrue(tally.seats >= 300, "edges seated ${tally.seats}") },
            { assertTrue(tally.clamps >= 450, "wake offsets written ${tally.clamps}") },
            { assertTrue(tally.clampsWithOutstanding >= 300, "offsets written on an edge with work in flight ${tally.clampsWithOutstanding}") },
            { assertTrue(tally.wakesWithLeaseOpen >= 190, "wakes of a leaf with a lease open ${tally.wakesWithLeaseOpen}") },
            { assertTrue(tally.departures >= 470, "departures stamped ${tally.departures}") },
            { assertTrue(tally.returns >= 380, "returners moved by the clock ${tally.returns}") },
            { assertTrue(tally.forgets >= 70, "observations forgotten ${tally.forgets}") },
            { assertTrue(tally.restarts >= 65, "restarts from a snapshot ${tally.restarts}") },
            { assertTrue(tally.reloads >= 80, "reloads ${tally.reloads}") },
            { assertTrue(tally.attaches >= 30, "attaches ${tally.attaches}") },
            { assertTrue(tally.lines >= 50, "share lines read ${tally.lines}") },
            { assertTrue(tally.deepPicks >= 160, "picks three levels down ${tally.deepPicks}") },
            { assertTrue(tally.widePicks >= 170, "picks among six or more siblings ${tally.widePicks}") },
        )
    }

    /** The trace of one seed's history: one line per call, each `<step> <call> <answer> mem=<digest> snap=<digest>`. */
    internal fun trace(seed: Int, tally: Tally): List<String> {
        val r = Random(seed)
        var topology = randomTree(r)
        val run = Run(LocalHeddle.bootWhole(topology, POLICY, epoch = 0L).also { it.reconcileCapacity(2L + r.nextInt(5)) }, topology)
        run.waiting += run.leaves().filter { r.nextBoolean() }
        val lines = ArrayList<String>()
        var before = run.observe()
        repeat(STEPS) { step ->
            val call = run.step(r, tally)
            val after = run.observe()
            tally.count(before, after)
            lines += "$step $call mem=${oracleDigest(after.memoryText)} snap=${oracleDigest(after.snapshotText)}"
            before = after
        }
        return lines
    }

    // ── one engine's history ────────────────────────────────────────────────────────────────────

    private inner class Run(var h: LocalHeddle, var topology: Topology) {
        val attached = ArrayList<Pair<List<String>, String>>()
        val waiting = HashSet<GroupId>()
        var epoch = 0L
        var startedAt = 0L

        /** Every group a lease may end at: lanes and attached children, sorted. */
        fun leaves(): List<GroupId> =
            (lanePaths(topology.children, emptyList()).map { topology.groupId(*it.toTypedArray()) } +
                attached.map { (g, n) -> topology.attachedChildId(g, n) }).distinct().sorted()

        fun waitingNow(): Set<GroupId> = waiting.toHashSet()

        fun step(r: Random, tally: Tally): String {
            tally.calls++
            // Leaves fall asleep and wake between calls, so the next call meets wakers and returners.
            val leaves = leaves()
            waiting.retainAll(leaves.toSet())
            repeat(r.nextInt(3)) {
                val leaf = leaves[r.nextInt(leaves.size)]
                if (leaf in waiting) waiting.remove(leaf) else waiting.add(leaf)
            }
            val open = h.snapshot().leases.sortedBy { it.id }
            return when (val dice = r.nextInt(100)) {
                in 0 until 40 -> acquire(r, tally)
                in 40 until 58 -> if (open.isEmpty()) acquire(r, tally) else complete(open[r.nextInt(open.size)], r)
                in 58 until 64 -> if (open.isEmpty()) acquire(r, tally) else "cancel ${spell(h.cancel(open[r.nextInt(open.size)].id))}"
                in 64 until 69 -> shrink(open, r)
                in 69 until 73 -> extend(open, r)
                in 73 until 78 -> admit(r)
                in 78 until 83 -> reload(r, tally)
                in 83 until 89 -> churn(r, tally)
                in 89 until 93 -> shareLine(tally)
                in 93 until 96 -> preview(r)
                else -> restart(tally, dice)
            }
        }

        private fun acquire(r: Random, tally: Tally): String {
            val wanted = waiting.sorted()
            if (wanted.isEmpty()) return "acquire none-waiting"
            val eligible = wanted.filter { r.nextInt(3) != 0 }.ifEmpty { listOf(wanted[r.nextInt(wanted.size)]) }.toSet()
            val out = h.acquire(waitingNow(), eligible, startedAt = startedAt++, reservation = 1L + r.nextInt(4))
            if (out is AcquireOutcome.Acquired) {
                tally.picks++
                val path = checkNotNull(h.capturedPath(out.lease.id))
                if (path.size >= 3) tally.deepPicks++
                val parent = h.snapshot().ledger.record(path.last())?.parent
                if (parent != null && h.snapshot().ledger.activeChildren(parent).size >= 6) tally.widePicks++
                return "acquire ${out.lease.id.epoch}.${out.lease.id.seq}@${out.lease.leaf.value}+${out.lease.reserved}"
            }
            return "acquire $out"
        }

        private fun complete(lease: Lease, r: Random): String =
            "complete ${lease.id.epoch}.${lease.id.seq} ${spell(h.complete(lease.id, actualCost = r.nextInt(7).toLong(), waiting = waitingNow()))}"

        private fun shrink(open: List<Lease>, r: Random): String {
            val shrinkable = open.filter { it.reserved >= 2L }
            if (shrinkable.isEmpty()) return "shrink none"
            val lease = shrinkable[r.nextInt(shrinkable.size)]
            return "shrink ${lease.id.epoch}.${lease.id.seq} ${spell(h.shrink(lease.id, 1L + r.nextInt((lease.reserved - 1L).toInt())))}"
        }

        private fun extend(open: List<Lease>, r: Random): String {
            if (open.isEmpty()) return "extend none"
            val lease = open[r.nextInt(open.size)]
            return "extend ${lease.id.epoch}.${lease.id.seq} ${spell(h.extend(lease.id, 1L + r.nextInt(3), waiting = waitingNow()))}"
        }

        private fun admit(r: Random): String {
            val wanted = waiting.sorted()
            if (wanted.isEmpty()) return "admit none-waiting"
            val leaf = wanted[r.nextInt(wanted.size)]
            return when (val out = h.admit(leaf, waitingNow(), startedAt = startedAt++, reservation = 1L + r.nextInt(3))) {
                is AcquireOutcome.Acquired -> "admit ${out.lease.id.epoch}.${out.lease.id.seq}@${out.lease.leaf.value}+${out.lease.reserved}"
                else -> "admit $out"
            }
        }

        private fun reload(r: Random, tally: Tally): String {
            val to = mutate(topology, r)
            val result = h.apply(to, generation = r.nextLong(0, 3))
            topology = to
            attached.retainAll { (g, _) -> templateAt(to, g) != null }
            tally.reloads++
            return "reload applied=${result.applied.size} refusals=${result.refusals.size}"
        }

        private fun churn(r: Random, tally: Tally): String {
            val marked = groupPaths(topology.children, emptyList()).filter { templateAt(topology, it) != null }
            if (marked.isEmpty()) return "churn none"
            return if (attached.isNotEmpty() && r.nextInt(3) == 0) {
                val (g, n) = attached.removeAt(r.nextInt(attached.size))
                "detach ${n}@${g.joinToString("/")} applied=${h.detach(g, n).applied.size}"
            } else {
                val child = marked[r.nextInt(marked.size)] to RUNTIME_NAMES[r.nextInt(RUNTIME_NAMES.size)]
                val result = h.attach(child.first, child.second, generation = r.nextLong(0, 3))
                if (child !in attached) attached += child
                tally.attaches++
                // A newborn often wants work straight away.
                if (r.nextBoolean()) waiting += topology.attachedChildId(child.first, child.second)
                "attach ${child.second}@${child.first.joinToString("/")} applied=${result.applied.size}"
            }
        }

        private fun shareLine(tally: Tally): String {
            val line = h.shareLine(waitingNow())
            val l = h.snapshot().ledger
            tally.lines++
            val groups = l.allEdges().sorted().filter { l.lifecycle(it) == Lifecycle.ACTIVE }.mapNotNull { l.record(it)?.child }
            val read = groups.joinToString(";") { g -> "${g.value}:${line.share(g)}:${line.lag(g)}:${line.had(g)}:${line.committed(g)}:${line.forgiven(g)}" }
            return "line ${oracleDigest(read)}"
        }

        private fun preview(r: Random): String {
            val wanted = waiting.sorted()
            if (wanted.isEmpty()) return "preview none-waiting"
            val counts = wanted.associateWith { 1 + r.nextInt(3) }
            val picks = h.previewPicks(counts, wanted.toSet(), List(1 + r.nextInt(4)) { 1L + r.nextInt(3) })
            return "preview ${picks.joinToString(",") { it.value }}"
        }

        private fun restart(tally: Tally, dice: Int): String {
            epoch++
            val text = Json.encodeToString(LocalHeddleSnapshot.serializer(), h.persist())
            val decoded = LocalHeddle.decode(text, Json)
            val snapshot = (decoded as? RestoreResult.Restored)?.snapshot ?: fail("a persisted snapshot did not decode: $decoded")
            h = LocalHeddle.restore(snapshot, POLICY, epoch)
            tally.restarts++
            return "restart $epoch ($dice)"
        }

        fun observe(): Observed {
            val snapshot = h.persist()
            val state = h.snapshot()
            return Observed(
                memory = state.allocatorMemory,
                ledger = state.ledger,
                openLeaves = state.leases.map { it.leaf }.toSet(),
                memoryText = renderMemory(state.allocatorMemory),
                snapshotText = Json.encodeToString(LocalHeddleSnapshot.serializer(), snapshot),
            )
        }
    }

    internal class Observed(
        val memory: AllocatorMemory,
        val ledger: EntitlementLedger,
        val openLeaves: Set<GroupId>,
        val memoryText: String,
        val snapshotText: String,
    )

    internal class Tally {
        var calls = 0
        var picks = 0
        var deepPicks = 0
        var widePicks = 0
        var seats = 0
        var clamps = 0
        var clampsWithOutstanding = 0
        var wakesWithLeaseOpen = 0
        var departures = 0
        var returns = 0
        var forgets = 0
        var restarts = 0
        var reloads = 0
        var attaches = 0
        var lines = 0

        /** What one call did to the memory and the seats, read off the two states either side of it. */
        fun count(before: Observed, after: Observed) {
            val seatedBefore = before.ledger.allEdges().count { before.ledger.gauge(it) != null }
            val seatedAfter = after.ledger.allEdges().count { after.ledger.gauge(it) != null }
            seats += maxOf(0, seatedAfter - seatedBefore)
            for ((id, offset) in after.memory.wakeOffsets.entries.sortedBy { it.key }) {
                val was = before.memory.wakeOffsets[id]
                if (was == null || was < offset) {
                    clamps++
                    if ((after.ledger.edge(id)?.outstanding ?: 0L) > 0L) clampsWithOutstanding++
                }
            }
            for ((id, demanding) in after.memory.demandingObserved.entries.sortedBy { it.key }) {
                if (!demanding || before.memory.demandingObserved[id] != false) continue
                val child = after.ledger.record(id)?.child ?: continue
                if (child in before.openLeaves) wakesWithLeaseOpen++
            }
            departures += after.memory.departures.keys.count { it !in before.memory.departures }
            returns += before.memory.departures.keys.count { it !in after.memory.departures && it in after.memory.demandingObserved }
            forgets += before.memory.demandingObserved.keys.count { it !in after.memory.demandingObserved }
        }

        override fun toString(): String =
            "calls=$calls picks=$picks deepPicks=$deepPicks widePicks=$widePicks seats=$seats clamps=$clamps " +
                "clampsWithOutstanding=$clampsWithOutstanding wakesWithLeaseOpen=$wakesWithLeaseOpen departures=$departures " +
                "returns=$returns forgets=$forgets restarts=$restarts reloads=$reloads attaches=$attaches lines=$lines"
    }

    /** A [LeaseOutcome], short: a trace line per call stays one screen wide. */
    private fun spell(out: LeaseOutcome): String =
        if (out is LeaseOutcome.Done) "done ${out.charged}/${out.overrun}/${out.unrecorded}" else out.toString()

    // ── generators ──────────────────────────────────────────────────────────────────────────────

    private fun randomTree(r: Random): Topology =
        Topology("root", NAMES.take(if (r.nextInt(4) == 0) 6 + r.nextInt(4) else 2 + r.nextInt(3)).shuffled(r).map { randomNode(r, it, depth = 1) })

    private fun randomChildren(r: Random, depth: Int): List<Node> {
        // A fifth of the groups are wide, so a pick among many siblings is reached.
        val count = if (r.nextInt(5) == 0) 6 + r.nextInt(4) else 1 + r.nextInt(3)
        return NAMES.take(count).shuffled(r).map { randomNode(r, it, depth) }
    }

    private fun randomNode(r: Random, name: String, depth: Int): Node {
        val weight = Weight.of(1L + r.nextInt(4))
        return if (depth < 3 && r.nextInt(5) < 2) {
            Group(name, weight, randomChildren(r, depth + 1), template = if (r.nextInt(3) == 0) ChildTemplate(Weight.of(1L + r.nextInt(3))) else null)
        } else {
            Lane(name, weight)
        }
    }

    /** One or two edits: reweights, an added lane, a removed one. */
    private fun mutate(t: Topology, r: Random): Topology {
        var current = t
        repeat(1 + r.nextInt(2)) { current = edit(current, r) }
        return current
    }

    private fun edit(t: Topology, r: Random): Topology {
        val paths = nodePaths(t.children, emptyList())
        val path = paths[r.nextInt(paths.size)]
        val node = nodeAt(t.children, path)
        return when (r.nextInt(5)) {
            0, 1 -> t.update(path) { it.withWeight(Weight.of(it.weight.numerator % 4 + 1)) }
            2 -> if (siblingsOf(t, path).size > 1) t.update(path) { null } else t
            else -> {
                val parent = if (node is Group) path else path.dropLast(1)
                val taken = (if (parent.isEmpty()) t.children else (nodeAt(t.children, parent) as Group).children).map { it.name }
                val free = NAMES.filter { it !in taken }
                if (free.isEmpty()) {
                    t
                } else {
                    val added = Lane(free[r.nextInt(free.size)], Weight.of(1L + r.nextInt(4)))
                    if (parent.isEmpty()) Topology(t.root, t.children + added) else t.update(parent) { (it as Group).copy(children = it.children + added) }
                }
            }
        }
    }

    private fun Node.withWeight(weight: Weight): Node = when (this) {
        is Group -> copy(weight = weight)
        is Lane -> copy(weight = weight)
    }

    private fun nodePaths(nodes: List<Node>, prefix: List<String>): List<List<String>> =
        nodes.flatMap { node -> listOf(prefix + node.name) + if (node is Group) nodePaths(node.children, prefix + node.name) else emptyList() }

    private fun lanePaths(nodes: List<Node>, prefix: List<String>): List<List<String>> =
        nodes.flatMap { node -> if (node is Group) lanePaths(node.children, prefix + node.name) else listOf(prefix + node.name) }

    private fun groupPaths(nodes: List<Node>, prefix: List<String>): List<List<String>> =
        nodes.filterIsInstance<Group>().flatMap { g -> listOf(prefix + g.name) + groupPaths(g.children, prefix + g.name) }

    private fun nodeAt(nodes: List<Node>, path: List<String>): Node {
        val node = nodes.single { it.name == path.first() }
        return if (path.size == 1) node else nodeAt((node as Group).children, path.drop(1))
    }

    private fun siblingsOf(t: Topology, path: List<String>): List<Node> =
        if (path.size == 1) t.children else (nodeAt(t.children, path.dropLast(1)) as Group).children

    private fun templateAt(t: Topology, path: List<String>): ChildTemplate? {
        var nodes = t.children
        var node: Node? = null
        for (name in path) {
            node = nodes.firstOrNull { it.name == name } ?: return null
            nodes = (node as? Group)?.children.orEmpty()
        }
        return (node as? Group)?.template
    }

    private fun Topology.update(path: List<String>, f: (Node) -> Node?): Topology = Topology(root, children.update(path, f))

    private fun List<Node>.update(path: List<String>, f: (Node) -> Node?): List<Node> = mapNotNull { node ->
        when {
            node.name != path.first() -> node
            path.size == 1 -> f(node)
            else -> (node as Group).copy(children = node.children.update(path.drop(1), f))
        }
    }

    internal companion object {
        const val SEEDS = 20
        const val STEPS = 100
        val POLICY = LocalPolicy(defaultReservation = 2L)
        val NAMES = listOf("a", "b", "c", "d", "e", "f", "g", "h", "i")
        val RUNTIME_NAMES = listOf("x", "y", "z")
    }
}

// ── digests, shared with AllocatorScheduleOracleTest ────────────────────────────────────────────

/** [memory] in key order, every map spelled out, so its digest moves when any entry does. */
internal fun renderMemory(memory: AllocatorMemory): String = buildString {
    append("w"); memory.wakeOffsets.forEach { (k, v) -> append(' ').append(k.value).append('=').append(v) }
    append("|o"); memory.demandingObserved.forEach { (k, v) -> append(' ').append(k.value).append('=').append(v) }
    append("|c"); memory.clocks.forEach { (k, v) -> append(' ').append(k.value).append('=').append(v) }
    append("|s"); memory.served.forEach { (k, v) -> append(' ').append(k.value).append('=').append(v) }
    append("|d"); memory.departures.forEach { (k, v) -> append(' ').append(k.value).append('=').append(v) }
    append("|r"); memory.shiftRemainders.forEach { (k, v) -> append(' ').append(k.value).append('=').append(v.numerator).append('/').append(v.denominator) }
}

/** FNV-1a over [text]'s UTF-16 code units, its top 48 bits as 12 hex digits: the same on every target. */
internal fun oracleDigest(text: String): String {
    var hash = -0x340d631b7bdddcdbL
    for (c in text) {
        hash = hash xor c.code.toLong()
        hash *= 0x100000001b3L
    }
    return (hash ushr 16).toString(16).padStart(12, '0')
}
