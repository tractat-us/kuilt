package us.tractat.kuilt.identity

import us.tractat.kuilt.identity.Committed.Role
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private typealias Rs = RuleStatement<Int, Int>

// O incepts committing RM; K is the device key behind RM when RM is a passkey.
private const val O = 1
private const val RM = 2
private const val K = 3
private const val T = 4
private const val X = 5
private const val N = 6

/**
 * #4066's reveal rules and option B's honest write, on the graphs the Alloy model's commands name
 * (`docs/superpowers/formal/personas.als`). Each has its revert control: [SixMutant.RevealUnchecked],
 * the engine before #4066, or [SixMutant.RecoveryWritesAll], option A, flips the verdict. Every arm
 * that turns on the key behind a recovery method runs a P-256 method too, which has none.
 */
class PersonaRevealRulesTest {
    private val passkey = SixRules(passkeys = mapOf(RM to K))
    private val unchecked = SixRules(SixMutant.RevealUnchecked, passkeys = mapOf(RM to K))
    private val optionA = SixRules(SixMutant.RecoveryWritesAll, passkeys = mapOf(RM to K))
    private val p256 = SixRules()

    private fun RuleGraph.inception(): Rs = incept(O, committed = setOf(Committed(RM, Role.Recovery)))

    /** The model's `endorseThenReveal_revealRefused` and, under the old engine, `endorseThenReveal_bothRoles_unchecked`. */
    @Test
    fun aRevealOverItsKeysEndorsementDoesNotStand() {
        fun graph(reveals: Int?): Pair<List<Rs>, Rs> = RuleGraph().run {
            val ok = endorse(by = O, key = K, ctx = listOf(inception()))
            val reveal = endorseAsRecovery(rm = RM, key = N, ctx = listOf(ok), reveals = reveals)
            statements to reveal
        }
        val (g, reveal) = graph(reveals = K)
        val six = passkey.valid(g)
        val old = unchecked.valid(g)
        val (pg, plain) = graph(reveals = null)
        val p = p256.valid(pg)
        assertAll(
            { assertFalse(reveal.hash in six.counted, "the reveal is refused") },
            { assertTrue(K in six.keys, "K stays a device") },
            { assertFalse(N in six.keys, "nothing the refused reveal endorses counts") },
            { assertTrue(reveal.hash in old.counted && K in old.keys, "control, the old engine: K holds both roles") },
            { assertTrue(plain.hash in p.counted && K in p.keys && N in p.keys, "a P-256 method reveals nothing, so nothing is refused") },
        )
    }

    /** The model's `revealThenEndorse_endorseRefused`. */
    @Test
    fun anEndorsementOverItsKeysRevealDoesNotStand() {
        lateinit var ok: Rs
        val g = RuleGraph().run {
            val reveal = endorseAsRecovery(rm = RM, key = N, ctx = listOf(inception()), reveals = K)
            ok = endorse(by = O, key = K, ctx = listOf(reveal))
            statements
        }
        val six = passkey.valid(g)
        val old = unchecked.valid(g)
        val p = p256.valid(g.map(::asP256))
        assertAll(
            { assertFalse(ok.hash in six.counted, "the endorsement is refused") },
            { assertFalse(K in six.keys) },
            { assertTrue(N in six.keys, "the reveal stands") },
            { assertTrue(ok.hash in old.counted && K in old.keys, "control, the old engine: K holds both roles") },
            { assertTrue(ok.hash in p.counted && K in p.keys, "a P-256 method revealed nothing, so the endorsement stands") },
        )
    }

    /** The model's `concurrent_revealKills`: in either arrival order, the reveal wins. */
    @Test
    fun aStandingRevealKillsAConcurrentEndorsementOfItsKey() {
        lateinit var ok: Rs
        lateinit var reveal: Rs
        val g = RuleGraph().run {
            val inc = inception()
            ok = endorse(by = O, key = K, ctx = listOf(inc))
            reveal = endorseAsRecovery(rm = RM, key = N, ctx = listOf(inc), reveals = K)
            statements
        }
        val six = passkey.valid(g)
        val reversed = passkey.valid(g.reversed())
        val old = unchecked.valid(g)
        assertAll(
            { assertTrue(ok.hash in six.counted && reveal.hash in six.counted, "the rig: neither saw the other, so both stand") },
            { assertFalse(K in six.keys, "the reveal kills the endorsement") },
            { assertEquals(setOf(ok.hash), six.killed) },
            { assertEquals(mapOf(ok.hash to listOf(reveal.hash)), six.killedBy, "a proof names the reveal as what kills it") },
            { assertEquals(six.keys, reversed.keys, "the same verdict in the other arrival order") },
            { assertTrue(K in old.keys, "control, the old engine: K holds both roles") },
        )
    }

