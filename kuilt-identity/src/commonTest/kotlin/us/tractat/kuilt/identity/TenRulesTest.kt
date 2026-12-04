package us.tractat.kuilt.identity

import us.tractat.kuilt.identity.Committed.Role
import us.tractat.kuilt.identity.Rank.Ordinary
import us.tractat.kuilt.identity.Rank.Trusted
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private typealias S = RuleStatement<Int, Int>

// Keys. The notation follows the plan's counterexamples: O the inception key, T a trusted key that
// may be stolen, RM a recovery method, W a witness.
private const val O = 1
private const val T = 2
private const val A = 3
private const val B = 4
private const val C = 5
private const val X = 6
private const val Y = 7
private const val L = 8
private const val L2 = 9
private const val P = 10
private const val Q = 11
private const val N = 12
private const val Z = 13
private const val D = 14
private const val TAB = 15
private const val M = 16
private const val N2 = 17
private const val RMA = 19
private const val RM = 20
private const val RMX = 21
private const val W = 30
private const val W2 = 31
private const val GRACE = 100L

/**
 * Hand-built persona graphs over `Int` keys and hashes. Device-signed statements take their
 * signer's next dot and chain `prev` to its last statement unless [At] says otherwise; a context
 * is given as the statements it names, one entry each.
 */
internal class RuleGraph {
    private val all = mutableListOf<S>()
    private val heads = HashMap<Int, S>()
    private var nextHash = 100

    val statements: List<S> get() = all.toList()

    /** Sign at an explicit dot and `prev` without moving the signer's head: a fork or a broken chain. */
    class At(val seq: Long, val prev: Int?)

    fun valid(): Validity<Int, Int> = TenRules.valid(all)

    fun authorityContext(key: Int): List<Entry<Int, Int>> = TenRules.authorityContext(all, key)

    fun add(s: S): S = s.also { all += it }

    fun incept(first: Int, committed: Set<Committed<Int>> = emptySet(), graceWindowMillis: Long? = null): S =
        add(RuleStatement.Inception<Int, Int>(hash(), first, committed, graceWindowMillis)).also { heads[first] = it }

    fun endorse(by: Int, key: Int, rank: Rank = Trusted, ctx: List<S> = emptyList(), at: At? = null, entries: List<Entry<Int, Int>>? = null): S =
        device(by, ctx, at, entries) { h, c -> RuleStatement.Endorse(h, c, by, emptySet(), key, rank) }

    fun revoke(by: Int, key: Int, keep: Set<Int> = emptySet(), ctx: List<S> = emptyList(), at: At? = null, entries: List<Entry<Int, Int>>? = null): S =
        device(by, ctx, at, entries) { h, c -> RuleStatement.Revoke(h, c, by, emptySet(), key, keep) }

    fun amend(by: Int, coSigners: Set<Int> = emptySet(), added: Set<Committed<Int>> = emptySet(), removed: Set<Committed<Int>> = emptySet(), ctx: List<S> = emptyList()): S =
        device(by, ctx, null, null) { h, c -> RuleStatement.Amend(h, c, by, coSigners, added, removed) }

    fun retire(by: Int, ctx: List<S> = emptyList()): S =
        device(by, ctx, null, null) { h, c -> RuleStatement.Retire(h, c, by, emptySet()) }

    fun abandon(by: Int, amendment: S, ctx: List<S> = emptyList()): S =
        device(by, ctx, null, null) { h, c -> RuleStatement.Abandon(h, c, by, emptySet(), amendment.hash) }

    /** [reveals] is the device key behind [rm] when it is a passkey (#4066); null, the default, for a P-256 method. */
    fun endorseAsRecovery(rm: Int, key: Int, rank: Rank = Trusted, ctx: List<S> = emptyList(), reveals: Int? = null): S =
        add(RuleStatement.Endorse(hash(), recovery(ctx, reveals), rm, emptySet(), key, rank))

    fun revokeAsRecovery(rm: Int, key: Int, keep: Set<Int> = emptySet(), ctx: List<S> = emptyList(), reveals: Int? = null): S =
        add(RuleStatement.Revoke(hash(), recovery(ctx, reveals), rm, emptySet(), key, keep))

    fun amendAsRecovery(rm: Int, added: Set<Committed<Int>> = emptySet(), removed: Set<Committed<Int>> = emptySet(), ctx: List<S> = emptyList()): S =
        add(RuleStatement.Amend(hash(), recovery(ctx, reveals = null), rm, emptySet(), added, removed))

    /** A recovery-signed statement from [entries] as given, revealing [reveals]: the honest write's context, say. */
    fun recoverySigned(rm: Int, entries: List<Entry<Int, Int>>, reveals: Int?, make: (Int, RuleCausal<Int, Int>) -> S): S =
        add(make(hash(), RuleCausal.Recovery(entries, reveals)))

    fun receipt(witness: Int, of: S, seq: Long, time: Long): S =
        add(RuleStatement.Receipt(hash(), witness, of.hash, seq, time))

    private fun device(by: Int, ctx: List<S>, at: At?, entries: List<Entry<Int, Int>>?, make: (Int, RuleCausal<Int, Int>) -> S): S {
        val context = entries ?: ctx.map(::entryOf)
        if (at != null) return add(make(hash(), RuleCausal.Device(at.seq, at.prev, context)))
        val head = heads[by]
        val seq = head?.let { (it.causal as RuleCausal.Device<Int, Int>).seq + 1 } ?: 1L
        return add(make(hash(), RuleCausal.Device(seq, head?.hash, context))).also { heads[by] = it }
    }

    private fun recovery(ctx: List<S>, reveals: Int?): RuleCausal<Int, Int> = RuleCausal.Recovery(ctx.map(::entryOf), reveals)

