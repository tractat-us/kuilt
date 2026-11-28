package us.tractat.kuilt.heddle

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Each of [ShareLine]'s fractions on both bases (#3799): owed among siblings,
 * [ShareLine.shareAmongSiblings], beside [ShareLine.had], and had of the whole pool,
 * [ShareLine.hadOfPool], beside [ShareLine.share].
 *
 * The properties run over [ShareLineHistories]' random trees, three levels deep at most, with
 * unequal fractional weights and unequal service, and parents of up to three competing children.
 * Each property counts the rows that could have told a wrong read from a right one, and requires
 * enough of them: a parent's level must be below the root, so owed-among-siblings is not `share`,
 * and a lineage two levels long, so had-of-pool is not `had`.
 */
class ShareLineBasisTest {

    /**
     * At every competing parent, a child's owed fraction among its siblings is its weight over
     * theirs, counted from the ledger's records, not from the line; it is the level's factor of
     * [ShareLine.share]; and the siblings' add up to `1`.
     */
    @Test
    fun owedAmongSiblingsIsTheWeightsPartAtTheParent() {
        var rows = 0
        var belowRoot = 0
        var wide = 0
        var unequal = 0
        forEachLine { asked ->
            val line = asked.line
            for (parent in asked.parents) {
                val records = asked.competingBeneath(parent)
                if (records.isEmpty() || line.lag(records.first().child) == null) continue
                val weights = records.map { Rational.of(it.weight.numerator, it.weight.denominator) }
                val total = ShareLineHistories.sum(weights)
                val owed = records.map { checkNotNull(line.shareAmongSiblings(it.child)) { "${it.child.value} reads a lag" } }
                for ((i, record) in records.withIndex()) {
                    assertAll(
                        { assertEquals(weights[i] / total, owed[i], "${record.child.value} beneath ${parent.value}: w / Σw") },
                        { assertEquals(line.share(record.child), owed[i] * line.share(parent), "${record.child.value}: the level's factor of share") },
                    )
                    rows++
                    if (parent != asked.h.root) belowRoot++
                }
                assertEquals(Rational.ONE, ShareLineHistories.sum(owed), "the owed fractions beneath ${parent.value}")
                if (records.size >= 3) wide++
                if (weights.distinct().size > 1) unequal++
            }
        }
        println("SHARELINE-BASIS owed rows=$rows belowRoot=$belowRoot wide=$wide unequal=$unequal")
        assertAll(
            { assertTrue(rows >= 2_000, "rows checked: $rows") },
            { assertTrue(belowRoot >= 500, "rows beneath a parent other than the root: $belowRoot") },
            { assertTrue(wide >= 200, "parents with three or more competing children: $wide") },
            { assertTrue(unequal >= 500, "parents whose children's weights differ: $unequal") },
        )
    }

    /**
     * The identity [ShareLine.had] states, from the line's public reads alone, with the owed
     * fraction read rather than derived: `lag = shareAmongSiblings · (N + F) − committed − forgiven`.
     */
    @Test
    fun theIdentityReadsFromPublicReadsAlone() {
        var rows = 0
        var forgivenRows = 0
        var offShare = 0
        forEachLine { asked ->
            val line = asked.line
            for (parent in asked.parents) {
                val kids = asked.competingBeneath(parent).map { it.child }
                if (kids.isEmpty() || line.lag(kids.first()) == null) continue
                val committed = kids.map { checkNotNull(line.committed(it)) }
                val forgiven = kids.map { checkNotNull(line.forgiven(it)) }
                val n = ShareLineHistories.sum(committed)
                val f = ShareLineHistories.sum(forgiven)
                for ((i, kid) in kids.withIndex()) {
                    val owed = checkNotNull(line.shareAmongSiblings(kid))
                    assertEquals(owed * (n + f) - committed[i] - forgiven[i], line.lag(kid), "${kid.value} beneath ${parent.value}")
                    rows++
                    if (forgiven[i] > Rational.ZERO) forgivenRows++
                    if (n != Rational.ZERO && line.had(kid) != owed) offShare++
                }
            }
        }
        println("SHARELINE-BASIS identity rows=$rows forgiven=$forgivenRows offShare=$offShare")
        assertAll(
            { assertTrue(rows >= 2_000, "rows checked: $rows") },
            { assertTrue(forgivenRows >= 500, "rows with something forgiven: $forgivenRows") },
            { assertTrue(offShare >= 500, "rows whose had is not what they are owed: $offShare") },
        )
    }

