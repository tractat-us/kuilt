package us.tractat.kuilt.core

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

// not wire vectors: made up for a test, or broken on purpose

/**
 * Pins the **wire additivity** of the hub's control frames (protocol 16, #3954), in the shape of
 * `RejectCodeWireCompatTest`. Two directions matter:
 *
 * - **old → new**: a room frame from a build older than 16 is read by this one exactly as before.
 *   [GOLDEN_ROOM_FRAME] is the `[len][name][payload]` frame `NamedFrame` has laid out since before 16,
 *   which this change leaves alone; a room hosted as the server's own id still sends it and nothing
 *   else ([HubRoomIdTest.aRoomHostedAsTheServersOwnIdSendsNoControlFrame]).
 * - **new → old**: every control frame starts with an empty name, which a build older than 16
 *   drops unread. Its client keeps a frame only for a channel view whose name matches, and no view
 *   has an empty name. Both checks below are the older build's own code, unchanged by 16:
 *   `NamedFrame.belongsTo` is how its client mux claims a frame.
 *
 * The control frames' own bytes are pinned too, so a change to their layout reds here first.
 */
class HubRoomIdWireCompatTest {

    @Test
    fun `a room frame from before 16 is still read as its room`() {
        val frame = Swatch(GOLDEN_ROOM_FRAME.hexToBytes(), sender = PeerId("server"))
        assertAll(
            { assertEquals("table-7", NamedFrame.decodeName(frame)) },
            { assertEquals(listOf<Byte>(1, 2), NamedFrame.strip(frame).toByteArray().toList()) },
            { assertFalse(HubControl.isControl(frame), "a room frame is never a control frame") },
            { assertNull(HubControl.decode(frame)) },
        )
    }

    @Test
    fun `a room frame is still laid out as before 16`() {
        assertEquals(GOLDEN_ROOM_FRAME, NamedFrame.encode("table-7".encodeToByteArray(), byteArrayOf(1, 2)).hex())
    }

    @Test
    fun `no channel a build before 16 can open claims a control frame`() {
        val controls = listOf(
            HubControl.encode(HubControl.Hello.THIS_BUILD),
            HubControl.encode(HubControl.Hello(emptySet())),
            HubControl.encode(HubControl.RoomId("table-7", PeerId("kp-x"))),
        ).map { Swatch(it) }
        // The names an older client could have opened: any 1..255-byte name, here the edges and
        // the bytes a control frame carries after its empty name.
        val names = listOf("t", "table-7", "\u0001", "\u0002", "x".repeat(NamedFrame.MAX_NAME_BYTES))
        assertAll(
            { assertTrue(controls.all { HubControl.isControl(it) }) },
            { assertTrue(controls.all { NamedFrame.decodeName(it) == "" }, "the name is empty") },
            {
                assertFalse(
                    controls.any { control -> names.any { NamedFrame.belongsTo(it.encodeToByteArray(), control) } },
                    "an older client's channel view claims no control frame",
                )
            },
        )
    }

    @Test
    fun `the control frame bytes are fixed`() {
        // wire vectors: the control frames of a hub
        assertAll(
            { assertEquals("000101", HubControl.encode(HubControl.Hello.THIS_BUILD).hex(), "both ends' HELLO at 16") },
            { assertEquals("0001", HubControl.encode(HubControl.Hello(emptySet())).hex(), "a HELLO that claims nothing") },
            {
                assertEquals(
                    "0002" + "07" + "7461626c652d37" + "00000004" + "6b702d78",
                    HubControl.encode(HubControl.RoomId("table-7", PeerId("kp-x"))).hex(),
                )
            },
        )
        // not wire vectors: made up for a test, or broken on purpose
    }

    @Test
    fun `a control frame round-trips`() {
        val roomId = HubControl.RoomId("table-7", PeerId("kp-x"))
        assertAll(
            { assertEquals(HubControl.Hello.THIS_BUILD, HubControl.decode(Swatch(HubControl.encode(HubControl.Hello.THIS_BUILD)))) },
            { assertEquals(HubControl.Hello(emptySet()), HubControl.decode(Swatch(HubControl.encode(HubControl.Hello(emptySet()))))) },
            { assertEquals(roomId, HubControl.decode(Swatch(HubControl.encode(roomId)))) },
        )
    }

