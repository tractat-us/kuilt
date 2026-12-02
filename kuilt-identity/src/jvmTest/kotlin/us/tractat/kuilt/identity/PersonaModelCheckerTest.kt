package us.tractat.kuilt.identity

import us.tractat.kuilt.identity.PersonaCounterexamples as Cx
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The persona rules, model-checked (#3919). The bound is [DEFAULT_BOUND] in `jvmTest`; the
 * `personaModelCheckDeep` task, which exists only under `-Ppersona.modelcheck.deep=true`, runs this
 * same class with a larger bound passed in `persona.modelcheck.bound` (`keys,statements`).
 */
class PersonaModelCheckerTest {
    private val bound: ModelBound = System.getProperty("persona.modelcheck.bound")
        ?.split(",")?.map { it.trim().toInt() }?.let { (k, s) -> ModelBound(k, s) }
        ?: DEFAULT_BOUND

    // ---- the candidate over the whole bound ----

    @Test
    fun candidateRulesSatisfyEveryPropertyWithinTheBound() {
        val report = reportFor(CandidateRules, bound)
        assertTrue(report.violations.isEmpty(), "$bound\n${report.summary()}\n" + report.violations.joinToString("\n"))
    }

    @Test
    fun everyFeatureIsVisited() {
        val report = reportFor(CandidateRules, bound)
        val missing = Feature.entries.filter { report.visits.getValue(it) == 0L }
        assertTrue(missing.isEmpty(), "$bound: never visited $missing; visits ${report.visits}")
    }

    @Test
    fun everyPropertysPreconditionIsMet() {
        val report = reportFor(CandidateRules, bound)
        val missing = Property.entries.filter { report.preconditionsMet.getValue(it) == 0L }
        assertTrue(missing.isEmpty(), "$bound: precondition never met for $missing; met ${report.preconditionsMet}")
    }

    @Test
    fun boundCoversEveryCounterexample() {
        val outside = Cx.all.filter { Cx.keysOf(it).size > bound.keys || it.statements.size > bound.statements }
            .map { "${it.label} needs ${Cx.keysOf(it).size} keys, ${it.statements.size} statements" }
        assertTrue(Cx.keysOf(Cx.c1).size <= bound.keys && Cx.c1.statements.size <= bound.statements, "C1 is outside $bound")
        assertTrue(outside.isEmpty(), "$bound does not cover:\n" + outside.joinToString("\n"))
    }

    // ---- the second draft ----

    @Test fun secondDraftFailsC1OnP1() = control(Cx.c1, SecondDraftRules(readingB = false), Property.P1)

    @Test fun secondDraftFailsC2OnP3() = control(Cx.c2, SecondDraftRules(readingB = false), Property.P3)

    @Test fun secondDraftFailsC3OnP3() = control(Cx.c3, SecondDraftRules(readingB = false), Property.P3)

    @Test fun secondDraftFailsC3OnP4() = control(Cx.c3Returns, SecondDraftRules(readingB = false), Property.P4)

    @Test fun secondDraftFailsC4OnP5() = control(Cx.c4, SecondDraftRules(readingB = false), Property.P5)

    @Test fun secondDraftFailsC4SecondGraphOnP4() = control(Cx.c4Second, SecondDraftRules(readingB = false), Property.P4)

    @Test fun secondDraftFailsR1OnP1() = control(Cx.r1, SecondDraftRules(readingB = false), Property.P1)

    @Test fun secondDraftFailsR2ReadingAOnP8() = control(Cx.r2ReadingA, SecondDraftRules(readingB = false), Property.P8)

    @Test fun secondDraftFailsR2ReadingBOnP8() = control(Cx.r2ReadingB, SecondDraftRules(readingB = true), Property.P8)

    @Test
    fun firstDraftAndSecondDraftFailP11OnFDAndH2() {
        val failures = mutableListOf<String>()
        for (rules in listOf(FirstDraftRules, SecondDraftRules(readingB = false))) {
            for (c in listOf(Cx.fd, Cx.h2)) {
                val run = c.run ?: fail("${c.label} has no honest run")
                if (p11(rules, c.statements, run) == null) failures += "$rules passes P11 on ${c.label}"
                p11(CandidateRules, c.statements, run)?.let { failures += "the candidate fails P11 on ${c.label}: $it" }
            }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    // ---- the third draft ----

    @Test
    fun thirdDraftFailsB1OnP1() {
        for (c in listOf(Cx.b1Poisoning, Cx.b1Cycle, Cx.b1Forward)) fixedControl(c, ThirdDraftRules, Property.P1)
        enumerated(ThirdDraftRules, Property.P1)
    }

    @Test fun thirdDraftFailsB2OnP4() = control(Cx.b2, ThirdDraftRules, Property.P4)

    @Test fun thirdDraftFailsB2RetirementOnP8() = control(Cx.b2Retirement, ThirdDraftRules, Property.P8)

    @Test
    fun thirdDraftFailsB3OnP3() {
        control(Cx.b3, ThirdDraftRules, Property.P3)
        val v = CandidateRules.valid(Cx.b3.statements)
        assertTrue(v.keys.isEmpty() && !v.retired, "the candidate gives ${v.keys} on B3, not ∅")
    }

    @Test fun thirdDraftFailsB4OnP10() = control(Cx.b4, ThirdDraftRules, Property.P10)

    @Test fun thirdDraftFailsK3OnP5() = control(Cx.k3, ThirdDraftRules, Property.P5)

    @Test fun thirdDraftFailsK6OnP5() = control(Cx.k6, ThirdDraftRules, Property.P5)

    @Test
    fun k5IsAllowedUnderTheNarrowedP6AndP8AndRejectedUnderTheFullOnes() {
        val narrowed = PersonaModelChecker.checkGraph(CandidateRules, Cx.k5.statements, Cx.k5.cast)
        val full = PersonaModelChecker.checkGraph(CandidateRules, Cx.k5.statements, Cx.k5.cast, full = true)
        assertTrue(!narrowed.breaks(Property.P6) && !narrowed.breaks(Property.P8), "K5 breaks the narrowed P6/P8:\n$narrowed")
        assertTrue(full.breaks(Property.P6) || full.breaks(Property.P8), "K5 passes the full P6/P8:\n$full")
    }

    // ---- per-rule mutation controls ----

    @Test fun mutatingRule1RedsSomeProperty() = mutant(1)

    @Test fun mutatingRule2RedsSomeProperty() = mutant(2)

    @Test fun mutatingRule3RedsSomeProperty() = mutant(3)

    @Test fun mutatingRule4RedsSomeProperty() = mutant(4)

    @Test fun mutatingRule5RedsSomeProperty() = mutant(5)

    @Test fun mutatingRule6RedsSomeProperty() = mutant(6)

    @Test fun mutatingRule7RedsSomeProperty() = mutant(7)

    @Test fun mutatingRule8RedsSomeProperty() = mutant(8)

    @Test fun mutatingRule9RedsSomeProperty() = mutant(9)

    @Test fun mutatingRule10RedsSomeProperty() = mutant(10)

    // ---- the engine review's holes (#3971), against the candidate ----

    @Test fun f2BreaksP5UnderTheCandidate() = hole(Cx.f2, Property.P5, Knobs(cascade = true))

    @Test fun f3BreaksP3UnderTheCandidate() = hole(Cx.f3, Property.P3, Knobs(inceptionWitnesses = true))

    @Test fun f4BreaksP10UnderTheCandidate() = hole(Cx.f4, Property.P10, Knobs(noLongerTrusted = true))

    /** Iain's ruling on #3971: only trusted keys co-sign. The candidate voids the amendment; V2 counts it. */
    @Test
    fun anOrdinaryKeysMissingCoSignatureVoidsNothingUnderV2() {
        val n = 6
        val c = Cx.ordinaryCoSigner
        assertTrue(n !in CandidateRules.valid(c.statements).keys, "the candidate already counts the amendment")
        for (readingOne in listOf(false, true)) {
            val v = RuleMutants.candidateV2(readingOne).valid(c.statements)
            assertTrue(v.keys[n] == Rank.Trusted, "${RuleMutants.candidateV2(readingOne)} gives ${v.keys}")
        }
    }

    // ---- the engine copy and V2 ----

    @Test
    fun configurableRulesWithNoKnobAgreeWithTheCandidate() {
        for (c in Cx.all) {
            val want = CandidateRules.valid(c.statements)
            val got = RuleMutants.Baseline.valid(c.statements)
            assertTrue(want.keys == got.keys && want.retired == got.retired && want.counted == got.counted && want.forks == got.forks, "${c.label}: $want vs $got")
        }
        val report = PersonaModelChecker.check(RuleMutants.Baseline, SMOKE_BOUND, Property.entries.toSet(), baseline = CandidateRules)
        assertTrue(report.violations.isEmpty(), "the copy differs from the candidate:\n" + report.violations.joinToString("\n"))
    }

    @Test
    fun candidateV2ReadingTwoSatisfiesEveryPropertyWithinTheBound() = v2(readingOne = false)

    @Test
    fun candidateV2ReadingOneSatisfiesEveryPropertyWithinTheBound() = v2(readingOne = true)

    private fun v2(readingOne: Boolean) {
        val rules = RuleMutants.candidateV2(readingOne)
        val holes = listOf(Cx.f2 to Property.P5, Cx.f3 to Property.P3, Cx.f4 to Property.P10)
            .mapNotNull { (c, p) -> PersonaModelChecker.checkGraph(rules, c.statements, c.cast).violations[p]?.let { "${c.label} still breaks $p: $it" } }
        val report = reportFor(rules, bound)
        println("$rules at $bound\n${report.summary()}\n" + report.violations.joinToString("\n"))
        assertTrue(holes.isEmpty() && report.violations.isEmpty(), "$rules at $bound\n${holes.joinToString("\n")}\n${report.summary()}\n" + report.violations.joinToString("\n"))
    }

    // ---- helpers ----

    /** The fixed graph breaks [property] under [rejected] and holds it under the candidate; the enumeration finds one too. */
    private fun control(c: Counterexample, rejected: RuleSet, property: Property) {
        fixedControl(c, rejected, property)
        enumerated(rejected, property)
    }

    private fun fixedControl(c: Counterexample, rejected: RuleSet, property: Property) {
        val bad = PersonaModelChecker.checkGraph(rejected, c.statements, c.cast, c.run)
        val good = PersonaModelChecker.checkGraph(CandidateRules, c.statements, c.cast, c.run)
        assertTrue(property in bad.met, "${c.label}: $property's precondition never holds\n$c")
        assertTrue(bad.breaks(property), "$rejected does not break $property on ${c.label}:\n$bad\n$c")
        assertTrue(!good.breaks(property), "the candidate breaks $property on ${c.label} too:\n$good\n$c")
    }

    private fun enumerated(rules: RuleSet, property: Property) {
        val report = PersonaModelChecker.check(rules, bound, setOf(property))
        assertTrue(report.violationsOf(property).isNotEmpty(), "enumerating $rules at $bound finds no $property violation (${report.states} states)")
        println("$rules: $property found after ${report.states} states, ${report.millis} ms\n${report.violationsOf(property).first()}")
    }

    /** A mutant reds a property on a graph where the candidate holds it. */
    private fun mutant(rule: Int) {
        val rules = RuleMutants.rule(rule)
        val report = PersonaModelChecker.check(rules, bound, Property.entries.toSet(), baseline = CandidateRules)
        assertTrue(report.violations.isNotEmpty(), "$rules reds nothing the candidate holds at $bound (${report.states} states)")
        println("$rules reds ${report.violations.first().property} after ${report.states} states\n${report.violations.first()}")
    }

    /**
     * A required hole: the fixed graph breaks [property] under the candidate and not under the
     * candidate with only its [fix]; the enumeration finds a graph the same, where the candidate
     * breaks [property] and the fix holds it.
     */
    private fun hole(c: Counterexample, property: Property, fix: Knobs) {
        val fixed = ConfigurableRules(fix, "Candidate + $fix")
        val under = PersonaModelChecker.checkGraph(CandidateRules, c.statements, c.cast)
        val after = PersonaModelChecker.checkGraph(fixed, c.statements, c.cast)
        assertTrue(under.breaks(property), "the candidate holds $property on ${c.label}:\n$under\n$c")
        assertTrue(!after.breaks(property), "$fixed still breaks $property on ${c.label}:\n$after\n$c")
        val report = PersonaModelChecker.check(CandidateRules, bound, setOf(property), baseline = fixed)
        assertTrue(report.violationsOf(property).isNotEmpty(), "enumerating at $bound finds no ${c.label}-shaped $property violation (${report.states} states): a pruning or bound defect")
        println("${c.label}: found after ${report.states} states\n${report.violationsOf(property).first()}")
    }

    private companion object {
        private val reports = HashMap<Pair<String, ModelBound>, CheckReport>()

        fun reportFor(rules: RuleSet, bound: ModelBound): CheckReport = reports.getOrPut(rules.toString() to bound) {
            PersonaModelChecker.check(rules, bound).also { println("$rules at $bound\n${it.summary()}") }
        }
    }
}
