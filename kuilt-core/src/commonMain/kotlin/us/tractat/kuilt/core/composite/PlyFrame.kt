package us.tractat.kuilt.core.composite

import us.tractat.kuilt.core.PeerId

/** A frame on the composite wire. Opaque-payload bytes from each ply's perspective. */
internal sealed interface PlyFrame {
    /**
     * Control: who is at this end of a link. [run] is one life of the composite called [id], [name] is what it calls this
     * link, and [echo] is what it has heard the far end call it, or [NO_NAME].
     */
    data class Hello(val id: PeerId, val run: Long, val name: Long, val echo: Long) : PlyFrame

    /**
     * A frame with a place in the count that its sender keeps for the run [to]. Any other run ignores it. A device that
     * restarts can read on its link what was meant for the life before it, and the numbers of two counts do not compare.
     */
    sealed interface Numbered : PlyFrame {
        val to: Long
    }

    /**
     * Control: no number below [from] is still to come on this link. Sent when a link comes into use, and in place of each
     * frame that was withdrawn or refused.
     *
     * [first] is the number that the count began with, or 0 if the sender may have sent to this run before that.
     */
    data class Start(val from: Long, val first: Long, override val to: Long) : Numbered

    /** Application: [payload] is the frame called [number] in the count that its sender keeps for this peer. */
    class Data(val number: Long, override val to: Long, val payload: ByteArray) : Numbered

    companion object {
        /** In [Hello.echo]: the far end has not been heard yet, or is asked to answer. */
        const val NO_NAME: Long = 0

        /** How long a composite's id may be, in UTF-8. */
        const val MAX_ID_BYTES: Int = 256

        // 1 and 2 were protocol 20's, and are not used again.
        private const val TAG_HELLO: Byte = 3
        private const val HELLO_FIXED_BYTES = 1 + 3 * Long.SIZE_BYTES
        private const val TAG_START: Byte = 4
        private const val START_BYTES = 1 + 3 * Long.SIZE_BYTES
        private const val TAG_DATA: Byte = 5

        /** What a [Data] frame adds to its payload. A composite takes it off the budget it publishes (`Seam.maxPayloadBytes`, #2058). */
        const val DATA_HEADER_BYTES: Int = 1 + 2 * Long.SIZE_BYTES

        fun encode(frame: PlyFrame): ByteArray =
            when (frame) {
                is Hello -> encodeHello(frame)
                is Start -> encodeStart(frame)
                is Data -> encodeData(frame)
            }

        private fun encodeHello(frame: Hello): ByteArray {
            val id = frame.id.value.encodeToByteArray()
            val out = ByteArray(HELLO_FIXED_BYTES + id.size)
            out[0] = TAG_HELLO
            writeLong(out, 1, frame.run)
            writeLong(out, 9, frame.name)
            writeLong(out, 17, frame.echo)
            id.copyInto(out, HELLO_FIXED_BYTES)
            return out
        }

        private fun encodeStart(frame: Start): ByteArray {
            val out = ByteArray(START_BYTES)
            out[0] = TAG_START
            writeLong(out, 1, frame.from)
            writeLong(out, 9, frame.first)
            writeLong(out, 17, frame.to)
            return out
        }

        private fun encodeData(frame: Data): ByteArray {
            val out = ByteArray(DATA_HEADER_BYTES + frame.payload.size)
            out[0] = TAG_DATA
            writeLong(out, 1, frame.number)
            writeLong(out, 9, frame.to)
            frame.payload.copyInto(out, DATA_HEADER_BYTES)
            return out
        }

        /**
         * Decode [bytes] as a [PlyFrame], throwing [IllegalArgumentException] for anything malformed.
         *
         * **Every check runs before the read it protects (#1788).** These bytes come from another peer, so a malformed frame
         * is input that can be expected, and not an error in this program. An index fault from a short frame once left the
         * inbound pump and, on Kotlin/Native, ended the process. No frame declares a length: the only field that varies in
         * size is the last one.
         *
         * **Why this throws, where `NamedFrame` and `GossipFrame.tryDecode` return `null`.** Those tell their own frames
         * from the app's, so `null` is an answer. Every frame on a composite's ply is a [PlyFrame], so one that does not
         * decode is a fault, and the exception is what `CompositeSeam` reports through `onPlyFailure`
         * ([PlyReconcileException.Phase.INBOUND]) when it drops the frame.
         */
        fun decode(bytes: ByteArray): PlyFrame {
            require(bytes.isNotEmpty()) { "empty ply frame" }
            return when (bytes[0]) {
                TAG_HELLO -> decodeHello(bytes)
                TAG_START -> decodeStart(bytes)
                TAG_DATA -> decodeData(bytes)
                else -> throw IllegalArgumentException("unknown ply frame tag: ${bytes[0]}")
            }
        }

        private fun decodeHello(bytes: ByteArray): Hello {
            require(bytes.size >= HELLO_FIXED_BYTES) { "truncated hello frame: ${bytes.size} bytes" }
            require(bytes.size - HELLO_FIXED_BYTES <= MAX_ID_BYTES) {
                "a hello's id is at most $MAX_ID_BYTES bytes, and this one has ${bytes.size - HELLO_FIXED_BYTES}"
            }
            val name = readLong(bytes, 9)
            require(name != NO_NAME) { "a hello must name its link" }
            return Hello(PeerId(bytes.decodeToString(HELLO_FIXED_BYTES)), readLong(bytes, 1), name, readLong(bytes, 17))
        }

        private fun decodeStart(bytes: ByteArray): Start {
            require(bytes.size == START_BYTES) { "a start frame has $START_BYTES bytes, and this one has ${bytes.size}" }
            val from = number(readLong(bytes, 1))
            val first = readLong(bytes, 9)
            require(first in 0..from) { "a count that goes on from $from cannot have begun with $first" }
            return Start(from, first, readLong(bytes, 17))
        }

        private fun decodeData(bytes: ByteArray): Data {
            require(bytes.size >= DATA_HEADER_BYTES) { "truncated data frame: ${bytes.size} bytes" }
            return Data(number(readLong(bytes, 1)), readLong(bytes, 9), bytes.copyOfRange(DATA_HEADER_BYTES, bytes.size))
        }

        /** Counts begin at 1, and there is always a next number. */
        private fun number(n: Long): Long = n.also { require(it in 1 until Long.MAX_VALUE) { "no frame can have the number $it" } }

        private fun writeLong(b: ByteArray, off: Int, v: Long) {
            for (i in 0 until 8) b[off + i] = (v ushr (56 - 8 * i)).toByte()
        }

        private fun readLong(b: ByteArray, off: Int): Long {
            var v = 0L
            for (i in 0 until 8) v = (v shl 8) or (b[off + i].toLong() and 0xFF)
            return v
        }
    }
}
