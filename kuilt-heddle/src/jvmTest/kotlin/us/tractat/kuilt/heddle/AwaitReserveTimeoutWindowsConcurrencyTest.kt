package us.tractat.kuilt.heddle

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Executors
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Whether [awaitReserveStress] opens the windows it exists for (#3559): callers served from the
 * queue, callers timed out in it, callers cancelled from outside, and the sample's hand-back. Each
 * depends on how eight threads fall, and the rate climbs as the JVM warms, so it is a measurement,
 * gated with the other real-threaded probes. The safety half runs in the default build, in
 * `AwaitReserveTimeoutStressTest`, and the hand-back window is pinned on one thread by
 * `HeddleNodeAwaitReserveTest`.
 *
 * Every round prints its tally, on green as well as red, so every run's results XML carries the
 * distribution of [StressTally.reservedAfterWaiting] and [StressTally.handedBack] (#3830).
 */
class AwaitReserveTimeoutWindowsConcurrencyTest {

    @Test
    fun theTimedFormsStressOpensItsWindows() = windows(WaitShape.TIMED)

    // Off until #3830's trim lands: its "hand-back ran" floor reds on runs that leak nothing, on
    // unrelated PRs. The trim drops that floor (the forced arms in HeddleNodeAwaitReserveTest
    // prove the hand-back) and removes this @Ignore in the same PR.
    @Ignore
    @Test
    fun theSamplesStressOpensItsWindowsAndHandsBack() = windows(WaitShape.SAFE_WRAPPER)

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
