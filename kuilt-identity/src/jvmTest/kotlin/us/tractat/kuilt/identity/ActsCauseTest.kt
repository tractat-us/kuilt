package us.tractat.kuilt.identity

import us.tractat.kuilt.identity.Committed.Role
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Pins [actsCause], the classifier [SixRulesModelCheckTest] relies on to call an Acts failure
 * explained. Each graph breaks Acts under the six rules for one cause, and the classifier must name
 * that cause; a classifier that answered a wrong cause, or none, would let a new failure pass the gate
 * as an old one. At least one graph per cause the classifier accepts: the gate's shortest Acts
 * counterexamples from RecoveryAfterLoss and InceptionStolen, the review of #4010's graph for a key
 * trusted only through the thief, and the design wall's graph and its two variants (ruling D).
 */
class ActsCauseTest {
    private val six = SixRules()

    private fun cause(statements: List<RuleStatement<Int, Int>>, cast: Map<Int, KeyRole>, beforeTheft: Set<Int> = emptySet()): String {
        val detail = PersonaModelChecker.checkGraph(six, statements, cast, beforeTheft = beforeTheft).violations[Property.Acts]
            ?: fail("Acts holds on this graph, so it pins nothing")
        return actsCause(six, six, statements, cast, beforeTheft, detail)
    }

    /** One of the wall's graphs and its cause: the detail must name owner device 4, as the deep run's did. */
    private fun wallCause(statements: List<RuleStatement<Int, Int>>, beforeTheft: Set<Int>): String {
        val detail = PersonaModelChecker.checkGraph(six, statements, wallCast, beforeTheft = beforeTheft).violations[Property.Acts]
            ?: fail("Acts holds on this graph, so it pins nothing")
        assertTrue(detail.startsWith("owner key 4 "), "the wall's failure is device 4's, not: $detail")
        return actsCause(six, six, statements, wallCast, beforeTheft, detail)
    }

    /** `inc(1, RM 2)`; 1→3; the thief 3 revokes 1; RM re-endorses 1. A revoked first key is never valid again (rule 5). */
    @Test
    fun aRevokedFirstKeyIsADeadFirstKey() {
        val g = RuleGraph().run {
            val inc = incept(1, committed = setOf(Committed(2, Role.Recovery)))
            val e = endorse(by = 1, key = 3, ctx = listOf(inc))
            val r = revoke(by = 3, key = 1, ctx = listOf(e))
            endorseAsRecovery(rm = 2, key = 1, ctx = listOf(r))
            statements
        }
        assertEquals("dead first key", cause(g, mapOf(1 to KeyRole.Owner, 2 to KeyRole.Recovery, 3 to KeyRole.Stolen)))
    }

    /** `inc(1, RM 2)`; 1→3; the thief, holding 1, revokes 3; RM re-endorses 3 while 1 still stands (rule 3). */
    @Test
    fun aRecoveryEndorsementThatSawTheRevocationIsKilled() {
        val g = RuleGraph().run {
            val inc = incept(1, committed = setOf(Committed(2, Role.Recovery)))
            val e = endorse(by = 1, key = 3, ctx = listOf(inc))
            val r = revoke(by = 1, key = 3, ctx = listOf(e))
            endorseAsRecovery(rm = 2, key = 3, ctx = listOf(r))
            statements
        }
        assertEquals("re-endorsed while its revoker stood", cause(g, mapOf(1 to KeyRole.Stolen, 2 to KeyRole.Recovery, 3 to KeyRole.Owner)))
    }

    /**
     * `inc(1)`; 1→2 ordinary; 1→3 trusted, and the thief holds 3; 3→2 trusted. Key 2 is trusted only
     * through the thief's endorsement, so what made it a key gives it no authority, and under ruling A
     * on #3971 the honest write keeps nothing more. The review of #4010's finding 3 graph.
     */
    @Test
    fun aKeyTrustedOnlyThroughTheThiefCannotAct() {
        val g = RuleGraph().run {
            val inc = incept(1)
            val ordinary = endorse(by = 1, key = 2, rank = Rank.Ordinary, ctx = listOf(inc))
            val stolen = endorse(by = 1, key = 3, ctx = listOf(ordinary))
            endorse(by = 3, key = 2, ctx = listOf(stolen))
            statements
        }
        assertEquals("trusted only by the thief", cause(g, mapOf(1 to KeyRole.Owner, 2 to KeyRole.Owner, 3 to KeyRole.Stolen)))
    }

