package us.tractat.kuilt.identity

import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * One [SixMutant] per restated property, each pinned to the property it must red: the enumeration
 * stops on that property alone, and records a violation only where [SixRules] holds the same
 * property on the same graph. The revert controls on fixed graphs are in [PersonaRulesTest].
 */
class SixRulesMutantTest {
    private val bound = SixRulesRuns.gateBound

    /** [without] drops shapes from [scenario]'s gate bound, so a control reds through the shapes left. */
    private fun reds(mutant: SixMutant, property: Property, scenario: Scenario? = null, at: ModelBound = bound, without: Set<Feature> = emptySet()) {
        val scenarioBound = scenario?.let { s -> SixRulesRuns.gateScenarioBound(s).let { it.copy(shapes = it.shapes - without) } }
        val report = if (scenario == null || scenarioBound == null) {
            PersonaModelChecker.check(SixRules(mutant), at, setOf(property), baseline = SixRules())
        } else {
            PersonaModelChecker.check(SixRulesRuns.rulesFor(scenario, mutant), scenario, setOf(property), SixRulesRuns.rulesFor(scenario), scenarioBound)
        }
        val rules = SixRules(mutant)
        val where = scenario?.let { "$it at $scenarioBound" } ?: "$at"
        assertTrue(report.violationsOf(property).isNotEmpty(), "$rules does not red $property in $where (${report.states} states)")
        println("$rules reds $property in $where after ${report.states} states\n${report.violationsOf(property).first()}")
    }

    @Test fun firstEdgeRankRedsP1() = reds(SixMutant.FirstEdgeRank, Property.P1)

    @Test fun ordinarySignsRedsP2() = reds(SixMutant.OrdinarySigns, Property.P2)

    @Test fun killedKeysCarryRedsP3() = reds(SixMutant.KilledKeysCarry, Property.P3)

    @Test fun laterRevocationVoidsRedsP4() = reds(SixMutant.LaterRevocationVoids, Property.P4)

    @Test fun killJudgedInTheFullGraphRedsP4() = reds(SixMutant.KillJudgedInFullGraph, Property.P4)

    @Test fun deviceRetiresWithRecoveryRedsP8() = reds(SixMutant.DeviceRetiresWithRecovery, Property.P8)

    @Test fun forksUnreportedRedsP9() = reds(SixMutant.ForksUnreported, Property.P9)

    @Test fun recoveryRevocationKillsNothingRedsP3() = reds(SixMutant.RecoveryRevocationKillsNothing, Property.P3, Scenario.RecoveryEndorsedTheft)

    @Test fun noFirstKeyKeepRedsP11() = reds(SixMutant.NoFirstKeyKeep, Property.P11)

    /** P11's reference is independent of the engine where the review of #4010 found it was not: Reading 1 of rule 5 reds it. */
    @Test fun keepOnAnyKeyRedsP11() = reds(SixMutant.KeepOnAnyKey, Property.P11)

    @Test fun ownPathFromEveryEndorsementRedsP10() = reds(SixMutant.OwnPathFromEveryEndorsement, Property.P10)

    @Test fun honestWriteFromEverythingRedsActs() = reds(SixMutant.HonestWriteFromEverything, Property.Acts)

    /** The restated P5: a recovery method whose revocations kill nothing cannot clear the thief. */
    @Test fun recoveryRevocationKillsNothingRedsP5() = reds(SixMutant.RecoveryRevocationKillsNothing, Property.P5, Scenario.RecoveryEndorsedTheft)

    /**
     * The honest write on the union (#3971 S1): #4006's per-statement write leaves the writer
     * untrusted in what it signs from. Under ruling A every per-statement failure the gate bound
     * reaches is one the union shares (a key trusted only through the thief), so this runs at
     * (3, 6), where the item-2 graph first fits; it stops at its first counterexample.
     */
    @Test fun honestWritePerStatementRedsActs() = reds(SixMutant.HonestWritePerStatement, Property.Acts, at = SixRulesRuns.v1Bound)

    /**
     * P12's three positive controls (ruling B on #3971), each through the merge and each by its own
     * clause: refusing a co-signed copy after a union voids a statement (verdict), storing the first
     * copy to arrive voids it when the co-signed copy comes first (verdict), and keeping a stranger's
     * signature grows the stored form (size).
     */
    private fun mergeReds(mutant: MergeMutant, clause: String) {
        val rules = SixRules(merge = SignerMerge(mutant))
        val report = PersonaModelChecker.check(rules, bound, setOf(Property.P12), baseline = SixRules())
        val found = assertNotNull(report.violationsOf(Property.P12).firstOrNull(), "$rules does not red P12 at $bound (${report.states} states)")
        assertTrue(found.detail.startsWith("P12 ($clause)"), "$rules reds P12 by the wrong clause: ${found.detail}")
        println("$rules reds P12 after ${report.states} states\n$found")
    }

    @Test fun coSignedCopyRefusedRedsP12() = mergeReds(MergeMutant.CoSignedCopyRefused, "verdict")

    @Test fun firstArrivalWinsRedsP12() = mergeReds(MergeMutant.FirstArrivalWins, "verdict")

    @Test fun unionKeepsStrangersRedsP12() = mergeReds(MergeMutant.UnionKeepsStrangers, "size")

    /**
     * K3, enumerated (the review of #4010, finding 1): judged in its own context, a revoked thief's
     * backdated revocation of the key recovery endorsed kills it. Restated P5 checks only the instant
     * recovery writes, so only the survival clause sees this.
     */
    @Test fun noJoinedContextRedsSurvival() = reds(SixMutant.NoJoinedContext, Property.Survival, Scenario.RecoveryAfterLoss)

    /** #4066 dropped: a passkey's reveal neither refuses nor kills an endorsement of its key, so the key holds both roles. */
    @Test fun revealUncheckedRedsDisjoint() = reds(SixMutant.RevealUnchecked, Property.Disjoint, Scenario.PasskeyRecovery)

    /**
     * Option A: the passkey's honest write keeps a thief's endorsement of its key, so its reveal is
     * refused and recovery cannot revoke the thief (the Alloy model's `P5_recoveryWritesAll`). Run
     * without the owner's endorsement of the key, as the Alloy control is with
     * `ownerEndorsesNoPasskey`, so it reds through the thief's (the review of #4124, finding 2).
     */
    @Test fun recoveryWritesAllRedsP5() =
        reds(SixMutant.RecoveryWritesAll, Property.P5, Scenario.PasskeyRecovery, without = setOf(Feature.PasskeyKeyEndorsedByOwner))

    /** The honest reference sees a re-endorsement the mutant kills: no other property does at the gate bounds. */
    @Test fun noJoinedContextRedsP11() = reds(SixMutant.NoJoinedContext, Property.P11, Scenario.RecoveryReEndorseTheft)
}
