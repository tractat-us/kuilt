package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Executes the persona store sample on every target, on real P-256, so the snippet the cookbook
 * quotes verbatim cannot drift from code that runs. Its `check`s are most of the assertions; this
 * adds what the next launch reads: two personas, the first at its first generation.
 */
class PersonaStoreSamplesRunTest {
    @Test
    fun personaStoreSampleRuns() = runTest {
        val durable = InMemoryDurableStore()
        val keys = InMemoryDeviceKeyStore()
        val me = samplePersonaStore(durable, keys, Random(3931))
        val reopened = PersonaStore.open(durable, keys, KeyScheme.P256).personas()
        assertAll(
            { assertEquals(1, me.generation) },
            { assertEquals(2, reopened.size) },
            { assertEquals(me.localDeviceId, reopened.single { it.id == me.id }.localDeviceId) },
        )
    }

    @Test
    fun forgetPersonaSampleRuns() = runTest {
        val durable = InMemoryDurableStore()
        val keys = InMemoryDeviceKeyStore()
        sampleForgetPersona(durable, keys, Random(3941), DeviceKey.generate().id)
        val reopened = PersonaStore.open(durable, keys, KeyScheme.P256)
        val handles = keys.personaKeyHandles()
        val stored = durable.read(PersonaStore.DEFAULT_STORE_KEY)
        assertAll(
            { assertEquals(emptyList(), reopened.personas()) },
            { assertEquals(emptyList(), handles) },
            { assertEquals(null, stored) },
        )
    }

    @Test
    fun forgetPersonasSampleRuns() = runTest {
        val durable = InMemoryDurableStore()
        val keys = InMemoryDeviceKeyStore()
        sampleForgetPersonas(durable, keys, Random(3941))
        val handles = keys.personaKeyHandles()
        val reopened = PersonaStore.open(durable, keys, KeyScheme.P256).personas()
        assertAll(
            { assertEquals(emptyList(), reopened) },
            { assertEquals(emptyList(), handles) },
        )
    }
}
