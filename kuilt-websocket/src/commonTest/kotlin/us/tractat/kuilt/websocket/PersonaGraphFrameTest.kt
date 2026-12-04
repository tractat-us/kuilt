package us.tractat.kuilt.websocket

import us.tractat.kuilt.identity.DeviceProofGate
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The graph frame a persona device sends first on a hub link: its canonical encoding, its lead byte, its size bound. */
class PersonaGraphFrameTest {

    @Test
    fun wiresRoundTripAtEveryHeaderWidth() {
        // One wire per header width: one byte, then one, two and four length bytes.
        val wires = listOf(1, 23, 24, 255, 256, 65_535, 65_536).map { size -> ByteArray(size) { (it % 251).toByte() } }

        val decoded = assertNotNull(PersonaGraphFrame.decode(PersonaGraphFrame.encode(wires)))

        assertAll(
            { assertEquals(wires.size, decoded.size) },
            *wires.zip(decoded).map { (sent, read) -> { assertContentEquals(sent, read) } }.toTypedArray(),
        )
    }

    /**
     * The lead byte is a CBOR array header, never a mesh frame type (`0x01` to `0x03`), at every count
     * a header width changes at, the empty frame a device knowing its persona is held sends included.
     */
    @Test
    fun theLeadByteIsNeverAMeshFrameType() {
        val meshTypes = setOf<Byte>(0x01, 0x02, 0x03)
        val counts = listOf(0, 1, 23, 24, 255, 256, 65_536)

        val leads = counts.map { count -> count to PersonaGraphFrame.encode(List(count) { byteArrayOf(7) })[0] }

        assertAll(
            { assertEquals(0x80.toByte(), PersonaGraphFrame.encode(emptyList())[0], "the empty frame is one byte, 0x80") },
            *leads.map { (count, lead) ->
                { assertTrue(lead !in meshTypes && (lead.toInt() and 0xe0) == 0x80, "count $count leads with $lead") }
            }.toTypedArray(),
        )
    }

    /**
     * Wires summing to exactly [DeviceProofGate.MAX_PRESENTED_BYTES] fit the frame bound in the
     * worst case for overhead, one-byte wires, each with its one-byte header. A bound of the
     * statements' size alone would refuse this frame, which the gate must still judge.
     */
    @Test
    fun theFrameBoundAllowsTheEncodingOverheadOfAMaximalGraph() {
        val wires = List(DeviceProofGate.MAX_PRESENTED_BYTES) { byteArrayOf(1) }

        val frame = PersonaGraphFrame.encode(wires)

        assertAll(
            { assertEquals(wires.sumOf { it.size }, DeviceProofGate.MAX_PRESENTED_BYTES, "rig: the wires come to the gate's limit") },
            { assertTrue(frame.size > DeviceProofGate.MAX_PRESENTED_BYTES, "rig: the headers make the frame longer than that") },
            { assertTrue(frame.size <= PersonaGraphFrame.MAX_FRAME_BYTES, "the frame fits the bound: ${frame.size}") },
            { assertEquals(wires.size, PersonaGraphFrame.decode(frame)?.size) },
        )
    }

    /** Every encoding but the canonical one is refused, so one graph has one frame. */
    @Test
    fun decodeRefusesEveryNonCanonicalOrMalformedFrame() {
        val good = PersonaGraphFrame.encode(listOf(byteArrayOf(9, 9)))
        val refused = listOf(
            "empty" to byteArrayOf(),
            "a mesh Hello's type byte" to byteArrayOf(0x01, 0x01, 0, 0, 0, 0),
            "trailing byte" to good + byteArrayOf(0),
            "count past the elements" to byteArrayOf(0x82.toByte(), 0x42, 9, 9),
            "element past the end" to byteArrayOf(0x81.toByte(), 0x45, 9, 9),
            "an empty wire" to byteArrayOf(0x81.toByte(), 0x40),
            "a text string, not bytes" to byteArrayOf(0x81.toByte(), 0x62, 9, 9),
            "count not in shortest form" to byteArrayOf(0x98.toByte(), 0x01, 0x42, 9, 9),
            "length not in shortest form" to byteArrayOf(0x81.toByte(), 0x58, 0x02, 9, 9),
            "indefinite-length array" to byteArrayOf(0x9f.toByte(), 0x42, 9, 9, 0xff.toByte()),
            "indefinite-length bytes" to byteArrayOf(0x81.toByte(), 0x5f, 0x42, 9, 9, 0xff.toByte()),
            "eight-byte count" to byteArrayOf(0x9b.toByte(), 0, 0, 0, 0, 0, 0, 0, 1, 0x42, 9, 9),
            "a count no frame could hold" to byteArrayOf(0x9a.toByte(), 0x7f, 0xff.toByte(), 0xff.toByte(), 0xff.toByte()),
            "a map, not an array" to byteArrayOf(0xa0.toByte()),
        )

        assertAll(
            { assertEquals(1, PersonaGraphFrame.decode(good)?.size, "control: the canonical frame decodes") },
            *refused.map { (name, frame) -> { assertNull(PersonaGraphFrame.decode(frame), name) } }.toTypedArray(),
        )
    }
}