    /** #4025, which the old engine kept: a reveal of the first key never stands. */
    @Test
    fun aRevealOfTheFirstKeyNeverStands() {
        lateinit var reveal: Rs
        val g = RuleGraph().run {
            reveal = endorseAsRecovery(rm = RM, key = N, ctx = listOf(inception()), reveals = O)
            statements
        }
        val first = SixRules(passkeys = mapOf(RM to O))
        val firstOld = SixRules(SixMutant.RevealUnchecked, passkeys = mapOf(RM to O))
        assertAll(
            { assertFalse(reveal.hash in first.valid(g).counted) },
            { assertFalse(reveal.hash in firstOld.valid(g).counted, "the old engine refused it too") },
            { assertTrue(reveal.hash in p256.valid(g.map(::asP256)).counted, "control: the same statement by a P-256 method stands") },
        )
    }

    /**
     * Option B's accepted cost, the model's `honestEndorseThenReveal_revealWins` and
     * `honestEndorseThenReveal_kNeverValid`: the owner endorses K, then K's passkey writes honestly,
     * leaving the endorsement out, so its reveal stands and kills it. Option A keeps the endorsement
     * in the context, and the reveal is refused.
     */
    @Test
    fun afterTheOwnersEndorseThenRevealTheRevealWins() {
        fun run(rules: SixRules): Triple<List<Rs>, Rs, Rs> = RuleGraph().run {
            val ok = endorse(by = O, key = K, ctx = listOf(inception()))
            val ctx = rules.authorityContext(statements, RM)
            val reveal = recoverySigned(RM, ctx, reveals = K) { h, c -> RuleStatement.Endorse(h, c, RM, emptySet(), N, Rank.Trusted) }
            Triple(statements, ok, reveal)
        }
        val (g, ok, reveal) = run(passkey)
        val six = passkey.valid(g)
        val (ag, aok, areveal) = run(optionA)
        val a = optionA.valid(ag)
        assertAll(
            { assertTrue(ok.hash !in Closures(g).ofEntries(reveal.causal.context), "the honest write leaves the endorsement out") },
            { assertTrue(reveal.hash in six.counted, "the reveal stands") },
            { assertTrue(ok.hash in six.counted && ok.hash in six.killed, "the endorsement stands, and is killed") },
            { assertFalse(K in six.keys, "K is never a device again") },
            { assertTrue(aok.hash in Closures(ag).ofEntries(areveal.causal.context), "control, option A: the write keeps the endorsement") },
            { assertTrue(areveal.hash !in a.counted && K in a.keys, "so its reveal is refused, and K stays a device") },
        )
    }

    /**
     * P5 past a thief's endorsement, the model's `recoveryPastAThiefsEndorsement` under `P5_six`:
     * the thief, holding trusted T, endorses K before K's passkey ever signs, and mints X. Recovery,
     * written honestly from all it has seen, revokes both and endorses a fresh key. Under option A
     * (`P5_recoveryWritesAll`) every recovery statement sees the thief's endorsement and is refused.
     * A P-256 method has no key behind it, so the thief's endorsement of K is nothing to it under
     * either.
     */
    @Test
    fun recoveryEstablishesAKeyPastAThiefsEndorsementOfThePasskeysKey() {
        val g = RuleGraph().run {
            val ot = endorse(by = O, key = T, ctx = listOf(inception()))
            val tk = endorse(by = T, key = K, ctx = listOf(ot))
            endorse(by = T, key = X, ctx = listOf(tk))
            statements
        }
        val cast = mapOf(O to KeyRole.Owner, RM to KeyRole.Recovery, T to KeyRole.Stolen, X to KeyRole.Minted)
        fun p5(rules: SixRules): Pair<String?, Int> {
            var met = 0
            return PersonaProperties(rules, rules).p5(g, cast, met = { met++ }) to met
        }
        val (six, sixMet) = p5(passkey)
        val (a, aMet) = p5(optionA)
        val (p, pMet) = p5(p256)
        val (pa, _) = p5(SixRules(SixMutant.RecoveryWritesAll))
        assertAll(
            { assertEquals(setOf(O, T, K, X), passkey.valid(g).keys.keys, "the rig: the thief's endorsement of K and its minted X stand") },
            { assertEquals(listOf(1, 1, 1), listOf(sixMet, aMet, pMet), "the rig: P5's precondition is met once in each") },
            { assertNull(six, "recovery holds past the thief's endorsement") },
            { assertNotNull(a, "control, option A: recovery is dead") },
            { assertNull(p, "a P-256 method recovers") },
            { assertNull(pa, "and option A changes nothing for it") },
        )
    }

