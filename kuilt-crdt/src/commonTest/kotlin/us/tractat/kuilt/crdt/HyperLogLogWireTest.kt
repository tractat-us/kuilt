@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.crdt

import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.crdt.internal.Murmur3
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

// not wire vectors: made up for a test, or broken on purpose

/**
 * What [HyperLogLog] refuses to decode, and what it must never refuse (#4727).
 *
 * The bytes are written out by hand, because no call on the type can build these sketches. Each
 * refusal is checked by its message: a codec error is an [IllegalArgumentException] too, so the type
 * alone would let a typo in the bytes pass as a refusal.
 */
class HyperLogLogWireTest {

    private val byteStrings = Cbor { alwaysUseByteString = true }

    // ── Refused ──────────────────────────────────────────────────────────────

    @Test
    fun aPrecisionOutsideTheRangeIsRefused() = assertAll(
        { assertRefused("precision must be in [4, 18], was 3", sketch(precision = "03", registers = "46" + "00".repeat(6))) },
        { assertRefused("precision must be in [4, 18], was 19", sketch(precision = "13", registers = NO_REGISTERS)) },
        // 1 shl 36 is 16, so without the range check this one would pass for a sketch of 16 registers.
        { assertRefused("precision must be in [4, 18], was 36", sketch(precision = "1824", registers = NO_REGISTERS)) },
        { assertRefused("precision must be in [4, 18], was -1", sketch(precision = "20", registers = NO_REGISTERS)) },
    )

    @Test
    fun registersOfTheWrongSizeAreRefused() = assertAll(
        { assertRefused("needs 12 bytes of registers, had 11", sketch(registers = "4b" + "00".repeat(11))) },
        { assertRefused("needs 12 bytes of registers, had 13", sketch(registers = "4d" + "00".repeat(13))) },
        { assertRefused("needs 24 bytes of registers, had 12", sketch(precision = "05", registers = NO_REGISTERS)) },
    )

    /** The most an add can write is 29 at precision 4 and 28 at precision 5. The rig is that each of those decodes. */
    @Test
    fun aRegisterHigherThanAnAddCanWriteIsRefused() = assertAll(
        { assertEquals(1, decode(sketch(registers = "4c74" + "00".repeat(11))).nonZeroRegisterCount(), "29 at precision 4") },
        { assertRefused("register 0 must be at most 29", sketch(registers = "4c78" + "00".repeat(11))) },
        { assertRefused("register 15 must be at most 29", sketch(registers = "4c" + "00".repeat(11) + "3f")) },
        { assertEquals(1, decode(sketch(precision = "05", registers = "581870" + "00".repeat(23))).nonZeroRegisterCount(), "28 at precision 5") },
        { assertRefused("register 0 must be at most 28", sketch(precision = "05", registers = "581874" + "00".repeat(23))) },
    )

    /** -2 and -1 are the two markers, and 15 is the last register at precision 4. */
    @Test
    fun aSparseIndexOutsideTheRegistersIsRefused() = assertAll(
        { assertRefused("sparseIndex must be in [-2, 16), was -3", sketch(registers = NO_REGISTERS, sparseIndex = "22")) },
        { assertRefused("sparseIndex must be in [-2, 16), was 16", sketch(registers = NO_REGISTERS, sparseIndex = "10")) },
        { assertRefused("sparseIndex must be in [-2, 16), was 99", sketch(registers = THREE_REGISTERS, sparseIndex = "1863")) },
        { assertEquals(1, decode(sketch(registers = LAST_REGISTER, sparseIndex = "0f")).nonZeroRegisterCount(), "the last register") },
    )

    /**
     * The registers hold three items, at 6, 8 and 10. [HyperLogLog.piece] believes `sparseIndex`, so
     * -2 lost all three and 6 lost two. The rig is that the same registers decode under -1, which
     * claims nothing.
     */
    @Test
    fun aSparseIndexThatHidesARegisterIsRefused() = assertAll(
        { assertEquals(3, decode(sketch(registers = THREE_REGISTERS, sparseIndex = "20")).nonZeroRegisterCount(), "the rig's registers") },
        { assertRefused("sparseIndex -2 says register 6 is zero, was 1", sketch(registers = THREE_REGISTERS, sparseIndex = "21")) },
        { assertRefused("sparseIndex 6 says register 8 is zero, was 1", sketch(registers = THREE_REGISTERS, sparseIndex = "06")) },
        { assertRefused("sparseIndex 10 says register 6 is zero, was 1", sketch(registers = THREE_REGISTERS, sparseIndex = "0a")) },
    )

