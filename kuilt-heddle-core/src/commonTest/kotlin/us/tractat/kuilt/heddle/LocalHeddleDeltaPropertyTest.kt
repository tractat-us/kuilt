package us.tractat.kuilt.heddle

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.json.Json
import us.tractat.kuilt.heddle.Topology.ChildTemplate
import us.tractat.kuilt.heddle.Topology.Group
import us.tractat.kuilt.heddle.Topology.Lane
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * [LocalHeddleDelta]'s contract over random histories (#4162): random sequences of every call that
 * can change an engine, a full copy taken at a random point, and at every later point
 *
 * - `persistSince(full).applyTo(full) == persist()`, in memory, through JSON and through CBOR;
 * - an engine restored from that result answers the next call as the live engine does, a pick
 *   included, and previews the same picks;
 * - the same delta applied to the engine's full copy from one call earlier is refused.
 *
 * The calls are [LocalHeddle.acquire], [LocalHeddle.admit], [LocalHeddle.extend],
 * [LocalHeddle.shrink], [LocalHeddle.cancel], [LocalHeddle.complete], [LocalHeddle.reconcileLeases]
 * (a read, which must leave the delta alone), [LocalHeddle.reconcileCapacity], [LocalHeddle.apply]
 * of a reweighted tree with a lane that comes and goes, and [LocalHeddle.attach] and
 * [LocalHeddle.detach] under a group with a template.
 *
 * The rig is counted, not assumed: a generator that never touched one part would leave that part's
 * half of the equality unexercised and green. So every part of the snapshot, the ledger, the wake
 * memory, the leases (added, changed and closed), the topology, the forgotten fold and the capacity,
 * must differ from the full copy at some point after it, the deltas must be non-empty, and the
 * restored engine must be asked for real picks. Every draw is from a `List` this file built.
 */
class LocalHeddleDeltaPropertyTest {

    private val seeds = 120
    private val steps = 40
    private val policy = LocalPolicy(defaultReservation = 2L)
    private val attachable = listOf("p", "q")

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun aDeltaAppliedToItsFullCopyIsThePersistedStateAndRestoresAlike() {
        for (seed in 0 until seeds) {
            val r = Random(seed)
            val tree = randomTree(r, withC = true)
            val h = LocalHeddle.bootWhole(tree, policy, epoch = r.nextLong(0, 3))
            h.reconcileCapacity(1L + r.nextInt(4))
            val run = Run(h)
            val takeAt = r.nextInt(steps / 2)
            var full: LocalHeddleSnapshot? = null
            var earlier: LocalHeddleSnapshot? = null
            for (step in 0 until steps) {
                if (step == takeAt - 1) earlier = h.persist()
                if (step == takeAt) full = h.persist()
                val base = full
                if (base == null) {
                    run.step(r, mirror = null)
                    continue
                }
                val at = "seed $seed step $step"
                val restored = verify(h, base, at)
                earlier?.let { refuseAgainst(h, base, it, at) }
                run.step(r, mirror = restored to at)
            }
            verify(h, checkNotNull(full), "seed $seed end")
            tally.histories++
        }
        println("DELTA-PROPERTY $tally")
        assertAll(
            { assertEquals(seeds, tally.histories) },
            // Floors sit below the counts measured on JVM, macosArm64 and wasmJs.
            { assertTrue(tally.checked >= 2_000, "points checked ${tally.checked}") },
            { assertTrue(tally.nonEmpty >= 1_800, "non-empty deltas ${tally.nonEmpty}") },
            { assertTrue(tally.ledger >= 1_500, "points whose ledger moved since the full copy ${tally.ledger}") },
            { assertTrue(tally.memory >= 1_500, "points whose wake memory moved ${tally.memory}") },
            { assertTrue(tally.leasesAdded >= 1_000, "points with a lease opened since the full copy ${tally.leasesAdded}") },
            { assertTrue(tally.leasesChanged >= 200, "points with a lease changed in place ${tally.leasesChanged}") },
            { assertTrue(tally.leasesClosed >= 1_000, "points with a lease closed since the full copy ${tally.leasesClosed}") },
            { assertTrue(tally.topology >= 300, "points whose topology moved ${tally.topology}") },
            { assertTrue(tally.forgotten >= 50, "points whose forgotten fold moved ${tally.forgotten}") },
            { assertTrue(tally.removedKeys >= 300, "points whose delta removes a ledger or memory key ${tally.removedKeys}") },
            { assertTrue(tally.capacity >= 100, "points whose capacity moved ${tally.capacity}") },
            { assertTrue(tally.picksCompared >= 500, "real picks compared on a restored engine ${tally.picksCompared}") },
            { assertTrue(tally.callsCompared >= 2_000, "calls compared on a restored engine ${tally.callsCompared}") },
            { assertTrue(tally.mismatchesRefused >= 2_000, "deltas refused against an earlier full copy ${tally.mismatchesRefused}") },
        )
    }