    private fun hash(): Int = nextHash++

    companion object {
        fun entryOf(s: S): Entry<Int, Int> = when (val causal = s.causal) {
            is RuleCausal.Device -> Entry(s.proposer, causal.seq, s.hash)
            is RuleCausal.Recovery -> Entry(s.proposer, 0L, s.hash)
        }

        /** Sign again at [s]'s own dot, with its `prev`: a fork of [s]. */
        fun forkOf(s: S): At {
            val causal = s.causal as RuleCausal.Device<Int, Int>
            return At(causal.seq, causal.prev)
        }
    }
}

private fun recovery(key: Int) = Committed(key, Role.Recovery)
private fun witness(key: Int) = Committed(key, Role.Witness)

/** Rules 1–10 of the personas spec (§ Persona graph), each on a hand-built graph. */
class TenRulesTest {

    // ---- Rule 1: roots ----

    @Test
    fun inceptionKeyIsTheOnlyRootWithNoRecovery() {
        val g = RuleGraph()
        val inc = g.incept(O)
        g.endorse(by = Z, key = Y, ctx = listOf(inc)) // Z was never endorsed
        g.endorseAsRecovery(rm = RM, key = X, ctx = listOf(inc)) // RM was never committed
        val v = g.valid()
        assertAll(
            { assertEquals(mapOf(O to Trusted), v.keys, "only the inception key is a root") },
            { assertEquals(setOf(inc.hash), v.counted, "neither stray endorsement counts") },
        )
    }

    // ---- Rule 2: a statement counts when its signers meet its row in valid(context) ----

    @Test
    fun ordinaryKeyEndorsementDoesNotCount() {
        val g = RuleGraph()
        val inc = g.incept(O)
        val op = g.endorse(by = O, key = P, rank = Ordinary, ctx = listOf(inc))
        val pq = g.endorse(by = P, key = Q, ctx = listOf(op))
        val v = g.valid()
        assertAll(
            { assertEquals(mapOf(O to Trusted, P to Ordinary), v.keys) },
            { assertFalse(pq.hash in v.counted, "an ordinary key's endorsement does not count") },
        )
    }

    @Test
    fun revocationNamingAKeyItsContextNeverSawDoesNotCount() {
        // B:1 revokes A, and B:2 keeps A, from a context in which A was never endorsed.
        fun graph(keepingIt: Boolean): Pair<Validity<Int, Int>, S> {
            val g = RuleGraph()
            val inc = g.incept(O)
            val ob = g.endorse(by = O, key = B, ctx = listOf(inc))
            val blind = if (keepingIt) {
                g.revoke(by = B, key = O, keep = setOf(B, A), ctx = listOf(ob))
            } else {
                g.revoke(by = B, key = A, ctx = listOf(ob))
            }
            g.endorse(by = O, key = A, ctx = listOf(ob))
            return g.valid() to blind
        }
        val (revoking, revocation) = graph(keepingIt = false)
        val (keeping, keep) = graph(keepingIt = true)
        assertAll(
            { assertFalse(revocation.hash in revoking.counted) },
            { assertEquals(mapOf(O to Trusted, B to Trusted, A to Trusted), revoking.keys) },
            { assertFalse(keep.hash in keeping.counted) },
            { assertEquals(mapOf(O to Trusted, B to Trusted, A to Trusted), keeping.keys) },
        )
    }

    // ---- Rule 3: removal is permanent ----

    @Test
    fun revokedKeyNeverComesBack() {
        val g = RuleGraph()
        val inc = g.incept(O)
        val oa = g.endorse(by = O, key = A, ctx = listOf(inc))
        val ob = g.endorse(by = O, key = B, ctx = listOf(oa))
        val revA = g.revoke(by = O, key = A, ctx = listOf(ob))
        val again = g.endorse(by = O, key = A, ctx = listOf(revA))
        val byB = g.endorse(by = B, key = A, ctx = listOf(again))
        val v = g.valid()
        assertAll(
            { assertTrue(again.hash in v.counted && byB.hash in v.counted, "both second endorsements count") },
            { assertEquals(mapOf(O to Trusted, B to Trusted), v.keys, "and A stays removed") },
        )
    }

    // ---- Rule 4: keep spares edges, never makes roots ----

    @Test
    fun keepSparesTheFirstDevicesOtherEdges() {
        fun replaceFirstDevice(keep: Set<Int>): Validity<Int, Int> {
            val g = RuleGraph()
            val inc = g.incept(O)
            val oa = g.endorse(by = O, key = A, ctx = listOf(inc))
            val ob = g.endorse(by = O, key = B, rank = Ordinary, ctx = listOf(oa))
            g.revoke(by = A, key = O, keep = keep, ctx = listOf(ob))
            return g.valid()
        }
        assertAll(
            { assertEquals(mapOf(A to Trusted, B to Ordinary), replaceFirstDevice(keep = setOf(A, B)).keys) },
            { assertEquals(mapOf(A to Trusted), replaceFirstDevice(keep = setOf(A)).keys, "an edge not kept is cut") },
        )
    }

    @Test
    fun keepNeverMakesARoot() {
        // B3 / K1: O:1; O:2 O→T; T:1 T→X ctx{O:2}; T:2 rev(O by T, keep{X}) ctx{O:2,T:1}; O:3 rev(T by O) ctx{O:2}.
        val g = RuleGraph()
        val inc = g.incept(O)
        val ot = g.endorse(by = O, key = T, ctx = listOf(inc))
        val tx = g.endorse(by = T, key = X, ctx = listOf(ot))
        val tRevO = g.revoke(by = T, key = O, keep = setOf(X), ctx = listOf(ot, tx))
        val oRevT = g.revoke(by = O, key = T, ctx = listOf(ot))
        val v = g.valid()
        assertAll(
            { assertTrue(tRevO.hash in v.counted && oRevT.hash in v.counted, "both revocations count") },
            { assertEquals(emptyMap(), v.keys, "the thief's keep{X} leaves X invalid") },
        )
    }

