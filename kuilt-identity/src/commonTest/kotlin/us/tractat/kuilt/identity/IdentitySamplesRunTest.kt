package us.tractat.kuilt.identity

import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Executes the documentation samples on every target, so the snippets the cookbook quotes verbatim
 * cannot drift from code that runs. Their `check`s are the assertions: a real name parses, a
 * well-formed name for an off-curve point is refused, and a key's signature verifies under its own
 * name and no other, a grant round-trips under its issuer's signature until one byte changes, and a
 * persona's pass to a persona round-trips naming both, and a
 * key store returns one key and keeps the newest grant per host and scope, and forgets both, and a host's trust
 * answers each defect with its own verdict and lets a fresh pass in after a revocation, and a
 * revocation kept in a store is still there when the host reopens it, and a device proof round-trips
 * under its subject's signature until one byte changes, and a server's nonce is spent once and then
 * runs out, and a server's gate proves a device's key once and reads the pass beside it, and a
 * persona's inception checks out under its own name and no other.
 */
class IdentitySamplesRunTest {
    @Test
    fun parseDidKeySampleRuns(): TestResult = runTest { sampleParseDidKey() }

    @Test
    fun deviceKeySignsSampleRuns(): TestResult = runTest { sampleDeviceKeySigns() }

    @Test
    fun issueGrantSampleRuns(): TestResult = runTest { sampleIssueGrant() }

    @Test
    fun issuePersonaGrantSampleRuns(): TestResult = runTest { sampleIssuePersonaGrant() }

    @Test
    fun deviceKeyStoreSampleRuns(): TestResult = runTest { sampleDeviceKeyStore() }

    /** Over one in-memory store, so the "next launch" is the forgotten store itself, on every target. */
    @Test
    fun forgetDeviceSampleRuns(): TestResult = runTest {
        val store = InMemoryDeviceKeyStore()
        sampleForgetDevice { store }
    }

    /** On a store reading the system clock, as a reader's would: the sample's passes never expire. */
    @Test
    fun passesPerPersonaSampleRuns(): TestResult = runTest {
        val persona = checkNotNull(PersonaId.parse("persona:z29d2S7vB453rNYFdR5Ycwt7y9haRT5fwVwL9zTmBhfV2"))
        samplePassesPerPersona(InMemoryDeviceKeyStore(), persona, DeviceKey.generate().id)
    }

    @Test
    fun grantTrustSampleRuns(): TestResult = runTest { sampleGrantTrust() }

    @Test
    fun personaGrantTrustSampleRuns(): TestResult = runTest { samplePersonaGrantTrust() }

    @Test
    fun durableRevocationsSampleRuns(): TestResult = runTest { sampleDurableRevocations() }

    @Test
    fun deviceProofSampleRuns(): TestResult = runTest { sampleDeviceProof() }

    @Test
    fun proofNoncesSampleRuns(): TestResult = runTest { sampleProofNonces() }

    @Test
    fun deviceProofGateSampleRuns(): TestResult = runTest { sampleDeviceProofGate() }

    @Test
    fun inceptSampleRuns(): TestResult = runTest { sampleIncept() }

    @Test
    fun checkInceptionSampleRuns(): TestResult = runTest {
        val first = DeviceKey.generate()
        val sealing = PersonaSealingKey(first.id.compressedPoint())
        val inception = Inception.create(first.asStatementSigner(), sealing, emptyList())
        val other = Inception.create(first.asStatementSigner(), sealing, emptyList())
        val tampered = inception.wire.also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        val accepted = sampleCheckInception(inception.persona.value, inception.wire)
        val wrongName = sampleCheckInception(other.persona.value, inception.wire)
        val badSignature = sampleCheckInception(inception.persona.value, tampered)
        val badName = sampleCheckInception("persona:nope", inception.wire)
        assertAll(
            { assertTrue(accepted) },
            { assertFalse(wrongName) },
            { assertFalse(badSignature) },
            { assertFalse(badName) },
        )
    }
}