    /**
     * The delta taken against [full], applied to [other], an earlier full copy of the same engine,
     * is refused whenever the two differ: as an exception from [LocalHeddleDelta.applyTo], and as
     * [RestoreResult.Corrupt] from [LocalHeddle.decodeDelta].
     */
    private fun refuseAgainst(h: LocalHeddle, full: LocalHeddleSnapshot, other: LocalHeddleSnapshot, at: String) {
        if (other == full) return
        val delta = h.persistSince(full)
        val thrown = try {
            delta.applyTo(other)
            null
        } catch (refused: IllegalArgumentException) {
            refused
        }
        if (thrown == null) fail("a delta applied to an earlier full copy was not refused at $at")
        val out = LocalHeddle.decodeDelta(other, Json.encodeToString(LocalHeddleDelta.serializer(), delta), Json)
        if (out !is RestoreResult.Corrupt || "another full copy" !in out.reason) fail("decodeDelta onto an earlier full copy gave $out at $at")
        tally.mismatchesRefused++
    }

    /**
     * The contract at one point, and the tallies that prove the rig reached it. Returns an engine
     * restored from the delta's result, for the caller to put the next call to.
     */
    @OptIn(ExperimentalSerializationApi::class)
    private fun verify(h: LocalHeddle, full: LocalHeddleSnapshot, at: String): LocalHeddle {
        val now = h.persist()
        val delta = h.persistSince(full)
        val applied = delta.applyTo(full)
        if (applied != now) fail("applying the delta to its full copy is not persist() at $at:\n$applied\n$now")
        val json = Json.encodeToString(LocalHeddleDelta.serializer(), delta)
        if (Json.decodeFromString(LocalHeddleDelta.serializer(), json) != delta) fail("the delta does not survive JSON at $at: $json")
        if (LocalHeddle.decodeDelta(full, json, Json) != RestoreResult.Restored(now)) fail("decodeDelta of JSON at $at")
        val cbor = Cbor.encodeToByteArray(LocalHeddleDelta.serializer(), delta)
        if (LocalHeddle.decodeDelta(full, cbor, Cbor) != RestoreResult.Restored(now)) fail("decodeDelta of CBOR at $at")
        if (h.persistSince(now).applyTo(now) != now) fail("the empty delta is not the identity at $at")

        tally.checked++
        val empty = h.persistSince(now).state
        if (delta.state.copy(base = empty.base) != empty) tally.nonEmpty++
        if (now.ledger != full.ledger) tally.ledger++
        if (now.allocatorMemory != full.allocatorMemory) tally.memory++
        if (now.lastApplied != full.lastApplied) tally.topology++
        if (now.totalSlots != full.totalSlots) tally.capacity++
        if (now.ledger.toFormat1().forgotten != full.ledger.toFormat1().forgotten) tally.forgotten++
        val before = full.leases.associateBy { it.id }
        val after = now.leases.associateBy { it.id }
        if (after.keys.any { it !in before }) tally.leasesAdded++
        if (before.keys.any { it !in after }) tally.leasesClosed++
        if (after.any { (id, lease) -> before[id]?.let { it != lease } == true }) tally.leasesChanged++
        val s = delta.state
        val removes = listOf(s.ledger.records, s.ledger.issued, s.ledger.gauges, s.ledger.lifecycle).any { it.remove.isNotEmpty() } ||
            listOf(s.allocatorMemory.departures, s.allocatorMemory.demandingObserved, s.allocatorMemory.served).any { it.remove.isNotEmpty() }
        if (removes) tally.removedKeys++

        val restored = LocalHeddle.restore(applied, policy, epoch = h.epoch + 1)
        val leaves = Run(h).leaves()
        val waiting = leaves.associateWith { 2 }
        val reservations = listOf(1L, 2L, 3L)
        val live = h.previewPicks(waiting, leaves.toSet(), reservations)
        if (restored.previewPicks(waiting, leaves.toSet(), reservations) != live) fail("the restored engine previews other picks at $at")
        return restored
    }