    /**
     * Had of the pool is the level's [ShareLine.had] times the parent's had of the pool, down to a
     * root that reads `1` once its children have had anything; a competing parent's children's add
     * up to its own wherever they have had anything between them; and no child reads more than its
     * parent.
     */
    @Test
    fun hadOfPoolIsTheProductOfHadsDownTheLineage() {
        var rows = 0
        var deep = 0
        var summed = 0
        var nothingHad = 0
        var rootOne = 0
        var rootZero = 0
        forEachLine { asked ->
            val line = asked.line
            val root = asked.h.root
            val rootKids = asked.competingBeneath(root).map { it.child }
            val rootN = ShareLineHistories.sum(rootKids.mapNotNull { line.committed(it) })
            val rootHad = line.hadOfPool(root)
            when {
                rootKids.isEmpty() -> assertNull(rootHad, "nothing competes")
                rootN == Rational.ZERO -> assertEquals(Rational.ZERO, rootHad, "the root's children had nothing").also { rootZero++ }
                else -> assertEquals(Rational.ONE, rootHad, "the root's children had something").also { rootOne++ }
            }
            for (g in asked.competing.sorted()) {
                if (g == root) continue
                val parent = parentOf(asked.ledger, g)
                val had = line.had(g)
                val parentHad = line.hadOfPool(parent)
                val expected = if (had == null || parentHad == null) null else had * parentHad
                assertEquals(expected, line.hadOfPool(g), "${g.value} beneath ${parent.value}")
                if (expected == null) continue
                val above = checkNotNull(parentHad)
                assertTrue(expected <= above, "${g.value} reads $expected, past its parent's $above")
                rows++
                if (parent != root && above != Rational.ONE && above != Rational.ZERO && had != Rational.ZERO) deep++
            }
            for (parent in asked.parents) {
                val kids = asked.competingBeneath(parent).map { it.child }
                val pooled = kids.map { line.hadOfPool(it) }
                if (pooled.any { it == null }) continue
                val n = ShareLineHistories.sum(kids.map { checkNotNull(line.committed(it)) })
                if (n == Rational.ZERO) {
                    assertTrue(pooled.all { it == Rational.ZERO }, "${parent.value}'s children had nothing")
                    nothingHad++
                } else {
                    assertEquals(line.hadOfPool(parent), ShareLineHistories.sum(pooled.map { checkNotNull(it) }), "the hads of the pool beneath ${parent.value}")
                    if (kids.size >= 2) summed++
                }
            }
        }
        println("SHARELINE-BASIS hadOfPool rows=$rows deep=$deep summed=$summed nothingHad=$nothingHad rootOne=$rootOne rootZero=$rootZero")
        assertAll(
            { assertTrue(rows >= 2_000, "rows checked: $rows") },
            { assertTrue(deep >= 500, "rows whose parent's had of the pool is a proper fraction: $deep") },
            { assertTrue(summed >= 500, "parents whose children's hads of the pool were summed: $summed") },
            { assertTrue(nothingHad >= 1, "parents whose children had nothing: $nothingHad") },
            { assertTrue(rootOne >= 100, "lines whose root reads 1: $rootOne") },
            { assertTrue(rootZero >= 1, "lines whose root reads 0: $rootZero") },
        )
    }

    /**
     * Over every group a ledger names and the root: owed among siblings is `null` exactly where
     * [ShareLine.lag] is, and had of the pool exactly where the group does not compete or some
     * level of its lineage reads no [ShareLine.had].
     */
    @Test
    fun bothAreNullExactlyWhereTheirLevelsAre() {
        var reading = 0
        var silent = 0
        forEachLine { asked ->
            val line = asked.line
            val root = asked.h.root
            for (g in (groupsOf(asked.ledger) + root).distinct()) {
                assertEquals(line.lag(g) == null, line.shareAmongSiblings(g) == null, "${g.value}'s owed among siblings")
                if (g == root) continue
                val lineageReads = g in asked.competing && generateSequence(g) { at -> if (at == root) null else parentOf(asked.ledger, at) }
                    .takeWhile { it != root }
                    .all { line.had(it) != null }
                assertEquals(!lineageReads, line.hadOfPool(g) == null, "${g.value}'s had of the pool")
                if (lineageReads) reading++ else silent++
            }
        }
        assertAll(
            { assertTrue(reading >= 2_000, "rows that read: $reading") },
            { assertTrue(silent >= 500, "rows that do not: $silent") },
        )
    }