    /** A later build may add a type, which this one skips. */
    @Test
    fun `an unknown type decodes to nothing`() {
        assertAll(
            *listOf("00ff", "007f", "007faabb", "0081", "0081ccdd", "0003").map { hex ->
                { assertNull(HubControl.decode(Swatch(hex.hexToBytes())), hex) }
            }.toTypedArray(),
        )
    }

    /**
     * Decoding a HELLO never refuses: a later build's bits this one does not know are dropped, bytes
     * past the ones this build reads are ignored, and a byte a short body does not carry reads as zero.
     * Every case here is hand-encoded, so none of it rests on this build's encoder.
     */
    @Test
    fun `a hello from a later build is read for the bits this one knows`() {
        val readsRoomIds = HubControl.Hello(setOf(HubCapability.ROOM_IDS))
        val claimsNothing = HubControl.Hello(emptySet())
        // wire vectors: a HELLO of a later hub
        val cases = mapOf(
            "v17: unknown bits in the first byte and two more bytes" to ("0001ffff07" to readsRoomIds),
            "an unknown bit alone" to ("000102" to claimsNothing),
            "bit 0 and a reserved tail" to ("000101abcd" to readsRoomIds),
            "a missing body byte reads as zero" to ("0001" to claimsNothing),
            "a zero byte" to ("000100" to claimsNothing),
        )
        // not wire vectors: made up for a test, or broken on purpose
        assertAll(
            *cases.map { (case, expected) ->
                { assertEquals(expected.second, HubControl.decode(Swatch(expected.first.hexToBytes())), case) }
            }.toTypedArray(),
        )
    }

    /** A 64 KiB body, as a later build might send with many capabilities, is read for bit 0 alone. */
    @Test
    fun `a hello with a 64 KiB body is read for the bits this build knows`() {
        val body = ByteArray(64 * 1024) { 0xFF.toByte() }
        val frame = byteArrayOf(0x00, 0x01) + body
        assertEquals(HubControl.Hello(setOf(HubCapability.ROOM_IDS)), HubControl.decode(Swatch(frame)))
    }

    /** A truncated control frame, the empty name with no type, decodes to nothing. */
    @Test
    fun `a control frame with no type decodes to nothing`() {
        val frame = Swatch("00".hexToBytes())
        assertAll(
            { assertTrue(HubControl.isControl(frame), "rig: it is a control frame") },
            { assertNull(HubControl.decode(frame)) },
        )
    }

    /** Peer-supplied bytes: a malformed room id is dropped, never thrown on a link's read loop. */
    @Test
    fun `a malformed room id decodes to nothing`() {
        val cases = mapOf(
            "no name length" to "0002",
            "an empty name" to "0002" + "00" + "00000004" + "6b702d78",
            "a name past the frame" to "0002" + "09" + "7461626c652d37",
            "no id length" to "0002" + "07" + "7461626c652d37" + "0000",
            "a negative id length" to "0002" + "07" + "7461626c652d37" + "ffffffff" + "6b702d78",
            "an id length past the frame" to "0002" + "07" + "7461626c652d37" + "00000005" + "6b702d78",
            "trailing bytes" to "0002" + "07" + "7461626c652d37" + "00000004" + "6b702d78" + "00",
            "a blank id" to "0002" + "07" + "7461626c652d37" + "00000001" + "20",
            "a name of malformed UTF-8 past 255 bytes" to "0002" + "ff" + "ff".repeat(255) + "00000004" + "6b702d78",
        )
        assertAll(
            *cases.map { (case, hex) -> { assertNull(HubControl.decode(Swatch(hex.hexToBytes())), case) } }.toTypedArray(),
        )
    }

    private fun String.hexToBytes(): ByteArray =
        ByteArray(length / 2) { i -> substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    private fun ByteArray.hex(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private companion object {
        // wire vectors: a room frame of a hub
        /** `NamedFrame.encode("table-7", [1, 2])`: `[0x07]["table-7"][0x01 0x02]`. */
        const val GOLDEN_ROOM_FRAME = "077461626c652d370102"
        // not wire vectors: made up for a test, or broken on purpose
    }
}