    /**
     * `inc(1, RM 2)`; 1→3; 3 revokes the first key keeping nothing, which cuts 1→3 (rule 5); RM
     * endorses 4, and the thief holds 4; 4→3. The owner's own statements leave 3 untrusted, and only
     * the thief's endorsement makes it trusted again: RecoveryEndorsedTheft's shortest graph once
     * ruling A applies.
     */
    @Test
    fun aKeyThatCutItselfAndIsTrustedOnlyThroughTheThiefCannotAct() {
        val g = RuleGraph().run {
            val inc = incept(1, committed = setOf(Committed(2, Role.Recovery)))
            val e = endorse(by = 1, key = 3, ctx = listOf(inc))
            val r = revoke(by = 3, key = 1, ctx = listOf(e))
            val stolen = endorseAsRecovery(rm = 2, key = 4, ctx = listOf(r))
            endorse(by = 4, key = 3, ctx = listOf(e, stolen, r))
            statements
        }
        assertEquals(
            "trusted only by the thief",
            cause(g, mapOf(1 to KeyRole.Owner, 2 to KeyRole.Recovery, 3 to KeyRole.Owner, 4 to KeyRole.Stolen)),
        )
    }

    /**
     * The design wall on #4010 (InceptionStolen at (4,6)): `inc(1, RM 2)`; 1→3 before the theft;
     * 3→4; the thief, holding 1, endorses 3 again; 4 revokes the first key keeping nothing, which
     * cuts its own chain (rule 5); RM re-endorses 3. The whole graph trusts 4 through 2→3→4, but 4's
     * base does not, and under ruling A the write stops there (ruling D).
     */
    @Test
    fun aDeviceThatRevokedTheFirstKeyAndWhoseParentWasReEndorsedCannotAct() {
        val (g, beforeTheft) = wallGraph { again, _ ->
            val cut = revoke(by = 4, key = 1, ctx = listOf(again))
            endorseAsRecovery(rm = 2, key = 3, ctx = listOf(cut))
        }
        assertEquals(SELF_CUT, wallCause(g, beforeTheft))
    }

    /** The wall's first variant: 4 revokes its parent 3 instead, keeping nothing, and RM re-endorses 3. */
    @Test
    fun aDeviceThatRevokedItsParentAndWhoseParentWasReEndorsedCannotAct() {
        val (g, beforeTheft) = wallGraph { again, _ ->
            val cut = revoke(by = 4, key = 3, ctx = listOf(again))
            endorseAsRecovery(rm = 2, key = 3, ctx = listOf(cut))
        }
        assertEquals(SELF_CUT, wallCause(g, beforeTheft))
    }

    /**
     * The wall's second variant: 4 revokes its parent 3, and only the thief's later 1→4 makes 4
     * trusted. The device cut itself, but nothing re-endorsed an ancestor: the thief endorsed 4
     * directly, so the cause is the thief's. Its base holds the thief's 1→3, which the classifier's
     * old "every base statement honest" test refused; it now asks which statements restore 4.
     */
    @Test
    fun aDeviceThatCutItselfAndIsTrustedOnlyThroughTheThiefsLaterEndorsementCannotAct() {
        val (g, beforeTheft) = wallGraph { again, pair ->
            revoke(by = 4, key = 3, ctx = listOf(again))
            endorse(by = 1, key = 4, ctx = listOf(again, pair))
        }
        assertEquals("trusted only by the thief", wallCause(g, beforeTheft))
    }

    /**
     * The self-cut shape with the thief restoring 4 as well, from InceptionStolen at (4,6): 4 revokes
     * its parent 3 keeping nothing, RM re-endorses 3, and the thief, holding 1, endorses 4 too (or,
     * in [aDeviceThatCutItselfIsReEndorsedByBothTheRecoveryMethodAndTheThiefCannotAct], 3). Either
     * restoration alone makes 4 trusted, so neither is the only one; with the thief's statements set
     * aside it is ruling D's shape, and ruling A refuses the thief's help anyway.
     */
    @Test
    fun aDeviceThatCutItselfAndIsRestoredByTheRecoveryMethodAndTheThiefCannotAct() {
        val (g, beforeTheft) = selfCutThenRecovered { e, pair, _ -> endorse(by = 1, key = 4, ctx = listOf(e, pair)) }
        assertEquals(SELF_CUT, wallCause(g, beforeTheft))
    }

    /** As above, with the thief re-endorsing 4's parent 3 after seeing 4's revocation of it. */
    @Test
    fun aDeviceThatCutItselfIsReEndorsedByBothTheRecoveryMethodAndTheThiefCannotAct() {
        val (g, beforeTheft) = selfCutThenRecovered { e, pair, cut -> endorse(by = 1, key = 3, ctx = listOf(e, pair, cut)) }
        assertEquals(SELF_CUT, wallCause(g, beforeTheft))
    }

    /**
     * `inc(1, RM 2)`; 1→3 before the theft; 3→4; 4 revokes its parent 3 keeping nothing; RM
     * re-endorses 3; then [thief] adds the stolen first key's statement.
     */
    private fun selfCutThenRecovered(
        thief: RuleGraph.(e: RuleStatement<Int, Int>, pair: RuleStatement<Int, Int>, cut: RuleStatement<Int, Int>) -> Unit,
    ): Pair<List<RuleStatement<Int, Int>>, Set<Int>> = RuleGraph().run {
        val inc = incept(1, committed = setOf(Committed(2, Role.Recovery)))
        val e = endorse(by = 1, key = 3, ctx = listOf(inc))
        val pair = endorse(by = 3, key = 4, ctx = listOf(e))
        val cut = revoke(by = 4, key = 3, ctx = listOf(pair))
        endorseAsRecovery(rm = 2, key = 3, ctx = listOf(cut))
        thief(e, pair, cut)
        statements to setOf(e.hash)
    }

