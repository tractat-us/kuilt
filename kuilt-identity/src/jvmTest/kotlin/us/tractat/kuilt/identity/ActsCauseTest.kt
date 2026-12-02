package us.tractat.kuilt.identity

import us.tractat.kuilt.identity.Committed.Role
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * Pins [actsCause], the classifier [SixRulesModelCheckTest] relies on to call an Acts failure
 * explained. Each graph breaks Acts under the six rules for one cause, and the classifier must name
 * that cause; a classifier that answered a wrong cause, or none, would let a new failure pass the gate
 * as an old one. One graph per cause the classifier accepts: the gate's shortest Acts
 * counterexamples from RecoveryAfterLoss and InceptionStolen, and the review of #4010's graph for a
 * key trusted only through the thief.
 */
class ActsCauseTest {
    private val six = SixRules()

    private fun cause(statements: List<RuleStatement<Int, Int>>, cast: Map<Int, KeyRole>): String {
        val detail = PersonaModelChecker.checkGraph(six, statements, cast).violations[Property.Acts]
            ?: fail("Acts holds on this graph, so it pins nothing")
        return actsCause(six, six, statements, cast, emptySet(), detail)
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
}
