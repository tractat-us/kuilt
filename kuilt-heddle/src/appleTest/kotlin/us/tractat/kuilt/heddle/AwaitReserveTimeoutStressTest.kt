package us.tractat.kuilt.heddle

import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.newFixedThreadPoolContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/**
 * [awaitReserveStress] on eight Kotlin/Native worker threads (#3559): the JVM test of the same name,
 * on Apple targets. Not on wasmJs, which has one thread and so cannot open the window.
 */
@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
class AwaitReserveTimeoutStressTest {

    @Test
    fun theTimedFormLeavesNothingBehind() = stress(WaitShape.TIMED)

    @Test
    fun theSampleAroundTheUntimedFormLeavesNothingBehind() = stress(WaitShape.SAFE_WRAPPER)

    private fun stress(shape: WaitShape) {
        val pool = newFixedThreadPoolContext(THREADS, "await-reserve-stress")
        try {
            val tally = runBlocking { withTimeout(CAP) { awaitReserveStress(pool, shape, CALLERS, seed = 1) } }
            assertStressLeftNothing(tally)
        } finally {
            pool.close()
        }
    }

    private companion object {
        const val THREADS = 8
        const val CALLERS = 3_000
        val CAP = 60.seconds
    }
}
