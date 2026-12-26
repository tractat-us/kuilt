package us.tractat.kuilt.core.composite

import us.tractat.kuilt.core.PeerId

/** A frame on the composite wire. Opaque-payload bytes from each ply's perspective. */
internal sealed interface PlyFrame {
    /**
     * Control: who is at this end of a link. [run] is one life of the composite called [id], [name] is what it calls this
     * link, and [echo] is what it has heard the far end call it, or [NO_NAME].
     */
    data class Hello(val id: PeerId, val run: Long, val name: Long, val echo: Long) : PlyFrame

    /** Application: origin-stamped payload for dedup + per-origin ordering. */
    data class Data(val originId: PeerId, val originSeq: Long, val payload: ByteArray) : PlyFrame

    companion object {
        /** In [Hello.echo]: the far end has not been heard yet, or is asked to answer. */
        const val NO_NAME: Long = 0

        /** How long a composite's id may be, in UTF-8. */
        const val MAX_ID_BYTES: Int = 256

        // 1 was the announcement of protocol 20 and before, and is not used again.
        private const val TAG_HELLO: Byte = 3
        private const val HELLO_FIXED_BYTES = 1 + 3 * Long.SIZE_BYTES
        private const val TAG_DATA: Byte = 2

        /** Fixed prefix of a [Data] frame: 1 tag byte + a 4-byte big-endian id length. */
        private const val HEADER_BYTES = 1 + Int.SIZE_BYTES

        /**
         * How many bytes a [Data] envelope adds around a payload stamped with [originId] — the
         * reservation a composite holds back from the budget it publishes
         * (`Seam.maxPayloadBytes`, #2058).
         *
         * Derived from [encodeData]'s own layout rather than restated, so a wire change moves the
         * reservation with it instead of leaving the published budget quietly wrong.
         */
        fun dataEnvelopeBytes(originId: PeerId): Int =
            HEADER_BYTES + originId.value.encodeToByteArray().size + Long.SIZE_BYTES

        fun encode(frame: PlyFrame): ByteArray =
            when (frame) {
                is Hello -> encodeHello(frame)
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

        private fun encodeData(frame: Data): ByteArray {
            val id = frame.originId.value.encodeToByteArray()
            val out = ByteArray(1 + 4 + id.size + 8 + frame.payload.size)
            out[0] = TAG_DATA
            writeInt(out, 1, id.size)
            id.copyInto(out, 5)
            writeLong(out, 5 + id.size, frame.originSeq)
            frame.payload.copyInto(out, 5 + id.size + 8)
            return out
        }

        /**
         * Decode [bytes] as a [PlyFrame], throwing [IllegalArgumentException] for anything malformed.
         *
         * ### Every check runs BEFORE the read it protects (#1788)
         * These bytes come off the wire from another peer, so a malformed frame is *reachable input*,
         * not a local programming error. It used to be worse than a rejected frame: `readInt(bytes, 1)`
         * ran **before** the `require` written to reject a short frame, so a **2-byte** frame threw
         * [IndexOutOfBoundsException] out of the composite's per-ply inbound pump — which on
         * Kotlin/Native is an unhandled coroutine exception on a `SupervisorJob` child, routed to the
         * global handler and, with no `setUnhandledExceptionHook` installed, **aborting the process**.
         * One short frame from any peer crashed a shipped app.
         *
         * Three malformed shapes a peer can put on the wire are rejected, not one:
         *  - a buffer too short to hold the [HEADER_BYTES] header at all — bounds-checked before [readInt]
         *    touches `bytes[1..4]`;
         *  - a **negative** declared length: the prefix is read as a signed [Int], so a peer can set its
         *    high bit and the old `bytes.size >= 5 + len` passed for a length no buffer can satisfy. (The
         *    read that followed then died in `decodeToString`'s own `startIndex > endIndex` check — a
         *    throw either way, just a different one, and nothing but that internal was closing the hole.)
         *  - a length that **overflows** when added to the header, wrapping `5 + len + 8` negative so that
         *    same comparison passed again. Hence [idLength] subtracts rather than adds.
         *
         * ### Do NOT "harmonize" [idLength] back to the additive form the other frame types use
         * `NamedFrame.headerLength` computes `1 + nameLen` and `GossipFrame.tryDecode` computes
         * `ORIGIN_OFFSET + originLen + 8` — both **additive**, and both correct, because their declared
         * length is an **8-bit** and a **16-bit** field respectively. Structurally capped at 255 and 65535,
         * those additions cannot overflow and the length cannot be negative, so neither file needs the two
         * checks above and neither is a template for them. This frame (like `MeshHello` and `NwHello`) reads
         * a full **signed 32-bit** length, which is precisely what makes `len < 0` and the wrap reachable.
         * What is shared with those two is only the *discipline* — check before the read, never after.
         *
         * ### Why this throws where those two return null
         * They are **discriminators**: a frame that does not decode there is ordinary application traffic,
         * passed through unwrapped, so `null` is a category and not a fault. Every frame arriving on a
         * composite ply is a `PlyFrame` by construction, so one that does not decode is a fault with a
         * diagnosis worth carrying — and the exception *is* the diagnosis `CompositeSeam`'s inbound pump
         * raises through `onPlyFailure` ([PlyReconcileException.Phase.INBOUND]) after dropping the frame.
         */
        fun decode(bytes: ByteArray): PlyFrame {
            require(bytes.isNotEmpty()) { "empty ply frame" }
            return when (bytes[0]) {
                TAG_HELLO -> decodeHello(bytes)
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

        private fun decodeData(bytes: ByteArray): Data {
            val len = idLength(bytes, trailing = Long.SIZE_BYTES, kind = "data")
            val id = bytes.decodeToString(HEADER_BYTES, HEADER_BYTES + len)
            val seq = readLong(bytes, HEADER_BYTES + len)
            val payload = bytes.copyOfRange(HEADER_BYTES + len + Long.SIZE_BYTES, bytes.size)
            return Data(PeerId(id), seq, payload)
        }

        /**
         * The **validated** declared id length of [bytes], for a frame carrying [trailing] fixed bytes
         * after the id (a [Data] frame's 8-byte sequence).
         *
         * Rejects all three peer-supplied malformed shapes — see [decode]. Once this returns,
         * `HEADER_BYTES + len (+ trailing)` is guaranteed to be a valid index into [bytes], so every read
         * in the callers is in bounds by construction rather than by inspection.
         */
        private fun idLength(bytes: ByteArray, trailing: Int, kind: String): Int {
            // BEFORE readInt, which touches bytes[1..4]: a 2-byte frame index-faulted here (#1788).
            require(bytes.size >= HEADER_BYTES) {
                "truncated $kind frame: ${bytes.size} bytes cannot hold the $HEADER_BYTES-byte header"
            }
            val len = readInt(bytes, 1)
            // The length is read as a SIGNED Int, so a peer can simply set the high bit.
            require(len >= 0) { "malformed $kind frame: negative declared id length $len" }
            // Subtract, never add: `HEADER_BYTES + len + trailing` wraps NEGATIVE for a large declared
            // length and `bytes.size >= <negative>` then passes — the overflow hole. The left-hand side
            // cannot overflow (a non-negative size minus two small constants), and its going negative is
            // itself a buffer too short for the header plus `trailing`, which this same check rejects.
            // The additive form in `NamedFrame`/`GossipFrame` is safe only because their length fields are
            // 8 and 16 bits wide; a 32-bit signed length cannot use it. See [decode].
            require(bytes.size - HEADER_BYTES - trailing >= len) {
                "truncated $kind frame: declared id length $len exceeds the ${bytes.size}-byte buffer"
            }
            return len
        }

        private fun writeInt(b: ByteArray, off: Int, v: Int) {
            b[off] = (v ushr 24).toByte()
            b[off + 1] = (v ushr 16).toByte()
            b[off + 2] = (v ushr 8).toByte()
            b[off + 3] = v.toByte()
        }

        private fun readInt(b: ByteArray, off: Int): Int =
            ((b[off].toInt() and 0xFF) shl 24) or
                ((b[off + 1].toInt() and 0xFF) shl 16) or
                ((b[off + 2].toInt() and 0xFF) shl 8) or
                (b[off + 3].toInt() and 0xFF)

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
