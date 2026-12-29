package us.tractat.kuilt.nearby

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The service two phones look for, and what stands in front of each frame (#4572). No serializer has them. The frames are the mesh's, and are
 * pinned in `:kuilt-core`.
 *
 * ## Changing a vector
 *
 * Don't, once a release holds it. Two phones that differ in the service never find each other, and two that differ in the number refuse each
 * other's first payload.
 */
class NearbyGoldenVectorTest {

    // wire vectors: what Nearby sends
    @Test
    fun theService() = assertEquals("us.tractat.kuilt.nearby", NearbyLoom.DEFAULT_SERVICE_ID)

    /** 0.7 looked for the app's own name, and must not find this. */
    @Test
    fun whatNearbyLooksFor() = assertEquals("com.example.app.mesh", radioServiceId("com.example.app"))

    /** A number of four bytes, big-endian, from 0 for each connection. */
    @Test
    fun aPayloadIsANumberAndAFrame() = runTest {
        val sent = mutableListOf<ByteArray>()
        val link = NearbyConnection(
            "ep",
            object : SilentNearbyApi() {
                override suspend fun sendBytesPayload(endpointId: String, bytes: ByteArray) {
                    sent += bytes
                }
            },
        )
        repeat(258) { link.send("ku".encodeToByteArray()) }

        assertEquals(listOf("000000006b75", "000000016b75", "000001016b75"), listOf(sent[0], sent[1], sent[257]).map { it.toHexString() })
    }
    // end of wire vectors
}
