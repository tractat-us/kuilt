package us.tractat.kuilt.session

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The number that a channel's name becomes on the wire, a whole channel frame, and the first byte of each family (#4572).
 * No serializer has them, so `api/wire/kuilt-session.wire` cannot show a change. The numbers were worked out by hand from
 * the rule in [RoomChannel.channelSubId], and not by the code.
 *
 * ## Changing a vector
 *
 * Don't, once a release holds it. Two members that differ here take part in one room and never hear each other.
 */
class RoomChannelGoldenVectorTest {

    // wire vectors: the channels of a room
    @Test
    fun aNameHasOneNumber() = assertAll(
        { assertEquals("6a3e", RoomChannel.channelSubId("kuilt.game").toHexString()) },
        { assertEquals("55c2", RoomChannel.channelSubId("raft").toHexString()) },
        { assertEquals("c00d", RoomChannel.channelSubId("overlay-unicast").toHexString()) },
        { assertEquals("6d67", RoomChannel.channelSubId("日本").toHexString(), "a name beyond ASCII") },
        { assertEquals("1505", RoomChannel.channelSubId("").toHexString()) },
    )

    @Test
    fun aChannelFrame() = assertAll(
        { assertEquals("6355c2aabbcc", framed("raft", "aabbcc")) },
        { assertEquals("636a3e", framed("kuilt.game", "")) },
    )

    @Test
    fun eachFamilyHasItsFirstByte() = assertEquals(
        "Admit=61 Channel=63 Lobby=65 Heartbeat=6b Relay=72",
        RoomFramePrefix.entries.joinToString(" ") { "$it=${it.byte.toHexString()}" },
    )
    // end of wire vectors

    private fun framed(name: String, payload: String): String =
        RoomChannel.frame(RoomChannel.channelSubId(name), payload.hexToByteArray()).toHexString()
}
