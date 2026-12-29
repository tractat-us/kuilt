package us.tractat.kuilt.nearby

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The service two phones look for, and the pieces of a message between them (#4572). No serializer has them.
 *
 * ## Changing a vector
 *
 * Don't, once a release holds it. Two phones that differ here never find each other, or cannot read what they send.
 */
class NearbyGoldenVectorTest {

    // wire vectors: what Nearby sends
    @Test
    fun theService() = assertEquals("us.tractat.kuilt.nearby", NearbyLoom.DEFAULT_SERVICE_ID)

    @Test
    fun theChunksOfAMessage() = assertAll(
        { assertEquals(listOf("0102030400000002aabb", "0102030400010002cc"), chunks("aabbcc")) },
        { assertEquals(listOf("0102030400000001"), chunks("")) },
        { assertEquals(DecodedChunk(0x01020304, 1, 2, "cc".hexToByteArray()), ChunkCodec.decodeChunk("0102030400010002cc".hexToByteArray())) },
    )
    // end of wire vectors

    private fun chunks(payload: String): List<String> =
        ChunkCodec.encode(payload.hexToByteArray(), msgId = 0x01020304, maxChunkPayload = 2).map { it.toHexString() }
}
