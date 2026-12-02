package us.tractat.kuilt.identity

import us.tractat.kuilt.identity.Committed.Role
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import us.tractat.kuilt.identity.PersonaCounterexamples as Cx

// Keys for the graphs this file adds, apart from PersonaCounterexamples' own.
private const val O = 1
private const val T = 2
private const val K3 = 3
private const val K4 = 4
private const val A = 5
private const val N = 6
private const val RM = 7
private const val L = 12
private const val L2 = 13
private const val P = 14

/** The graphs #3971's simplification pass asks the six rules to be run on, beyond [PersonaCounterexamples]. */
internal object SixRulesGraphs {
    /** Q2's 4-key graph: `inc(O, rec RM)`; RM→3; 3→4; O revokes 4; RM revokes O. Key 4 is stolen and must stay out. */
    val q2FourKey: Counterexample = RuleGraph().run {
        val inc = incept(O, committed = setOf(Committed(RM, Role.Recovery)))
        val e3 = endorseAsRecovery(rm = RM, key = K3, ctx = listOf(inc))
        val e4 = endorse(by = K3, key = K4, ctx = listOf(e3))
        val r4 = revoke(by = O, key = K4, ctx = listOf(e4))
        revokeAsRecovery(rm = RM, key = O, ctx = listOf(r4))
        Counterexample("Q2 four-key", statements, mapOf(O to KeyRole.Owner, RM to KeyRole.Recovery, K3 to KeyRole.Owner, K4 to KeyRole.Stolen))
    }

    /**
     * The Fable pass's SAT case: T revokes O keeping itself; O, not having seen that, revokes T; the
     * owner's recovery method, having seen T's revocation, endorses T again; then RM revokes T. The
     * first [RE_ENDORSED_PREFIX] statements stop before RM's revocation.
     */
    val reEndorsedThief: Counterexample = RuleGraph().run {
        val inc = incept(O, committed = setOf(Committed(RM, Role.Recovery)))
        val ot = endorse(by = O, key = T, ctx = listOf(inc))
        val tRevO = revoke(by = T, key = O, keep = setOf(T), ctx = listOf(ot))
        revoke(by = O, key = T, ctx = listOf(ot))
        val rmT = endorseAsRecovery(rm = RM, key = T, ctx = listOf(tRevO))
        revokeAsRecovery(rm = RM, key = T, ctx = listOf(rmT))
        Counterexample("re-endorsed thief", statements, mapOf(O to KeyRole.Owner, T to KeyRole.Stolen, RM to KeyRole.Recovery))
    }

    const val RE_ENDORSED_PREFIX = 5

    /**
     * The honest write is not closed under union: O→2; O→T; O revokes T; T, not having seen
     * that, endorses 2 and then revokes O keeping only itself. Each statement passes the honest
     * write for 2 alone (T's revocation because its own context holds T→2), and together they
     * leave 2 with no live path. Dropping T's revocation alone leaves 2 trusted.
     */
    val honestWriteUnion: Counterexample = RuleGraph().run {
        val inc = incept(O)
        val o2 = endorse(by = O, key = 2, ctx = listOf(inc))
        val ot = endorse(by = O, key = 3, ctx = listOf(o2))
        revoke(by = O, key = 3, ctx = listOf(ot))
        val t2 = endorse(by = 3, key = 2, ctx = listOf(ot))
        revoke(by = 3, key = O, keep = setOf(3), ctx = listOf(t2))
        Counterexample("honest-write union", statements, mapOf(O to KeyRole.Owner, 2 to KeyRole.Owner, 3 to KeyRole.Stolen))
    }

    /**
     * The review of #4005's finding 1: `inc(O, RM)`; O→A; RM revokes O; RM re-endorses A; RM→T, T
     * stolen. A is trusted, so P10 must ask A to answer, though the owner's recovery method removed
     * A's first endorser.
     */
    val reEndorsedAfterRecovery: Counterexample = RuleGraph().run {
        val inc = incept(O, committed = setOf(Committed(RM, Role.Recovery)))
        val oa = endorse(by = O, key = A, ctx = listOf(inc))
        val revO = revokeAsRecovery(rm = RM, key = O, ctx = listOf(oa))
        val reA = endorseAsRecovery(rm = RM, key = A, ctx = listOf(revO))
        endorseAsRecovery(rm = RM, key = T, ctx = listOf(reA))
        Counterexample("re-endorsed after recovery", statements, mapOf(O to KeyRole.Owner, A to KeyRole.Owner, RM to KeyRole.Recovery, T to KeyRole.Stolen))
    }
}

/**
 * The six rules ([SixRules]) on the graphs #3971's simplification pass names, each checked on
 * what v1 admits of it ([v1Admissible]), with the restated properties. Each graph this file adds
 * has a revert control: the [SixMutant] that reopens it flips its verdict.
 */
class SixRulesTest {
    private val six = SixRules()

    private fun verdict(c: Counterexample, rules: SixRules = six) = rules.valid(v1Admissible(c.statements))

