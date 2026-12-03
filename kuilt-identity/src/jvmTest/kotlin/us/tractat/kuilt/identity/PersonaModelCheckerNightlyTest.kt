package us.tractat.kuilt.identity

import us.tractat.kuilt.identity.ModelCheckControls.mutant
import us.tractat.kuilt.identity.ModelCheckControls.reportFor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The full [TenRules] run at [DEFAULT_BOUND] and the rows that read it: the enumerator's coverage,
 * why the ten rules were rejected, and the rule-6 mutant. They took 496 s of a GitHub runner's
 * 15-minute `jvmTest` budget, so `jvmTest` excludes this class (#4010). Every row must pass:
 * `apple-nightly.yml`'s `persona-model-check` job runs the class each night through
 * `personaModelCheckDeep` (#4022). The by-hand measurements stay in [PersonaModelCheckerDeepTest].
 * The class takes about 140 s on a laptop and 250 s on a GitHub runner, most of it the
 * 1,180,098-state run that every row but the mutant's shares.
 */
class PersonaModelCheckerNightlyTest {
    /** The default bound and every scenario under [TenRules]: the enumerator's coverage. */
    private fun gateReports(): List<CheckReport> = listOf(reportFor(TenRules, DEFAULT_BOUND)) + Scenario.original.map { reportFor(TenRules, it) }

    /** Why the ten rules were rejected: within the bound they break P3, P4 and P10, all of which the six rules hold. */
    @Test
    fun theTenRulesBreakWhatTheSixRulesHoldWithinTheBound() {
        val report = reportFor(TenRules, DEFAULT_BOUND)
        val held = listOf(Property.P3, Property.P4, Property.P10).filter { report.violationCounts.getValue(it) == 0L }
        assertTrue(held.isEmpty(), "TenRules no longer breaks $held at $DEFAULT_BOUND: re-read #3971 S1\n${report.summary()}")
    }

    /**
     * Every property [TenRules] breaks at [DEFAULT_BOUND], as measured at `f008f790b8`: P2 26,312
     * times, P3 58, P4 274, P8 186, P10 2,208 and Acts 9,602, over 1,180,098 states. This row used
     * to assert that the ten rules break nothing. That has been false since the breaks that got them
     * rejected (#3971 S1), and nobody saw it because nothing ran the row (#4022). The set is fixed,
     * so a change to the checker that moves the ten rules' verdict either way reds here.
     */
    @Test
    fun theTenRulesBreakExactlyTheirMeasuredSetWithinTheBound() {
        val report = reportFor(TenRules, DEFAULT_BOUND)
        val broken = report.violationCounts.filterValues { it > 0L }.keys
        val measured = setOf(Property.P2, Property.P3, Property.P4, Property.P8, Property.P10, Property.Acts)
        assertEquals(measured, broken, "TenRules at $DEFAULT_BOUND\n${report.summary()}")
    }

    @Test
    fun everyFeatureIsVisited() {
        val reports = gateReports()
        // The six-rule review's shapes run only in v1's space; SixRulesModelCheckTest asserts each is visited.
        val missing = (Feature.entries - Feature.reviewOf4005 - Feature.sixRulesReview).filter { f -> reports.all { it.visits.getValue(f) == 0L } }
        assertTrue(missing.isEmpty(), "$DEFAULT_BOUND and the scenarios: never visited $missing; visits ${reports.map { it.visits }}")
    }

    @Test
    fun everyPropertysPreconditionIsMet() {
        val reports = gateReports()
        // P12 and P5's survival clause read the six rules' merge and restated recovery; SixRulesModelCheckTest asserts both are reached.
        val missing = (Property.entries - Property.P12 - Property.Survival).filter { p -> reports.all { it.preconditionsMet.getValue(p) == 0L } }
        assertTrue(missing.isEmpty(), "$DEFAULT_BOUND and the scenarios: precondition never met for $missing; met ${reports.map { it.preconditionsMet }}")
    }

    /** P5, P6 and P7 each need their scenario: the plain bound meets P5 0 times. */
    @Test
    fun eachScenarioMeetsThePropertyItIsFor() {
        val wanted = mapOf(
            Scenario.RecoveryAfterLoss to Property.P5,
            Scenario.TheftWithRecoveryMethod to Property.P5,
            Scenario.LateRecovery to Property.P6,
            Scenario.Witness to Property.P7,
            Scenario.RecoveryEndorsedTheft to Property.P3,
        )
        val missing = wanted.filter { (s, p) -> reportFor(TenRules, s).preconditionsMet.getValue(p) == 0L }
        assertTrue(missing.isEmpty(), "scenarios that never meet their property: $missing")
    }

    /** Rule 6's mutant first reds at DEFAULT_BOUND after 86,702 states: 27 s on a laptop, 81 s on a GitHub runner. */
    @Test fun mutatingRule6RedsSomeProperty() = mutant(6, DEFAULT_BOUND)
}
