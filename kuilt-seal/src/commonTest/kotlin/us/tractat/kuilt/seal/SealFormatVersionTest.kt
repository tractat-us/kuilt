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
    fun thePointFormBytesKeepTheirReasonsAtEveryLength() = runTest {
        // The bytes that start a point form other than P-256's 0x04 are never a later algorithm's
        // tag: 0x02/0x03 are reserved for compressed P-256, and 0x00/0x06/0x07 can never start a
        // key. A later build that assigns one of them as a tag reds here. The lengths are the
        // compressed, uncompressed and a P-384-sized point, so no reason can come from the length.
        val expected = mapOf(
            0x00.toByte() to SealKeyException.Reason.MALFORMED,
            0x02.toByte() to SealKeyException.Reason.UNSUPPORTED_ALGORITHM,
            0x03.toByte() to SealKeyException.Reason.UNSUPPORTED_ALGORITHM,
            0x06.toByte() to SealKeyException.Reason.MALFORMED,
            0x07.toByte() to SealKeyException.Reason.MALFORMED,
        )
        val cases = expected.keys.flatMap { tag -> listOf(33, 65, 97).map { length -> tag to length } }
        val actual = cases.associateWith { (tag, length) ->
            keyFailure(byteArrayOf(tag) + ByteArray(length - 1) { 7 }).reason
        }
        assertAll(
            { assertEquals(15, actual.size, "every byte at every length was tried") },
            { assertEquals(cases.associateWith { (tag, _) -> expected.getValue(tag) }, actual) },
        )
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

    /**
     * The sizes the API reports agree with what [SealedBox.seal] writes. It does not show the
     * overhead is computed from the key: a hard-coded 94 passes too, and with one algorithm that is
     * correct. The literal sizes are pinned by `SealedBoxKnownAnswerTest`.
     */
    @Test
    fun theReportedSizesMatchWhatSealWrites() = runTest {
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