    /**
     * A parent whose children's weights fail the weight budget gives its children no owed fraction
     * and no had of the pool, and every group beneath them no had of the pool either, though their
     * own level reads. The grandchild's own `had` is `0` there, so a read that took a `0` anywhere
     * on the lineage for the answer would read `0` instead of `null`.
     */
    @Test
    fun aRefusedStepNullsHadOfPoolForEveryGroupBeneathIt() {
        val root = GroupId("root")
        val p = GroupId("p")
        val x = GroupId("x")
        val a = GroupId("a")
        val b = GroupId("b")
        val a1 = GroupId("a1")
        val a2 = GroupId("a2")
        val ledger = shapedLedger(
            root,
            listOf(
                edgeOf(root, p), edgeOf(root, x),
                AttachmentRecord(AttachmentId("p>a"), p, a, Weight.of(1L, 30_721L)),
                AttachmentRecord(AttachmentId("p>b"), p, b, Weight.of(1L, 30_722L)),
                edgeOf(a, a1), edgeOf(a, a2, weight = 2L),
            ),
        )
        val line = engineOver(ledger, root, supply = 0).shareLine(setOf(a1, a2, b, x))
        assertAll(
            { assertTrue(!weightsFitTheBudget(listOf(Weight.of(1L, 30_721L), Weight.of(1L, 30_722L))), "the rig: p's weights fail the budget") },
            { assertNull(line.lag(a), "the rig: p's step is refused") },
            { assertEquals(Rational.ZERO, line.had(a1), "the rig: a1's own level reads, and reads 0") },
            { assertNull(line.shareAmongSiblings(a)) },
            { assertNull(line.shareAmongSiblings(b)) },
            { assertNull(line.hadOfPool(a)) },
            { assertNull(line.hadOfPool(b)) },
            { assertNull(line.hadOfPool(a1), "beneath the refused step") },
            { assertNull(line.hadOfPool(a2), "beneath the refused step") },
            { assertEquals(Rational.of(1L, 3L), line.shareAmongSiblings(a1), "a1's own level still reads") },
            { assertEquals(Rational.of(1L, 2L), line.shareAmongSiblings(p), "the root's level still reads") },
            { assertEquals(Rational.ZERO, line.hadOfPool(p), "nothing was had beneath the root") },
            { assertEquals(Rational.ZERO, line.hadOfPool(root)) },
            { assertEquals(Rational.of(30_722L, 2L * 61_443L), line.share(a), "the pool's owed fraction still reads") },
        )
    }

    /** A root whose own step is refused reads no had of the pool, though its share is `1`. */
    @Test
    fun aRootWhoseStepIsRefusedReadsNull() {
        val root = GroupId("root")
        val p = GroupId("p")
        val q = GroupId("q")
        val ledger = shapedLedger(
            root,
            listOf(
                AttachmentRecord(AttachmentId("root>p"), root, p, Weight.of(1L, 30_721L)),
                AttachmentRecord(AttachmentId("root>q"), root, q, Weight.of(1L, 30_722L)),
            ),
        )
        val line = engineOver(ledger, root, supply = 0).shareLine(setOf(p, q))
        assertAll(
            { assertEquals(Rational.ONE, line.share(root), "the rig: something competes") },
            { assertNull(line.lag(p), "the rig: the root's step is refused") },
            { assertNull(line.hadOfPool(root)) },
            { assertNull(line.hadOfPool(p)) },
            { assertNull(line.shareAmongSiblings(q)) },
        )
    }

