package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.store.StoreKey
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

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
        val kept = reopened.personas()
        assertAll(
            { assertEquals(1, kept.size, "the persona the account deletion kept is still held") },
            { assertEquals(kept.map { it.key.handle }, handles, "and only its key") },
            { assertNotNull(stored, "in the store it is kept in") },
        )
    }

    @Test
    fun retirePersonaSampleRuns() = runTest {
        val durable = InMemoryDurableStore()
        val keys = InMemoryDeviceKeyStore()
        val personas = PersonaStore.open(durable, keys, KeyScheme.P256)
        val retired = sampleRetirePersona(personas, Random(3957), DeviceKey.generate().asStatementSigner())
        val reopened = PersonaStore.open(durable, keys, KeyScheme.P256)
        assertAll(
            { assertEquals(emptyList(), retired.hostsToTell, "no host had let the board's persona in") },
            { assertEquals(emptyList(), reopened.personas()) },
            { assertEquals(true, reopened.tombstone(retired.tombstone.persona)?.isRetired, "the tombstone survives a reopen") },
        )
    }

    @Test
    fun retryMintSampleRuns() = runTest {
        val durable = OneFailedWrite()
        val keys = InMemoryDeviceKeyStore()
        val personas = PersonaStore.open(durable, keys, KeyScheme.P256)
        val failed = assertFailsWith<IllegalStateException> { personas.mint(Random(4064)) }
        val unfinished = keys.personaKeyHandles().single()
        val other = DeviceKey.generate().id
        val minted = sampleRetryMint(personas, Random(4065), listOf(RecoveryKeySource { RecordedRecovery.P256(other) }))
        val handles = keys.personaKeyHandles()
        val reopened = PersonaStore.open(durable, keys, KeyScheme.P256).personas()
        assertAll(
            { assertEquals(OneFailedWrite.MESSAGE, failed.message, "the rig: the first mint's write failed") },
            { assertNotEquals(unfinished, minted.key.handle, "the sample reclaimed the unfinished key") },
            { assertEquals(listOf(minted.key.handle), handles) },
            { assertEquals(listOf(minted.id), reopened.map { it.id }) },
        )
    }

    /** A durable store whose first write fails, changing nothing. */
    private class OneFailedWrite : DurableStore {
        private val inner = InMemoryDurableStore()
        private var failed = false

        override suspend fun read(key: StoreKey): ByteArray? = inner.read(key)

        override suspend fun write(key: StoreKey, bytes: ByteArray) {
            if (!failed) {
                failed = true
                throw IllegalStateException(MESSAGE)
            }
            inner.write(key, bytes)
        }

        override suspend fun delete(key: StoreKey) = inner.delete(key)

        companion object {
            const val MESSAGE = "the sample's store refused its first write"
        }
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

    /** The sample keeps one persona and forgets the rest, one [PersonaStore.personas] leaves out included. */
    @Test
    fun withheldPersonasSampleRuns() = runTest {
        val durable = InMemoryDurableStore()
        val keys = InMemoryDeviceKeyStore()
        val personas = PersonaStore.open(durable, keys, KeyScheme.P256)
        val kept = personas.mint(Random(4560))
        val shown = personas.mint(Random(4561))
        val hidden = personas.mint(Random(4562))
        keys.forgetPersonaKey(hidden.key.handle) // its key is lost, so the next launch leaves it out
        val nextLaunch = PersonaStore.open(durable, keys, KeyScheme.P256)
        val shownBefore = nextLaunch.personas().map { it.id }.toSet()
        val clean = sampleWithheldPersonas(nextLaunch, keys, keep = setOf(kept.id))
        val left = nextLaunch.personas().map { it.id }
        val withheld = nextLaunch.withheldPersonas()
        keys.forgetPersonaKey(kept.key.handle)
        val afterLoss = sampleWithheldPersonas(nextLaunch, keys, keep = setOf(kept.id))
        assertAll(
            { assertEquals(setOf(kept.id, shown.id), shownBefore, "rig: one persona is hidden") },
            { assertEquals(true, clean, "nothing else is left, and the kept persona's key is there") },
            { assertEquals(listOf(kept.id), left) },
            { assertEquals(emptyList(), withheld) },
            { assertEquals(false, afterLoss, "a kept persona's key the key store lost") },
        )
    }
}
