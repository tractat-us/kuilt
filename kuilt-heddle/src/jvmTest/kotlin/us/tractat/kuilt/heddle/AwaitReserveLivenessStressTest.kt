package us.tractat.kuilt.heddle

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/**
 * [awaitReserveLivenessStress] on eight JVM threads (#3559): untimed waiters at one leaf whose only
 * wakes are a release and a leaving head, so a lost wake is a hang. Each seed runs under its own cap,
 * so a hang reds that seed's row with its tally rather than wedging the suite.
 */
class AwaitReserveLivenessStressTest {

    @Test
    fun untimedWaitersAreAllServedWhenOnlyReleasesWakeThem() {
        val tallies = Executors.newFixedThreadPool(THREADS).asCoroutineDispatcher().use { pool ->
            (1..SEEDS).map { seed -> runBlocking { awaitReserveLivenessStress(pool, CALLERS, seed, CAP) } }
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
