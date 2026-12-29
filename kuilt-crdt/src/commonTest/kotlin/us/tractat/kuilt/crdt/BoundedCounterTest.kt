package us.tractat.kuilt.crdt

import kotlinx.serialization.json.Json
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// not wire vectors: made up for a test, or broken on purpose

class BoundedCounterTest {

    private val a = ReplicaId("A")
    private val b = ReplicaId("B")

    private fun apply(state: BoundedCounter, patch: Patch<BoundedCounter>): BoundedCounter =
        state.piece(patch)

    @Test
    fun initSetsPerReplicaQuotas() {
        val bc = BoundedCounter.init(mapOf(a to 5L, b to 5L))
        assertEquals(10L, bc.totalBudget)
        assertEquals(0L, bc.totalSpent)
        assertEquals(5L, bc.quota(a))
        assertEquals(5L, bc.quota(b))
        // unknown replica has zero quota — not negative
        assertEquals(0L, bc.quota(ReplicaId("nobody")))
    }

    @Test
    fun initRejectsNegativeQuota() {
        assertFailsWith<IllegalArgumentException> { BoundedCounter.init(mapOf(a to -1L)) }
    }

    @Test
    fun trySpendWithinQuotaProducesADeltaThatDebitsTheReplica() {
        val bc = BoundedCounter.init(mapOf(a to 5L))
        val delta = bc.trySpend(a, 3L)
        assertNotNull(delta)
        val next = apply(bc, delta)
        assertEquals(2L, next.quota(a))
        assertEquals(3L, next.totalSpent)
        assertEquals(2L, next.totalBudget) // 5 received - 3 spent
    }

    @Test
    fun trySpendOverQuotaIsDenied() {
        val bc = BoundedCounter.init(mapOf(a to 5L))
        assertNull(bc.trySpend(a, 6L))
        // and the state is unchanged
        assertEquals(5L, bc.quota(a))
        assertEquals(0L, bc.totalSpent)
    }

    @Test
    fun trySpendMustBePositive() {
        val bc = BoundedCounter.init(mapOf(a to 5L))
        assertFailsWith<IllegalArgumentException> { bc.trySpend(a, 0L) }
    }

    @Test
    fun trySpendDefaultsToOne() {
        val bc = BoundedCounter.init(mapOf(a to 5L))
        val delta = bc.trySpend(a)
        assertNotNull(delta)
        assertEquals(4L, apply(bc, delta).quota(a))
    }

    @Test
    fun reproducesTheSlideOnePnCounterBug_butDeniesInstead() {
        // Budget 10 split 5/5. With a plain PN-counter, two independent 7-spends
        // would converge to a balance of -4. With BoundedCounter, each 7-spend
        // is denied at its own replica — invariant held.
        val start = BoundedCounter.init(mapOf(a to 5L, b to 5L))
        val aliceBranch = start  // alice's local view
        val bobBranch = start    // bob's local view
        assertNull(aliceBranch.trySpend(a, 7L))   // denied — only 5 quota
        assertNull(bobBranch.trySpend(b, 7L))     // denied — only 5 quota
        // (No deltas → state unchanged; merge is trivial; total spent stays 0.)
    }

    @Test
    fun bothPeersSpendingTheirFullQuotaConvergesToZeroBalanceNotOverdraw() {
        val start = BoundedCounter.init(mapOf(a to 5L, b to 5L))
        val alicePatch = start.trySpend(a, 5L)!!
        val bobPatch = start.trySpend(b, 5L)!!
        // merge order doesn't matter — laws guarantee that
        val merged = apply(start, alicePatch).piece(apply(start, bobPatch))
        assertEquals(10L, merged.totalSpent)
        assertEquals(0L, merged.totalBudget)
        // and any further spend on either is denied
        assertNull(merged.trySpend(a, 1L))
        assertNull(merged.trySpend(b, 1L))
    }

    @Test
    fun transferMovesQuotaFromSenderToReceiver() {
        val bc = BoundedCounter.init(mapOf(a to 5L, b to 5L))
        val delta = bc.transfer(from = a, to = b, amount = 3L)
        assertNotNull(delta)
        val next = apply(bc, delta)
        assertEquals(2L, next.quota(a)) // 5 - 3
        assertEquals(8L, next.quota(b)) // 5 + 3
        assertEquals(10L, next.totalBudget) // unchanged — it's just redistribution
        assertEquals(0L, next.totalSpent)   // transfers do not bump spent
    }