    @Test
    fun edgeSurvivesOnlyIfEveryRevocationKeepsIt() {
        val g = RuleGraph()
        val inc = g.incept(O)
        val oa = g.endorse(by = O, key = A, ctx = listOf(inc))
        val ob = g.endorse(by = O, key = B, ctx = listOf(oa))
        val oc = g.endorse(by = O, key = C, ctx = listOf(ob))
        val byA = g.revoke(by = A, key = O, keep = setOf(A, B, C), ctx = listOf(oc))
        val byB = g.revoke(by = B, key = O, keep = setOf(A, B), ctx = listOf(oc))
        val v = g.valid()
        assertAll(
            { assertTrue(byA.hash in v.counted && byB.hash in v.counted, "both revocations of O count") },
            { assertEquals(mapOf(A to Trusted, B to Trusted), v.keys, "O→C is cut by the one that does not keep it") },
        )
    }

    // ---- Rule 5: valid keys ----

    @Test
    fun concurrentEndorsementSurvivesUnrelatedRevocation() {
        // FD: O endorses B, C; rev(C by B, keep{O,B}) concurrent with O→D.
        val g = RuleGraph()
        val inc = g.incept(O)
        val ob = g.endorse(by = O, key = B, ctx = listOf(inc))
        val oc = g.endorse(by = O, key = C, ctx = listOf(ob))
        val bRevC = g.revoke(by = B, key = C, keep = setOf(O, B), ctx = listOf(oc))
        g.endorse(by = O, key = D, ctx = listOf(oc))
        val v = g.valid()
        assertAll(
            { assertTrue(bRevC.hash in v.counted) },
            { assertEquals(mapOf(O to Trusted, B to Trusted, D to Trusted), v.keys, "D survives; only C falls") },
        )
    }

    @Test
    fun endorsementConcurrentWithItsEndorsersEndorserRevocationSurvives() {
        // H2: O→L; L→P concurrent with rev(O by L2, keep{L,L2}).
        val g = RuleGraph()
        val inc = g.incept(O)
        val ol = g.endorse(by = O, key = L, ctx = listOf(inc))
        val ol2 = g.endorse(by = O, key = L2, ctx = listOf(ol))
        g.endorse(by = L, key = P, ctx = listOf(ol))
        val l2RevO = g.revoke(by = L2, key = O, keep = setOf(L, L2), ctx = listOf(ol2))
        val v = g.valid()
        assertAll(
            { assertTrue(l2RevO.hash in v.counted) },
            { assertEquals(mapOf(L to Trusted, L2 to Trusted, P to Trusted), v.keys, "P is L's, not O's, so it stays") },
        )
    }

    @Test
    fun twoRevokedEndorsersMintNothing() {
        // C3, first half: O→A, O→B; A→X, B→X; rev(A by O), rev(B by O).
        val g = RuleGraph()
        val inc = g.incept(O)
        val oa = g.endorse(by = O, key = A, ctx = listOf(inc))
        val ob = g.endorse(by = O, key = B, ctx = listOf(oa))
        val ax = g.endorse(by = A, key = X, ctx = listOf(ob))
        val bx = g.endorse(by = B, key = X, ctx = listOf(ob, ax))
        val revA = g.revoke(by = O, key = A, ctx = listOf(ob))
        g.revoke(by = O, key = B, ctx = listOf(revA))
        val v = g.valid()
        assertAll(
            { assertTrue(ax.hash in v.counted && bx.hash in v.counted, "both endorsements of X count") },
            { assertEquals(mapOf(O to Trusted), v.keys, "and X has no path through a key that was not removed") },
        )
    }

    // ---- Rule 6: amendments stand or fall with their signers ----

    @Test
    fun amendmentFallsWhenAContextKeyThatDidNotSignRevokesASigner() {
        // C1: O→T; T stolen; rev(O by T, keep{T}); amend(+RMx) by T alone; RMx→Z; rev(T by O).
        fun c1(ownerAnswers: Boolean): Pair<Validity<Int, Int>, S> {
            val g = RuleGraph()
            val inc = g.incept(O)
            val ot = g.endorse(by = O, key = T, ctx = listOf(inc))
            val tRevO = g.revoke(by = T, key = O, keep = setOf(T), ctx = listOf(ot))
            val amend = g.amend(by = T, added = setOf(recovery(RMX)), ctx = listOf(ot, tRevO))
            g.endorseAsRecovery(rm = RMX, key = Z, ctx = listOf(amend))
            if (ownerAnswers) g.revoke(by = O, key = T, ctx = listOf(ot))
            return g.valid() to amend
        }
        val (unanswered, amendment) = c1(ownerAnswers = false)
        val (answered, _) = c1(ownerAnswers = true)
        assertAll(
            { assertTrue(amendment.hash in unanswered.counted, "rig: alone, the thief's amendment counts") },
            { assertTrue(Z in unanswered.keys, "rig: and its recovery method mints Z") },
            { assertFalse(amendment.hash in answered.counted, "O was in its context, did not sign, and revoked T") },
            { assertEquals(emptyMap(), answered.keys, "so RMx is no root: the thief keeps nothing") },
        )
    }

