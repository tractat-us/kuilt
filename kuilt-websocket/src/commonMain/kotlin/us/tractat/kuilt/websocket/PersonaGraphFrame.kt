package us.tractat.kuilt.websocket

import us.tractat.kuilt.identity.DeviceProofGate

/**
 * The first frame a device dialling a hub as a persona sends after the upgrade: the wire forms of
 * the persona statements it presents, as one CBOR array of byte strings, the shape a room's
 * `AdmitMessage.Proof.personaStatements` has. Always sent by such a device, an empty array included,
 * so a hub that holds the persona already reads one frame and judges on its own graph.
 *
 * The encoding is canonical and the only one [decode] reads: a definite-length array, each length in
 * its shortest form, every element a definite-length byte string that is not empty, and nothing after
 * the array.
 *
 * **Its lead byte is never a mesh frame type.** A definite-length array's header byte is `0x80` to
 * `0x9b`, and a mesh frame's type byte is `0x01` to `0x03`, so a hub that is not reading this frame
 * reads it as a malformed `MeshHello` and drops the link, rather than taking it for one.
 */
internal object PersonaGraphFrame {
    private const val MAJOR_BYTES = 0x40
    private const val MAJOR_ARRAY = 0x80
    private const val ONE_BYTE = 24
    private const val TWO_BYTES = 25
    private const val FOUR_BYTES = 26

    /**
     * The most bytes a frame [decode] reads: room for statements that come to
     * [DeviceProofGate.MAX_PRESENTED_BYTES] with their CBOR headers. Every wire is at least one byte,
     * and its header is never longer than it (one byte below 24, two below 256, three below 65 536,
     * five above), so the headers add at most as many bytes again, plus the array's own of at most five.
     */
    const val MAX_FRAME_BYTES: Int = 2 * DeviceProofGate.MAX_PRESENTED_BYTES + 5

    /** The frame for [wires], in the canonical encoding. Each wire must not be empty. */
    fun encode(wires: List<ByteArray>): ByteArray {
        require(wires.none { it.isEmpty() }) { "a persona statement's wire is empty" }
        val out = ByteArray(headerSize(wires.size) + wires.sumOf { headerSize(it.size) + it.size })
        var at = header(out, 0, MAJOR_ARRAY, wires.size)
        wires.forEach { wire ->
            at = header(out, at, MAJOR_BYTES, wire.size)
            wire.copyInto(out, at)
            at += wire.size
        }
        return out
    }

    /**
     * The wires [frame] carries, or `null` when it is not exactly a canonical frame: another lead
     * byte, a length not in its shortest form or past the frame's end, an element that is not a byte
     * string or is empty, or bytes after the array. Reads no statement.
     */
    fun decode(frame: ByteArray): List<ByteArray>? {
        val reader = Reader(frame)
        val count = reader.header(MAJOR_ARRAY) ?: return null
        // Each element takes at least two bytes, so a count past that is a lie about the frame.
        if (count > (frame.size - reader.at) / 2) return null
        val wires = ArrayList<ByteArray>(count)
        repeat(count) {
            val size = reader.header(MAJOR_BYTES) ?: return null
            if (size == 0 || size > frame.size - reader.at) return null
            wires += frame.copyOfRange(reader.at, reader.at + size)
            reader.at += size
        }
        return wires.takeIf { reader.at == frame.size }
    }

    private fun headerSize(length: Int): Int =
        when {
            length < ONE_BYTE -> 1
            length < 0x100 -> 2
            length < 0x10000 -> 3
            else -> 5
        }

    /** Writes [major]'s header for [length] at [at] in its shortest form, and answers where it ends. */
    private fun header(out: ByteArray, at: Int, major: Int, length: Int): Int {
        val size = headerSize(length)
        out[at] = (
            major or when (size) {
                1 -> length
                2 -> ONE_BYTE
                3 -> TWO_BYTES
                else -> FOUR_BYTES
            }
            ).toByte()
        (1 until size).forEach { i -> out[at + i] = (length ushr (8 * (size - 1 - i))).toByte() }
        return at + size
    }

    private class Reader(private val frame: ByteArray) {
        var at: Int = 0

        /** A header of [major]'s, its length in shortest form, or `null`. */
        fun header(major: Int): Int? {
            val lead = byte() ?: return null
            if ((lead and 0xe0) != major) return null
            return when (val info = lead and 0x1f) {
                in 0 until ONE_BYTE -> info
                ONE_BYTE -> byte()?.takeIf { it >= ONE_BYTE }
                TWO_BYTES -> wide(2)?.takeIf { it >= 0x100 }
                FOUR_BYTES -> wide(4)?.takeIf { it >= 0x10000 }
                else -> null // eight-byte lengths, and the indefinite-length forms
            }
        }

        private fun byte(): Int? = if (at < frame.size) frame[at++].toInt() and 0xff else null

        /** [bytes] big-endian bytes, or `null` past the end or past [Int.MAX_VALUE]. */
        private fun wide(bytes: Int): Int? {
            var value = 0L
            repeat(bytes) { value = (value shl 8) or (byte() ?: return null).toLong() }
            return value.takeIf { it <= Int.MAX_VALUE }?.toInt()
        }
    }
}
