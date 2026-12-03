package us.tractat.kuilt.identity

import us.tractat.kuilt.identity.ModelCheckControls.enumerated
import us.tractat.kuilt.identity.ModelCheckControls.holeEnumerated
import us.tractat.kuilt.identity.ModelCheckControls.mutant
import us.tractat.kuilt.identity.ModelCheckControls.reportFor
import us.tractat.kuilt.identity.ModelCheckControls.satisfiesEverything
import us.tractat.kuilt.identity.PersonaCounterexamples as Cx
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The model checker's heavy runs: each takes minutes at [DEFAULT_BOUND] and more above it, so
 * `jvmTest` excludes this class. It runs only in `personaModelCheckDeep`, which exists only under
 * `-Ppersona.modelcheck.deep=true` and passes the bound in `persona.modelcheck.bound`
 * (`keys,statements`); `persona.modelcheck.graceWindows=false` gives v1's null-grace space. The
 * rows pinned to [DEFAULT_BOUND] moved here from [PersonaModelCheckerTest] when they outgrew a
 * GitHub runner's `jvmTest` budget (#4010); they run at that bound whatever the task passes.
 */
class PersonaModelCheckerDeepTest {
    private val bound: ModelBound = run {
        // ALLOW-selfSkipGate: the bound the deep task passes in; the task, not the read, gates the run
        val (k, s) = System.getProperty("persona.modelcheck.bound")?.split(",")?.map { it.trim().toInt() }
            ?: listOf(DEFAULT_BOUND.keys, DEFAULT_BOUND.statements)
        // ALLOW-selfSkipGate: picks the grace-window space, never whether the run happens
        ModelBound(k, s, graceWindows = System.getProperty("persona.modelcheck.graceWindows") != "false")
    }

    // ---- the full ten-rule run at DEFAULT_BOUND, and the rows that read it (from PersonaModelCheckerTest, #4010) ----
    // Pinned at DEFAULT_BOUND, not at the deep bound, so each row checks what it checked in `jvmTest`.

    /** The default bound and every scenario under [TenRules]: the enumerator's coverage. */
    private fun gateReports(): List<CheckReport> = listOf(reportFor(TenRules, DEFAULT_BOUND)) + Scenario.original.map { reportFor(TenRules, it) }