    @Test
    fun onlyARecoveryMethodRemovesARecoveryCommitment() {
        val byDevices = RuleGraph().run {
            val inc = incept(O, committed = setOf(recovery(RM)))
            val oa = endorse(by = O, key = A, ctx = listOf(inc))
            val amend = amend(by = O, coSigners = setOf(A), removed = setOf(recovery(RM)), ctx = listOf(oa))
            endorseAsRecovery(rm = RM, key = N, ctx = listOf(amend))
            valid() to amend
        }
        val byRecovery = RuleGraph().run {
            val inc = incept(O, committed = setOf(recovery(RM)))
            val oa = endorse(by = O, key = A, ctx = listOf(inc))
            val amend = amendAsRecovery(rm = RM, removed = setOf(recovery(RM)), ctx = listOf(oa))
            endorseAsRecovery(rm = RM, key = N, ctx = listOf(amend))
            valid() to amend
        }
        assertAll(
            { assertFalse(byDevices.second.hash in byDevices.first.counted, "every valid device signing is not enough") },
            { assertTrue(N in byDevices.first.keys, "so RM still endorses") },
            { assertTrue(byRecovery.second.hash in byRecovery.first.counted, "a recovery method may remove itself") },
            { assertFalse(N in byRecovery.first.keys, "after which it endorses nothing") },
        )
    }

    @Test
    fun deviceRevocationNamingARecoveryMethodDoesNotCount() {
        val g = RuleGraph()
        val inc = g.incept(O, committed = setOf(recovery(RM)))
        val ot = g.endorse(by = O, key = T, ctx = listOf(inc))
        val rmN = g.endorseAsRecovery(rm = RM, key = N, ctx = listOf(ot))
        val revRm = g.revoke(by = O, key = RM, ctx = listOf(ot, rmN))
        val rmM = g.endorseAsRecovery(rm = RM, key = M, ctx = listOf(revRm))
        val v = g.valid()
        // Rule 7 also shields a recovery method once it has signed. One that never has is shielded
        // by this rule alone.
        val unrevealed = RuleGraph().run {
            val first = incept(O, committed = setOf(recovery(RM)))
            val revocation = revoke(by = O, key = RM, ctx = listOf(first))
            valid() to revocation
        }
        assertAll(
            { assertFalse(revRm.hash in v.counted) },
            { assertFalse(unrevealed.second.hash in unrevealed.first.counted, "nor of one that has not yet signed") },
            { assertTrue(rmM.hash in v.counted, "RM still endorses after it") },
            { assertEquals(mapOf(O to Trusted, T to Trusted, N to Trusted, M to Trusted), v.keys) },
        )
    }

    // ---- Rule 7: recovery outranks devices ----

    @Test
    fun recoveryRootedKeyIsRevocableOnlyByRecoveryOrRecoveryRooted() {
        fun revokeN(revoker: RuleGraph.(ot: S, rmN2: S) -> S): Pair<Validity<Int, Int>, S> {
            val g = RuleGraph()
            val inc = g.incept(O, committed = setOf(recovery(RM)))
            val ot = g.endorse(by = O, key = T, ctx = listOf(inc))
            val rmN = g.endorseAsRecovery(rm = RM, key = N, ctx = listOf(ot))
            val rmN2 = g.endorseAsRecovery(rm = RM, key = N2, ctx = listOf(rmN))
            val revocation = g.revoker(ot, rmN2)
            return g.valid() to revocation
        }
        val byDevice = revokeN { ot, rmN2 -> revoke(by = T, key = N, ctx = listOf(ot, rmN2)) }
        val byRecoveryRooted = revokeN { _, rmN2 -> revoke(by = N2, key = N, ctx = listOf(rmN2)) }
        val byRecovery = revokeN { _, rmN2 -> revokeAsRecovery(rm = RM, key = N, ctx = listOf(rmN2)) }
        assertAll(
            { assertFalse(byDevice.second.hash in byDevice.first.counted, "T has no path from RM") },
            { assertTrue(N in byDevice.first.keys) },
            { assertTrue(byRecoveryRooted.second.hash in byRecoveryRooted.first.counted, "N2 has one") },
            { assertFalse(N in byRecoveryRooted.first.keys) },
            { assertTrue(byRecovery.second.hash in byRecovery.first.counted, "RM itself may") },
            { assertFalse(N in byRecovery.first.keys) },
        )
    }

    @Test
    fun recoveryEndorsedKeyIsNotEveryonesDescendant() {
        // C4: after total loss, RM→N; N revokes the old tablet with no keep. N must not remove itself.
        val g = RuleGraph()
        val inc = g.incept(O, committed = setOf(recovery(RM)))
        val oTab = g.endorse(by = O, key = TAB, ctx = listOf(inc))
        val rmRevO = g.revokeAsRecovery(rm = RM, key = O, ctx = listOf(oTab))
        val rmN = g.endorseAsRecovery(rm = RM, key = N, ctx = listOf(rmRevO))
        val nRevTab = g.revoke(by = N, key = TAB, ctx = listOf(rmN))
        val v = g.valid()
        assertAll(
            { assertTrue(nRevTab.hash in v.counted) },
            { assertEquals(mapOf(N to Trusted), v.keys) },
        )
    }

    // ---- Rule 8: witness order (phase 4) ----

    /** O→T; T:1 rev(O by T, keep{T}) and O:3 rev(T by O), each without the other: a race. */
    private class Race(witnesses: Set<Int>) {
        val g = RuleGraph()
        private val inc = g.incept(O, committed = witnesses.map(::witness).toSet(), graceWindowMillis = GRACE)
        val ownerEndorsesThief = g.endorse(by = O, key = T, ctx = listOf(inc))
        private val ot = ownerEndorsesThief
        val thiefRevokesOwner = g.revoke(by = T, key = O, keep = setOf(T), ctx = listOf(ot))
        val ownerRevokesThief = g.revoke(by = O, key = T, ctx = listOf(ot))
    }

