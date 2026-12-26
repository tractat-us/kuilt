package us.tractat.kuilt.core.fabric

/** The most payload one piece of a frame carries. With [PIECE_OVERHEAD_BYTES] it counts for exactly 64 KiB. */
internal const val MAX_PIECE_BYTES: Int = 65_472

/** What a piece counts for besides its payload, so that a flood of tiny frames has a limit too. */
internal const val PIECE_OVERHEAD_BYTES: Int = 64

/** What a piece counts for against a [LinkWindow], and what it buys on the clock when it arrives. */
internal fun pieceWeight(payloadBytes: Int): Long = payloadBytes.toLong() + PIECE_OVERHEAD_BYTES

/** What became of one piece given to a [PieceJoiner]. */
internal sealed interface JoinedPiece {
    /** It was joined to the frame in hand, which has more to come. */
    data object Partial : JoinedPiece

    /** It ended its frame. */
    class Whole(val frame: ByteArray) : JoinedPiece

    /** The far end broke the rules, and the link has to end. */
    data class Refused(val reason: PieceFault) : JoinedPiece
}

/** Why a [PieceJoiner] gave up on a link. */
internal sealed interface PieceFault {
    data class PieceTooLarge(val pieceBytes: Int) : PieceFault

    /** A piece with more to follow carried nothing. Such pieces could go on for ever. */
    data object EmptyPartialPiece : PieceFault

    data class FrameTooLarge(val frameBytes: Long, val maxFrameBytes: Int) : PieceFault

    /** The stream ended with a frame half here. It was cut off, and did not close cleanly. */
    data class CutOff(val heldBytes: Int) : PieceFault
}

/**
 * Rebuilds the frames of one link from their pieces, which arrive in order and never mix.
 *
 * It holds one frame at most, and no more than [maxFrameBytes] of it. Nothing in a piece says how large its frame
 * will be, so there is no size here for a far end to lie about. A piece that breaks the rules gives
 * [JoinedPiece.Refused] and never throws, because a throw would end the loop that reads the link (#1819). After
 * one refusal every later piece is refused for the same reason.
 *
 * Not thread-safe: the loop that reads the link is its one user.
 */
internal class PieceJoiner(private val maxFrameBytes: Int) {
    init {
        require(maxFrameBytes >= 0) { "maxFrameBytes must not be negative, was $maxFrameBytes" }
    }

    // One buffer that grows, not a list of pieces: a far end that sends one byte at a time would make a list
    // cost many times the frame.
    private var buffer = EMPTY
    private var held = 0
    private var fault: PieceFault? = null

    /** Take the next piece. [more] says that the same frame goes on after it. The caller gives [piece] away. */
    fun join(piece: ByteArray, more: Boolean): JoinedPiece {
        val refusal = fault ?: faultIn(piece, more)
        if (refusal != null) return refuse(refusal)
        // The usual frame is one piece, and is not copied.
        if (held == 0 && !more) return JoinedPiece.Whole(piece)
        append(piece)
        if (more) return JoinedPiece.Partial
        val frame = if (buffer.size == held) buffer else buffer.copyOf(held)
        drop()
        return JoinedPiece.Whole(frame)
    }

    /** The stream has ended. Null when it ended cleanly, between two frames. */
    fun end(): PieceFault? = fault ?: PieceFault.CutOff(held).takeIf { held > 0 }

    private fun faultIn(piece: ByteArray, more: Boolean): PieceFault? {
        val size = held.toLong() + piece.size
        return when {
            piece.size > MAX_PIECE_BYTES -> PieceFault.PieceTooLarge(piece.size)
            more && piece.isEmpty() -> PieceFault.EmptyPartialPiece
            size > maxFrameBytes -> PieceFault.FrameTooLarge(size, maxFrameBytes)
            else -> null
        }
    }

    private fun refuse(reason: PieceFault): JoinedPiece {
        fault = reason
        drop()
        return JoinedPiece.Refused(reason)
    }

    private fun append(piece: ByteArray) {
        val size = held + piece.size
        if (size > buffer.size) {
            val doubled = (buffer.size * 2L).coerceAtMost(maxFrameBytes.toLong()).toInt()
            buffer = buffer.copyOf(maxOf(size, doubled))
        }
        piece.copyInto(buffer, held)
        held = size
    }

    private fun drop() {
        buffer = EMPTY
        held = 0
    }

    private companion object {
        val EMPTY = ByteArray(0)
    }
}
