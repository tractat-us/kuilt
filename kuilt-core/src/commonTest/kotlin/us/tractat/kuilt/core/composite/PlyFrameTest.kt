package us.tractat.kuilt.core.composite

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PlyFrameTest {
    @Test
    fun helloRoundTrips() {
        val hello = PlyFrame.Hello(PeerId("composite-7"), run = -5, name = Long.MIN_VALUE, echo = 9)
        assertEquals(hello, PlyFrame.decode(PlyFrame.encode(hello)))
    }

    @Test
    fun aHelloIsRejectedIfItNamesNoLinkOrItsIdIsTooLong() {
        val longest = PlyFrame.Hello(PeerId("x".repeat(PlyFrame.MAX_ID_BYTES)), 1, 1, PlyFrame.NO_NAME)
        assertAll(
            { assertEquals(longest, PlyFrame.decode(PlyFrame.encode(longest))) },
            { assertFailsWith<IllegalArgumentException> { PlyFrame.decode(PlyFrame.encode(longest) + 0) } },
            { assertFailsWith<IllegalArgumentException> { PlyFrame.decode(PlyFrame.encode(longest.copy(name = PlyFrame.NO_NAME))) } },
        )
    }

    @Test
    fun startAndDataRoundTrip() {
        val start = PlyFrame.Start(from = Long.MAX_VALUE - 1, first = 0x0102030405060708L, to = -1)
        val data = PlyFrame.decode(PlyFrame.encode(PlyFrame.Data(0x0102030405060708L, 0x1112131415161718L, byteArrayOf(1, 2, 3)))) as PlyFrame.Data
        assertAll(
            { assertEquals(start, PlyFrame.decode(PlyFrame.encode(start))) },
            { assertEquals(0x0102030405060708L, data.number) },
            { assertEquals(0x1112131415161718L, data.to) },
            { assertEquals(listOf<Byte>(1, 2, 3), data.payload.toList()) },
        )
    }

    @Test
    fun emptyPayloadRoundTrips() {
        val bytes = PlyFrame.encode(PlyFrame.Data(1, 1, ByteArray(0)))
        assertAll(
            { assertEquals(0, (PlyFrame.decode(bytes) as PlyFrame.Data).payload.size) },
            { assertEquals(PlyFrame.DATA_HEADER_BYTES, bytes.size) },
        )
    }

    @Test
    fun unknownTagThrows() {
        for (tag in listOf(0, 1, 2, 6, 99, -1)) {
            assertFailsWith<IllegalArgumentException>("$tag") { PlyFrame.decode(ByteArray(64).also { it[0] = tag.toByte() }) }
        }
    }

    // ── what any peer can send (#1788): an escape from the inbound pump once ended the process ──

    @Test
    fun aFrameCutShortBeforeItsPayloadIsRejected() {
        for (whole in listOf(PlyFrame.Hello(PeerId(""), 1, 1, 1), PlyFrame.Start(1, 1, 1), PlyFrame.Data(1, 1, ByteArray(0))).map(PlyFrame::encode)) {
            for (size in 0 until whole.size) assertFailsWith<IllegalArgumentException>("$size") { PlyFrame.decode(whole.copyOf(size)) }
        }
    }

    /** Counts begin at 1, and one more must always be a number too. */
    @Test
    fun aNumberThatNoFrameCanHaveIsRejected() {
        for (n in listOf(0, -1, Long.MIN_VALUE, Long.MAX_VALUE)) {
            assertAll(
                { assertFailsWith<IllegalArgumentException>("$n") { PlyFrame.decode(PlyFrame.encode(PlyFrame.Data(n, 1, ByteArray(0)))) } },
                { assertFailsWith<IllegalArgumentException>("$n") { PlyFrame.decode(PlyFrame.encode(PlyFrame.Start(n, 0, 1))) } },
            )
        }
    }

    @Test
    fun aStartCannotGoOnFromBeforeItsCountBegan() {
        for (first in listOf(-1L, 6L)) {
            assertFailsWith<IllegalArgumentException>("$first") { PlyFrame.decode(PlyFrame.encode(PlyFrame.Start(5, first, 1))) }
        }
    }
}