    @Test
    fun lateRevocationOutsideGraceWindowCountsAgainstNobody() {
        val race = Race(setOf(W))
        race.g.receipt(W, race.ownerRevokesThief, seq = 1, time = 1_000)
        race.g.receipt(W, race.thiefRevokesOwner, seq = 2, time = 1_000 + GRACE + 1)
        val v = race.g.valid()
        val unwitnessed = Race(emptySet()).g.valid()
        assertAll(
            { assertEquals(emptyMap(), unwitnessed.keys, "rig: unwitnessed, the race destroys the persona") },
            { assertFalse(race.thiefRevokesOwner.hash in v.counted, "past the window, T's revocation is late") },
            { assertTrue(race.ownerEndorsesThief.hash in v.counted, "O:2 has no receipt, but precedes the revocation of O") },
            { assertEquals(mapOf(O to Trusted), v.keys) },
        )
    }

    @Test
    fun raceInsideGraceWindowStaysMutual() {
        val race = Race(setOf(W))
        race.g.receipt(W, race.ownerRevokesThief, seq = 1, time = 1_000)
        race.g.receipt(W, race.thiefRevokesOwner, seq = 2, time = 1_000 + GRACE)
        val v = race.g.valid()
        assertAll(
            { assertTrue(race.thiefRevokesOwner.hash in v.counted && race.ownerRevokesThief.hash in v.counted) },
            { assertEquals(emptyMap(), v.keys) },
        )
    }

    @Test
    fun witnessesAreNeverCompared() {
        // Each witness alone sees a race inside the window. Read across the two clocks, either
        // revocation would be hours late.
        val race = Race(setOf(W, W2))
        race.g.receipt(W, race.ownerRevokesThief, seq = 1, time = 1_000_000)
        race.g.receipt(W, race.thiefRevokesOwner, seq = 2, time = 1_000_005)
        race.g.receipt(W2, race.ownerRevokesThief, seq = 1, time = 10)
        race.g.receipt(W2, race.thiefRevokesOwner, seq = 2, time = 12)
        val v = race.g.valid()
        assertAll(
            { assertTrue(race.thiefRevokesOwner.hash in v.counted && race.ownerRevokesThief.hash in v.counted) },
            { assertEquals(emptyMap(), v.keys) },
        )
    }

    // ---- Rule 9: equivocation is evidence, not removal ----

    @Test
    fun forkIsReportedAndRemovesNothing() {
        val g = RuleGraph()
        val inc = g.incept(O)
        val ot = g.endorse(by = O, key = T, ctx = listOf(inc))
        val tx = g.endorse(by = T, key = X, ctx = listOf(ot))
        val ty = g.endorse(by = T, key = Y, ctx = listOf(ot), at = RuleGraph.forkOf(tx))
        val v = g.valid()
        assertAll(
            { assertEquals(setOf(Fork(T, tx.hash, ty.hash)), v.forks) },
            { assertEquals(mapOf(O to Trusted, T to Trusted, X to Trusted, Y to Trusted), v.keys) },
        )
    }

    @Test
    fun brokenPrevIsAFork() {
        val g = RuleGraph()
        val inc = g.incept(O)
        val ot = g.endorse(by = O, key = T, ctx = listOf(inc))
        val tx = g.endorse(by = T, key = X, ctx = listOf(ot))
        val ty = g.endorse(by = T, key = Y, ctx = listOf(ot, tx), at = RuleGraph.At(seq = 2, prev = ot.hash))
        val v = g.valid()
        assertAll(
            { assertEquals(setOf(Fork(T, tx.hash, ty.hash)), v.forks) },
            { assertEquals(mapOf(O to Trusted, T to Trusted, X to Trusted, Y to Trusted), v.keys, "and removes nothing") },
        )
    }

    @Test
    fun eachForkIsJudgedAgainstItsOwnContext() {
        val g = RuleGraph()
        val inc = g.incept(O)
        val ot = g.endorse(by = O, key = T, ctx = listOf(inc))
        val tx = g.endorse(by = T, key = X, ctx = listOf(ot))
        val ty = g.endorse(by = T, key = Y, ctx = listOf(inc), at = RuleGraph.forkOf(tx)) // T not yet endorsed here
        val v = g.valid()
        assertAll(
            { assertEquals(setOf(Fork(T, tx.hash, ty.hash)), v.forks) },
            { assertTrue(tx.hash in v.counted) },
            { assertFalse(ty.hash in v.counted) },
            { assertEquals(mapOf(O to Trusted, T to Trusted, X to Trusted), v.keys) },
        )
    }

    @Test
    fun laterForkNeverEntersAnOlderContext() {
        // A:1 names T:1 by hash. T's later fork at the same dot revokes A; pinned, A:1 never sees it.
        val g = RuleGraph()
        val inc = g.incept(O)
        val oa = g.endorse(by = O, key = A, ctx = listOf(inc))
        val ot = g.endorse(by = O, key = T, ctx = listOf(oa))
        val tx = g.endorse(by = T, key = X, ctx = listOf(ot))
        val az = g.endorse(by = A, key = Z, ctx = listOf(ot, tx))
        val tRevA = g.revoke(by = T, key = A, ctx = listOf(ot), at = RuleGraph.forkOf(tx))
        val v = g.valid()
        assertAll(
            { assertEquals(setOf(Fork(T, tx.hash, tRevA.hash)), v.forks) },
            { assertTrue(tRevA.hash in v.counted, "rig: the fork itself counts, and removes A") },
            { assertTrue(az.hash in v.counted, "A:1 is judged against T:1, not against T's later fork") },
        )
    }

