package us.tractat.kuilt.identity

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The model checker at [SMOKE_BOUND] on every target. The counts are pinned: the enumerator walks
 * only ordered collections, so the same bound visits the same states on the JVM, Kotlin/Native and
 * wasm, and a target that disagrees has met a hash-ordered walk.
 */
class PersonaModelCheckerSmokeTest {
    @Test
    fun smokeBoundCountsAgreeOnEveryTarget() {
        val report = PersonaModelChecker.check(CandidateRules, SMOKE_BOUND)
        val actual = "states=${report.states} visits=${report.visits.values.toList()} " +
            "met=${report.preconditionsMet.values.toList()} violations=${report.violationCounts.values.toList()}"
        println("SMOKE $actual in ${report.millis} ms")
        assertEquals(EXPECTED, actual)
    }

    private companion object {
        const val EXPECTED = "states=3434 visits=[946, 356, 312, 408, 184, 200, 60, 24, 746, 0, 0, 0, 0, 20, 112, 0, 4, 20, 0, 0, 0] " +
            "met=[3434, 1463, 385, 493, 0, 0, 0, 368, 816, 2208, 121, 3717] violations=[0, 62, 0, 0, 0, 0, 0, 0, 0, 8, 3, 16]"
    }
}