    /** One engine's history: the calls are drawn here, and each is put to [mirror] too when there is one. */
    private inner class Run(val h: LocalHeddle) {
        private var clock = 0L

        /** Every group a lease may end at, by the test's own reading: the tree's lanes and the attached children. */
        fun leaves(): List<GroupId> {
            val t = h.topology
            val ledger = h.snapshot().ledger
            val lanes = lanePaths(t.children, emptyList()).map { t.groupId(*it.toTypedArray()) }
            val attached = attachable.map { t.attachedChildId(listOf("t"), it) }.filter { ledger.isLeaf(it) }
            return (lanes + attached).sorted()
        }

        /**
         * One call, drawn at random, on [h] and on [mirror]'s engine. The two must answer alike: a
         * pick names the same leaf and reserves the same, and every other answer is equal outright.
         * A lease id the mirror issued is under a later epoch, so a lease is compared without its id.
         */
        fun step(r: Random, mirror: Pair<LocalHeddle, String>?) {
            val open = h.snapshot().leases
            val leaves = leaves()
            val op: (LocalHeddle) -> Any = when (val pick = r.nextInt(16)) {
                in 0..3 -> {
                    val waiting = leaves.filter { r.nextInt(4) != 0 }.toSet()
                    val eligible = waiting.filter { r.nextInt(4) != 0 }.toSet()
                    val reservation = 1L + r.nextInt(3)
                    val startedAt = clock++
                    ({ e -> e.acquire(waiting, eligible, startedAt, reservation) })
                }
                4 -> {
                    if (leaves.isEmpty()) return
                    val leaf = leaves[r.nextInt(leaves.size)]
                    val waiting = leaves.filter { it == leaf || r.nextBoolean() }.toSet()
                    val startedAt = clock++
                    val reservation = 1L + r.nextInt(3)
                    ({ e -> e.admit(leaf, waiting, startedAt, reservation) })
                }
                5 -> {
                    if (open.isEmpty()) return
                    val lease = open[r.nextInt(open.size)].id
                    val amount = 1L + r.nextInt(3)
                    val waiting = leaves.filter { r.nextBoolean() }.toSet()
                    ({ e -> e.extend(lease, amount, waiting) })
                }
                6 -> {
                    val shrinkable = open.filter { it.reserved > 0L }
                    if (shrinkable.isEmpty()) return
                    val lease = shrinkable[r.nextInt(shrinkable.size)]
                    val amount = 1L + r.nextLong(lease.reserved)
                    ({ e -> e.shrink(lease.id, amount) })
                }
                7 -> {
                    if (open.isEmpty()) return
                    val lease = open[r.nextInt(open.size)].id
                    ({ e -> e.cancel(lease) })
                }
                8, 9, 10 -> {
                    if (open.isEmpty()) return
                    val lease = open[r.nextInt(open.size)].id
                    val cost = r.nextInt(6).toLong()
                    val waiting = leaves.filter { r.nextBoolean() }.toSet()
                    ({ e -> e.complete(lease, cost, waiting) })
                }
                11 -> {
                    val live = open.filter { r.nextBoolean() }.map { it.id }.toSet()
                    val now = clock + 5
                    ({ e -> e.reconcileLeases(live, now) })
                }
                12 -> {
                    val slots = r.nextInt(5).toLong()
                    ({ e -> e.reconcileCapacity(slots) })
                }
                13 -> {
                    val tree = randomTree(r, withC = r.nextBoolean())
                    val generation = r.nextLong(0, 4)
                    ({ e -> e.apply(tree, generation) })
                }
                14 -> {
                    val name = attachable[r.nextInt(attachable.size)]
                    val generation = r.nextLong(0, 4)
                    ({ e -> e.attach(listOf("t"), name, generation) })
                }
                else -> {
                    check(pick == 15)
                    val name = attachable[r.nextInt(attachable.size)]
                    ({ e -> e.detach(listOf("t"), name) })
                }
            }
            val live = op(h).comparable()
            if (mirror == null) return
            val (engine, at) = mirror
            val restored = op(engine).comparable()
            if (restored != live) fail("the restored engine answered $restored where the live one answered $live, at $at")
            tally.callsCompared++
            if (live is PickedLease) tally.picksCompared++
        }
    }