    @Test
    fun aDotBelongsToItsSigner() {
        // T signs at seq 2 while O:2 exists. A dot is its signer's, so this forks nothing of O's.
        val g = RuleGraph()
        val inc = g.incept(O)
        val ot = g.endorse(by = O, key = T, ctx = listOf(inc))
        val tAt2 = g.endorse(by = T, key = X, ctx = listOf(ot), at = RuleGraph.At(seq = 2, prev = null))
        val v = g.valid()
        assertAll(
            { assertEquals(RuleDot(T, 2), tAt2.dot) },
            { assertEquals(RuleDot(O, 2), ot.dot) },
            { assertEquals(emptySet(), v.forks) },
            { assertTrue(X in v.keys) },
        )
    }

    @Test
    fun copiesOfARecoveryLayoutWithDifferentFirstSignersMerge() {
        // A recovery layout does not name its signer, so RMA, a key a thief's uncounted amendment
        // names, signs the copy of RM's revocation of T first. RMA sorts before RM.
        fun graph(thiefNamesRma: Boolean): Triple<RuleGraph, S, S> {
            val g = RuleGraph()
            val inc = g.incept(O, committed = setOf(recovery(RM)))
            val ot = g.endorse(by = O, key = T, ctx = listOf(inc))
            if (thiefNamesRma) g.amend(by = T, added = setOf(recovery(RMA)), ctx = listOf(ot))
            val byRm = g.revokeAsRecovery(rm = RM, key = T, ctx = listOf(ot))
            g.add((byRm as RuleStatement.Revoke<Int, Int>).copy(proposer = RMA))
            val rmN = g.endorseAsRecovery(rm = RM, key = N, ctx = listOf(byRm)) // names (RM, 0, byRm)
            return Triple(g, byRm, rmN)
        }
        val (dropped, revocation, _) = graph(thiefNamesRma = false)
        val (merged, sameRevocation, endorsement) = graph(thiefNamesRma = true)
        val droppedVerdict = dropped.valid()
        val mergedVerdict = merged.valid()
        val answer = merged.revoke(by = O, key = Z, entries = merged.authorityContext(O))
        assertAll(
            { assertTrue(revocation.hash in droppedVerdict.counted, "RMA was never committed: its copy is dropped") },
            { assertEquals(mapOf(O to Trusted, N to Trusted), droppedVerdict.keys) },
            { assertTrue(sameRevocation.hash in mergedVerdict.counted, "RM signed it too, so it still counts") },
            { assertFalse(endorsement.hash in mergedVerdict.held, "and RM's entry still names it") },
            { assertEquals(mapOf(O to Trusted, N to Trusted), mergedVerdict.keys) },
            { assertFalse(answer.hash in merged.valid().held, "a context authorityContext writes is never held") },
        )
    }

    @Test
    fun recoveryCopyCannotHideItsSignerFromRule6() {
        // C1 with an inception RM: the thief's amendment adds RMA, which sorts before RM, and RMA
        // re-signs RM's revocation of T so that RMA becomes its first signer.
        fun graph(shadowed: Boolean): Pair<Validity<Int, Int>, S> {
            val g = RuleGraph()
            val inc = g.incept(O, committed = setOf(recovery(RM)))
            val ot = g.endorse(by = O, key = T, ctx = listOf(inc))
            val tRevO = g.revoke(by = T, key = O, keep = setOf(T), ctx = listOf(ot))
            val amendment = g.amend(by = T, added = setOf(recovery(RMA)), ctx = listOf(ot, tRevO))
            g.endorseAsRecovery(rm = RMA, key = Z, ctx = listOf(amendment))
            val byRm = g.revokeAsRecovery(rm = RM, key = T, ctx = listOf(ot))
            if (shadowed) g.add((byRm as RuleStatement.Revoke<Int, Int>).copy(proposer = RMA))
            return g.valid() to amendment
        }
        val (plain, amendment) = graph(shadowed = false)
        val (shadowed, sameAmendment) = graph(shadowed = true)
        assertAll(
            { assertFalse(amendment.hash in plain.counted, "rig: RM's revocation of T brings the amendment down") },
            { assertFalse(sameAmendment.hash in shadowed.counted, "and still does with RMA signing it first") },
            { assertFalse(Z in shadowed.keys, "so RMA mints nothing") },
        )
    }

    @Test
    fun copyByAKeyNeverCommittedAsRecoveryIsDropped() {
        // O endorses then revokes D, so D appears in every later context. O and T amend twice: the
        // first adds W, the second adds RM; RM then revokes T. D, never a recovery method anywhere,
        // signs a copy of that revocation. Kept, D would be a rule-6 revoker the first amendment's
        // context mentions, and that amendment would fall.
        val g = RuleGraph()
        val inc = g.incept(O)
        val ot = g.endorse(by = O, key = T, ctx = listOf(inc))
        val od = g.endorse(by = O, key = D, ctx = listOf(ot))
        val oRevD = g.revoke(by = O, key = D, ctx = listOf(od))
        val first = g.amend(by = O, coSigners = setOf(T), added = setOf(witness(W)), ctx = listOf(oRevD))
        val second = g.amend(by = O, coSigners = setOf(T), added = setOf(recovery(RM)), ctx = listOf(first))
        val rmRevT = g.revokeAsRecovery(rm = RM, key = T, ctx = listOf(second))
        g.add((rmRevT as RuleStatement.Revoke<Int, Int>).copy(proposer = D))
        val v = g.valid()
        assertAll(
            { assertTrue(rmRevT.hash in v.counted, "rig: RM's revocation of T counts") },
            { assertTrue(first.hash in v.counted, "D's copy is dropped, so D revokes nothing") },
            { assertTrue(second.hash in v.counted) },
            { assertEquals(mapOf(O to Trusted), v.keys) },
        )
    }

