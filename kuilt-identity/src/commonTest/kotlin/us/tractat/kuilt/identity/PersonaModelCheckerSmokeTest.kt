package us.tractat.kuilt.identity

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The model checker on the adopted rules, at [SMOKE_BOUND] in v1's space, on every target. The
 * counts are pinned: the enumerator walks only ordered collections, so the same bound visits the
 * same states on the JVM, Kotlin/Native and wasm, and a target that disagrees has met a
 * hash-ordered walk. The two Acts failures are owner keys trusted only by the thief (ruling A on
 * #3971); the gate classifies them.
 */
class PersonaModelCheckerSmokeTest {
    @Test
    fun smokeBoundCountsAgreeOnEveryTarget() {
        val report = PersonaModelChecker.check(SixRules(), SMOKE_BOUND.copy(graceWindows = false, v1Only = true, shapes = Feature.v1Shapes))
        val actual = "states=${report.states} visits=${report.visits.values.toList()} " +
            "met=${report.preconditionsMet.values.toList()} violations=${report.violationCounts.values.toList()}"
        println("SMOKE $actual in ${report.millis} ms, causes ${report.causes}")
        assertEquals(EXPECTED, actual)
    }

    private companion object {
        const val EXPECTED = "states=8760 visits=[1425, 0, 582, 886, 239, 256, 0, 0, 1058, 0, 0, 0, 0, 86, 204, 255, 0, 13, 248, 1298, 46, 3994, 33, 15, 0, 0] " +
            "met=[8760, 1510, 1164, 9046, 5717, 0, 0, 2932, 6384, 5449, 738, 8760, 67, 9760, 0] violations=[0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2, 0]"
    }
}
