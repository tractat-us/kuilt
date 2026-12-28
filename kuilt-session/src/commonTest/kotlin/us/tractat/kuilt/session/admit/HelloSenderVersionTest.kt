package us.tractat.kuilt.session.admit

import us.tractat.kuilt.session.TEST_KEY_A
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A [AdmitMessage.Hello] built to be sent declares a version even when its author never thought about
 * one (#2117). The decoder keeps the opposite default, `null` for a frame that names no version:
 * [HelloVersionWireCompatTest] pins that on captured bytes.
 */
class HelloSenderVersionTest {
    private val key = TEST_KEY_A
    private val nonce = ByteArray(AdmitMessage.Hello.JOINER_NONCE_SIZE) { it.toByte() }

    /**
     * `AdmitMessage.encode` of a Hello with every field set and version 22, captured from the encoder
     * before the sender's constructor existed.
     */
    private val goldenFullHello =
        "619f6568656c6c6fbf6b646973706c61794e616d65634164616973657373696f6e496463732d316864657669636549646364" +
            "2d316a746172676574526f6f6d66726f6f6d2d376f70726f746f636f6c56657273696f6e16636b657978396469643a6b6579" +
            "3a7a446e616557646d794b465a72686176384b6664667659366f4c6147677072564b594654366864726e454d34315169357a" +
            "6b6a6f696e65724e6f6e636550000102030405060708090a0b0c0d0e0fffff"

    @Test
    fun `a hello built without naming a version declares the current one`() {
        val hello = AdmitMessage.Hello(displayName = "Ada", sessionId = "s-1", key = key, joinerNonce = nonce)
        val received = AdmitMessage.decode(AdmitMessage.encode(hello)) as AdmitMessage.Hello

        assertAll(
            { assertEquals(ProtocolVersion.CURRENT, hello.protocolVersion, "as built") },
            { assertEquals(ProtocolVersion.CURRENT, received.protocolVersion, "as a host reads it") },
        )
    }

    @Test
    fun `a sent hello encodes to the bytes it always did`() {
        val hello = AdmitMessage.Hello(
            displayName = "Ada",
            sessionId = "s-1",
            deviceId = "d-1",
            targetRoom = "room-7",
            protocolVersion = 22,
            key = key,
            joinerNonce = nonce,
        )
        assertEquals(goldenFullHello, AdmitMessage.encode(hello).toHexString())
    }
}
