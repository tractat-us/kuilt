package us.tractat.kuilt.identity

import kotlin.test.Test

class PersonaModelCheckerTest {
    @Test
    fun measure() {
        for (b in listOf(ModelBound(3, 5), ModelBound(4, 5), ModelBound(3, 6), ModelBound(4, 6))) {
            val r = PersonaModelChecker.check(CandidateRules, b)
            println("BOUND $b\n$r")
        }
    }
}
