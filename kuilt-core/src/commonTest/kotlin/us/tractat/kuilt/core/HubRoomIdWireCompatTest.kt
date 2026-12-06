package us.tractat.kuilt.core

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
            HubControl.encode(HubControl.ReadsRoomIds),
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
        assertAll(
            { assertEquals("0001", HubControl.encode(HubControl.ReadsRoomIds).hex()) },
            {
                assertEquals(
                    "0002" + "07" + "7461626c652d37" + "00000004" + "6b702d78",
                    HubControl.encode(HubControl.RoomId("table-7", PeerId("kp-x"))).hex(),
                )
            },
        )
    }

    @Test
    fun `a control frame round-trips`() {
        val roomId = HubControl.RoomId("table-7", PeerId("kp-x"))
        assertAll(
            { assertEquals(HubControl.ReadsRoomIds, HubControl.decode(Swatch(HubControl.encode(HubControl.ReadsRoomIds)))) },
            { assertEquals(roomId, HubControl.decode(Swatch(HubControl.encode(roomId)))) },
        )
    }

    /** A later build may add a type, or bytes after the type that this one does not read. */
    @Test
    fun `an unknown type is skipped and a reserved tail is ignored`() {
        assertAll(
            { assertNull(HubControl.decode(Swatch("00ff".hexToBytes()))) },
            { assertEquals(HubControl.ReadsRoomIds, HubControl.decode(Swatch("0001abcd".hexToBytes()))) },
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
        /** `NamedFrame.encode("table-7", [1, 2])`: `[0x07]["table-7"][0x01 0x02]`. */
        const val GOLDEN_ROOM_FRAME = "077461626c652d370102"
    }
}