    /** An answer with any lease in it reduced to what a restored engine issues alike: leaf, reservation and start. */
    private fun Any.comparable(): Any = when (this) {
        is AcquireOutcome.Acquired -> PickedLease(lease.leaf, lease.reserved, lease.startedAt)
        else -> this
    }

    private data class PickedLease(val leaf: GroupId, val reserved: Long, val startedAt: Long)

    /** What the property reached: a fresh instance runs each test, so the counts are this run's. */
    private val tally = Tally()

    private class Tally {
        var histories = 0
        var checked = 0
        var nonEmpty = 0
        var ledger = 0
        var memory = 0
        var leasesAdded = 0
        var leasesChanged = 0
        var leasesClosed = 0
        var topology = 0
        var forgotten = 0
        var removedKeys = 0
        var capacity = 0
        var picksCompared = 0
        var callsCompared = 0
        var mismatchesRefused = 0

        override fun toString(): String =
            "histories=$histories checked=$checked nonEmpty=$nonEmpty ledger=$ledger memory=$memory " +
                "leasesAdded=$leasesAdded leasesChanged=$leasesChanged leasesClosed=$leasesClosed topology=$topology " +
                "forgotten=$forgotten removedKeys=$removedKeys capacity=$capacity picksCompared=$picksCompared callsCompared=$callsCompared mismatchesRefused=$mismatchesRefused"
    }

    /**
     * `root → {a, b, c?, g → {x, y}, t (a template)}`, each weight drawn from 1 to 3: a reload
     * between two draws reweights some edges, which moves their leases and forgets the drained old
     * edge, and adds or removes `c`, which drains under any lease open there.
     */
    private fun randomTree(r: Random, withC: Boolean): Topology {
        fun w() = Weight.of(1L + r.nextInt(3))
        val children = listOf(
            Lane("a", w()),
            Lane("b", w()),
            Group("g", w(), listOf(Lane("x", w()), Lane("y", w()))),
            Group("t", w(), emptyList(), template = ChildTemplate(Weight.ONE)),
        ) + if (withC) listOf(Lane("c", w())) else emptyList()
        return Topology("root", children)
    }

    private fun lanePaths(nodes: List<Topology.Node>, prefix: List<String>): List<List<String>> =
        nodes.flatMap { node -> if (node is Group) lanePaths(node.children, prefix + node.name) else listOf(prefix + node.name) }
}