    @Test
    fun recoverySignedStatementsHaveNoDotAndNeverFork() {
        val g = RuleGraph()
        val inc = g.incept(O, committed = setOf(recovery(RM)))
        val rmN = g.endorseAsRecovery(rm = RM, key = N, ctx = listOf(inc))
        val rmM = g.endorseAsRecovery(rm = RM, key = M, ctx = listOf(inc))
        val v = g.valid()
        assertAll(
            { assertEquals(emptySet(), v.forks) },
            { assertTrue(rmN.hash in v.counted && rmM.hash in v.counted) },
            { assertEquals(mapOf(O to Trusted, N to Trusted, M to Trusted), v.keys) },
        )
    }

    // ---- Rule 10: retirement is final ----

    @Test
    fun countedRetirementLeavesNoKeyValid() {
        val g = RuleGraph()
        val inc = g.incept(O)
        val oa = g.endorse(by = O, key = A, ctx = listOf(inc))
        val retire = g.retire(by = A, ctx = listOf(oa))
        val after = g.endorse(by = O, key = B, ctx = listOf(oa, retire))
        val v = g.valid()
        assertAll(
            { assertTrue(v.retired) },
            { assertTrue(retire.hash in v.counted) },
            { assertFalse(after.hash in v.counted, "nothing counts after it") },
            { assertEquals(emptyMap(), v.keys) },
        )
    }

    @Test
    fun laterRevocationOfRetirerCannotUncountIt() {
        val g = RuleGraph()
        val inc = g.incept(O)
        val ot = g.endorse(by = O, key = T, ctx = listOf(inc))
        val retire = g.retire(by = T, ctx = listOf(ot))
        val oRevT = g.revoke(by = O, key = T, ctx = listOf(ot))
        val v = g.valid()
        assertAll(
            { assertTrue(oRevT.hash in v.counted, "rig: the revocation of the retirer counts") },
            { assertTrue(retire.hash in v.counted && v.retired, "and the retirement still stands") },
            { assertEquals(emptyMap(), v.keys) },
        )
    }

    // ---- Abandon ----

    @Test
    fun abandonSpendsTheProposersDot() {
        // O:3 proposes an amendment A never signs; O:4 abandons it; O:5 writes on. Then the variant
        // where A's signature does arrive: the amendment counts, and the abandon voids nothing.
        fun graph(signatureArrives: Boolean): Pair<Validity<Int, Int>, List<S>> {
            val g = RuleGraph()
            val inc = g.incept(O)
            val oa = g.endorse(by = O, key = A, ctx = listOf(inc))
            val amendment = g.amend(by = O, added = setOf(witness(W)), ctx = listOf(oa))
            if (signatureArrives) g.add((amendment as RuleStatement.Amend<Int, Int>).copy(coSigners = setOf(A)))
            val abandon = g.abandon(by = O, amendment = amendment, ctx = listOf(amendment))
            val next = g.endorse(by = O, key = B, ctx = listOf(abandon))
            return g.valid() to listOf(amendment, abandon, next)
        }
        val (gaveUp, statements) = graph(signatureArrives = false)
        val (amendment, abandon, next) = statements
        val (signed, signedStatements) = graph(signatureArrives = true)
        assertAll(
            { assertFalse(amendment.hash in gaveUp.counted, "unsigned by A, the amendment does not count") },
            { assertTrue(abandon.hash in gaveUp.counted, "so O may abandon it") },
            { assertEquals(emptySet(), gaveUp.forks, "the next write takes the next dot") },
            { assertTrue(next.hash in gaveUp.counted && B in gaveUp.keys) },
            { assertTrue(signedStatements[0].hash in signed.counted, "signed by every valid key, it counts") },
            { assertFalse(signedStatements[1].hash in signed.counted, "and abandoning it is refused") },
            { assertEquals(emptySet(), signed.forks, "though the abandon still spent its dot") },
        )
    }

    @Test
    fun abandonCannotVoidACountedAmendment() {
        // inc(O); O→T; O:3 amend(+RM) signed by O and T; RM revokes O; RM→N; the thief holding O
        // signs O:4 abandon(O:3), naming it in its context or, understating, only through its prev.
        fun graph(thiefAbandons: Boolean, understated: Boolean = false): Pair<Validity<Int, Int>, S?> {
            val g = RuleGraph()
            val inc = g.incept(O)
            val ot = g.endorse(by = O, key = T, ctx = listOf(inc))
            val amendment = g.amend(by = O, coSigners = setOf(T), added = setOf(recovery(RM)), ctx = listOf(ot))
            val rmRevO = g.revokeAsRecovery(rm = RM, key = O, ctx = listOf(amendment))
            g.endorseAsRecovery(rm = RM, key = N, ctx = listOf(rmRevO))
            val abandonCtx = if (understated) listOf(ot) else listOf(amendment)
            val abandon = if (thiefAbandons) g.abandon(by = O, amendment = amendment, ctx = abandonCtx) else null
            return g.valid() to abandon
        }
        val (before, _) = graph(thiefAbandons = false)
        val (after, abandon) = graph(thiefAbandons = true)
        val (understated, hidden) = graph(thiefAbandons = true, understated = true)
        assertAll(
            { assertEquals(mapOf(N to Trusted), before.keys, "rig: recovery leaves N alone valid") },
            { assertTrue(abandon != null && abandon.hash !in after.counted, "the amendment already counted") },
            { assertEquals(mapOf(N to Trusted), after.keys, "so N stays valid") },
            { assertTrue(hidden != null && hidden.hash !in understated.counted, "nor from a context that leaves it out") },
            { assertEquals(mapOf(N to Trusted), understated.keys) },
        )
    }