    private fun checked(c: Counterexample, rules: SixRules = six, prefix: Int = c.statements.size): GraphVerdict {
        val g = v1Admissible(c.statements.take(prefix))
        return PersonaModelChecker.checkGraph(rules, g, c.cast, c.run)
    }

    private fun holdsAll(c: Counterexample, vararg met: Property) {
        val v = checked(c)
        assertAll(
            { assertTrue(v.violations.isEmpty(), "${c.label} under the six rules:\n$v\n$c") },
            { assertTrue(v.met.containsAll(met.toList()), "${c.label}: preconditions ${met.toList()} not all met: ${v.met}") },
        )
    }

    // ---- the review graphs: the six rules' verdict on each ----

    @Test
    fun c1HasItsAmendmentRefusedAndNoKeyLeft() {
        val v = verdict(Cx.c1)
        assertAll(
            { assertEquals(emptyMap(), v.keys, "T revoked O and O revoked T: both are out") },
            { assertTrue(Cx.c1.statements.filterIsInstance<RuleStatement.Amend<Int, Int>>().none { it.hash in v.counted }, "v1 refuses the amendment") },
            { assertEquals(1, v.held.size, "RMx's revocation names the refused amendment, so it is held") },
        )
        holdsAll(Cx.c1, Property.P3)
    }

    @Test
    fun c2AndF3AreRefusedForTheirWitnessOrGraceWindow() = assertAll(
        { assertEquals(emptySet(), verdict(Cx.c2).counted, "C2's inception lists a witness and a window, so v1 has no persona") },
        { assertEquals(emptySet(), verdict(Cx.f3).counted, "F3's inception has a grace window") },
        { assertTrue(checked(Cx.c2).violations.isEmpty()) },
        { assertTrue(checked(Cx.f3).violations.isEmpty()) },
    )

    @Test
    fun c3KillsBothStolenKeysAndTheirDescendant() {
        assertEquals(mapOf(O to Rank.Trusted), verdict(Cx.c3).keys)
        holdsAll(Cx.c3, Property.P3)
    }

    @Test
    fun c3ReturnsByAFreshEndorsement() {
        assertEquals(setOf(O, 4, 5), verdict(Cx.c3Returns).keys.keys)
        holdsAll(Cx.c3Returns)
    }

    @Test
    fun c4KeepsTheRecoveredKey() {
        assertEquals(setOf(O, N), verdict(Cx.c4).keys.keys)
        holdsAll(Cx.c4, Property.P3, Property.P5)
        assertEquals(setOf(O), verdict(Cx.c4Second).keys.keys)
        holdsAll(Cx.c4Second, Property.P3)
    }

    @Test
    fun fdAndH2MatchTheHonestReference() {
        assertEquals(setOf(3, 4, 17), verdict(Cx.fd).keys.keys)
        assertEquals(setOf(L, L2, P), verdict(Cx.h2).keys.keys)
        holdsAll(Cx.fd, Property.P11)
        holdsAll(Cx.h2, Property.P11)
    }

    @Test
    fun f4AndN2LeaveTheThiefInUntilTheOwnersOtherDeviceAnswers() {
        assertEquals(mapOf(T to Rank.Trusted), verdict(Cx.f4).keys)
        assertEquals(mapOf(T to Rank.Trusted), verdict(Cx.n2).keys)
        holdsAll(Cx.f4, Property.P10, Property.Acts)
        holdsAll(Cx.n2, Property.P10, Property.Acts)
    }

    @Test
    fun n1LetsTheInceptionDeviceRevokeARecoveryEndorsedKey() {
        assertEquals(mapOf(O to Rank.Trusted), verdict(Cx.n1).keys)
        holdsAll(Cx.n1, Property.P3)
    }

    /** K3 with the thief naming N: T endorses N and X revokes it, after RM revoked T and endorsed N. */
    @Test
    fun k3KeepsNWhenTheThiefNamesIt() {
        assertEquals(setOf(O, N), verdict(Cx.k3).keys.keys)
        holdsAll(Cx.k3, Property.P5)
    }

    @Test
    fun k3ReopensWithoutRule3sJoinedContext() {
        val mutant = SixRules(SixMutant.NoJoinedContext)
        assertAll(
            { assertTrue(N !in verdict(Cx.k3, mutant).keys, "judged in X's own context, X's revocation kills RM→N") },
            { assertTrue(checked(Cx.k3, mutant).breaks(Property.P5), "P5 reds:\n${checked(Cx.k3, mutant)}") },
        )
    }

    @Test
    fun q2FourKeyKeepsTheStolenKeyOut() {
        assertEquals(mapOf(K3 to Rank.Trusted), verdict(SixRulesGraphs.q2FourKey).keys)
        holdsAll(SixRulesGraphs.q2FourKey, Property.P3)
    }

