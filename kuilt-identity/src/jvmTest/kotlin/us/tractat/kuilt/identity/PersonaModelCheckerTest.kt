package us.tractat.kuilt.identity

import us.tractat.kuilt.identity.ModelCheckControls.enumerated
import us.tractat.kuilt.identity.ModelCheckControls.fits
import us.tractat.kuilt.identity.ModelCheckControls.fixedControl
import us.tractat.kuilt.identity.ModelCheckControls.holeEnumerated
import us.tractat.kuilt.identity.ModelCheckControls.holeOnItsGraph
import us.tractat.kuilt.identity.ModelCheckControls.mutant
import us.tractat.kuilt.identity.ModelCheckControls.reportFor
import us.tractat.kuilt.identity.PersonaCounterexamples as Cx
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The rejected rule sets, model-checked at [DEFAULT_BOUND] (#3919): the part that fits `jvmTest`.
 * The adopted six rules are gated in [SixRulesModelCheckTest] on v1's space; this class keeps the
 * evidence that the drafts and [TenRules] fail, and that the enumerator reaches every shape. One
 * full [TenRules] run, which admits every statement kind, is shared by the coverage tests; every
 * other enumeration stops at its first counterexample. The full runs of the variants, the three
 * slow mutants and the enumeration arms of the counterexamples [DEFAULT_BOUND] cannot hold are in
 * [PersonaModelCheckerDeepTest].
 */
class PersonaModelCheckerTest {
    private val bound = DEFAULT_BOUND

    // ---- the ten-rule candidate over the whole bound: rejected (#3971 S1) ----

    /** The default bound and every scenario under [TenRules]: the enumerator's coverage. */
    private fun gateReports(): List<CheckReport> = listOf(reportFor(TenRules, bound)) + Scenario.original.map { reportFor(TenRules, it) }

    /** Why the ten rules were rejected: within the bound they break P3, P4 and P10, all of which the six rules hold. */
    @Test
    fun theTenRulesBreakWhatTheSixRulesHoldWithinTheBound() {
        val report = reportFor(TenRules, bound)
        val held = listOf(Property.P3, Property.P4, Property.P10).filter { report.violationCounts.getValue(it) == 0L }
        assertTrue(held.isEmpty(), "TenRules no longer breaks $held at $bound: re-read #3971 S1\n${report.summary()}")
    }

    /** And in RecoveryAfterLoss, where the six rules hold P4 and P10. */
    @Test
    fun theTenRulesBreakWhatTheSixRulesHoldAfterRecovery() {
        val report = reportFor(TenRules, Scenario.RecoveryAfterLoss)
        val held = listOf(Property.P4, Property.P10).filter { report.violationCounts.getValue(it) == 0L }
        assertTrue(held.isEmpty(), "TenRules no longer breaks $held in RecoveryAfterLoss\n${report.summary()}")
    }

    @Test
    fun everyFeatureIsVisited() {
        val reports = gateReports()
        // The six-rule review's shapes run only in v1's space; SixRulesModelCheckTest asserts each is visited.
        val missing = (Feature.entries - Feature.reviewOf4005 - Feature.sixRulesReview).filter { f -> reports.all { it.visits.getValue(f) == 0L } }
        assertTrue(missing.isEmpty(), "$bound and the scenarios: never visited $missing; visits ${reports.map { it.visits }}")
    }

    @Test
    fun everyPropertysPreconditionIsMet() {
        val reports = gateReports()
        // P12 and P5's survival clause read the six rules' merge and restated recovery; SixRulesModelCheckTest asserts both are reached.
        val missing = (Property.entries - Property.P12 - Property.Survival).filter { p -> reports.all { it.preconditionsMet.getValue(p) == 0L } }
        assertTrue(missing.isEmpty(), "$bound and the scenarios: precondition never met for $missing; met ${reports.map { it.preconditionsMet }}")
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

    /**
     * C1 fits the default bound; every counterexample fits [DEEP_COVER], which the deep task can
     * run at. Most need four or five keys, so their enumeration arms are deep-only and their
     * fixed-graph arms run here.
     */
    @Test
    fun boundsCoverEveryCounterexample() {
        assertTrue(fits(Cx.c1, bound), "C1 is outside $bound")
        val outside = Cx.all.filterNot { fits(it, DEEP_COVER) }
            .map { "${it.label} needs ${Cx.keysOf(it).size} keys, ${it.statements.size} statements" }
        assertTrue(outside.isEmpty(), "$DEEP_COVER does not cover:\n" + outside.joinToString("\n"))
    }

    // ---- the second draft ----

    @Test fun secondDraftFailsC1OnP1() = control(Cx.c1, SecondDraftRules(readingB = false), Property.P1)

    @Test fun secondDraftFailsC2OnP3() = control(Cx.c2, SecondDraftRules(readingB = false), Property.P3)

    @Test fun secondDraftFailsC3OnP3() = control(Cx.c3, SecondDraftRules(readingB = false), Property.P3)

    @Test fun secondDraftFailsC3OnP4() = control(Cx.c3Returns, SecondDraftRules(readingB = false), Property.P4)

    @Test fun secondDraftFailsC4OnP5() = control(Cx.c4, SecondDraftRules(readingB = false), Property.P5)

    @Test fun secondDraftFailsC4SecondGraphOnP4() = control(Cx.c4Second, SecondDraftRules(readingB = false), Property.P4)

    @Test fun secondDraftFailsR1OnP1() = control(Cx.r1, SecondDraftRules(readingB = false), Property.P1)

    /**
     * R2, reading A: T retires, then O revokes T. The second draft let the revocation un-count the
     * retirement; under the six rules it stands, since T was trusted where it signed and, with no
     * recovery method, any trusted key retires (rule 2). P8 holds: the persona stays retired. The
     * second draft's failure is no longer visible to P8 as #4005 narrowed it to a persona with a
     * recovery method, so R2A pins the six rules' side only; reading B still pins the draft.
     */
    @Test
    fun r2ReadingAsRetirementStandsUnderTheSixRules() {
        val c = Cx.r2ReadingA
        val verdict = PersonaModelChecker.checkGraph(SixRules(), c.statements, c.cast)
        assertTrue(Property.P8 in verdict.met && verdict.violations.isEmpty(), "$verdict")
        assertTrue(SixRules().valid(c.statements).retired, "T's retirement stands")
    }

    @Test fun secondDraftFailsR2ReadingBOnP8() = control(Cx.r2ReadingB, SecondDraftRules(readingB = true), Property.P8)

    /** The plan's table: FD is the first draft's over-removal and H2 the second draft's, and P11 catches each; the six rules pass both. */
    @Test
    fun firstDraftFailsP11OnFDAndSecondDraftOnH2() {
        val failures = mutableListOf<String>()
        for ((rules, c) in listOf(FirstDraftRules to Cx.fd, SecondDraftRules(readingB = false) to Cx.h2)) {
            val run = c.run ?: fail("${c.label} has no honest run")
            if (p11(rules, c.statements, run) == null) failures += "$rules passes P11 on ${c.label}"
        }
        for (c in listOf(Cx.fd, Cx.h2)) {
            val run = c.run ?: fail("${c.label} has no honest run")
            p11(SixRules(), c.statements, run)?.let { failures += "the six rules fail P11 on ${c.label}: $it" }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    // ---- the third draft ----

    @Test
    fun thirdDraftFailsB1OnP1() {
        for (c in listOf(Cx.b1Poisoning, Cx.b1Cycle, Cx.b1Forward)) fixedControl(c, ThirdDraftRules, Property.P1)
        enumerated(ThirdDraftRules, Property.P1, bound)
    }

    @Test fun thirdDraftFailsB2OnP4() = control(Cx.b2, ThirdDraftRules, Property.P4)

    @Test fun thirdDraftFailsB2RetirementOnP8() = control(Cx.b2Retirement, ThirdDraftRules, Property.P8)

    @Test
    fun thirdDraftFailsB3OnP3() {
        control(Cx.b3, ThirdDraftRules, Property.P3)
        val v = TenRules.valid(Cx.b3.statements)
        assertTrue(v.keys.isEmpty() && !v.retired, "the candidate gives ${v.keys} on B3, not ∅")
    }

    @Test fun thirdDraftFailsB4OnP10() = control(Cx.b4, ThirdDraftRules, Property.P10)

    @Test fun thirdDraftFailsK3OnP5() = control(Cx.k3, ThirdDraftRules, Property.P5)

    @Test fun thirdDraftFailsK6OnP5() = control(Cx.k6, ThirdDraftRules, Property.P5)

    @Test
    fun k5IsAllowedUnderTheNarrowedP6AndP8AndRejectedUnderTheFullOnes() {
        val narrowed = PersonaModelChecker.checkGraph(TenRules, Cx.k5.statements, Cx.k5.cast)
        val full = PersonaModelChecker.checkGraph(TenRules, Cx.k5.statements, Cx.k5.cast, full = true)
        assertTrue(!narrowed.breaks(Property.P6) && !narrowed.breaks(Property.P8), "K5 breaks the narrowed P6/P8:\n$narrowed")
        assertTrue(full.breaks(Property.P6) || full.breaks(Property.P8), "K5 passes the full P6/P8:\n$full")
    }

    // ---- per-rule mutation controls (rules 1, 7 and 8 through the scenarios that reach them) ----

    @Test fun mutatingRule1RedsSomeProperty() = mutant(1, Scenario.RecoveryAfterLoss)

    @Test fun mutatingRule7RedsSomeProperty() = mutant(7, Scenario.RecoveryAfterLoss)

    @Test fun mutatingRule8RedsSomeProperty() = mutant(8, Scenario.Witness)

    @Test fun mutatingRule2RedsSomeProperty() = mutant(2, bound)

    @Test fun mutatingRule3RedsSomeProperty() = mutant(3, bound)

    @Test fun mutatingRule4RedsSomeProperty() = mutant(4, bound)

    @Test fun mutatingRule5RedsSomeProperty() = mutant(5, bound)

    @Test fun mutatingRule6RedsSomeProperty() = mutant(6, bound)

    @Test fun mutatingRule9RedsSomeProperty() = mutant(9, bound)

    @Test fun mutatingRule10RedsSomeProperty() = mutant(10, bound)

    // ---- the engine review's holes (#3971), against the candidate ----

    /** F2 needs 5 keys: its enumeration arm is in the deep class. */
    @Test fun f2BreaksP5UnderTheCandidate() = holeOnItsGraph(Cx.f2, Property.P5, Knobs(cascade = true))

    @Test
    fun f3BreaksP3UnderTheCandidate() {
        holeOnItsGraph(Cx.f3, Property.P3, Knobs(inceptionWitnesses = true))
        holeEnumerated(Cx.f3, Property.P3, Knobs(inceptionWitnesses = true), bound)
    }

    @Test
    fun f4BreaksP10UnderTheCandidate() {
        holeOnItsGraph(Cx.f4, Property.P10, Knobs(madeKeyTrust = true))
        holeEnumerated(Cx.f4, Property.P10, Knobs(madeKeyTrust = true), bound)
    }

    /** Iain's ruling on #3971: only trusted keys co-sign. The candidate voids the amendment; V2 and V3 count it. */
    @Test
    fun anOrdinaryKeysMissingCoSignatureVoidsNothingUnderV2AndV3() {
        val n = 6
        val c = Cx.ordinaryCoSigner
        assertTrue(n !in TenRules.valid(c.statements).keys, "the candidate already counts the amendment")
        for (rules in listOf(RuleMutants.candidateV2(false), RuleMutants.candidateV2(true), RuleMutants.CandidateV3)) {
            val v = rules.valid(c.statements)
            assertTrue(v.keys[n] == Rank.Trusted, "$rules gives ${v.keys}")
        }
    }

    /**
     * The P2 residue V2 left. Rule 6 counts every signer of a recovery revocation as a revoker, so
     * a device's co-signature voids the amendment that added the recovery method. Under the
     * candidate F2's hole lets the recovery revocation count anyway, so the keys do not move, but
     * RM is no longer committed, and the observable sees it since it includes the commitments. The
     * F2 cascade (V2, V3) moves the keys too, and counting only the signer (V3b) closes it.
     */
    @Test
    fun aDeviceCoSignatureOnARecoveryRevocationVoidsAnAmendmentUnderTheCascade() {
        val c = Cx.coSignedRecoveryRevocation
        fun p2(rules: RuleSet) = PersonaModelChecker.checkGraph(rules, c.statements, c.cast).violations[Property.P2]
        for (rules in listOf(TenRules, RuleMutants.candidateV2(readingOne = true), RuleMutants.CandidateV3)) {
            assertTrue(p2(rules) != null, "$rules holds P2 on ${c.label}")
        }
        assertTrue(p2(RuleMutants.CandidateV3b) == null, "CandidateV3b still breaks P2 on ${c.label}: ${p2(RuleMutants.CandidateV3b)}")
    }

    /**
     * Review item 4 on #3977: P's ordinary co-signature lets rule 6 void the amendment that adds
     * RM2, and keys and retirement do not move, so only the committed sets show it. Under V3d P's
     * signature is not required, so without it the amendment stands and RM2 is committed: P2 must
     * report it on the whole graph. (The candidate breaks P2 one statement earlier, on the known
     * ordinary co-signer: it requires P's signature, so stripping it voids the amendment.)
     */
    @Test
    fun anOrdinaryCoSignatureThatStripsARecoveryMethodBreaksP2() {
        val c = Cx.requiredSignerStrip
        val v3d = RuleMutants.candidateV3d(true)
        val p2 = PersonaProperties(v3d).p2(c.statements, c.cast)
        assertTrue(p2 != null && "recovery=[7, 19]" in p2, "$v3d holds P2 on ${c.label}, or breaks it for another reason: $p2\n$c")
    }

    /** V3e reads rule 6's "its signers" as the required signers only, so P's extra signature voids nothing. */
    @Test
    fun requiredSignersCloseTheStrip() {
        val c = Cx.requiredSignerStrip
        val v3e = RuleMutants.candidateV3e(true)
        val verdict = PersonaModelChecker.checkGraph(v3e, c.statements, c.cast)
        assertTrue(!verdict.breaks(Property.P2), "$v3e still breaks P2 on ${c.label}:\n$verdict\n$c")
        assertTrue(observe(c.statements, v3e.valid(c.statements)).recovery == setOf(7, 19), "$v3e strips RM2: ${observe(c.statements, v3e.valid(c.statements))}")
    }

    /**
     * Review item 2 on #3977: rule 6 voids T's amendment only if its revoker A appears in the
     * amendment's context, and A was endorsed concurrently with T's revocation of O. So RMx stays
     * committed, and the key it endorses is valid after the owner revoked T. Prints which variants
     * break which property on both forms; RMx→X breaks P3 under every variant so far. The control
     * moves O→A into T's context, where rule 6 sees A, and P3 must then hold.
     */
    @Test
    fun aConcurrentlyEndorsedRevokerLeavesTheThiefARecoveryMethod() {
        val variants = listOf(
            TenRules, RuleMutants.candidateV2(true), RuleMutants.CandidateV3b, RuleMutants.candidateV3c(true),
            RuleMutants.candidateV3d(true), RuleMutants.candidateV3d(false), RuleMutants.candidateV3e(true), RuleMutants.candidateV3e(false),
        )
        for (c in listOf(Cx.concurrentRevokerX, Cx.concurrentRevokerT)) {
            for (r in variants) {
                val verdict = PersonaModelChecker.checkGraph(r, c.statements, c.cast)
                println("ITEM2 ${c.label} | $r | valid=${r.valid(c.statements).keys} | breaks ${verdict.violations.keys.sorted()}")
            }
        }
        val holds = variants.filter { !PersonaModelChecker.checkGraph(it, Cx.concurrentRevokerX.statements, Cx.concurrentRevokerX.cast).breaks(Property.P3) }
        assertTrue(holds.isEmpty(), "RMx→X no longer breaks P3 under $holds: update the review's item 2 finding")
        val seen = RuleGraph().run {
            val inc = incept(1)
            val ot = endorse(by = 1, key = 2, ctx = listOf(inc))
            val oa = endorse(by = 1, key = 3, ctx = listOf(ot))
            revoke(by = 3, key = 2, ctx = listOf(oa))
            val tRevO = revoke(by = 2, key = 1, keep = setOf(2), ctx = listOf(oa))
            val amend = amend(by = 2, added = setOf(Committed(8, Committed.Role.Recovery)), ctx = listOf(tRevO))
            endorseAsRecovery(rm = 8, key = 5, ctx = listOf(amend))
            statements
        }
        for (r in variants) {
            val verdict = PersonaModelChecker.checkGraph(r, seen, Cx.concurrentRevokerX.cast)
            assertTrue(!verdict.breaks(Property.P3), "$r breaks P3 with A in T's context too, so the hole is not the concurrency:\n$verdict")
        }
    }

    /**
     * Acts sees N5's precondition. Under the candidate RM's authority context holds T's amendment
     * removing RM, so nothing RM signs counts: before Acts the generator dropped RM's moves in
     * silence. V3c's recovery honest write signs from before that amendment, and RM acts.
     */
    @Test
    fun actsReportsARecoveryMethodThatCannotAnswer() {
        val candidate = Cx.n5(TenRules)
        val v3c = RuleMutants.candidateV3c(true)
        val under = PersonaModelChecker.checkGraph(TenRules, candidate.statements, candidate.cast).violations[Property.Acts]
        val after = PersonaModelChecker.checkGraph(v3c, Cx.n5(v3c).statements, Cx.n5(v3c).cast)
        assertTrue(under != null && "recovery method 7 cannot act" in under, "the candidate's RM acts on N5: $under\n$candidate")
        assertTrue(!after.breaks(Property.Acts) && Property.Acts in after.met, "$v3c: $after")
    }

    /**
     * P10 asks only the keys the owner still stands behind. O endorses B, B endorses A, and O then
     * revokes B, so A falls by the owner's own hand; T stays valid. A was trusted once and never
     * revoked itself, so the strong reading used to demand that A answer, which it cannot.
     */
    @Test
    fun p10DoesNotAskAKeyTheOwnerTookOut() {
        val g = RuleGraph().run {
            val inc = incept(1)
            val ot = endorse(by = 1, key = 2, ctx = listOf(inc))
            val ob = endorse(by = 1, key = 4, ctx = listOf(ot))
            val ba = endorse(by = 4, key = 3, ctx = listOf(ob))
            revoke(by = 1, key = 4, ctx = listOf(ba))
            statements
        }
        val cast = mapOf(1 to KeyRole.Owner, 2 to KeyRole.Stolen, 3 to KeyRole.Owner, 4 to KeyRole.Owner)
        val verdict = PersonaModelChecker.checkGraph(TenRules, g, cast)
        assertTrue(Property.P10 in verdict.met && !verdict.breaks(Property.P10), "$verdict")
    }

    // ---- the Alloy cross-check's graphs (#3987) ----

    /** Each graph breaks the property Alloy names, under the rule set Alloy names. Prints the whole matrix. */
    @Test
    fun alloyGraphsReproduceInKotlin() {
        val v2 = RuleMutants.candidateV2(readingOne = true)
        val v3 = RuleMutants.CandidateV3
        val expected = listOf(
            Triple(Cx.n1, TenRules, Property.P3),
            Triple(Cx.n2, TenRules, Property.P10),
            Triple(Cx.n2, v2, Property.P10),
            Triple(Cx.n4a, v2, Property.P5),
            Triple(Cx.n4b, v2, Property.P5),
            Triple(Cx.n5(TenRules), TenRules, Property.P5),
            Triple(Cx.p4Rule7, TenRules, Property.P4),
            Triple(Cx.p4Rule7Narrow, RuleMutants.candidateV3d(true), Property.P4),
            Triple(Cx.p8Cascade, v2, Property.P8),
            Triple(Cx.f2, v3, Property.P8),
        )
        println(matrix())
        val missing = expected.filter { (c, rules, p) -> !PersonaModelChecker.checkGraph(rules, c.statements, c.cast).breaks(p) }
            .map { (c, rules, p) -> "${c.label} does not break $p under $rules:\n${PersonaModelChecker.checkGraph(rules, c.statements, c.cast)}\n$c" }
        assertTrue(missing.isEmpty(), missing.joinToString("\n\n"))
    }

    private fun matrix(): String = buildString {
        val sets = listOf(
            TenRules, RuleMutants.candidateV2(true), RuleMutants.CandidateV3, RuleMutants.CandidateV3b,
            RuleMutants.candidateV3c(true), RuleMutants.candidateV3d(true), RuleMutants.candidateV3d(false), RuleMutants.candidateV3e(true),
        )
        val graphs = listOf(Cx.fd, Cx.h2, Cx.c3, Cx.c3Returns, Cx.c4, Cx.c4Second, Cx.c2, Cx.f2, Cx.f3, Cx.f4, Cx.n1, Cx.n2, Cx.n4a, Cx.n4b, Cx.p4Rule7, Cx.p4Rule7Narrow, Cx.p8Cascade, Cx.coSignedRecoveryRevocation, Cx.ordinaryCoSigner, Cx.requiredSignerStrip, Cx.concurrentRevokerX, Cx.concurrentRevokerT)
        fun cell(r: RuleSet, c: Counterexample) = PersonaModelChecker.checkGraph(r, c.statements, c.cast, c.run).violations.keys.sorted().joinToString(",").ifEmpty { "-" }
        appendLine("MATRIX graph | " + sets.joinToString(" | "))
        for (c in graphs) appendLine("MATRIX ${c.label} | " + sets.joinToString(" | ") { cell(it, c) })
        appendLine("MATRIX N5 (own write) | " + sets.joinToString(" | ") { cell(it, Cx.n5(it)) })
    }

    // ---- the engine copy ----

    @Test
    fun configurableRulesWithNoKnobAgreeWithTheTenRules() {
        for (c in Cx.all) {
            val want = TenRules.valid(c.statements)
            val got = RuleMutants.Baseline.valid(c.statements)
            assertTrue(want.keys == got.keys && want.retired == got.retired && want.counted == got.counted && want.forks == got.forks, "${c.label}: $want vs $got")
        }
        val report = PersonaModelChecker.check(RuleMutants.Baseline, SMOKE_BOUND, Property.entries.toSet(), baseline = TenRules)
        assertTrue(report.violations.isEmpty(), "the copy differs from the candidate:\n" + report.violations.joinToString("\n"))
    }

    /** Both arms on the fixed graph; the enumeration arm here only where the graph fits [bound]. */
    private fun control(c: Counterexample, rejected: RuleSet, property: Property) {
        fixedControl(c, rejected, property)
        if (fits(c, bound)) enumerated(rejected, property, bound)
    }
}
