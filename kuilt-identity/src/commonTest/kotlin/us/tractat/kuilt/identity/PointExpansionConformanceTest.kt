package us.tractat.kuilt.identity

import com.ionspin.kotlin.bignum.integer.BigInteger
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// not wire vectors: the known answers of an algorithm that kuilt does not define

/**
 * Every platform expands and refuses exactly the points the common arithmetic does (#4032).
 *
 * On Apple [expandPoint] takes CryptoKit's `y` ([platformY]); everywhere else it computes `y` itself.
 * This suite runs on every target and holds three paths to one table: the platform path, the common
 * path with no offer, and [decompress] through the cache. The table's points come from outside this
 * module (Wycheproof's keys, and points computed apart in [P256CurveTest]); its refusals are each
 * kind the common path refuses: `x ≥ p`, an `x` with no point, a bad lead byte and a wrong length.
 */
class PointExpansionConformanceTest {
    @Test
    fun everyPathAgreesWithTheTableOnThisTarget() {
        val rows = table().map { (label, compressed, expected) ->
            Row(
                label = label,
                expected = expected,
                platform = expandPoint(compressed)?.toHexString(),
                common = expandPoint(compressed, offeredY = { null }, root = P256::yAt)?.toHexString(),
                cached = decompress(compressed)?.toHexString(),
            )
        }
        assertAll(
            { assertTrue(rows.count { it.expected != null } >= 12, "precondition: the table has points") },
            { assertTrue(rows.count { it.expected == null } >= 12, "precondition: the table has refusals") },
            *rows.flatMap { row ->
                listOf(
                    { assertEquals(row.expected, row.platform, "${row.label}: the platform path") },
                    { assertEquals(row.expected, row.common, "${row.label}: the common path") },
                    { assertEquals(row.expected, row.cached, "${row.label}: decompress") },
                )
            }.toTypedArray(),
        )
    }

    private class Row(val label: String, val expected: String?, val platform: String?, val common: String?, val cached: String?)

    private fun table(): List<Triple<String, ByteArray, String?>> {
        val points = P256CurveTest.KNOWN_POINTS.map { (c, u) -> Triple("known point $c", c.hexToByteArray(), u) } +
            DeviceKeySignatureTest.WYCHEPROOF.map { it.uncompressedKey }.distinct().map { u ->
                Triple("Wycheproof key $u", compress(u), u)
            } +
            listOf(
                Triple("y = 1", "03$Y_ONE_X".hexToByteArray(), "04$Y_ONE_X${"00".repeat(31)}01"),
                Triple("y = p − 1", "02$Y_ONE_X".hexToByteArray(), "04$Y_ONE_X$P_MINUS_ONE"),
            )
        val generator = P256CurveTest.GENERATOR_COMPRESSED.hexToByteArray()
        val p = P256.P.toFixedBytes()
        val noPoint = (0L until SMALL_XS).map { BigInteger(it) }.filter { !P256.hasPointAt(it) }
        val refusals = buildList {
            noPoint.forEach { x ->
                add(Triple("x = $x has no point, even", byteArrayOf(0x02) + x.toFixedBytes(), null))
                add(Triple("x = $x has no point, odd", byteArrayOf(0x03) + x.toFixedBytes(), null))
            }
            add(Triple("x = p", byteArrayOf(0x02) + p, null))
            add(Triple("x = p + 5, whose x mod p has a point", byteArrayOf(0x03) + (P256.P + BigInteger(5)).toFixedBytes(), null))
            add(Triple("x = 2^256 − 1", byteArrayOf(0x02) + ByteArray(32) { -1 }, null))
            listOf(0x00, 0x01, 0x04, 0x05, 0x06, 0x07, 0xff).forEach { lead ->
                add(Triple("lead byte $lead on the generator's x", generator.copyOf().also { it[0] = lead.toByte() }, null))
            }
            add(Triple("0 bytes", ByteArray(0), null))
            add(Triple("32 bytes", generator.copyOf(32), null))
            add(Triple("34 bytes", generator + 0x00, null))
            add(Triple("the uncompressed generator", P256CurveTest.GENERATOR_UNCOMPRESSED.hexToByteArray(), null))
        }
        return points + refusals
    }

    private fun compress(uncompressedHex: String): ByteArray {
        val u = uncompressedHex.hexToByteArray()
        val lead = if (u[64].toInt() and 1 == 1) 0x03 else 0x02
        return byteArrayOf(lead.toByte()) + u.copyOfRange(1, 33)
    }

    private fun BigInteger.toFixedBytes(): ByteArray {
        val magnitude = toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
        check(magnitude.size <= 32) { "does not fit in 32 bytes" }
        return ByteArray(32 - magnitude.size) + magnitude
    }

    private companion object {
        const val SMALL_XS = 16L

        /**
         * The `x` of the points with `y = 1` and `y = p − 1`, the extremes of `y`: a root of
         * `x³ − 3x + b − 1` over `F_p`, found in Python apart from this module.
         */
        const val Y_ONE_X = "09e78d4ef60d05f750f6636209092bc43cbdd6b47e11a9de20a9feb2a50bb96c"
        const val P_MINUS_ONE = "ffffffff00000001000000000000000000000000fffffffffffffffffffffffe"
    }
}