    @Test
    fun transferOverSenderQuotaIsDenied() {
        val bc = BoundedCounter.init(mapOf(a to 5L))
        assertNull(bc.transfer(from = a, to = b, amount = 6L))
    }

    @Test
    fun transferToSelfIsRejected() {
        val bc = BoundedCounter.init(mapOf(a to 5L))
        assertFailsWith<IllegalArgumentException> { bc.transfer(from = a, to = a, amount = 1L) }
    }

    @Test
    fun transferMustBePositive() {
        val bc = BoundedCounter.init(mapOf(a to 5L))
        assertFailsWith<IllegalArgumentException> { bc.transfer(from = a, to = b, amount = 0L) }
    }

    @Test
    fun afterTransferTheAccountingMatches() {
        val bc = BoundedCounter.init(mapOf(a to 5L, b to 5L))
        val transferred = apply(bc, bc.transfer(a, b, 3L)!!)
        val final = apply(transferred, transferred.trySpend(b, 8L)!!)
        assertEquals(2L, final.quota(a))
        assertEquals(0L, final.quota(b))
        assertEquals(8L, final.totalSpent)  // only consumption; transfers conserved
        assertEquals(2L, final.totalBudget) // 10 initial - 8 spent
    }

    @Test
    fun mergeIsTheProductOfTheTwoGCounters() {
        // Two replicas applied each its own spend; merging combines via elementwise max
        val start = BoundedCounter.init(mapOf(a to 5L, b to 5L))
        val aliceLocal = apply(start, start.trySpend(a, 2L)!!)
        val bobLocal = apply(start, start.trySpend(b, 3L)!!)
        val merged = aliceLocal.piece(bobLocal)
        assertEquals(3L, merged.quota(a)) // 5-2
        assertEquals(2L, merged.quota(b)) // 5-3
        assertEquals(5L, merged.totalSpent)
    }

    @Test
    fun roundTripsThroughJson() {
        val bc = apply(
            BoundedCounter.init(mapOf(a to 5L, b to 5L)),
            BoundedCounter.init(mapOf(a to 5L, b to 5L)).trySpend(a, 2L)!!,
        )
        val encoded = Json.encodeToString(BoundedCounter.serializer(), bc)
        assertEquals(bc, Json.decodeFromString(BoundedCounter.serializer(), encoded))
    }

    @Test
    fun concurrentMultiDonorTransfersConverge() {
        // Alice and Charles each hold 5 quota; both concurrently transfer 3 to Bob.
        // The 2D matrix preserves both transfers — Bob ends with 6 new quota; donors keep 2 each.
        // The 1D model (received: GCounter) collides on `received[bob]` and silently loses one transfer.
        val a = ReplicaId("A"); val c = ReplicaId("C"); val b = ReplicaId("B")
        val start = BoundedCounter.init(mapOf(a to 5L, c to 5L))

        val aliceBranch = start.piece(start.transfer(from = a, to = b, amount = 3L)!!)
        val charlesBranch = start.piece(start.transfer(from = c, to = b, amount = 3L)!!)
        val merged = aliceBranch.piece(charlesBranch)

        assertEquals(6L, merged.quota(b))           // both 3-transfers survived
        assertEquals(2L, merged.quota(a))
        assertEquals(2L, merged.quota(c))
        assertEquals(10L, merged.totalBudget)       // 10 initial, 0 spent — transfers conserved
        assertEquals(0L, merged.totalSpent)         // no consumption yet
    }

    // ── Overflow (#3318) ─────────────────────────────────────────────────────────────────────

    /**
     * Quotas that add up to one past [Long.MAX_VALUE]: the budget does not fit and is refused,
     * the counter still prints, and once one unit is spent the budget is answered exactly, so
     * it is formed from the exact totals rather than by subtracting two checked ones.
     */
    @Test
    fun aBudgetPastLongMaxValueIsRefusedYetPrintsAndIsExactOnceItFits() {
        val bc = BoundedCounter.init(mapOf(a to Long.MAX_VALUE, b to 1L))
        val spentOne = apply(bc, assertNotNull(bc.trySpend(b, 1L)))
        assertAll(
            { assertFailsWith<ArithmeticException> { bc.totalBudget } },
            { assertTrue("budget=9223372036854775808" in bc.toString(), bc.toString()) },
            { assertEquals(Long.MAX_VALUE, spentOne.totalBudget) },
        )
    }

    // ── Quota past Long.MAX_VALUE (#3343) ────────────────────────────────────────────────────

