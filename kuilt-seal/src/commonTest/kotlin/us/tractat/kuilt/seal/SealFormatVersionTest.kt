package us.tractat.kuilt.seal

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * A box and a key each name their algorithm in their first byte, so a later algorithm is an
 * addition: this build refuses one it does not know with a typed reason, never with a size error.
 *
 * Several unknown inputs here are sized so that a size check alone would also refuse them. That is
 * the point: MALFORMED for an unknown tag means the decoder measured before it read the tag, and a
 * later, longer key or box would then be reported as a broken one.
 */
class SealFormatVersionTest {
    private val associatedData = "problem-report:v1".encodeToByteArray()

    @Test
    fun aShortBoxWithAnUnknownVersionIsUnsupportedNotMalformed() = runTest {
        val recipient = SealPrivateKey.generate()
        // Too short for a version-1 box, so a decoder that measures first calls it MALFORMED.
        val failure = assertFailsWith<SealedBoxException> {
            SealedBox.open(recipient, ByteArray(10) { 2 }, associatedData)
        }
        assertEquals(SealedBoxException.Reason.UNSUPPORTED_VERSION, failure.reason)
    }

    @Test
    fun aLongBoxWithAnUnknownVersionIsUnsupported() = runTest {
        val recipient = SealPrivateKey.generate()
        val sealed = SealedBox.seal(recipient.publicKey, "x".encodeToByteArray(), associatedData)
        val unknown = byteArrayOf(0x7F) + sealed.copyOfRange(1, sealed.size) + ByteArray(2000)
        val failure = assertFailsWith<SealedBoxException> { SealedBox.open(recipient, unknown, associatedData) }
        assertEquals(SealedBoxException.Reason.UNSUPPORTED_VERSION, failure.reason)
    }

    @Test
    fun anEmptyBoxIsMalformed() = runTest {
        val recipient = SealPrivateKey.generate()
        val failure = assertFailsWith<SealedBoxException> { SealedBox.open(recipient, ByteArray(0), associatedData) }
        assertEquals(SealedBoxException.Reason.MALFORMED, failure.reason)
    }

    @Test
    fun aKeyWithAnUnknownTagIsUnsupportedWhateverItsLength() = runTest {
        val p256 = SealPrivateKey.generate().publicKey.encoded()
        // The right length for a P-256 key with another first byte, and a length no P-256 key has.
        val sameLength = keyFailure(byteArrayOf(0x05) + p256.copyOfRange(1, p256.size))
        val longer = keyFailure(byteArrayOf(0x10) + ByteArray(1216) { 7 })
        assertAll(
            { assertEquals(SealKeyException.Reason.UNSUPPORTED_ALGORITHM, sameLength.reason) },
            { assertEquals(SealKeyException.Reason.UNSUPPORTED_ALGORITHM, longer.reason) },
        )
    }

    @Test
    fun aCompressedP256PointIsUnsupported() = runTest {
        // SEC 1's compressed form starts 0x02 or 0x03. This build reads only the 0x04 form.
        val p256 = SealPrivateKey.generate().publicKey.encoded()
        val compressed = byteArrayOf(0x02) + p256.copyOfRange(1, 33)
        assertEquals(SealKeyException.Reason.UNSUPPORTED_ALGORITHM, keyFailure(compressed).reason)
    }

    @Test
    fun aBrokenP256KeyIsMalformed() = runTest {
        val p256 = SealPrivateKey.generate().publicKey.encoded()
        val offCurve = ByteArray(65).also { it[0] = 0x04; it[64] = 7 }
        val empty = keyFailure(ByteArray(0))
        val short = keyFailure(p256.copyOf(64))
        val long = keyFailure(p256 + byteArrayOf(0))
        val notAPoint = keyFailure(offCurve)
        assertAll(
            { assertEquals(SealKeyException.Reason.MALFORMED, empty.reason) },
            { assertEquals(SealKeyException.Reason.MALFORMED, short.reason) },
            { assertEquals(SealKeyException.Reason.MALFORMED, long.reason) },
            { assertEquals(SealKeyException.Reason.MALFORMED, notAPoint.reason) },
        )
    }

    @Test
    fun aKeyRefusalIsStillAnIllegalArgumentException() = runTest {
        // The key decoder has always thrown IllegalArgumentException; a caller catching that keeps working.
        val failure: Throwable = keyFailure(byteArrayOf(0x05) + ByteArray(64))
        assertIs<IllegalArgumentException>(failure)
    }

    @Test
    fun aKeysEncodedSizeAndABoxsOverheadComeFromTheKey() = runTest {
        val key = SealPrivateKey.generate().publicKey
        val sealed = SealedBox.seal(key, ByteArray(5), associatedData)
        assertAll(
            { assertEquals(key.encoded().size, key.encodedSize) },
            { assertEquals(5 + SealedBox.overhead(key), sealed.size) },
        )
    }

    /** What [SealPublicKey.decode] threw for [bytes]; fails the test if it returned. */
    private suspend fun keyFailure(bytes: ByteArray): SealKeyException =
        assertFailsWith<SealKeyException> { SealPublicKey.decode(bytes) }
}
