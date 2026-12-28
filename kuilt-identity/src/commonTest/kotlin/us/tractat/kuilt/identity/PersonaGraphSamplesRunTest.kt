package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Executes the persona graph sample on every target, on real P-256, so the snippet the cookbook
 * quotes verbatim cannot drift from code that runs: an inception and an endorsement from another
 * device, read back as bytes, give two valid keys and one piece of news.
 */
class PersonaGraphSamplesRunTest {
    @Test
    fun personaGraphSampleRuns() = runTest {
        val first = DeviceKey.generate()
        val second = DeviceKey.generate()
        val inception = Inception.create(first.asStatementSigner(), PersonaSealingKey(first.id.compressedPoint()), recoveryKeys = emptyList())
        val causal = CausalFields.Device(Dot(first.id.replica, 2), inception.hash, listOf(ContextEntry(first.id.replica, 1, inception.hash)))
        val endorsement = Endorsement.signed(
            inception.persona, causal, second.id, PersonaSealingKey(second.id.compressedPoint()), DeviceRank.Trusted, listOf(first.asStatementSigner()),
        )
        val (valid, news) = samplePersonaGraph(inception, listOf(endorsement.wire), myDevices = setOf(second.id))
        assertAll(
            { assertEquals(mapOf(first.id to DeviceRank.Trusted, second.id to DeviceRank.Trusted), valid) },
            { assertEquals(listOf("a new device was added: ${second.id.value}"), news) },
        )
    }

    /** The signing sample: a context for a trusted device, and none for a key the persona never endorsed. */
    @Test
    fun signAsDeviceSampleRuns() = runTest {
        val first = DeviceKey.generate()
        val stranger = DeviceKey.generate()
        val inception = Inception.create(first.asStatementSigner(), PersonaSealingKey(first.id.compressedPoint()), recoveryKeys = emptyList())
        val graph = assertNotNull(PersonaGraph.of(inception, KeyScheme.P256))
        assertAll(
            { assertEquals(listOf(ContextEntry(first.id.replica, 1, inception.hash)), sampleSignAsDevice(graph, first.id)) },
            { assertNull(sampleSignAsDevice(graph, stranger.id)) },
        )
    }
}
