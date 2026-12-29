package us.tractat.kuilt.nw

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The frames of an Apple mesh link, written by hand from [NwWire] and [NwHello] (#4572). `NwPskTest` has the key a room is
 * secured with.
 *
 * ## Changing a vector
 *
 * Don't, once a release holds it. A build that speaks another [NW_WIRE_VERSION] is refused, so a new version ends the
 * rooms that two releases share.
 */
class NwGoldenVectorTest {

    // wire vectors: the frames of an Apple mesh link
    @Test
    fun theFrames() = assertAll(
        {
            assertEquals(
                "01" + "02" + "00000005" + "616c696365" + "000102030405060708090a0b0c0d0e0f" + "0000000000000003",
                NwWire.encodeHello(hello).toHexString(),
            )
        },
        { assertEquals("02aabbcc", NwWire.encodeData("aabbcc".hexToByteArray()).toHexString()) },
        { assertEquals("03", NwWire.encodeGoodbye().toHexString()) },
        { assertEquals("050102030405060708", NwWire.encodeEcho(NwDropCount(0x0102030405060708)).toHexString()) },
    )
    // end of wire vectors

    @Test
    fun aHelloIsReadBack() = assertEquals(NwWireFrame.Hello(hello), NwWire.decode(NwWire.encodeHello(hello)))

    private val hello = NwHello(PeerId("alice"), ByteArray(NONCE_BYTES) { it.toByte() }, NwDropCount(3))
}
