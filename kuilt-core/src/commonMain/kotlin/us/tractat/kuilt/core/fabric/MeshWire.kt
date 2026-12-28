package us.tractat.kuilt.core.fabric

import us.tractat.kuilt.core.PeerId

/**
 * What one mesh frame body *is*, as a single leading byte.
 *
 * Each case declares an **explicit, stable [code]**; the wire value is never derived from the
 * enum's ordinal, so reordering or inserting a case cannot silently renumber the wire.
 * (`MeshWireTest` asserts no code coincides with its ordinal, so an ordinal-derived encoder cannot
 * masquerade as this one.)
 */
internal enum class MeshFrameType(val code: Byte) {
    /** An opaque consumer payload; the body is the payload verbatim, and may be empty. */
    Data(0x02),

    /**
     * "I have finished writing on this link."
     *
     * The application-layer FIN, and the terminator of the graceful displacement drain (#2474). A
     * `Connection.close` is *not* a sound end-of-tail marker: the one every mesh link is wrapped in
     * ([singleCollection]) cancels its pump before closing its delegate, so whatever the delegate had
     * already handed over but the pump had not yet republished is discarded — and a fabric whose
     * transport really does flush on close has no way to say so through this SPI either. `MeshSeam`
     * writes exactly one `GOODBYE` on a link its dedup displaced, as the last thing it ever puts
     * there — FIFO behind every byte written into the publish-then-swap window, which is what makes
     * its arrival a sound end-of-tail marker for the receiver's ordering hold.
     */
    Goodbye(0x03),
    ;

    internal companion object {
        /** The type for [code], or `null` if this build has no case for it. */
        fun fromCode(code: Byte): MeshFrameType? = entries.firstOrNull { it.code == code }
    }
}

/** One decoded mesh frame body, classified by its [MeshFrameType]. */
internal sealed interface MeshWireFrame {

    /**
     * A [MeshFrameType.Data].
     *
     * The payload is deliberately **not** carried here. It is the frame minus its leading
     * [MeshWire.TYPE_BYTES], and `MeshSeam` strips exactly that many bytes zero-copy via
     * `Swatch.dropFirst` — the pattern `Swatch` documents for framing layers. Materialising it here
     * too would mean a second full copy of every received payload on every link's read loop.
     */
    data object Data : MeshWireFrame

    /**
     * A [MeshFrameType.Goodbye] — the remote has finished writing on this link.
     *
     * Carries nothing this build reads: which link it arrived on is the whole message, and `MeshSeam`
     * already knows that. See [MeshFrameType.Goodbye].
     */
    data object Goodbye : MeshWireFrame
}

/**
 * A frame body this build refuses to interpret. Every case names *what* was wrong, because the only
 * alternative on a self-describing wire is a generic "malformed frame", which is exactly what makes
 * a version break read as data corruption.
 *
 * Extends [IllegalArgumentException]: peer-supplied bytes are an argument like any other, and
 * `MeshSeam`'s read loop drops the link one came on.
 */
internal sealed class MeshWireFormatException(message: String) : IllegalArgumentException(message)

/** The frame ended before a field this build had to read — there is nothing to name. */
internal class MeshTruncatedFrameException(message: String) : MeshWireFormatException(message)

/** The leading type byte is one this build has no case for. */
internal class MeshUnknownFrameTypeException(val code: Byte) : MeshWireFormatException(
    "unknown mesh frame type 0x${code.toHexString()} — this build reads DATA=0x02 and GOODBYE=0x03",
)

/**
 * The self-describing mesh frame body: **one type byte, then the body**.
 *
 * ```
 * DATA    [0x02][payload]
 * GOODBYE [0x03]
 * ```
 *
 * It is what a mesh sends once a link has been greeted ([FormedLink.greet]), inside whatever the features on that link
 * put around it. `0x01` was a mesh's own hello, up to v0.7.9. The greeting took its place, and the byte is not used again.
 */
internal object MeshWire {

    /** Bytes of frame-type discriminator at the head of every body — the seam strips exactly this many. */
    const val TYPE_BYTES: Int = 1

    /** `[DATA][payload]`. [payload] may be empty — a zero-length payload is a frame, not a fault. */
    fun encodeData(payload: ByteArray): ByteArray =
        ByteArray(TYPE_BYTES + payload.size).also {
            it[0] = MeshFrameType.Data.code
            payload.copyInto(it, destinationOffset = TYPE_BYTES)
        }

    /** `[GOODBYE]`, and nothing else — see [MeshFrameType.Goodbye]. */
    fun encodeGoodbye(): ByteArray = byteArrayOf(MeshFrameType.Goodbye.code)

    /**
     * Classify one frame body, throwing a [MeshWireFormatException] naming the reason if this build
     * cannot.
     *
     * A [MeshFrameType.Goodbye] carrying a trailing body is **accepted and its trailing bytes
     * ignored**: the body is reserved (a future build may add a drain reason), and a build that does
     * not know a reserved field must skip it rather than tear the link over it. The type byte is the
     * one thing that is never reserved — an unclassifiable frame cannot be routed at all, so it is
     * refused.
     */
    fun decode(frame: ByteArray): MeshWireFrame {
        if (frame.size < TYPE_BYTES) {
            throw MeshTruncatedFrameException(
                "truncated mesh frame: ${frame.size} bytes cannot hold the $TYPE_BYTES-byte frame type",
            )
        }
        return when (MeshFrameType.fromCode(frame[0]) ?: throw MeshUnknownFrameTypeException(frame[0])) {
            MeshFrameType.Data -> MeshWireFrame.Data
            MeshFrameType.Goodbye -> MeshWireFrame.Goodbye
        }
    }
}
