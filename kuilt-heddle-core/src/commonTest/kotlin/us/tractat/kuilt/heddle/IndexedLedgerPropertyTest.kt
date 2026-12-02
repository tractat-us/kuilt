package us.tractat.kuilt.heddle

import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.math.Int128
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * [IndexedLedger] over seeded random ledger histories (#3199): two replicas prepare, activate,
 * delegate, release, seat, close and retire edges, write raw counters, and merge into each other.
 *
 * - **A delta names every edge it writes**: after every piece, each edge whose record, lifecycle,
 *   [EdgeSummary], gauge or base issuance moved is one [EntitlementLedger.namedEdges] names. That is
 *   the proviso [IndexedLedger.advance] rests on. Its positive control is the same check over
 *   [EntitlementLedger.allEdges], which misses a seat.
 * - **The carrier matches a rebuild**: after every advance each parent's kept index equals one built
 *   from nothing over the same ledger, child by child and class by class.
 * - **The read is by identity**: an equal ledger that is not the carried value reads nothing.
 *
 * Every seeded draw indexes a list kept in creation order, so a seed walks the same history on
 * every target.
 */
class IndexedLedgerPropertyTest {

    @Test
    fun aDeltaNamesEveryEdgeItWrites() {
        val tally = Tally()
        for (seed in 0 until SEEDS) History(Random(seed), seed).run(tally) { delta -> delta.namedEdges() }
        assertAll(
            { assertTrue(tally.deltas > SEEDS * STEPS / 5, "deltas checked: ${tally.deltas}") },
            { assertTrue(tally.seats > SEEDS, "seat deltas: ${tally.seats}") },
            { assertTrue(tally.merges > SEEDS, "merges: ${tally.merges}") },
            { assertTrue(tally.edgesMoved > SEEDS * STEPS / 5, "edges a delta moved: ${tally.edgesMoved}") },
        )
    }

    @Test
    fun allEdgesAloneMissesASeat() {
        val red = assertFailsWith<AssertionError> {
            for (seed in 0 until SEEDS) History(Random(seed), seed).run(Tally()) { delta -> delta.allEdges() }
        }
        assertTrue("gauge" in red.message.orEmpty(), "red on something other than a gauge: ${red.message}")
    }

    @Test
    fun theCarrierMatchesARebuildThroughRandomHistories() {
        val tally = Tally()
        for (seed in 0 until SEEDS) {
            var carrier = GROUPS.fold(IndexedLedger.of(EntitlementLedger.ZERO, VIEW)) { c, g -> c.indexing(g) }
            History(Random(seed), seed).run(tally, onDelta = { delta, context ->
                carrier = carrier.advance(delta)
                assertMatchesRebuild(carrier, tally, context)
            }) { delta -> delta.namedEdges() }
        }
        assertAll(
            { assertTrue(tally.indexesCompared > SEEDS * STEPS, "indexes compared: ${tally.indexesCompared}") },
            { assertTrue(tally.childrenCompared > SEEDS * STEPS, "children compared: ${tally.childrenCompared}") },
            { assertTrue(tally.classesCompared > SEEDS * STEPS / 2, "classes compared: ${tally.classesCompared}") },
        )
    }

    @Test
    fun anEqualLedgerThatIsNotTheCarriedValueReadsNothing() {
        val carrier = IndexedLedger.of(EntitlementLedger.ZERO, VIEW).indexing(ROOT)
        val equal = carrier.ledger.piece(EntitlementLedger.ZERO)
        assertAll(
            { assertTrue(equal == carrier.ledger && equal !== carrier.ledger, "the rig: an equal, distinct ledger") },
            { assertTrue(carrier.indexAt(ROOT, carrier.ledger) != null, "the carried ledger reads its index") },
            { assertNull(carrier.indexAt(ROOT, equal), "an equal ledger read the index") },
            { assertNull(carrier.indexAt(GroupId("a"), carrier.ledger), "an unindexed parent read an index") },
        )
    }

    /**
     * A record that diverges takes its edge out of the index it was in. The ledger then names no
     * parent for it, so the advance finds that index through the record the ledger held before the
     * delta. No random history here merges two records for one id, so this case is what pins it.
     */
    @Test
    fun aRecordThatDivergesLeavesTheIndexItWasIn() {
        val record = AttachmentRecord(AttachmentId("e1"), ROOT, GroupId("root/g0"), Weight.ONE)
        val prepared = EntitlementLedger.ZERO.piece(checkNotNull(EntitlementLedger.ZERO.prepare(record)).delta)
        val active = prepared.piece(checkNotNull(prepared.activate(record.id)).delta)
        val carrier = IndexedLedger.of(active, VIEW).indexing(ROOT)
        val rival = checkNotNull(EntitlementLedger.ZERO.prepare(record.copy(weight = Weight.of(2L)))).delta
        val next = carrier.advance(rival)
        val rebuilt = IndexedLedger.of(next.ledger, VIEW).indexing(ROOT)
        assertAll(
            { assertTrue(carrier.indexAt(ROOT, carrier.ledger)?.get(record.id) != null, "the rig: the edge was indexed") },
            { assertNull(next.ledger.record(record.id), "the rig: two records for one id diverge") },
            { assertNull(next.indexAt(ROOT, next.ledger)?.get(record.id), "a diverged edge stayed in its index") },
            { assertEquals(rebuilt.indexAt(ROOT, rebuilt.ledger)?.children(), next.indexAt(ROOT, next.ledger)?.children(), "against a rebuild") },
            {
                // The demand view is asked only about an edge whose record is whole (#3859 review, finding 6).
                val summary = checkNotNull(next.ledger.edge(record.id)) { "the rig: a diverged edge keeps its summary" }
                assertNull(policyEdgeOf(next.ledger, summary, { fail("the demand of a diverged edge was asked") }, Int128.ZERO))
            },
        )
    }

    private fun assertMatchesRebuild(carrier: IndexedLedger, tally: Tally, context: String) {
        val rebuilt = GROUPS.fold(IndexedLedger.of(carrier.ledger, VIEW)) { c, g -> c.indexing(g) }
        for (g in GROUPS) {
            val at = "$context, parent ${g.value}"
            val kept = checkNotNull(carrier.indexAt(g, carrier.ledger)) { "$at: no index" }
            val fresh = checkNotNull(rebuilt.indexAt(g, rebuilt.ledger)) { "$at: no rebuilt index" }
            assertEquals(emptyList(), kept.checkInvariants(), "$at: index invariants")
            assertEquals(fresh.children(), kept.children(), "$at: children")
            assertEquals(fresh.classes.map { it.weight }, kept.classes.map { it.weight }, "$at: classes")
            for ((k, f) in kept.classes.zip(fresh.classes)) {
                assertEquals(emptyList(), k.tree.checkInvariants(), "$at, class ${k.weight}: invariants")
                assertEquals(f.tree.sums, k.tree.sums, "$at, class ${k.weight}: sums")
                tally.classesCompared++
            }
            tally.indexesCompared++
            tally.childrenCompared += kept.size
        }
    }

    private fun ParentIndex.children(): List<IndexedChild> =
        classes.flatMap { c -> c.tree.entries().map { IndexedChild(c.weight, it) } }.sortedBy { it.id }

    private class Tally {
        var deltas = 0
        var seats = 0
        var merges = 0
        var edgesMoved = 0
        var indexesCompared = 0
        var childrenCompared = 0
        var classesCompared = 0
    }

    /** What one edge reads as: everything [IndexedLedger] builds a child from. */
    private data class EdgeReads(
        val record: AttachmentRecord?,
        val lifecycle: Lifecycle?,
        val summary: EdgeSummary?,
        val gauge: Gauge?,
        val baseIssued: Long,
    )

    private class History(private val random: Random, private val seed: Int) {
        private val states = MutableList(2) { EntitlementLedger.ZERO }
        private val edges = ArrayList<AttachmentId>()
        private var nextEdge = 0
        private var nextMint = 0

        fun run(tally: Tally, onDelta: (EntitlementLedger, String) -> Unit = { _, _ -> }, naming: (EntitlementLedger) -> Set<AttachmentId>) {
            repeat(STEPS) { step ->
                val i = random.nextInt(2)
                val me = REPLICAS[i]
                val delta: EntitlementLedger? = when (random.nextInt(12)) {
                    0 -> states[i].mint(MintId("m${seed}_${nextMint++}"), ROOT, me, random.nextLong(5L, 40L)).delta
                    1, 2 -> states[i].prepare(newRecord())?.delta
                    3, 4 -> edge()?.let { states[i].activate(it)?.delta }
                    5, 6 -> edge()?.let { states[i].delegate(me, it, random.nextLong(1L, 4L))?.delta }
                    7 -> edge()?.let { states[i].release(me, it, random.nextLong(1L, 3L))?.delta }
                    8 -> edge()?.takeIf { states[i].gauge(it) == null }?.let {
                        states[i].seatAtWide(it, Int128.of(random.nextLong(0L, 2_000L)))?.delta
                    }?.also { tally.seats++ }
                    9 -> edge()?.let { (if (random.nextBoolean()) states[i].close(it) else states[i].retire(it))?.delta }
                    10 -> states[1 - i].also { tally.merges++ }
                    else -> edge()?.let { EntitlementLedger.of(returned = mapOf(it to GCounter.of(me to random.nextLong(1L, 3L)))) }
                }
                if (delta == null || i != 0) {
                    if (delta != null) states[i] = states[i].piece(delta)
                    return@repeat
                }
                val context = "seed $seed, step $step"
                val before = states[0]
                val after = before.piece(delta)
                val named = naming(delta)
                for (e in (before.namedEdges() + after.namedEdges()).sorted()) {
                    val was = reads(before, e)
                    val now = reads(after, e)
                    if (was == now) continue
                    tally.edgesMoved++
                    val what = listOfNotNull(
                        "record".takeIf { was.record != now.record },
                        "lifecycle".takeIf { was.lifecycle != now.lifecycle },
                        "summary".takeIf { was.summary != now.summary },
                        "gauge".takeIf { was.gauge != now.gauge },
                        "base issuance".takeIf { was.baseIssued != now.baseIssued },
                    )
                    assertTrue(e in named, "$context: the delta moved ${e.value}'s $what without naming it")
                }
                tally.deltas++
                onDelta(delta, context)
                states[0] = after
            }
        }

        private fun reads(l: EntitlementLedger, e: AttachmentId) =
            EdgeReads(l.record(e), l.lifecycle(e), l.edge(e), l.gauge(e), l.baseIssuance(e))

        private fun edge(): AttachmentId? = if (edges.isEmpty()) null else edges[random.nextInt(edges.size)]

        private fun newRecord(): AttachmentRecord {
            val id = AttachmentId("e${nextEdge++}")
            edges += id
            val parent = GROUPS[random.nextInt(GROUPS.size)]
            val child = GroupId("${parent.value}/g${random.nextInt(4)}")
            return AttachmentRecord(id, parent, child, Weight.of(random.nextLong(1L, 4L)))
        }
    }

    private object View : ChildView {
        override fun offsetTicks(id: AttachmentId): Int128 = Int128.of(id.value.last().digitToInt().toLong())

        override fun asking(id: AttachmentId): Boolean = id.value.last().digitToInt() % 2 == 0
    }

    private companion object {
        const val SEEDS = 16
        const val STEPS = 200
        val ROOT = GroupId("root")
        val GROUPS: List<GroupId> = listOf("root", "root/g0", "root/g1", "root/g2").map(::GroupId)
        val REPLICAS: List<ReplicaId> = listOf("R0", "R1").map(::ReplicaId)
        val VIEW: ChildView = View
    }
}
