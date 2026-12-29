package us.tractat.kuilt.identity

import com.ionspin.kotlin.bignum.integer.BigInteger
import com.ionspin.kotlin.bignum.integer.Sign
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

// not wire vectors: the known answers of an algorithm that kuilt does not define

/**
 * [expandPoint] takes a platform's `y` only when it checks out (#4032). Each arm offers a `y` that is
 * wrong in one way, and counts the calls to the common root: a wrong offer must reach the root, and a
 * right one must not.
 */
class ExpandPointOfferTest {
    @Test
    fun aRightOfferIsTakenWithoutTheRoot() {
        val root = CountingRoot()
        val point = expandPoint(GENERATOR.hexToByteArray(), offeredY = { GENERATOR_Y.hexToByteArray() }, root = root::invoke)
        assertAll(
            { assertEquals(GENERATOR_UNCOMPRESSED, point?.toHexString(), "the generator") },
            { assertEquals(0, root.calls, "the root was not asked") },
        )
    }

    @Test
    fun theOtherParitysYFallsToTheRoot() {
        val root = CountingRoot()
        val otherY = (P256.P - BigInteger.fromByteArray(GENERATOR_Y.hexToByteArray(), Sign.POSITIVE)).toFixed()
        val point = expandPoint(GENERATOR.hexToByteArray(), offeredY = { otherY }, root = root::invoke)
        assertAll(
            { assertEquals(GENERATOR_UNCOMPRESSED, point?.toHexString(), "still the odd point the lead byte asks for") },
            { assertEquals(1, root.calls, "the root decided it") },
        )
    }

    @Test
    fun aYOffCurveFallsToTheRoot() {
        val root = CountingRoot()
        val wrong = GENERATOR_Y.hexToByteArray().also { it[31] = (it[31].toInt() xor 0x02).toByte() }
        val point = expandPoint(GENERATOR.hexToByteArray(), offeredY = { wrong }, root = root::invoke)
        assertAll(
            { assertEquals(GENERATOR_UNCOMPRESSED, point?.toHexString(), "the generator, not the offered y") },
            { assertEquals(1, root.calls, "the root decided it") },
        )
    }

    /** An `x` with no point stays refused whatever is offered: no `y` squares to a non-square. */
    @Test
    fun anOfferForAnXWithNoPointIsRefused() {
        val root = CountingRoot()
        val point = expandPoint(OFF_CURVE.hexToByteArray(), offeredY = { GENERATOR_Y.hexToByteArray() }, root = root::invoke)
        assertAll(
            { assertEquals(null, point?.toHexString(), "x = 1 is refused") },
            { assertEquals(1, root.calls, "the root decided it") },
        )
    }

    @Test
    fun anOfferOfTheWrongLengthFallsToTheRoot() {
        val root = CountingRoot()
        val long = byteArrayOf(0) + GENERATOR_Y.hexToByteArray()
        val point = expandPoint(GENERATOR.hexToByteArray(), offeredY = { long }, root = root::invoke)
        assertAll(
            { assertEquals(GENERATOR_UNCOMPRESSED, point?.toHexString(), "the generator") },
            { assertEquals(1, root.calls, "the root decided it") },
        )
    }

    /**
     * `p + 1` is 32 bytes, even, and squares to `1`, so it passes every check but `y < p` for the even
     * point at [Y_ONE_X], whose `y` is `p − 1`. Taken, it would be a coordinate no provider reads.
     */
    @Test
    fun anOfferAtOrAbovePFallsToTheRoot() {
        val root = CountingRoot()
        val compressed = ("02$Y_ONE_X").hexToByteArray()
        val point = expandPoint(compressed, offeredY = { (P256.P + BigInteger.ONE).toFixed() }, root = root::invoke)
        assertAll(
            { assertEquals("04${Y_ONE_X}ffffffff00000001000000000000000000000000fffffffffffffffffffffffe", point?.toHexString(), "y = p − 1") },
            { assertEquals(1, root.calls, "the root decided it") },
        )
    }

    /** The length, lead byte and `x < p` are refused before the platform is asked at all. */
    @Test
    fun theCheapRefusalsNeverReachThePlatform() {
        var asked = 0
        val offer: (ByteArray) -> ByteArray? = { asked++; GENERATOR_Y.hexToByteArray() }
        val generator = GENERATOR.hexToByteArray()
        val verdicts = listOf(
            expandPoint(generator.copyOf(32), offer, P256::yAt),
            expandPoint(generator.copyOf().also { it[0] = 0x04 }, offer, P256::yAt),
            expandPoint(byteArrayOf(0x03) + P256.P.toFixed(), offer, P256::yAt),
        )
        assertAll(
            { assertEquals(listOf(null, null, null), verdicts.map { it?.toHexString() }, "each is refused") },
            { assertEquals(0, asked, "the platform was never asked") },
        )
    }

    private class CountingRoot {
        var calls = 0
            private set

        fun invoke(x: BigInteger, odd: Boolean): BigInteger? {
            calls++
            return P256.yAt(x, odd)
        }
    }

    private fun BigInteger.toFixed(): ByteArray {
        val magnitude = toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
        return ByteArray(32 - magnitude.size) + magnitude
    }

    private companion object {
        const val GENERATOR = "036b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296"
        const val GENERATOR_Y = "4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5"
        const val GENERATOR_UNCOMPRESSED =
            "046b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296$GENERATOR_Y"
        const val OFF_CURVE = "020000000000000000000000000000000000000000000000000000000000000001"

        /**
         * The `x` of the P-256 points with `y = 1` and `y = p − 1`: a root of `x³ − 3x + b − 1` over
         * `F_p`, found in Python by polynomial gcd with `x^p − x`, apart from this module.
         */
        const val Y_ONE_X = "09e78d4ef60d05f750f6636209092bc43cbdd6b47e11a9de20a9feb2a50bb96c"
    }
}