    /**
     * K3 past a thief's endorsement, the model's `k3PastAThiefsEndorsement` under `K3_six`: recovery
     * revokes T and endorses N, each written honestly, after the thief endorsed K; the thief then
     * revokes N from a context that never saw it. N stays valid. Under option A (`K3_recoveryWritesAll`)
     * recovery's statements are refused and N is never valid.
     */
    @Test
    fun k3HoldsPastAThiefsEndorsementOfThePasskeysKey() {
        fun run(rules: SixRules): Pair<List<Rs>, Validity<Int, Int>> = RuleGraph().run {
            val ot = endorse(by = O, key = T, ctx = listOf(inception()))
            val tk = endorse(by = T, key = K, ctx = listOf(ot))
            val reveals = rules.passkeys[RM]
            val rev = recoverySigned(RM, rules.authorityContext(statements, RM), reveals) { h, c -> RuleStatement.Revoke(h, c, RM, emptySet(), T, emptySet()) }
            recoverySigned(RM, rules.authorityContext(statements, RM), reveals) { h, c -> RuleStatement.Endorse(h, c, RM, emptySet(), N, Rank.Trusted) }
            check(rev.hash in Closures(statements).ofEntries(statements.last().causal.context)) { "the endorsement of N saw the revocation of T" }
            revoke(by = T, key = N, ctx = listOf(tk))
            statements to rules.valid(statements)
        }
        val (_, six) = run(passkey)
        val (_, a) = run(optionA)
        val (_, p) = run(p256)
        val (_, pa) = run(SixRules(SixMutant.RecoveryWritesAll))
        assertAll(
            { assertTrue(N in six.keys && T !in six.keys, "N stays, T is gone") },
            { assertFalse(K in six.keys, "recovery's reveal killed the thief's endorsement of K") },
            { assertTrue(N !in a.keys && T in a.keys, "control, option A: recovery's statements are refused") },
            { assertTrue(N in p.keys && T !in p.keys, "a P-256 method recovers") },
            { assertTrue(N in pa.keys && T !in pa.keys, "and option A changes nothing for it") },
        )
    }

    /**
     * The theft hole the guard keeps an honest app out of (#4105, the Fable review on #4136), which
     * the checker's P3 and P10 do not see: the owner endorses K, K's passkey signs and reveals K, the
     * owner endorses T having seen the reveal, and T is stolen. K, answering, revokes T. The reveal
     * killed K's endorsement, so K is no device and its revocation does not count: **T stays trusted.**
     *
     * **An accepted limitation, pinned so it cannot change unnoticed.** Option B accepts this verdict
     * for a graph that bypassed the guard: an honest writer refuses O→K, the endorsement that opens
     * the hole (`PersonaStoreEndorseTest`, `PersonaRevealWritesTest`), but a peer that skipped the
     * guard, or a device that recorded the passkey only after endorsing K, can still build it. A
     * change to the rules that closes the hole flips the third assertion. That change must also
     * update the spec's *The guard* paragraph, which states the limitation, and this KDoc. The
     * control: a P-256 method reveals nothing, so K stays a device and its revocation removes T.
     */
    @Test
    fun theTheftHoleStaysOpenForAGraphThatBypassedTheGuard() {
        fun graph(reveals: Int?): Triple<List<Rs>, Rs, Rs> = RuleGraph().run {
            val inc = inception()
            val ok = endorse(by = O, key = K, ctx = listOf(inc))
            // RM's honest write under option B leaves O's endorsement of K out.
            val reveal = endorseAsRecovery(rm = RM, key = N, ctx = listOf(inc), reveals = reveals)
            val ot = endorse(by = O, key = T, ctx = listOf(ok, reveal))
            val answer = revoke(by = K, key = T, ctx = listOf(ot))
            Triple(statements, ok, answer)
        }
        val (g, ok, answer) = graph(reveals = K)
        val six = passkey.valid(g)
        val (pg, _, panswer) = graph(reveals = null)
        val p = p256.valid(pg)
        assertAll(
            { assertTrue(ok.hash in six.killed, "the rig: K's reveal kills O's endorsement of K") },
            { assertFalse(K in six.keys, "the rig: K is no device") },
            { assertEquals(Rank.Trusted, six.keys[T], "the accepted hole: T stays trusted (closing it is a spec change, see KDoc)") },
            { assertFalse(answer.hash in six.counted, "K's revocation of T does not count") },
            { assertTrue(K in p.keys && T !in p.keys && panswer.hash in p.counted, "control, a P-256 method: K answers and T is gone") },
        )
    }

    /** [s] signed by a P-256 recovery method instead: the same statement, revealing nothing. */
    private fun asP256(s: Rs): Rs {
        val causal = s.causal as? RuleCausal.Recovery ?: return s
        val plain = RuleCausal.Recovery(causal.context, reveals = null)
        return when (s) {
            is RuleStatement.Endorse -> s.copy(causal = plain)
            is RuleStatement.Revoke -> s.copy(causal = plain)
            else -> s
        }
    }
}
