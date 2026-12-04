package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue

/** Executes the ephemeral persona sample on every target, on real P-256. */
class EphemeralPersonaSamplesRunTest {
    @Test
    fun ephemeralPersonaSampleRuns() = runTest {
        val guest = sampleEphemeralPersona(Random(3956))
        assertTrue(guest.graph.isValid(guest.key.id))
    }
}
