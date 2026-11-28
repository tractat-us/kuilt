package us.tractat.kuilt.heddle

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/**
 * [awaitReserveStress] on eight JVM threads (#3559): thousands of callers at one leaf with random
 * timeouts, outside cancels, completes and cancels, after which nothing may stay earmarked or
 * waiting. The bare `withTimeoutOrNull` shape is the positive control, gated with the other
 * real-threaded probes in `AwaitReserveNaiveTimeoutConcurrencyTest`.
 */
class AwaitReserveTimeoutStressTest {

    @Test
    fun theTimedFormLeavesNothingBehind() = stress(WaitShape.TIMED)

    @Test
    fun theSampleAroundTheUntimedFormLeavesNothingBehind() = stress(WaitShape.SAFE_WRAPPER)

    private fun stress(shape: WaitShape) {
        Executors.newFixedThreadPool(THREADS).asCoroutineDispatcher().use { pool ->
            val tally = runBlocking { withTimeout(CAP) { awaitReserveStress(pool, shape, CALLERS, seed = 1) } }
            assertStressLeftNothing(tally)
        }
    }

    private companion object {
        const val THREADS = 8
        const val CALLERS = 3_000
        val CAP = 60.seconds
    }
}
