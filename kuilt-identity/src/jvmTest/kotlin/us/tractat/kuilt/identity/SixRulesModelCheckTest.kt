package us.tractat.kuilt.identity

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The six-rule simplification (#3971 S1–S4) on v1's statement space, at [SixRulesRuns.gateBound]
 * and in each scenario at [SixRulesRuns.gateScenarioBound]. It pins what the six rules hold, and
 * pins each failure they show to a classified cause: a new cause, or a property that starts to
 * fail, reds here. The full comparison with V3e is `PersonaModelCheckerDeepTest.sixRulesTable`.
 */
class SixRulesModelCheckTest {
    private val holds = listOf(Property.P1, Property.P2, Property.P3, Property.P4, Property.P5, Property.P8, Property.P9, Property.P10)

    private fun pinned(name: String, rep: CheckReport) {
        println("SIX $name | states=${rep.states} | " + rep.violationCounts.entries.joinToString(" ") { "${it.key}=${it.value}" } + " | causes ${rep.causes}")
        rep.violations.groupBy { it.property }.forEach { (p, vs) -> println("SHORTEST $name $p\n${vs.minBy { it.graph.size }}") }
        rep.unexplained.forEach { println("UNEXPLAINED $name\n$it") }
        val acts = rep.causes.filterKeys { it.startsWith("Acts: ") }.values.sum()
        val p11 = rep.causes.filterKeys { !it.startsWith("Acts: ") && !it.startsWith("P5: ") }.values.sum()
        assertAll(
            { assertTrue(holds.all { rep.violationCounts[it] == 0L }, "$name: the six rules break ${holds.filter { rep.violationCounts[it] != 0L }}\n${rep.summary()}") },
            { assertEquals(rep.violationCounts[Property.Acts], acts, "$name: every Acts failure has a cause") },
            { assertEquals(rep.violationCounts[Property.P11], p11, "$name: every P11 divergence has a cause") },
            { assertTrue(rep.causes.keys.none { it.endsWith("other") || it.startsWith("other") }, "$name: an unclassified cause: ${rep.causes}\n${rep.unexplained.joinToString("")}") },
            { assertTrue(rep.preconditionsMet.getValue(Property.P3) > 0 && rep.preconditionsMet.getValue(Property.P4) > 0, "$name: P3 and P4 were never reached") },
        )
    }

    @Test
    fun atTheGateBound() = pinned("at ${SixRulesRuns.gateBound}", PersonaModelChecker.check(SixRules(), SixRulesRuns.gateBound))

    @Test
    fun inEveryScenario() {
        for (s in SixRulesRuns.scenarios) pinned("in $s", PersonaModelChecker.check(SixRules(), s, bound = SixRulesRuns.gateScenarioBound(s)))
    }
}

/** The bounds and scenarios the six-rule runs use: v1's space, null grace, no witness (Q1), no amendment. */
internal object SixRulesRuns {
    val v1Bound = DEFAULT_BOUND.copy(graceWindows = false, v1Only = true, shapes = Feature.v1Shapes)

    /** What `jvmTest`'s heap holds; the deep task runs [v1Bound] and above. */
    val gateBound = v1Bound.copy(statements = 5)

    /** The original scenarios that make sense without amendments, and the three the review of #4005 added. LateRecovery's prefix is an amendment. */
    val scenarios = listOf(Scenario.RecoveryAfterLoss, Scenario.RecoveryEndorsedTheft, Scenario.RecoveryReEndorseTheft, Scenario.InceptionStolen, Scenario.TwoDeviceTheft)

    fun boundOf(s: Scenario): ModelBound =
        if (s.bound.v1Only) s.bound else s.bound.copy(graceWindows = false, v1Only = true, shapes = s.bound.shapes - Feature.ThiefCoSignsAmendment + Feature.v1Shapes)

    fun gateScenarioBound(s: Scenario): ModelBound = boundOf(s).let { it.copy(statements = minOf(it.statements, 5)) }
}
