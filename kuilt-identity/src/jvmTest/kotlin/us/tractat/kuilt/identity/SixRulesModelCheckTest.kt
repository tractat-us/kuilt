package us.tractat.kuilt.identity

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The adopted six rules (#3971 S1–S4, [PersonaRules]) on v1's statement space, at
 * [SixRulesRuns.gateBound] and in each scenario at [SixRulesRuns.gateScenarioBound]: the gate. P1–P5
 * and P8–P12 hold, P3, P4, P5 and P10 as restated; P6 and P7 have no v1 precondition. Every Acts
 * failure has one of the four causes [actsCause] accepts, and a new cause, or a property that
 * starts to fail, reds here. The causes are pinned by name, not only by count: the gate bound must
 * reach a dead first key, and the scenarios together must reach all four. InceptionStolen reaches
 * the fourth, a device that cut itself (ruling D on #4010), at five statements; before the
 * classifier asked which statements restore the key, it called those graphs the thief's. The full
 * run is `PersonaModelCheckerDeepTest.sixRulesTable`.
 */
class SixRulesModelCheckTest {
    private val holds = listOf(
        Property.P1, Property.P2, Property.P3, Property.P4, Property.P5, Property.Survival, Property.P8, Property.P9, Property.P10, Property.P11, Property.P12,
        Property.Disjoint,
    )

    private fun pinned(name: String, rep: CheckReport) {
        println("SIX $name | states=${rep.states} | " + rep.violationCounts.entries.joinToString(" ") { "${it.key}=${it.value}" } + " | causes ${rep.causes}")
        rep.violations.groupBy { it.property }.forEach { (p, vs) -> println("SHORTEST $name $p\n${vs.minBy { it.graph.size }}") }
        rep.unexplained.forEach { println("UNEXPLAINED $name\n$it") }
        val acts = rep.causes.filterKeys { it.startsWith("Acts: ") }.values.sum()
        assertAll(
            { assertTrue(holds.all { rep.violationCounts[it] == 0L }, "$name: the six rules break ${holds.filter { rep.violationCounts[it] != 0L }}\n${rep.summary()}") },
            { assertEquals(rep.violationCounts[Property.Acts], acts, "$name: every Acts failure has a cause") },
            { assertTrue(rep.causes.keys.all { it in ACCEPTED }, "$name: a cause the classifier does not accept: ${rep.causes}\n${rep.unexplained.joinToString("")}") },
            { assertTrue(rep.preconditionsMet.getValue(Property.P3) > 0 && rep.preconditionsMet.getValue(Property.P4) > 0, "$name: P3 and P4 were never reached") },
            { assertTrue(rep.preconditionsMet.getValue(Property.P5) > 0, "$name: P5 was never reached") },
            { assertTrue(rep.preconditionsMet.getValue(Property.P12) > 0, "$name: P12 was never reached") },
            { assertTrue(rep.visits.getValue(Feature.StrangerCoSigns) > 0, "$name: no stranger co-signed a copy") },
        )
    }

    @Test
    fun atTheGateBound() {
        val rep = PersonaModelChecker.check(SixRules(), SixRulesRuns.gateBound)
        pinned("at ${SixRulesRuns.gateBound}", rep)
        assertAll(
            { assertTrue((rep.causes[DEAD_FIRST_KEY] ?: 0) > 0, "the recovery re-endorsement shapes reach a dead first key: ${rep.causes}") },
            { assertTrue(Feature.sixRulesReview.all { rep.visits.getValue(it) > 0 }, "a shape the six-rule review added was never visited: ${rep.visits}") },
        )
    }

    @Test
    fun inEveryScenario() {
        val causes = HashSet<String>()
        var survival = 0L
        for (s in SixRulesRuns.scenarios) {
            val rep = PersonaModelChecker.check(SixRulesRuns.rulesFor(s), s, bound = SixRulesRuns.gateScenarioBound(s))
            pinned("in $s", rep)
            causes += rep.causes.keys
            survival += rep.preconditionsMet.getValue(Property.Survival)
            if (s.passkeys.isNotEmpty()) {
                assertAll(
                    { assertTrue(rep.preconditionsMet.getValue(Property.Disjoint) > 0, "in $s: no reveal ever stood") },
                    { assertTrue(Feature.passkeyShapes.all { rep.visits.getValue(it) > 0 }, "in $s: a passkey shape was never visited: ${rep.visits}") },
                )
            }
        }
        assertAll(
            { assertEquals(ACCEPTED, causes, "the scenarios together reach every accepted cause, and no other") },
            { assertTrue(survival > 0, "P5's survival clause was never reached") },
        )
    }

    private companion object {
        const val DEAD_FIRST_KEY = "Acts: dead first key"
        val ACCEPTED = setOf(
            DEAD_FIRST_KEY,
            "Acts: trusted only by the thief",
            "Acts: re-endorsed while its revoker stood",
            "Acts: cut itself, an ancestor re-endorsed",
            "Acts: revealed by its passkey",
        )
    }
}

/** The bounds and scenarios the six-rule runs use: v1's space, null grace, no witness (Q1), no amendment. */
internal object SixRulesRuns {
    /**
     * v1's space with every shape it can make: [Feature.v1Shapes] and the two recovery
     * re-endorsement shapes, without which no Acts cause the six rules make is reachable.
     */
    val v1Bound = DEFAULT_BOUND.copy(graceWindows = false, v1Only = true, shapes = Feature.v1Shapes + Feature.recoveryReEndorsement)

    /** What `jvmTest`'s heap holds; the deep task runs [v1Bound] and above. */
    val gateBound = v1Bound.copy(statements = 5)

    /**
     * The original scenarios that make sense without amendments, the three the review of #4005
     * added, and #4066's passkey recovery method (#4124). LateRecovery's prefix is an amendment.
     */
    val scenarios = listOf(
        Scenario.RecoveryAfterLoss, Scenario.RecoveryEndorsedTheft, Scenario.RecoveryReEndorseTheft, Scenario.InceptionStolen, Scenario.TwoDeviceTheft,
        Scenario.PasskeyRecovery,
    )

    /** The six rules, or [mutant] of them, with the passkeys [s] is built around. */
    fun rulesFor(s: Scenario, mutant: SixMutant? = null): SixRules = SixRules(mutant, passkeys = s.passkeys)

    fun boundOf(s: Scenario): ModelBound =
        if (s.bound.v1Only) s.bound else s.bound.copy(graceWindows = false, v1Only = true, shapes = s.bound.shapes - Feature.ThiefCoSignsAmendment + Feature.v1Shapes)

    fun gateScenarioBound(s: Scenario): ModelBound = boundOf(s).let { it.copy(statements = minOf(it.statements, 5)) }
}
