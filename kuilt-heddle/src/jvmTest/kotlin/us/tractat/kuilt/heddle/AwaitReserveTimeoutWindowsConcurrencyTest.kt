package us.tractat.kuilt.heddle

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Whether [awaitReserveStress] opens the windows it reaches (#3559): callers timed out in the queue,
 * and callers cancelled from outside while they waited. Each depends on how eight threads fall, so
 * it is a measurement, gated with the other real-threaded probes. The safety half runs in the default
 * build, in `AwaitReserveTimeoutStressTest`. The sample's hand-back is not asserted here: the rig
 * reaches its window too rarely (#3830), and `HeddleNodeAwaitReserveTest`'s hand-back arms open it on
 * one thread.
 *
 * Every round prints its tally, on green as well as red, so every run's results XML carries the
 * distribution of [StressTally.reservedAfterWaiting], [StressTally.handedBack] and
 * [StressTally.worstArrivalToGrant] (#3830, #3866).
 */
class AwaitReserveTimeoutWindowsConcurrencyTest {

    @Test
    fun theTimedFormsStressOpensItsWindows() = windows(WaitShape.TIMED)

    @Test
    fun theSamplesStressOpensItsWindows() = windows(WaitShape.SAFE_WRAPPER)

    private fun windows(shape: WaitShape) {
        Executors.newFixedThreadPool(THREADS).asCoroutineDispatcher().use { pool ->
            val tallies = (1..SEEDS).map { seed ->
                runBlocking { withTimeout(CAP) { awaitReserveStress(pool, shape, CALLERS, seed) } }.also { printTally(seed, it) }
            }
            assertStressLeftNothing(tallies)
            assertStressWindowsOpened(tallies)
        }
    }

    private companion object {
        const val THREADS = 8
        const val SEEDS = 10
        const val CALLERS = 3_000
        val CAP = 30.seconds
    }
}
