package us.tractat.kuilt.bolt

import kotlinx.io.Buffer
import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Instant

/**
 * An archive's segment header and its frames, byte by byte (#4572). They were made from the layout in `BoltFrame.kt` by a
 * script outside kuilt, and not by the code.
 *
 * ## Changing a vector
 *
 * Don't, once a release holds it. A new layout is a new [BOLT_FORMAT_VERSION], and this build still reads the old one.
 */
class BoltGoldenVectorTest {

    @Test
    fun aSegmentsHeader() {
        val header = SegmentHeader(formatVersion = 1, opFormat = "op", elementType = "el", baseOffset = 258)
        assertAll(
            { assertEquals(HEADER, encodeSegmentHeader(header).toHexString()) },
            { assertEquals(header, readSegmentHeader(buffer(HEADER), "op", "el")) },
        )
    }

    @Test
    fun aFrame() = assertAll(
        {
            assertBothWays(
                FRAME,
                RawFrame(
                    Instant.fromEpochMilliseconds(1_700_000_000_000), setOf(Dot(ReplicaId("alice"), 7L)), "k",
                    listOf(byteArrayOf(1, 2), byteArrayOf()),
                ),
            )
        },
        { assertBothWays(FRAME_WITHOUT_A_KEY, RawFrame(Instant.fromEpochMilliseconds(0), emptySet(), null, listOf(byteArrayOf(9)))) },
    )

    private fun assertBothWays(hex: String, frame: RawFrame) {
        val read = assertNotNull(readFrame(buffer(hex), FIRST_FORMAT_VERSION))
        assertAll(
            { assertEquals(hex, encodeFrame(frame).toHexString()) },
            { assertEquals(listOf(frame.arrivedAt, frame.insertDots, frame.key), listOf(read.arrivedAt, read.insertDots, read.key)) },
            { assertEquals(frame.ops.map { it.toHexString() }, read.ops.map { it.toHexString() }) },
        )
    }

    private fun buffer(hex: String) = Buffer().apply { write(hex.hexToByteArray()) }

    private companion object {
        // wire vectors: an archive
        const val HEADER =
            "424f4c5400000001000000000000000000000102000000026f7000000002656cbe9e5a7c"
        const val FRAME =
            "000000300000018bcfe56800000000016b0000000100000005616c6963650000000000000007000000020000000201020000000061a84aa4"
        const val FRAME_WITHOUT_A_KEY =
            "000000190000000000000000ffffffff000000000000000100000001098eb94177"
        // end of wire vectors
    }
}
