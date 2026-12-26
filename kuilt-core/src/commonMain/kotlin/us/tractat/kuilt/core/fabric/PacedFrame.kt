package us.tractat.kuilt.core.fabric

/**
 * What a paced link carries after its hello. Each frame has one leading byte, and the rest is in
 * `docs/architecture/link-stall.md`, *The wire*.
 */
internal sealed interface PacedFrame {
    /** The sender reads this link now, and has [window] for it. The first frame after the hello, each way. */
    data class Open(val window: LinkWindow) : PacedFrame

    /** One piece of a frame. [more] says that the same frame goes on after it. */
    class Piece(val payload: ByteArray, val more: Boolean) : PacedFrame

    /** The sender has counted this many pieces, for the link's whole life. */
    data class Report(val count: Long) : PacedFrame

    /** A frame this build refuses, and why. It costs its link and nothing else. */
    data class Refused(val reason: String) : PacedFrame

    companion object {
        /** What a tag adds to a piece. */
        const val TAG_BYTES: Int = 1

        /** The largest frame that is not a piece. A link that cannot carry this cannot be paced. */
        const val REPORT_BYTES: Int = TAG_BYTES + Long.SIZE_BYTES

        private const val OPEN: Byte = 0x11
        private const val DATA: Byte = 0x12
        private const val REPORT: Byte = 0x13
        private const val MORE: Byte = 0x14
        private const val VERSION: Byte = 1
        private const val OPEN_BYTES = TAG_BYTES + 1 + Int.SIZE_BYTES

        fun open(window: LinkWindow): ByteArray = ByteArray(OPEN_BYTES).also {
            it[0] = OPEN
            it[1] = VERSION
            it.writeInt(window.bytes, offset = 2)
        }

        /** The piece of [frame] from [from] up to [to], tagged for whether the frame goes on. */
        fun piece(frame: ByteArray, from: Int, to: Int): ByteArray = ByteArray(TAG_BYTES + to - from).also {
            it[0] = if (to < frame.size) MORE else DATA
            frame.copyInto(it, destinationOffset = TAG_BYTES, startIndex = from, endIndex = to)
        }

        fun report(count: Long): ByteArray = ByteArray(REPORT_BYTES).also {
            it[0] = REPORT
            it.writeInt((count ushr Int.SIZE_BITS).toInt(), offset = 1)
            it.writeInt(count.toInt(), offset = 1 + Int.SIZE_BYTES)
        }

        /** Read one frame. Never throws: the loop that reads a link must not end on what a far end sent (#1819). */
        fun decode(bytes: ByteArray): PacedFrame = when (val tag = bytes.firstOrNull()) {
            null -> Refused("an empty frame")
            DATA, MORE -> Piece(bytes.copyOfRange(TAG_BYTES, bytes.size), more = tag == MORE)
            REPORT -> when (bytes.size) {
                REPORT_BYTES -> report(bytes)
                else -> Refused("a report of ${bytes.size} bytes, not $REPORT_BYTES")
            }
            OPEN -> open(bytes)
            else -> Refused("a frame of unknown type 0x${tag.toHexString()}")
        }

        private fun report(bytes: ByteArray): PacedFrame {
            val low = bytes.readInt(offset = 1 + Int.SIZE_BYTES).toLong() and 0xffff_ffffL
            val count = (bytes.readInt(offset = 1).toLong() shl Int.SIZE_BITS) or low
            return if (count < 0) Refused("a report of ${count.toULong()} pieces") else Report(count)
        }

        private fun open(bytes: ByteArray): PacedFrame {
            if (bytes.size != OPEN_BYTES) return Refused("an Open of ${bytes.size} bytes, not $OPEN_BYTES")
            if (bytes[1] != VERSION) return Refused("an Open of version ${bytes[1].toUByte()}; this build speaks $VERSION")
            val window = bytes.readInt(offset = 2)
            // Four unsigned bytes on the wire. One of 2 GiB or more is more than this end will ever fill.
            val bounded = if (window < 0) Int.MAX_VALUE else window
            if (bounded < LinkWindow.MIN_BYTES) return Refused("a window of $bounded bytes, under ${LinkWindow.MIN_BYTES}")
            return Open(LinkWindow(bounded))
        }
    }
}