    /**
     * Ruling D's other half: the device's own fresh endorsement restores its ability to sign. The
     * wall's graph with RM endorsing 4 instead of its parent: the honest write takes RM's
     * endorsement as what made 4 a key, so Acts holds.
     */
    @Test
    fun aRecoveryEndorsementOfTheDeviceItselfRestoresItsAbilityToSign() {
        val (g, beforeTheft) = wallGraph { again, _ ->
            val cut = revoke(by = 4, key = 1, ctx = listOf(again))
            endorseAsRecovery(rm = 2, key = 4, ctx = listOf(cut))
        }
        assertEquals(null, PersonaModelChecker.checkGraph(six, g, wallCast, beforeTheft = beforeTheft).violations[Property.Acts])
    }

    /**
     * The wall's prefix: `inc(1, RM 2)`; 1→3 before the theft; 3→4; the thief, holding 1, endorses 3
     * again. [rest] adds the rest on top of the thief's endorsement and 3→4. Returns the graph and
     * what 1 signed before the theft.
     */
    private fun wallGraph(rest: RuleGraph.(again: RuleStatement<Int, Int>, pair: RuleStatement<Int, Int>) -> Unit): Pair<List<RuleStatement<Int, Int>>, Set<Int>> =
        RuleGraph().run {
            val inc = incept(1, committed = setOf(Committed(2, Role.Recovery)))
            val e = endorse(by = 1, key = 3, ctx = listOf(inc))
            val pair = endorse(by = 3, key = 4, ctx = listOf(e))
            val again = endorse(by = 1, key = 3, ctx = listOf(e, pair))
            rest(again, pair)
            statements to setOf(e.hash)
        }

    /**
     * `inc(1, RM 2)`, where RM is a passkey over 3; 1→4, and the thief holds 4; 1→3; RM revokes 4
     * from a context without 1→3, as option B writes, and so reveals 3 (#4066). The reveal kills
     * 1→3, and the device writer refuses to sign with 3: PasskeyRecovery's accepted cost. With a
     * P-256 method the same graph breaks no Acts, so the reveal is the cause and not the graph.
     */
    @Test
    fun aKeyItsPasskeyRevealedIsRevealedByItsPasskey() {
        val passkey = SixRules(passkeys = mapOf(2 to 3))
        fun graph(reveals: Int?) = RuleGraph().run {
            val inc = incept(1, committed = setOf(Committed(2, Role.Recovery)))
            val stolen = endorse(by = 1, key = 4, ctx = listOf(inc))
            endorse(by = 1, key = 3, ctx = listOf(stolen))
            revokeAsRecovery(rm = 2, key = 4, ctx = listOf(stolen), reveals = reveals)
            statements
        }
        val cast = mapOf(1 to KeyRole.Owner, 2 to KeyRole.Recovery, 3 to KeyRole.Owner, 4 to KeyRole.Stolen)
        val g = graph(reveals = 3)
        val detail = PersonaModelChecker.checkGraph(passkey, g, cast).violations[Property.Acts] ?: fail("Acts holds on this graph, so it pins nothing")
        assertAll(
            { assertTrue(detail.startsWith("owner key 3 "), "the failure is key 3's, not: $detail") },
            { assertEquals("revealed by its passkey", actsCause(passkey, passkey, g, cast, emptySet(), detail)) },
            { assertEquals(null, PersonaModelChecker.checkGraph(six, graph(reveals = null), cast).violations[Property.Acts], "a P-256 method reveals nothing") },
        )
    }

    /** A recovery method that cannot act is no accepted cause: under the six rules it never happens, so it must red the gate. */
    @Test
    fun aRecoveryMethodThatCannotActIsAFinding() {
        val g = SixRulesGraphs.q2FourKey.statements
        assertEquals("other", actsCause(six, six, g, SixRulesGraphs.q2FourKey.cast, emptySet(), "recovery method 7 cannot act: an endorsement does not count"))
    }

    /** An owner key that fails Acts for neither accepted reason is a finding, not an explained failure. */
    @Test
    fun anOwnerKeyThatFailsForAnotherReasonIsAFinding() {
        val c = SixRulesGraphs.q2FourKey
        assertEquals("other", actsCause(six, six, c.statements, c.cast, emptySet(), "owner key 3 cannot act: its authority context gives {}"))
    }

    private companion object {
        const val SELF_CUT = "cut itself, an ancestor re-endorsed"

        /** The design wall's cast: the thief holds the first key, and 3 and 4 are the owner's devices. */
        val wallCast = mapOf(1 to KeyRole.Stolen, 2 to KeyRole.Recovery, 3 to KeyRole.Owner, 4 to KeyRole.Owner)
    }
}
