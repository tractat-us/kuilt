package us.tractat.kuilt.websocket

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * What a dial says before its first link frame: the names in its URL, and the frame with a persona's statements (#4572).
 * `HubRefusalTest` has the codes a hub refuses with. The app names the path.
 *
 * ## Changing a vector
 *
 * Don't, once a release holds it. A hub on the other release refuses the dial, or takes it for a device without a persona.
 */
class DialGoldenVectorTest {

    // wire vectors: what a dial says first
    @Test
    fun theNamesInItsUrl() = assertAll(
        { assertEquals("peer", PEER_QUERY_PARAM) },
        { assertEquals("kuilt-proof", DeviceProofDialer.PROOF_QUERY_PARAM) },
        { assertEquals("kuilt-pass", DeviceProofDialer.PASS_QUERY_PARAM) },
        { assertEquals("-_-_AA", DeviceProofDialer.WIRE_BASE64.encode("fbffbf00".hexToByteArray()), "the URL's alphabet, without padding") },
    )

    @Test
    fun aPersonasStatements() = assertAll(
        { assertEquals("82" + "42aabb" + "41cc", PersonaGraphFrame.encode(statements).toHexString()) },
        { assertEquals("80", PersonaGraphFrame.encode(emptyList()).toHexString()) },
        { assertEquals("81" + "5818", PersonaGraphFrame.encode(listOf(ByteArray(24))).toHexString().take(6), "24 bytes have a length byte") },
    )
    // end of wire vectors

    @Test
    fun theStatementsAreReadBack() {
        val read = checkNotNull(PersonaGraphFrame.decode(PersonaGraphFrame.encode(statements)))
        assertAll(*statements.indices.map { { assertContentEquals(statements[it], read[it]) } }.toTypedArray())
    }

    private val statements = listOf("aabb".hexToByteArray(), "cc".hexToByteArray())
}
