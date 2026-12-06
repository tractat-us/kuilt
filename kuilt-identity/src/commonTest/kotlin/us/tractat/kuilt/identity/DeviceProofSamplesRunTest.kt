package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Executes the persona device-proof samples on every target, on real P-256, so the snippets the
 * cookbook quotes verbatim cannot drift from code that runs. Their `check`s are most of the
 * assertions; this adds the end state.
 */
class DeviceProofSamplesRunTest {
    @Test
    fun deviceProofForAPersonaSampleRuns() = runTest {
        val proof = sampleDeviceProofForAPersona(InMemoryDeviceKeyStore(), Random(3952))
        val decoded = assertNotNull(DeviceProof.decode(proof.wire))
        assertAll(
            { assertNotNull(decoded.persona, "the proof names the persona") },
            { assertEquals(proof, decoded) },
        )
    }

    @Test
    fun personaDeviceProofGateSampleRuns() = runTest {
        samplePersonaDeviceProofGate(InMemoryDeviceKeyStore(), InMemoryDeviceKeyStore(), Random(3952))
    }
}
