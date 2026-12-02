package us.tractat.kuilt.identity

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * One [SixMutant] per restated property, each pinned to the property it must red: the enumeration
 * stops on that property alone, and records a violation only where [SixRules] holds the same
 * property on the same graph. P5's and P3's revert controls on fixed graphs are in [SixRulesTest].
 */
class SixRulesMutantTest {
    private val bound = SixRulesRuns.gateBound

    private fun reds(mutant: SixMutant, property: Property, scenario: Scenario? = null) {
        val rules = SixRules(mutant)
        val report = if (scenario == null) {
            PersonaModelChecker.check(rules, bound, setOf(property), baseline = SixRules())
        } else {
            PersonaModelChecker.check(rules, scenario, setOf(property), SixRules(), SixRulesRuns.gateScenarioBound(scenario))
        }
        val where = scenario?.let { "$it at ${SixRulesRuns.gateScenarioBound(it)}" } ?: "$bound"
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

    @Test fun ownPathFromEveryEndorsementRedsP10() = reds(SixMutant.OwnPathFromEveryEndorsement, Property.P10)

    @Test fun honestWriteFromEverythingRedsActs() = reds(SixMutant.HonestWriteFromEverything, Property.Acts)
}
