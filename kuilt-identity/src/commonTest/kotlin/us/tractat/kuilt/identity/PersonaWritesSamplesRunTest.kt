package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Executes the persona writer sample on every target, on real P-256, so the snippet the cookbook
 * quotes verbatim cannot drift from code that runs. Its `check`s are most of the assertions; this
 * adds the end state: the laptop alone speaks for the persona.
 */
class PersonaWritesSamplesRunTest {
    @Test
    fun personaWritesSampleRuns() = runTest {
        val keys = InMemoryDeviceKeyStore()
        val graph = samplePersonaWrites(InMemoryDurableStore(), keys, Random(3928), recoveryKey = DeviceKey.generate().id)
        assertAll(
            { assertEquals(1, graph.validKeys.size) },
            { assertEquals(DeviceRank.Trusted, graph.validKeys.values.single()) },
            { assertFalse(graph.isRetired) },
        )
    }
}