    /**
     * Two donors hand C transfers that add up to one past [Long.MAX_VALUE]. C's quota does not fit
     * and is refused rather than wrapped, and C can still spend and transfer out of it: those
     * compare against the exact quota. Before the fix the quota wrapped to [Long.MIN_VALUE], so C
     * was refused every spend.
     */
    @Test
    fun aQuotaReceivedPastLongMaxValueIsRefusedYetStillSpendsAndTransfers() {
        val c = ReplicaId("C")
        val bc = receivedPastLongMax(c)
        assertAll(
            { assertEquals(0L, bc.quota(a), "the rig: A gave all of its quota to C") },
            { assertEquals(0L, bc.quota(b), "the rig: B gave all of its quota to C") },
            { assertFailsWith<ArithmeticException> { bc.quota(c) } },
            { assertNotNull(bc.trySpend(c, Long.MAX_VALUE), "C holds 2^63, so it can spend Long.MAX_VALUE") },
            { assertNotNull(bc.transfer(c, a, 1L), "C holds 2^63, so it can give 1 back") },
        )
    }

    /** [BoundedCounter.quotaOrNull] answers what [BoundedCounter.quota] answers, and `null` where it throws. */
    @Test
    fun quotaOrNullIsNullExactlyWhereQuotaThrows() {
        val c = ReplicaId("C")
        val bc = receivedPastLongMax(c)
        val gaveOneBack = apply(bc, assertNotNull(bc.transfer(c, a, 1L)))
        assertAll(
            { assertEquals(0L, bc.quotaOrNull(a)) },
            { assertNull(bc.quotaOrNull(c), "C holds 2^63") },
            { assertEquals(Long.MAX_VALUE, gaveOneBack.quotaOrNull(c), "one less than 2^63 fits") },
            { assertEquals(gaveOneBack.quota(c), gaveOneBack.quotaOrNull(c)) },
        )
    }

    /**
     * The fair share divides the bound, every seed, exactly: answered when the bound and the remaining
     * budget are both past [Long.MAX_VALUE], `null` only when the share itself is.
     */
    @Test
    fun fairShareOrNullDividesTheWholeBoundExactly() {
        val c = ReplicaId("C")
        val received = receivedPastLongMax(c)
        val spent = apply(received, assertNotNull(received.trySpend(c, 3L)))
        val twoFull = BoundedCounter.init(mapOf(a to Long.MAX_VALUE, b to Long.MAX_VALUE))
        assertAll(
            { assertFailsWith<ArithmeticException>("the rig: the remaining budget is 2^63") { received.totalBudget } },
            { assertEquals(3_074_457_345_618_258_602L, received.fairShareOrNull(3), "floor(2^63 / 3)") },
            { assertEquals(3_074_457_345_618_258_602L, spent.fairShareOrNull(3), "spending leaves the bound alone") },
            { assertEquals(Long.MAX_VALUE, twoFull.fairShareOrNull(2), "a bound of 2·MAX over two") },
            { assertNull(twoFull.fairShareOrNull(1), "2·MAX for one party does not fit") },
            { assertFailsWith<IllegalArgumentException> { twoFull.fairShareOrNull(0) } },
        )
    }

    /**
     * C, holding one past [Long.MAX_VALUE], gives it all away to D and E. Its transfers out add up
     * past [Long.MAX_VALUE] too, and its quota is exactly 0 again.
     */
    @Test
    fun aQuotaWhoseTransfersOutAddUpPastLongMaxValueIsExact() {
        val c = ReplicaId("C")
        val d = ReplicaId("D")
        val e = ReplicaId("E")
        val received = receivedPastLongMax(c)
        val toD = apply(received, assertNotNull(received.transfer(c, d, Long.MAX_VALUE)))
        val toE = apply(toD, assertNotNull(toD.transfer(c, e, 1L)))
        assertAll(
            { assertEquals(0L, toE.quota(c)) },
            { assertEquals(Long.MAX_VALUE, toE.quota(d)) },
            { assertEquals(1L, toE.quota(e)) },
        )
    }

    /** A gives C [Long.MAX_VALUE] and B gives C 1, so C has received 2⁶³ from two donors. */
    private fun receivedPastLongMax(c: ReplicaId): BoundedCounter {
        val seeded = BoundedCounter.init(mapOf(a to Long.MAX_VALUE, b to 1L))
        val fromA = apply(seeded, assertNotNull(seeded.transfer(a, c, Long.MAX_VALUE)))
        return apply(fromA, assertNotNull(fromA.transfer(b, c, 1L)))
    }
}
