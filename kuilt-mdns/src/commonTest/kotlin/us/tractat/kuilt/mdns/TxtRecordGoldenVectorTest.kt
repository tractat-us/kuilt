package us.tractat.kuilt.mdns

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The names and the values in the record that a host advertises (#4572). The service type is the app's.
 *
 * ## Changing a vector
 *
 * Don't, once a release holds it. A guest on the other release does not find the host.
 */
class TxtRecordGoldenVectorTest {

    // wire vectors: the record of an advertised host
    @Test
    fun theNames() = assertEquals(
        setOf("peerId", "wsPath", "protoVersion", "hostOs", "fabrics", "mcPeer", "room"),
        kuiltReservedTxtKeys,
    )

    @Test
    fun theValues() = assertAll(
        { assertEquals("/peer", MDNSAdvertisement.DEFAULT_WS_PATH) },
        { assertEquals("2", MDNSAdvertisement.PROTOCOL_VERSION) },
        { assertEquals(listOf("jvm", "android", "apple"), MDNSAdvertisement.HostOs.entries.map { it.txtValue }) },
        {
            assertEquals(
                listOf("ws", "mc", "nearby"),
                listOf(MDNSAdvertisement.FABRIC_WS, MDNSAdvertisement.FABRIC_MC, MDNSAdvertisement.FABRIC_NEARBY),
            )
        },
    )
    // end of wire vectors
}
