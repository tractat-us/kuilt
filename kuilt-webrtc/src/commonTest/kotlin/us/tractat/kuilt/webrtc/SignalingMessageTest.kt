@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.webrtc

import kotlinx.serialization.descriptors.elementNames
import kotlin.test.Test
import kotlin.test.assertEquals

class SignalingMessageTest {
    @Test
    fun offerRoundTrip() {
        val msg = SignalingMessage.Offer(sdp = "v=0\r\no=- 1 1 IN IP4 0\r\n")
        val encoded = SignalingMessageCodec.encode(msg)
        assertEquals(msg, SignalingMessageCodec.decode(encoded))
    }

    @Test
    fun answerRoundTrip() {
        val msg = SignalingMessage.Answer(sdp = "v=0\r\n")
        val encoded = SignalingMessageCodec.encode(msg)
        assertEquals(msg, SignalingMessageCodec.decode(encoded))
    }

    @Test
    fun iceRoundTripWithSdpMidAndIndex() {
        val msg =
            SignalingMessage.IceCandidate(
                candidate = "candidate:842163049 1 udp 1677729535 192.0.2.1 51234 typ srflx",
                sdpMid = "0",
                sdpMLineIndex = 0,
            )
        val encoded = SignalingMessageCodec.encode(msg)
        assertEquals(msg, SignalingMessageCodec.decode(encoded))
    }

    @Test
    fun iceRoundTripWithNullSdpMid() {
        val msg =
            SignalingMessage.IceCandidate(
                candidate = "candidate:1 1 udp 2113937151 ::1 12345 typ host",
                sdpMid = null,
                sdpMLineIndex = null,
            )
        val encoded = SignalingMessageCodec.encode(msg)
        assertEquals(msg, SignalingMessageCodec.decode(encoded))
    }

    @Test
    fun byeRoundTrip() {
        val msg = SignalingMessage.Bye
        val encoded = SignalingMessageCodec.encode(msg)
        assertEquals(msg, SignalingMessageCodec.decode(encoded))
    }

    @Test
    fun offerEncodesWithExpectedShape() {
        val msg = SignalingMessage.Offer(sdp = "test-sdp")
        val encoded = SignalingMessageCodec.encode(msg)
        assertEquals("""{"type":"offer","sdp":"test-sdp"}""", encoded)
    }

    @Test
    fun byeEncodesAsBareTypeField() {
        val encoded = SignalingMessageCodec.encode(SignalingMessage.Bye)
        assertEquals("""{"type":"bye"}""", encoded)
    }

    @Test
    fun roleHostRoundTrip() {
        val msg = SignalingMessage.Role(host = true)
        val encoded = SignalingMessageCodec.encode(msg)
        assertEquals(msg, SignalingMessageCodec.decode(encoded))
    }

    @Test
    fun roleJoinerRoundTrip() {
        val msg = SignalingMessage.Role(host = false)
        val encoded = SignalingMessageCodec.encode(msg)
        assertEquals(msg, SignalingMessageCodec.decode(encoded))
    }

    @Test
    fun roleEncodesWithTypeField() {
        val encoded = SignalingMessageCodec.encode(SignalingMessage.Role(host = true))
        assertEquals("""{"type":"role","host":true}""", encoded)
    }

    /** What the other browser, on any build, sends and reads. The text was written by hand, not by this codec. */
    private val texts = mapOf(
        SignalingMessage.Offer(sdp = "v=0\r\n") to """{"type":"offer","sdp":"v=0\r\n"}""",
        SignalingMessage.Answer(sdp = "v=0\r\n") to """{"type":"answer","sdp":"v=0\r\n"}""",
        SignalingMessage.IceCandidate(candidate = "c", sdpMid = "0", sdpMLineIndex = 0) to
            """{"type":"ice","candidate":"c","sdpMid":"0","sdpMLineIndex":0}""",
        SignalingMessage.IceCandidate(candidate = "c") to """{"type":"ice","candidate":"c"}""",
        SignalingMessage.Bye to """{"type":"bye"}""",
        SignalingMessage.Role(host = false) to """{"type":"role","host":false}""",
    )

    @Test
    fun everyMessageHasOneCommittedText() {
        assertEquals(texts.values.toList(), texts.keys.map(SignalingMessageCodec::encode))
        assertEquals(texts.keys.toList(), texts.values.map(SignalingMessageCodec::decode))
    }

    /** What a later build may add to any message, as long as this one can do without it (#4572). */
    @Test
    fun aFieldNobodyKnowsIsSkippedInEveryMessage() {
        val kinds = SignalingMessage.serializer().descriptor.getElementDescriptor(1).elementNames.toSet()
        val grown = texts.values.map { it.replaceFirst("{", """{"before":[1,{"a":null}],""").removeSuffix("}") + ""","after":{"b":"c"}}""" }
        assertEquals(kinds, texts.values.map { it.substringAfter(""""type":"""").substringBefore('"') }.toSet(), "a text for every kind")
        assertEquals(texts.keys.toList(), grown.map(SignalingMessageCodec::decode))
    }

    /** A browser names an absent `sdpMid` or `sdpMLineIndex` as `null`, where this codec leaves it out. */
    @Test
    fun aCandidateWithItsNullsSpelledOutDecodes() {
        val spelledOut = """{"type":"ice","candidate":"c","sdpMid":null,"sdpMLineIndex":null}"""
        assertEquals(SignalingMessage.IceCandidate(candidate = "c"), SignalingMessageCodec.decode(spelledOut))
    }
}
