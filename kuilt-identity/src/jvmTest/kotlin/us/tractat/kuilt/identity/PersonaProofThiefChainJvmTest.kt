package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/**
 * #4047 at the measured shape, 1,000 junk revocations, beside 10 and 100. JVM only: judging the
 * 2,004-statement graph takes about 4 s here, and past `runTest`'s minute on `macosArm64` debug, so
 * the common test runs the two smaller counts on every target and this adds the large one.
 */
class PersonaProofThiefChainJvmTest {
    @Test
    fun aThousandJunkRevocationsDoNotGrowAnHonestProof() = runTest {
        ThiefChains.assertChainLengthDoesNotGrowAProof(listOf(10, 100, 1_000))
    }
}