    /** Why the ten rules were rejected: within the bound they break P3, P4 and P10, all of which the six rules hold. */
    @Test
    fun theTenRulesBreakWhatTheSixRulesHoldWithinTheBound() {
        val report = reportFor(TenRules, DEFAULT_BOUND)
        val held = listOf(Property.P3, Property.P4, Property.P10).filter { report.violationCounts.getValue(it) == 0L }
        assertTrue(held.isEmpty(), "TenRules no longer breaks $held at $DEFAULT_BOUND: re-read #3971 S1\n${report.summary()}")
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

    // ---- full runs ----

    @Test fun candidateSatisfiesEveryProperty() = satisfiesEverything(TenRules, bound)

    @Test fun candidateV2ReadingOneSatisfiesEveryProperty() = satisfiesEverything(RuleMutants.candidateV2(readingOne = true), bound)

    @Test fun candidateV2ReadingTwoSatisfiesEveryProperty() = satisfiesEverything(RuleMutants.candidateV2(readingOne = false), bound)

    @Test fun candidateV3SatisfiesEveryProperty() = satisfiesEverything(RuleMutants.CandidateV3, bound)

    @Test fun candidateV3bSatisfiesEveryProperty() = satisfiesEverything(RuleMutants.CandidateV3b, bound)

    /**
     * Every variant at [bound], with grace windows and without (v1's space), run side by side on
     * `persona.modelcheck.threads` threads; prints one row per run and fails if any has a violation.
     */
    @Test
    fun variantTable() {
        val variants = listOf(
            TenRules, RuleMutants.candidateV2(readingOne = true), RuleMutants.CandidateV3, RuleMutants.CandidateV3b,
            RuleMutants.candidateV3c(true), RuleMutants.candidateV3d(true), RuleMutants.candidateV3d(false), RuleMutants.candidateV3e(true),
        )
        val runs = variants.flatMap { r -> listOf(r to bound.copy(graceWindows = true), r to bound.copy(graceWindows = false)) }
        // ALLOW-selfSkipGate: a thread count, never whether the run happens
        val pool = java.util.concurrent.Executors.newFixedThreadPool(System.getProperty("persona.modelcheck.threads")?.toInt() ?: 4)
        val futures = runs.map { (r, b) -> pool.submit<Pair<String, CheckReport>> { "$r grace=${b.graceWindows}" to PersonaModelChecker.check(r, b) } }
        val rows = futures.map { it.get() }
        pool.shutdown()
        val table = rows.joinToString("\n") { (name, rep) ->
            "ROW $name | states=${rep.states} ms=${rep.millis} | " +
                rep.violationCounts.entries.joinToString(" ") { "${it.key}=${it.value}" } +
                " | met " + rep.preconditionsMet.entries.joinToString(" ") { "${it.key}=${it.value}" }
        }
        println(table)
        for ((name, rep) in rows) {
            for ((p, vs) in rep.violations.groupBy { it.property }) println("SHORTEST $name $p\n${vs.minBy { it.graph.size }}")
        }
        kotlin.test.assertTrue(rows.all { it.second.violations.isEmpty() }, table)
    }

    @Test fun candidateV3dSatisfiesEveryProperty() = satisfiesEverything(RuleMutants.candidateV3d(true), bound)

    /**
     * The rule sets #3971 chooses between, at [bound] and in every [Scenario], on
     * `persona.modelcheck.threads` threads. Each row prints as its run ends, so a run cut short by
     * the task's timeout still leaves the rows it finished. `persona.modelcheck.scenarios=false`
     * skips the scenarios. Reports only: the candidates are known to break properties.
     */
    @Test
    fun countTable() {
        val variants = listOf(
            TenRules, RuleMutants.candidateV2(readingOne = true), RuleMutants.candidateV3d(true), RuleMutants.candidateV3e(true),
        )
        // ALLOW-selfSkipGate: drops the scenario rows; the bound rows always run
        val scenarios = if (System.getProperty("persona.modelcheck.scenarios") == "false") emptyList() else Scenario.original
        val runs: List<Pair<String, () -> CheckReport>> = variants.flatMap { r ->
            listOf<Pair<String, () -> CheckReport>>("$r at $bound" to { PersonaModelChecker.check(r, bound) }) +
                scenarios.map { s -> "$r in $s" to { PersonaModelChecker.check(r, s) } }
        }
        // ALLOW-selfSkipGate: a thread count, never whether the run happens
        val pool = java.util.concurrent.Executors.newFixedThreadPool(System.getProperty("persona.modelcheck.threads")?.toInt() ?: 4)
        runs.map { (name, run) ->
            pool.submit {
                val rep = run()
                val row = "COUNT $name | states=${rep.states} ms=${rep.millis} | " +
                    rep.violationCounts.entries.joinToString(" ") { "${it.key}=${it.value}" } +
                    " | met " + rep.preconditionsMet.entries.joinToString(" ") { "${it.key}=${it.value}" }
                synchronized(this) { println(row); System.out.flush() }
            }
        }.forEach { it.get() }
        pool.shutdown()
    }

    /**
     * The six-rule simplification against V3e with Reading 2, on v1's space (null grace, no
     * witness, no amendment: Q1, Q5, #3971 S2), at [bound] and in [SixRulesRuns.scenarios], on
     * `persona.modelcheck.threads` threads. `persona.modelcheck.shapes` replaces the bound's shapes
     * and `persona.modelcheck.scenarioBound` every scenario's bound; `persona.modelcheck.scenarios=false`
     * skips the scenarios, a comma-separated list of scenario names runs only those, and
     * `persona.modelcheck.sixOnly=true` skips V3e. Reports only: each row, its
     * causes, and each property's shortest counterexample print as the run ends.
     */
    @Test
    fun sixRulesTable() {
        // ALLOW-selfSkipGate: picks the shapes, never whether the run happens
        val shapes = System.getProperty("persona.modelcheck.shapes").orEmpty().split(",").map { it.trim() }.filter { it.isNotEmpty() }.map { Feature.valueOf(it) }.toSet()
        // ALLOW-selfSkipGate: picks the scenario bound, never whether the run happens
        val scenarioBound = System.getProperty("persona.modelcheck.scenarioBound").orEmpty().split(",").map { it.trim() }.filter { it.isNotEmpty() }.map { it.toInt() }
        val v1 = bound.copy(graceWindows = false, v1Only = true, shapes = shapes.ifEmpty { SixRulesRuns.v1Bound.shapes })
        fun scenarioBoundOf(s: Scenario): ModelBound {
            val b = SixRulesRuns.boundOf(s)
            val sized = if (scenarioBound.size == 2) b.copy(keys = scenarioBound[0], statements = scenarioBound[1]) else b
            return if (shapes.isEmpty()) sized else sized.copy(shapes = shapes)
        }
        // ALLOW-selfSkipGate: drops the scenario rows, or keeps the named ones; the bound rows always run
        val scenarios = when (val named = System.getProperty("persona.modelcheck.scenarios").orEmpty()) {
            "false" -> emptyList()
            "", "true" -> SixRulesRuns.scenarios
            else -> named.split(",").map { Scenario.valueOf(it.trim()) }
        }
        // ALLOW-selfSkipGate: drops V3e's rows; the six-rule rows always run
        val variants = if (System.getProperty("persona.modelcheck.sixOnly") == "true") listOf(SixRules()) else listOf(SixRules(), RuleMutants.candidateV3e(readingOne = false))
        val runs: List<Pair<String, () -> CheckReport>> = variants.flatMap { r ->
            listOf<Pair<String, () -> CheckReport>>("$r at $v1" to { PersonaModelChecker.check(r, v1) }) +
                scenarios.map { s -> "$r in $s at ${scenarioBoundOf(s)}" to { PersonaModelChecker.check(r, s, bound = scenarioBoundOf(s)) } }
        }
        // ALLOW-selfSkipGate: a thread count, never whether the run happens
        val pool = java.util.concurrent.Executors.newFixedThreadPool(System.getProperty("persona.modelcheck.threads")?.toInt() ?: 4)
        runs.map { (name, run) ->
            pool.submit {
                val rep = run()
                val text = buildString {
                    appendLine("SIX $name | states=${rep.states} ms=${rep.millis} | " + rep.violationCounts.entries.joinToString(" ") { "${it.key}=${it.value}" } +
                        " | met " + rep.preconditionsMet.entries.joinToString(" ") { "${it.key}=${it.value}" } + " | causes ${rep.causes}")
                    rep.violations.groupBy { it.property }.forEach { (p, vs) -> appendLine("SHORTEST $name $p\n${vs.minBy { it.graph.size }}") }
                    rep.unexplained.forEach { appendLine("UNEXPLAINED $name\n$it") }
                }
                synchronized(this) { println(text); System.out.flush() }
            }
        }.forEach { it.get() }
        pool.shutdown()
    }

    // ---- the slow mutants ----

    @Test fun mutatingRule1RedsSomeProperty() = mutant(1, bound)

    @Test fun mutatingRule7RedsSomeProperty() = mutant(7, bound)

    @Test fun mutatingRule8RedsSomeProperty() = mutant(8, bound)

    // ---- enumeration arms of the counterexamples DEFAULT_BOUND cannot hold ----

    @Test fun secondDraftC3P3IsEnumerated() = enumerated(SecondDraftRules(readingB = false), Property.P3, bound)

    @Test fun secondDraftC3P4IsEnumerated() = enumerated(SecondDraftRules(readingB = false), Property.P4, bound)

    @Test fun secondDraftC4P5IsEnumerated() = enumerated(SecondDraftRules(readingB = false), Property.P5, bound)

    @Test fun thirdDraftB2P4IsEnumerated() = enumerated(ThirdDraftRules, Property.P4, bound)

    @Test fun thirdDraftK3K6P5IsEnumerated() = enumerated(ThirdDraftRules, Property.P5, bound)

    @Test fun f2IsEnumerated() = holeEnumerated(Cx.f2, Property.P5, Knobs(cascade = true), bound)
}
