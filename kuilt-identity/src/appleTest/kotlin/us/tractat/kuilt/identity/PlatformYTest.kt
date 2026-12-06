package us.tractat.kuilt.identity

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * On Apple, [platformY] is CryptoKit's `y` (#4032). [PointExpansionConformanceTest] holds the answers
 * [expandPoint] gives, whoever computed them; this holds that CryptoKit is the one computing them
 * here, since a [platformY] that always failed would pass that suite on the common arithmetic alone.
 */
class PlatformYTest {
    @Test
    fun cryptoKitGivesEveryKnownPointsY() {
        val rows = P256CurveTest.KNOWN_POINTS.map { (compressed, uncompressed) ->
            Triple(compressed, uncompressed.substring(66), platformY(compressed.hexToByteArray())?.toHexString())
        }
        assertAll(*rows.map { (compressed, y, offered) -> { assertEquals(y, offered, "CryptoKit's y for $compressed") } }.toTypedArray())
    }

    /**
     * What CryptoKit does with the inputs [expandPoint] refuses. Recorded, not relied on: [expandPoint]
     * refuses the first three before asking and checks any `y` it gets for the last.
     */
    @Test
    fun cryptoKitOffersNothingForWhatTheCommonPathRefuses() {
        val generator = P256CurveTest.GENERATOR_COMPRESSED.hexToByteArray()
        val p = "ffffffff00000001000000000000000000000000ffffffffffffffffffffffff"
        val offers = listOf(
            "32 bytes" to generator.copyOf(32),
            "a 0x04 lead byte" to generator.copyOf().also { it[0] = 0x04 },
            "x = p" to ("02$p").hexToByteArray(),
            "x = 1, no point" to ("02" + "00".repeat(31) + "01").hexToByteArray(),
        ).map { (label, bytes) -> label to platformY(bytes)?.toHexString() }
        assertAll(*offers.map { (label, offered) -> { assertEquals(null, offered, "CryptoKit offers nothing for $label") } }.toTypedArray())
    }
}
