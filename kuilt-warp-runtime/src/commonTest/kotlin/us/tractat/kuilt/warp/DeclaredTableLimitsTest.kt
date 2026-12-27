package us.tractat.kuilt.warp

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The table-section reader on bytes the shared TCK cannot show it on every target. wasm3 skips the
 * section unread, so on Apple these bytes come straight from a peer.
 */
class DeclaredTableLimitsTest {

    private fun moduleWithTables(vararg payload: Int): ByteArray =
        bytes(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x04, payload.size, *payload)

    private fun bytes(vararg ints: Int) = ByteArray(ints.size) { ints[it].toByte() }

    private fun limitsOf(vararg payload: Int): List<Pair<Long, Long?>> =
        declaredTableLimits(moduleWithTables(*payload)).map { it.min to it.max }

    @Test
    fun everyTableIsReadWhateverItsElementType() {
        assertAll(
            { assertEquals(listOf(1L to 2L, 3L to null), limitsOf(0x02, 0x70, 0x01, 0x01, 0x02, 0x6f, 0x00, 0x03)) },
            // (ref null 200), whose type index takes two bytes.
            { assertEquals(listOf(1L to 2L, 3L to 4L), limitsOf(0x02, 0x63, 0xc8, 0x01, 0x01, 0x01, 0x02, 0x70, 0x01, 0x03, 0x04)) },
            { assertEquals(emptyList(), limitsOf(0x00)) },
            { assertEquals(emptyList(), declaredTableLimits(bytes(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00)).map { it.min to it.max }) },
        )
    }

    @Test
    fun anEntryThatCannotBeReadToTheEndIsRefused() {
        val overlongNumber = IntArray(12) { 0xff }
        assertAll(
            { assertFailsWith<WasmLoadException>("an initializer") { limitsOf(0x01, 0x40, 0x00, 0x70, 0x01, 0x01, 0x02) } },
            { assertFailsWith<WasmLoadException>("a 64-bit table") { limitsOf(0x01, 0x70, 0x05, 0x01, 0x02) } },
            { assertFailsWith<WasmLoadException>("a missing max") { limitsOf(0x01, 0x70, 0x01, 0x01) } },
            { assertFailsWith<WasmLoadException>("more tables than there are") { limitsOf(0x7f, 0x70, 0x01, 0x01, 0x02) } },
            { assertFailsWith<WasmLoadException>("a number with no end") { limitsOf(0x01, 0x70, 0x01, 0x01, *overlongNumber) } },
        )
    }

    /**
     * wasm3 drops the bits above 32 in a section's size and reads this type section as 4 bytes long.
     * Read in full, the size runs past the end, and the table behind it must not count as absent.
     */
    @Test
    fun aSectionLongerThanTheModuleIsRefused() {
        val padded = bytes(
            0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00,
            0x01, 0x84, 0x80, 0x80, 0x80, 0x10, 0x01, 0x60, 0x00, 0x00,
            0x04, 0x04, 0x01, 0x70, 0x00, 0x01,
        )
        assertFailsWith<WasmLoadException> { declaredTableLimits(padded) }
    }

    /** The table says it has a max, and the only byte left to read one from belongs to the next section. */
    @Test
    fun aTableCannotTakeItsMaxFromTheNextSection() {
        val memorySection = intArrayOf(0x05, 0x04, 0x01, 0x01, 0x01, 0x10)
        val tableSection = intArrayOf(0x04, 0x04, 0x01, 0x70, 0x01, 0x01)
        assertFailsWith<WasmLoadException> {
            declaredTableLimits(bytes(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, *tableSection, *memorySection))
        }
    }

    /** Large enough that a plain sum of the maxima would wrap round to a negative number. */
    @Test
    fun hugeMaximaDoNotOverflowTheSum() {
        val huge = DeclaredTableLimits(min = 0, max = Long.MAX_VALUE)
        assertFailsWith<WasmLoadException> { rejectTablesPastTheEntryLimit(listOf(huge, huge)) }
    }
}