    /** Revert control: judged in the full graph, as S1's fallback does, O's revocation of 4 stops killing 3→4 once RM revokes O. */
    @Test
    fun q2FourKeyReopensWhenTheKillIsJudgedInTheFullGraph() {
        val mutant = SixRules(SixMutant.KillJudgedInFullGraph)
        assertAll(
            { assertTrue(K4 in verdict(SixRulesGraphs.q2FourKey, mutant).keys, "4 comes back") },
            { assertTrue(checked(SixRulesGraphs.q2FourKey, mutant).breaks(Property.P3), "${checked(SixRulesGraphs.q2FourKey, mutant)}") },
        )
    }

    /** The review's item-2 hole needs an amendment; v1 refuses it, so RMx never exists and its endorsement is held. */
    @Test
    fun theItem2HoleCannotBeWrittenInV1() {
        for (c in listOf(Cx.concurrentRevokerX, Cx.concurrentRevokerT)) {
            val v = verdict(c)
            val rmxEndorsement = c.statements.last()
            assertAll(
                { assertTrue(c.statements.filterIsInstance<RuleStatement.Amend<Int, Int>>().none { it.hash in v.counted }, "${c.label}: the amendment is refused") },
                { assertTrue(rmxEndorsement.hash in v.held, "${c.label}: RMx's endorsement names the refused amendment, so it is held") },
                { assertTrue(v.keys.keys.none { c.cast[it]?.honest == false }, "${c.label}: no thief key is valid: ${v.keys}") },
            )
            holdsAll(c, Property.P3)
        }
    }

    /** The SAT case: T is valid until RM revokes it, and P3 as restated holds throughout, where P3 as first written does not. */
    @Test
    fun aReEndorsedThiefIsValidUntilRecoveryRevokesIt() {
        val c = SixRulesGraphs.reEndorsedThief
        val before = c.statements.take(SixRulesGraphs.RE_ENDORSED_PREFIX)
        val original = PersonaModelChecker.checkGraph(RuleSetOnly(six), before, c.cast)
        assertAll(
            { assertEquals(mapOf(T to Rank.Trusted), six.valid(before).keys, "RM's fresh endorsement of T stands unkilled") },
            { assertEquals(emptyMap(), six.valid(c.statements).keys, "RM's revocation of T ends it") },
            { assertTrue(checked(c, prefix = SixRulesGraphs.RE_ENDORSED_PREFIX).violations.isEmpty(), "restated P3 holds before RM revokes T") },
            { assertTrue(checked(c).violations.isEmpty(), "and after") },
            { assertTrue(original.breaks(Property.P3), "P3 as first written reds here, which is why it is restated: $original") },
        )
    }

    /** Finding 1: A, trusted after RM re-endorsed it, answers the thief, and P10 now asks it to. */
    @Test
    fun aKeyReEndorsedAfterRecoveryStandsForP10() {
        val c = SixRulesGraphs.reEndorsedAfterRecovery
        assertEquals(setOf(A, T), verdict(c).keys.keys)
        holdsAll(c, Property.P10)
    }

    /** Control: under V3e's narrowed rule 7 A's revocation of T does not count, and the fixed P10 says so. */
    @Test
    fun theSameGraphRedsP10UnderV3e() {
        val c = SixRulesGraphs.reEndorsedAfterRecovery
        val v = PersonaModelChecker.checkGraph(RuleMutants.candidateV3e(readingOne = false), c.statements, c.cast)
        assertTrue(v.breaks(Property.P10), "V3e:\n$v")
    }

    /** A finding, pinned: the honest write as the Alloy model states it hands key 2 a context it is not trusted in. */
    @Test
    fun theHonestWriteIsNotClosedUnderUnion() {
        val c = SixRulesGraphs.honestWriteUnion
        val own = setOf(c.statements[1].hash)
        val ctx = Closures(c.statements).ofEntries(six.authorityContext(c.statements, 2, own))
        val withoutTheftRevocation = c.statements.dropLast(1)
        assertAll(
            { assertEquals(c.statements.map { it.hash }.toSet(), ctx, "every statement passes the honest write alone") },
            { assertEquals(emptyMap(), six.valid(c.statements).keys, "together they leave no key, 2 included") },
            { assertEquals(Rank.Trusted, six.valid(withoutTheftRevocation).keys[2], "without T's revocation, 2 is trusted") },
            { assertTrue(checked(c).breaks(Property.Acts), "so Acts reds: ${checked(c)}") },
        )
    }

    /** Revert control: judged in its own context, O's concurrent revocation of T kills RM's re-endorsement too. */
    @Test
    fun aReEndorsedThiefFallsEarlyWithoutTheJoinedContext() {
        val before = SixRulesGraphs.reEndorsedThief.statements.take(SixRulesGraphs.RE_ENDORSED_PREFIX)
        assertEquals(emptyMap(), SixRules(SixMutant.NoJoinedContext).valid(before).keys)
    }
}

/** [rules] behind a plain [RuleSet], so the checker applies the properties as first written. */
internal class RuleSetOnly(private val rules: RuleSet) : RuleSet by rules {
    override fun toString(): String = "$rules (original properties)"
}
