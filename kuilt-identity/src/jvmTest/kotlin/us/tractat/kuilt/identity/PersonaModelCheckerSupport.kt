package us.tractat.kuilt.identity

import kotlin.test.assertTrue

/** The assertions [PersonaModelCheckerTest], [PersonaModelCheckerNightlyTest] and [PersonaModelCheckerDeepTest] share. */
internal object ModelCheckControls {
    private val reports = HashMap<Pair<String, ModelBound>, CheckReport>()

    /** One full run per rule set and bound per JVM, shared by the tests that read it. */
    fun reportFor(rules: RuleSet, bound: ModelBound): CheckReport = reports.getOrPut(rules.toString() to bound) {
        PersonaModelChecker.check(rules, bound).also { println("$rules at $bound\n${it.summary()}") }
    }

    private val scenarioReports = HashMap<Pair<String, Scenario>, CheckReport>()

    /** One full run per rule set and scenario per JVM. */
    fun reportFor(rules: RuleSet, scenario: Scenario): CheckReport = scenarioReports.getOrPut(rules.toString() to scenario) {
        PersonaModelChecker.check(rules, scenario).also { println("$rules in $scenario at ${scenario.bound}\n${it.summary()}") }
    }

    /** A mutant reds, within [scenario], a property the candidate holds on the same graph. */
    fun mutant(rule: Int, scenario: Scenario) {
        val rules = RuleMutants.rule(rule)
        val report = PersonaModelChecker.check(rules, scenario, Property.entries.toSet(), baseline = TenRules)
        assertTrue(report.violations.isNotEmpty(), "$rules reds nothing the candidate holds in $scenario (${report.states} states)")
        println("$rules reds ${report.violations.first().property} in $scenario after ${report.states} states, ${report.millis} ms\n${report.violations.first()}")
    }

    fun fits(c: Counterexample, bound: ModelBound): Boolean =
        PersonaCounterexamples.keysOf(c).size <= bound.keys && c.statements.size <= bound.statements

    /** No violation of any property within [bound]. */
    fun satisfiesEverything(rules: RuleSet, bound: ModelBound) {
        val report = reportFor(rules, bound)
        assertTrue(report.violations.isEmpty(), "$rules at $bound\n${report.summary()}\n" + report.violations.joinToString("\n"))
    }

    /**
     * The fixed graph breaks [property] under [rejected] and holds it under the adopted six rules,
     * on what v1 admits of it.
     */
    fun fixedControl(c: Counterexample, rejected: RuleSet, property: Property) {
        val bad = PersonaModelChecker.checkGraph(rejected, c.statements, c.cast, c.run)
        val good = PersonaModelChecker.checkGraph(SixRules(), v1Admissible(c.statements), c.cast, c.run)
        assertTrue(property in bad.met, "${c.label}: $property's precondition never holds\n$c")
        assertTrue(bad.breaks(property), "$rejected does not break $property on ${c.label}:\n$bad\n$c")
        assertTrue(!good.breaks(property), "the six rules break $property on ${c.label} too:\n$good\n$c")
    }

    /** Enumerating [rules] within [bound] finds a violation of [property]. */
    fun enumerated(rules: RuleSet, property: Property, bound: ModelBound) {
        val report = PersonaModelChecker.check(rules, bound, setOf(property))
        assertTrue(report.violationsOf(property).isNotEmpty(), "enumerating $rules at $bound finds no $property violation (${report.states} states)")
        println("$rules: $property found after ${report.states} states, ${report.millis} ms\n${report.violationsOf(property).first()}")
    }

    /** A mutant reds a property on a graph where the candidate holds it. */
    fun mutant(rule: Int, bound: ModelBound) {
        val rules = RuleMutants.rule(rule)
        val report = PersonaModelChecker.check(rules, bound, Property.entries.toSet(), baseline = TenRules)
        assertTrue(report.violations.isNotEmpty(), "$rules reds nothing the candidate holds at $bound (${report.states} states)")
        println("$rules reds ${report.violations.first().property} after ${report.states} states, ${report.millis} ms\n${report.violations.first()}")
    }

    /** A required hole: the fixed graph breaks [property] under the candidate, and not with only its [fix]. */
    fun holeOnItsGraph(c: Counterexample, property: Property, fix: Knobs) {
        val fixed = ConfigurableRules(fix, "Candidate + $fix")
        val under = PersonaModelChecker.checkGraph(TenRules, c.statements, c.cast)
        val after = PersonaModelChecker.checkGraph(fixed, c.statements, c.cast)
        assertTrue(under.breaks(property), "the candidate holds $property on ${c.label}:\n$under\n$c")
        assertTrue(!after.breaks(property), "$fixed still breaks $property on ${c.label}:\n$after\n$c")
    }

    /** The enumeration finds a graph where the candidate breaks [property] and the candidate with only [fix] holds it. */
    fun holeEnumerated(c: Counterexample, property: Property, fix: Knobs, bound: ModelBound) {
        val fixed = ConfigurableRules(fix, "Candidate + $fix")
        val report = PersonaModelChecker.check(TenRules, bound, setOf(property), baseline = fixed)
        assertTrue(report.violationsOf(property).isNotEmpty(), "enumerating at $bound finds no ${c.label}-shaped $property violation (${report.states} states): a pruning or bound defect")
        println("${c.label}: found after ${report.states} states, ${report.millis} ms\n${report.violationsOf(property).first()}")
    }
}
