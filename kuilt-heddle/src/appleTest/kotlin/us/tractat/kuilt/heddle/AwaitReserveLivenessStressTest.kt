package us.tractat.kuilt.heddle

import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.newFixedThreadPoolContext
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/**
 * [awaitReserveLivenessStress] on eight Kotlin/Native worker threads (#3559): the JVM test of the
 * same name, on Apple targets. Not on wasmJs, which has one thread.
 */
@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
class AwaitReserveLivenessStressTest {

    @Test
    fun untimedWaitersAreAllServedWhenOnlyReleasesWakeThem() {
        val pool = newFixedThreadPoolContext(THREADS, "await-reserve-liveness")
        val tallies = try {
            (1..SEEDS).map { seed -> runBlocking { awaitReserveLivenessStress(pool, CALLERS, seed, CAP) } }
        } finally {
            pool.close()
        }
        assertLivenessHeld(tallies)
    }

    private companion object {
        const val THREADS = 8
        const val SEEDS = 12
        const val CALLERS = 6_000
        val CAP = 10.seconds
    }
}
