package us.tractat.kuilt.core.fabric

import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PieceJoinerTest {
    @Test
    fun framesCutAnywhereComeBackWhole() {
        var cutFrames = 0
        repeat(200) { seed ->
            val random = Random(seed)
            val joiner = PieceJoiner(maxFrameBytes = 5_000)
            repeat(20) {
                val frame = random.nextBytes(if (random.nextInt(8) == 0) 0 else random.nextInt(5_001))
                val pieces = cut(frame, random)
                if (pieces.size > 1) cutFrames++
                pieces.dropLast(1).forEach { assertSame(JoinedPiece.Partial, joiner.join(it, more = true), "seed $seed") }
                val whole = assertIs<JoinedPiece.Whole>(joiner.join(pieces.last(), more = false), "seed $seed")
                assertContentEquals(frame, whole.frame, "seed $seed")
                assertNull(joiner.end(), "seed $seed")
            }
        }
        assertTrue(cutFrames > 1_000, "rig: only $cutFrames frames were cut")
    }

    /** Any pieces at all, against the rules written out over a plain list. Nothing may throw. */
    @Test
    fun anyPiecesGiveTheAnswerTheRulesGive() {
        val refusals = mutableSetOf<String>()
        repeat(500) { seed ->
            val random = Random(seed)
            val limit = random.nextInt(0, 3 * MAX_PIECE_BYTES)
            val joiner = PieceJoiner(limit)
            var held = listOf<Byte>()
            var fault: PieceFault? = null
            repeat(6) {
                val piece = random.nextBytes(EDGES[random.nextInt(EDGES.size)])
                val more = random.nextInt(3) > 0
                val size = held.size.toLong() + piece.size
                fault = fault ?: when {
                    piece.size > 65_472 -> PieceFault.PieceTooLarge(piece.size)
                    more && piece.isEmpty() -> PieceFault.EmptyPartialPiece
                    size > limit -> PieceFault.FrameTooLarge(size, limit)
                    else -> null
                }
                val answer = joiner.join(piece, more)
                val expected = fault
                if (expected != null) {
                    refusals += expected::class.simpleName.orEmpty()
                    assertEquals(JoinedPiece.Refused(expected), answer, "seed $seed")
                } else if (more) {
                    held = held + piece.toList()
                    assertSame(JoinedPiece.Partial, answer, "seed $seed")
                } else {
                    assertContentEquals((held + piece.toList()).toByteArray(), assertIs<JoinedPiece.Whole>(answer).frame, "seed $seed")
                    held = emptyList()
                }
            }
            assertEquals(fault ?: PieceFault.CutOff(held.size).takeIf { held.isNotEmpty() }, joiner.end(), "seed $seed")
        }
        assertEquals(setOf("PieceTooLarge", "EmptyPartialPiece", "FrameTooLarge"), refusals, "rig: every refusal was reached")
    }

    @Test
    fun aStreamThatEndsBetweenTwoPiecesWasCutOff() {
        val joiner = PieceJoiner(maxFrameBytes = 10)
        val before = joiner.end()
        joiner.join(ByteArray(3), more = true)
        val between = joiner.end()
        // An empty last piece is legal, and ends the frame.
        val last = joiner.join(ByteArray(0), more = false)
        assertAll(
            { assertNull(before) },
            { assertEquals(PieceFault.CutOff(3), between) },
            { assertEquals(3, assertIs<JoinedPiece.Whole>(last).frame.size) },
            { assertNull(joiner.end()) },
        )
    }

    private fun cut(frame: ByteArray, random: Random): List<ByteArray> {
        val pieces = mutableListOf<ByteArray>()
        var from = 0
        while (frame.size - from > 1 && random.nextInt(5) > 0) {
            val to = from + random.nextInt(1, frame.size - from)
            pieces += frame.copyOfRange(from, to)
            from = to
        }
        return pieces + frame.copyOfRange(from, frame.size)
    }

    private companion object {
        val EDGES = listOf(0, 1, 100, 65_471, 65_472, 65_473)
    }
}
