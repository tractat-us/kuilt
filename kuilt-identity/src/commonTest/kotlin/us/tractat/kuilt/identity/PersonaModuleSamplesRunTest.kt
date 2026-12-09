package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Executes the persona samples `module.md` quotes verbatim, on every target and on real P-256, so a
 * snippet on the module page cannot drift from code that runs.
 *
 * `sampleReadAStatement` is run over the four statements a store writes today: an inception, an
 * endorsement and a revocation signed by devices, and a retirement signed by a recovery method. Its
 * `Amendment` and `Abandoned` arms are compiled and not run: no public writer signs either yet.
 */
class PersonaModuleSamplesRunTest {
    @Test
    fun addADeviceSampleRuns() = runTest {
        val phoneKeys = InMemoryDeviceKeyStore()
        val phone = PersonaStore.open(InMemoryDurableStore(), phoneKeys, KeyScheme.P256)
        val laptopDurable = InMemoryDurableStore()
        val laptopKeys = InMemoryDeviceKeyStore()
        val held = sampleAddADevice(phone, laptopDurable, laptopKeys, Random(3962))
        val reopened = PersonaStore.open(laptopDurable, laptopKeys, KeyScheme.P256).personas()
        val phoneGraph = checkNotNull(phone.graph(held.id))
        assertAll(
            { assertEquals(1, held.generation, "the laptop's first key for the persona") },
            { assertEquals(listOf(held.id), reopened.map { it.id }, "the laptop keeps the persona across a restart") },
            { assertEquals(true, phoneGraph.isValid(held.key.id), "the phone's graph holds the laptop's key valid") },
        )
    }

    @Test
    fun readAStatementSampleRuns() = runTest {
        val keys = InMemoryDeviceKeyStore()
        val personas = PersonaStore.open(InMemoryDurableStore(), keys, KeyScheme.P256)
        val recovery = DeviceKey.generate().asStatementSigner()
        val me = personas.mint(Random(3962), listOf(RecoveryKeySource { RecordedRecovery.P256(recovery.key) }))
        val inception = checkNotNull(personas.graph(me.id)).statements.filterIsInstance<Inception>().single()
        val laptop = keys.newPersonaKey()
        val endorsed = personas.endorse(me.id, by = me.key, key = laptop.id, sealingKey = laptop.sealingKey, rank = DeviceRank.Trusted)
            as PersonaWrite.Written
        val revoked = checkNotNull(personas.graph(me.id)).revoke(by = me.key, key = laptop.id) as PersonaWrite.Written
        personas.merge(me.id, listOf(revoked.statement))
        val retired = personas.retireAsRecovery(me.id, by = recovery) as RetirementOutcome.Retired
        val name = me.id.value
        assertAll(
            { assertEquals("$name: the persona began, with ${me.key.id.value} (signed by a device, in its statement 1)", sampleReadAStatement(inception.wire)) },
            { assertEquals("$name: ${laptop.id.value} now speaks for it, as Trusted (signed by a device, in its statement 2)", sampleReadAStatement(endorsed.statement.wire)) },
            { assertEquals("$name: ${laptop.id.value} no longer speaks for it (signed by a device, in its statement 3)", sampleReadAStatement(revoked.statement.wire)) },
            { assertEquals("$name: it is retired, for good (signed by a recovery method)", sampleReadAStatement(retired.retirement.wire)) },
            { assertEquals("unreadable", sampleReadAStatement(byteArrayOf(1, 2, 3))) },
        )
    }

    @Test
    fun passkeyOfferSampleRuns() {
        assertAll(
            { assertEquals(null, samplePasskeyOffer(PasskeyAvailability.Available)) },
            { assertEquals("Open the board at its own address, not http://10.0.0.2:8080.", samplePasskeyOffer(PasskeyAvailability.PageOriginIsNotTheRpId("http://10.0.0.2:8080"))) },
            { assertEquals("This browser has no passkeys.", samplePasskeyOffer(PasskeyAvailability.Unsupported)) },
        )
    }

    @Test
    fun androidPasskeyOriginsSampleRuns() = runTest {
        val release = ByteArray(PasskeyOrigin.CERTIFICATE_HASH_SIZE) { 1 }
        val debug = ByteArray(PasskeyOrigin.CERTIFICATE_HASH_SIZE) { 2 }
        val cache = sampleAndroidPasskeyOrigins(InMemoryDeviceKeyStore(), InMemoryDurableStore(), release, debug)
        val listed = KeyScheme.P256.listing(setOf(PasskeyOrigin.androidApp(release), PasskeyOrigin.androidApp(debug)))
        assertAll(
            { assertEquals(true, cache.checksSignaturesLike(listed), "the cache accepts both certificates' origins") },
            { assertEquals(false, cache.checksSignaturesLike(KeyScheme.P256), "and so is no plain P-256 room's") },
        )
    }

    @Test
    fun recoveryMethodsSampleRuns() = runTest {
        val personas = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore(), KeyScheme.P256)
        val passkey = RecordedRecovery.Passkey(DeviceKey.generate().id, rpId = "board.example", credentialId = byteArrayOf(7))
        val written = RecordedRecovery.P256(DeviceKey.generate().id)
        val board = personas.mint(Random(3958), listOf(RecoveryKeySource { passkey }, RecoveryKeySource { written }))
        val shown = sampleRecoveryMethods(personas, board.id)
        assertEquals(
            setOf("a passkey for board.example", "a recovery key you wrote down"),
            shown.toSet(),
            "both methods the mint recorded, in did:key order: $shown",
        )
    }
}
