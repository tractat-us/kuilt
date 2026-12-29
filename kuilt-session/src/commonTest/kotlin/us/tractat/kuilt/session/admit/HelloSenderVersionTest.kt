package us.tractat.kuilt.session.admit

import us.tractat.kuilt.identity.VersionRange
import us.tractat.kuilt.session.TEST_KEY_A
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

// not wire vectors: frames of builds from before the floor, which this one refuses

/**
 * A [AdmitMessage.Hello] built to be sent states its versions even when its author never thought about
 * them (#2117). The decoder keeps the opposite default, `null` for a frame that names no version:
 * [HelloVersionWireCompatTest] pins that on captured bytes.
 */
class HelloSenderVersionTest {
    private val key = TEST_KEY_A
    private val nonce = ByteArray(AdmitMessage.Hello.JOINER_NONCE_SIZE) { it.toByte() }

    /**
     * `AdmitMessage.encode` of a Hello with every field set and versions 21 to 22. All but the last field,
     * `oldestVersion` (#4572), was captured from the encoder before the sender's constructor existed.
     */
    private val goldenFullHello =
        "619f6568656c6c6fbf6b646973706c61794e616d65634164616973657373696f6e496463732d316864657669636549646364" +
            "2d316a746172676574526f6f6d66726f6f6d2d376f70726f746f636f6c56657273696f6e16636b657978396469643a6b6579" +
            "3a7a446e616557646d794b465a72686176384b6664667659366f4c6147677072564b594654366864726e454d34315169357a" +
            "6b6a6f696e65724e6f6e636550000102030405060708090a0b0c0d0e0f" +
            "6d6f6c6465737456657273696f6e15ffff"

    @Test
    fun `a hello built without naming a version states every one this build speaks`() {
        val hello = AdmitMessage.Hello(displayName = "Ada", sessionId = "s-1", key = key, joinerNonce = nonce)
        val received = AdmitMessage.decode(AdmitMessage.encode(hello)) as AdmitMessage.Hello

        assertAll(
            { assertEquals(ProtocolVersion.SUPPORTED, hello.versions, "as built") },
            { assertEquals(ProtocolVersion.SUPPORTED, received.versions, "as a host reads it") },
            { assertEquals(ProtocolVersion.CURRENT, received.protocolVersion, "the newest is where older hosts look") },
        )
    }

    @Test
    fun `a sent hello encodes to its committed bytes`() {
        val hello = AdmitMessage.Hello(
            displayName = "Ada",
            sessionId = "s-1",
            deviceId = "d-1",
            targetRoom = "room-7",
            versions = VersionRange(21, 22),
            key = key,
            joinerNonce = nonce,
        )
        assertEquals(goldenFullHello, AdmitMessage.encode(hello).toHexString())
    }
}
