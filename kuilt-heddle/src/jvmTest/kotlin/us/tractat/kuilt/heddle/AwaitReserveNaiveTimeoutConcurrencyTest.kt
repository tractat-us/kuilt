package us.tractat.kuilt.heddle

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The positive control for [AwaitReserveTimeoutStressTest] (#3559): the untimed form inside a bare
 * `withTimeoutOrNull` drops a reservation when the timeout fires after the wait returned, and the
 * stress's end-state invariant sees it. It asserts the leak, so it is the proof that the invariant
 * can fail at all, not a property of the library.
 *
 * The window is a few instructions wide, so a single run can miss it; this runs up to [ROUNDS]
 * rounds and needs a leak in one. Real-threaded and racing, so `-Pconcurrency.stress.tests`-gated,
 * as every `*ConcurrencyTest` is.
 */
class AwaitReserveNaiveTimeoutConcurrencyTest {

    @Test
    fun aBareWithTimeoutOrNullAroundTheUntimedFormLeavesAnEarmarkBehind() {
        val tallies = ArrayList<StressTally>()
        Executors.newFixedThreadPool(THREADS).asCoroutineDispatcher().use { pool ->
            for (round in 1..ROUNDS) {
                val tally = runBlocking { withTimeout(CAP) { awaitReserveStress(pool, WaitShape.NAIVE_WRAPPER, CALLERS, seed = round) } }
                tallies += tally
                if (tally.earmarked > 0L) break
            }
        }
        assertTrue(tallies.any { it.earmarked > 0L }, "the control: a bare withTimeoutOrNull never leaked in ${tallies.size} rounds: $tallies")
    }

    private companion object {
        const val THREADS = 8
        const val CALLERS = 3_000
        const val ROUNDS = 10
        val CAP = 60.seconds
    }
}