    /** The fields of a CBOR map come in any order, so the check must not depend on `sparseIndex` coming last. */
    @Test
    fun aSparseIndexWrittenFirstIsCheckedToo() =
        assertRefused("sparseIndex -2 says register 6 is zero, was 1", "bf${SPARSE_INDEX}21${PRECISION}04$REGISTERS${THREE_REGISTERS}ff")

    // ── Never refused ────────────────────────────────────────────────────────

    /** Every way the type builds a sketch. The bytes are compared as well, since equality ignores `sparseIndex`. */
    @Test
    fun everySketchTheTypeBuildsRoundTrips() = assertAll(
        *listOf(4, 5, 14).flatMap { precision ->
            val empty = HyperLogLog.empty(precision)
            val full = (0 until 200).fold(empty) { sketch, i -> sketch.piece(sketch.add("item$i")) }
            val delta = empty.add("ada").delta
            val noChange = full.add("item0").delta
            listOf(
                "empty" to empty,
                "an add's delta" to delta,
                "a delta that changes nothing" to noChange,
                "a full state" to full,
                "a full state that absorbed a delta" to full.piece(delta),
                "a delta that absorbed another" to delta.piece(empty.add("bob").delta),
                "a delta that absorbed one that changes nothing" to delta.piece(noChange),
                "a delta that changes nothing, after absorbing one" to noChange.piece(delta),
                "a delta that absorbed a full state" to delta.piece(full),
                "two full states" to full.piece(empty.piece(delta)),
            ).map { (name, sketch) -> { assertRoundTrips("$name at precision $precision", sketch) } }
        }.toTypedArray(),
    )

    /**
     * An add can reach the highest register the check allows. At precision 18 that takes a hash whose
     * last 14 bits are zero, which one item in 16384 has.
     */
    @Test
    fun anAddThatWritesTheHighestRegisterRoundTrips() {
        val item = (0 until 1_000_000).firstNotNullOf { i -> "item$i".takeIf { Murmur3.hash32(it) shl 18 == 0 } }
        assertRoundTrips("the highest register at precision 18", HyperLogLog.empty(precision = 18).add(item).delta)
    }

    private fun assertRoundTrips(name: String, sketch: HyperLogLog) {
        for (cbor in listOf(Cbor, byteStrings)) {
            val bytes = cbor.encodeToByteArray(HyperLogLog.serializer(), sketch)
            val read = cbor.decodeFromByteArray(HyperLogLog.serializer(), bytes)
            assertEquals(sketch, read, name)
            assertEquals(bytes.toHexString(), cbor.encodeToByteArray(HyperLogLog.serializer(), read).toHexString(), "$name, written again")
        }
    }

    /** Reads `m` and drops the sketch: a failed assertion prints the block's result, and a bad sketch throws when printed. */
    private fun assertRefused(because: String, hex: String) {
        val refusal = assertFailsWith<IllegalArgumentException>(because) { decode(hex).m }
        assertTrue(because in refusal.message.orEmpty(), "expected a refusal saying \"$because\", got $refusal")
    }

    private fun decode(hex: String): HyperLogLog = byteStrings.decodeFromByteArray(HyperLogLog.serializer(), hex.hexToByteArray())

    /** One sketch in CBOR. Each argument is the hex of that field's whole value, its CBOR header included. */
    private fun sketch(precision: String = "04", registers: String, sparseIndex: String? = null): String =
        "bf$PRECISION$precision$REGISTERS$registers${sparseIndex?.let { SPARSE_INDEX + it }.orEmpty()}ff"

    private companion object {
        // wire vectors: the parts of a HyperLogLog
        /** The three field names, each with its CBOR text header. */
        const val PRECISION = "69707265636973696f6e"
        const val REGISTERS = "69726567697374657273"
        const val SPARSE_INDEX = "6b737061727365496e646578"

        /** Twelve bytes, which is sixteen registers of six bits: none set, then 6, 8 and 10 at 1, then 15 at 1. */
        const val NO_REGISTERS = "4c000000000000000000000000"
        const val THREE_REGISTERS = "4c000000000040040040000000"
        const val LAST_REGISTER = "4c000000000000000000000001"
        // not wire vectors: made up for a test, or broken on purpose
    }
}
