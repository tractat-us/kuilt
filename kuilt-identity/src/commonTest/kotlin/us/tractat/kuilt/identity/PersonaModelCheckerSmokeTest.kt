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
        const val EXPECTED = "states=3278 visits=[946, 352, 312, 296, 184, 200, 60, 24, 682] " +
            "met=[3278, 1371, 385, 481, 0, 0, 0, 345, 592, 2098, 121] violations=[0, 12, 0, 0, 0, 0, 0, 0, 0, 8, 3]"
    }
}