    @Test
    fun revokedProposerCannotAbandon() {
        // A:1 proposes an amendment O never signs; O revokes A; A:2 abandons it, having seen that.
        val g = RuleGraph()
        val inc = g.incept(O)
        val oa = g.endorse(by = O, key = A, ctx = listOf(inc))
        val amendment = g.amend(by = A, added = setOf(witness(W)), ctx = listOf(oa))
        val oRevA = g.revoke(by = O, key = A, ctx = listOf(amendment))
        val abandon = g.abandon(by = A, amendment = amendment, ctx = listOf(amendment, oRevA))
        val v = g.valid()
        assertAll(
            { assertFalse(amendment.hash in v.counted, "rig: the amendment never counted") },
            { assertTrue(oRevA.hash in v.counted) },
            { assertFalse(abandon.hash in v.counted, "A is not valid where it abandoned") },
        )
    }

    @Test
    fun abandonAfterARetirementVoidsNothing() {
        // O→A; amend(+W) signed by O and A; A:1 retires; O:4 abandons the amendment from A:1's context.
        val g = RuleGraph()
        val inc = g.incept(O)
        val oa = g.endorse(by = O, key = A, ctx = listOf(inc))
        val amendment = g.amend(by = O, coSigners = setOf(A), added = setOf(witness(W)), ctx = listOf(oa))
        val retire = g.retire(by = A, ctx = listOf(amendment))
        val abandon = g.abandon(by = O, amendment = amendment, ctx = listOf(retire))
        val v = g.valid()
        assertAll(
            { assertTrue(v.retired && retire.hash in v.counted) },
            { assertFalse(abandon.hash in v.counted, "nothing counts after a retirement") },
            { assertTrue(amendment.hash in v.counted) },
        )
    }


    // ---- Holding ----

    @Test
    fun heldUntilEveryContextEntryArrives() {
        val g = RuleGraph()
        val inc = g.incept(O)
        val oa = g.endorse(by = O, key = A, ctx = listOf(inc))
        val ab = g.endorse(by = A, key = B, ctx = listOf(oa))
        val oc = g.endorse(by = O, key = C, ctx = listOf(inc)) // waits on O:2 through its prev alone
        val withoutOa = TenRules.valid(listOf(inc, ab, oc))
        val whole = g.valid()
        assertAll(
            { assertEquals(setOf(ab.hash, oc.hash), withoutOa.held) },
            { assertEquals(mapOf(O to Trusted), withoutOa.keys) },
            { assertEquals(emptySet(), whole.held) },
            { assertEquals(mapOf(O to Trusted, A to Trusted, B to Trusted, C to Trusted), whole.keys) },
        )
    }

    @Test
    fun contextNamingAnUnheldHashStaysHeld() {
        val g = RuleGraph()
        val inc = g.incept(O)
        val ghost = g.endorse(by = O, key = T, entries = listOf(RuleGraph.entryOf(inc), Entry(A, 1, 999)))
        val wrongSeq = g.endorse(by = O, key = X, entries = listOf(Entry(O, 7, inc.hash)), at = RuleGraph.At(seq = 9, prev = null))
        val dependent = g.endorse(by = O, key = Y, ctx = listOf(ghost))
        val v = g.valid()
        assertAll(
            { assertEquals(setOf(ghost.hash, wrongSeq.hash, dependent.hash), v.held) },
            { assertEquals(mapOf(O to Trusted), v.keys) },
            { assertEquals(setOf(inc.hash), v.counted) },
        )
    }

    // ---- The authority context: how an honest device writes ----

    @Test
    fun authorityContextExcludesWhatRevokedMe() {
        val g = RuleGraph()
        val inc = g.incept(O)
        val oa = g.endorse(by = O, key = A, ctx = listOf(inc))
        val ot = g.endorse(by = O, key = T, ctx = listOf(oa))
        val tRevO = g.revoke(by = T, key = O, keep = setOf(T), ctx = listOf(ot))
        val aSaw = g.endorse(by = A, key = B, ctx = listOf(ot, tRevO)) // A merged T's revocation
        assertAll(
            { assertEquals(listOf(Entry(O, 3, ot.hash)), g.authorityContext(O), "neither T:1 nor what saw it") },
            {
                assertEquals(
                    listOf(Entry(O, 3, ot.hash), Entry(T, 1, tRevO.hash), Entry(A, 1, aSaw.hash)),
                    g.authorityContext(A),
                    "A was revoked nowhere, so it keeps everything",
                )
            },
        )
    }

    @Test
    fun revokedOwnerCanStillRevokeTheThief() {
        // B4: the owner's device holds rev(O by T, keep{T}). Judged against everything it holds, it
        // could not answer; from its authority context it can, and the race is mutual.
        fun race(fromAuthority: Boolean): Pair<Validity<Int, Int>, S> {
            val g = RuleGraph()
            val inc = g.incept(O)
            val ot = g.endorse(by = O, key = T, ctx = listOf(inc))
            val tRevO = g.revoke(by = T, key = O, keep = setOf(T), ctx = listOf(ot))
            val entries = if (fromAuthority) g.authorityContext(O) else listOf(ot, tRevO).map(RuleGraph::entryOf)
            val answer = g.revoke(by = O, key = T, entries = entries)
            return g.valid() to answer
        }
        val (merged, mergedAnswer) = race(fromAuthority = false)
        val (authority, answer) = race(fromAuthority = true)
        assertAll(
            { assertFalse(mergedAnswer.hash in merged.counted, "rig: from the merged context, O cannot answer") },
            { assertEquals(mapOf(T to Trusted), merged.keys, "and the thief keeps") },
            { assertTrue(answer.hash in authority.counted, "from its authority context, it can") },
            { assertEquals(emptyMap(), authority.keys, "and no thief key is valid") },
        )
    }
}