    /** The root reads `0` before anything is had, `1` after, and `null` when nothing competes. */
    @Test
    fun theRootReadsOneZeroOrNull() {
        val tree = draft("pool") {
            lane("web")
            lane("ops", Weight.of(3))
        }
        val pool = tree.groupId()
        val waiting = setOf(tree.groupId("web"), tree.groupId("ops"))
        val h = LocalHeddle.bootWhole(tree, LocalPolicy(defaultReservation = 1L), epoch = 0L).also { it.reconcileCapacity(1L) }
        val before = h.shareLine(waiting)
        h.lease(waiting)
        assertAll(
            { assertEquals(Rational.ZERO, before.hadOfPool(pool)) },
            { assertEquals(Rational.ONE, h.shareLine(waiting).hadOfPool(pool)) },
            { assertNull(h.shareLine(emptySet()).hadOfPool(pool)) },
            { assertNull(before.shareAmongSiblings(pool)) },
        )
    }

    /**
     * The shape of the complaint #3799 was filed on, three levels deep beneath siblings of unequal
     * weight: web is owed 12% of the pool and has had 67% beside its siblings, which reads as far
     * ahead. On either one basis it is close: owed 60% and had 67% among its siblings, owed 12% and
     * had 15% of the pool.
     */
    @Test
    fun aRowThatLooksFarAheadAcrossBasesIsCloseOnEach() {
        val tree = draft("pool") {
            group("team") {
                lane("web", Weight.of(3))
                lane("mobile")
                lane("docs")
            }
            lane("ops", Weight.of(4))
        }
        val web = tree.groupId("team", "web")
        val mobile = tree.groupId("team", "mobile")
        val docs = tree.groupId("team", "docs")
        val ops = tree.groupId("ops")
        val all = setOf(web, mobile, docs, ops)
        val h = LocalHeddle.bootWhole(tree, LocalPolicy(defaultReservation = 1L), epoch = 0L).also { it.reconcileCapacity(26L) }
        repeat(4) { h.lease(setOf(web)) }
        h.lease(setOf(mobile))
        h.lease(setOf(docs))
        repeat(20) { h.lease(setOf(ops)) }
        val line = h.shareLine(all)
        val share = line.share(web)
        val had = assertNotNull(line.had(web))
        val owed = assertNotNull(line.shareAmongSiblings(web))
        val pooled = assertNotNull(line.hadOfPool(web))
        assertAll(
            { assertEquals(Rational.of(3L, 25L), share) },
            { assertEquals(Rational.of(2L, 3L), had) },
            { assertEquals(Rational.of(3L, 5L), owed) },
            { assertEquals(Rational.of(2L, 13L), pooled) },
            { assertTrue(had - share > Rational.of(1L, 2L), "across bases: $share beside $had") },
            { assertTrue(had - owed < Rational.of(1L, 10L), "among siblings: $owed beside $had") },
            { assertTrue(pooled - share < Rational.of(1L, 20L), "of the pool: $share beside $pooled") },
        )
    }

    /**
     * Why had of the pool is not folded with [Rational.times]: `n/2³⁵ · n/2³⁵ · 2⁶²/n²` is `1/256`,
     * but the first two alone are `n²/2⁷⁰`, whose denominator leaves `Long`. Cancelling every
     * numerator against every denominator first reaches the answer.
     */
    @Test
    fun theProductFitsWhereAPairwiseFoldDoesNot() {
        val n = (1L shl 31) + 1
        val fractions = listOf(longArrayOf(n, 1L shl 35), longArrayOf(n, 1L shl 35), longArrayOf(1L shl 62, n * n))
        assertAll(
            { assertTrue(n * n > 1L shl 62, "the rig: 2⁶²/n² is below 1, as every had is") },
            { assertEquals(Rational.of(1L, 256L), ShareLine.productOf(fractions)) },
            { assertFailsWith<ArithmeticException> { fractions.map { Rational.of(it[0], it[1]) }.reduce(Rational::times) } },
        )
    }

    // ── Fixtures ────────────────────────────────────────────────────────────────────────────────

    private fun forEachLine(check: (ShareLineHistories.Asked) -> Unit) = ShareLineHistories.forEachLine(salt = 3_799, check)

    /** The parent [group] hangs from by the last edge of its lineage. */
    private fun parentOf(ledger: EntitlementLedger, group: GroupId): GroupId {
        val edge = checkNotNull(ledger.lineageOf(group)?.lastOrNull()) { "${group.value} has no lineage" }
        return checkNotNull(ledger.record(edge)) { "lineage edge ${edge.value} has no record" }.parent
    }
}
