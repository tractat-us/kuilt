package us.tractat.kuilt.identity

/**
 * A passkey's public key as an authenticator reports it, a COSE_Key (RFC 9052 §7, RFC 9053 §7.1),
 * read as the [DidKey] a persona commits to and a [WebAuthnSignature] is verified under.
 *
 * Only the one key a persona's passkey may be is read: EC2 (`kty` 2), ES256 (`alg` −7), P-256
 * (`crv` 1), with 32-byte `x` and `y` that are a point on the curve. That is a CBOR map of exactly
 * those five entries, in any order, each key and small value in its one-byte form and each
 * coordinate as a byte string with a one-byte length (`0x58 0x20`). Anything else, another curve, an
 * RSA or EdDSA key, an extra entry or a longer encoding, is `null`: a [WebAuthnSignature] counts only
 * as ES256, so a passkey of any other kind could never sign a statement.
 */
internal object CosePublicKey {
    private const val MAP_OF_FIVE = 0xA5
    private const val KTY = 0x01
    private const val ALG = 0x03
    private const val CRV = 0x20 // −1
    private const val X = 0x21 // −2
    private const val Y = 0x22 // −3
    private const val KTY_EC2 = 0x02
    private const val ALG_ES256 = 0x26 // −7
    private const val CRV_P256 = 0x01
    private const val BYTES_ONE_BYTE_LENGTH = 0x58
    private const val COORDINATE_SIZE = 32

    /** A key read from [bytes], and the offset just past it, where the authenticator data goes on. */
    class Read(val key: DidKey, val end: Int)

    /** The P-256 key whose COSE_Key starts at [at] in [bytes], or `null` unless it is exactly the shape above. Never throws. */
    fun decodeP256(bytes: ByteArray, at: Int = 0): Read? {
        var i = at
        fun byte(): Int? = if (i < bytes.size) bytes[i++].toInt() and 0xFF else null
        if (byte() != MAP_OF_FIVE) return null
        val seen = HashSet<Int>()
        var x: ByteArray? = null
        var y: ByteArray? = null
        repeat(5) {
            val label = byte() ?: return null
            if (!seen.add(label)) return null
            when (label) {
                KTY -> if (byte() != KTY_EC2) return null
                ALG -> if (byte() != ALG_ES256) return null
                CRV -> if (byte() != CRV_P256) return null
                X, Y -> {
                    if (byte() != BYTES_ONE_BYTE_LENGTH || byte() != COORDINATE_SIZE) return null
                    if (bytes.size - i < COORDINATE_SIZE) return null
                    val coordinate = bytes.copyOfRange(i, i + COORDINATE_SIZE)
                    i += COORDINATE_SIZE
                    if (label == X) x = coordinate else y = coordinate
                }
                else -> return null
            }
        }
        val xs = x ?: return null
        val ys = y ?: return null
        val compressed = byteArrayOf(if (ys.last().toInt() and 1 == 0) EVEN else ODD) + xs
        // On the curve, and with this y: a point that decompresses to another y is not this key.
        val uncompressed = decompress(compressed) ?: return null
        if (!uncompressed.contentEquals(byteArrayOf(UNCOMPRESSED) + xs + ys)) return null
        return Read(DidKey.ofCompressedPoint(compressed), i)
    }

    private const val EVEN: Byte = 0x02
    private const val ODD: Byte = 0x03
    private const val UNCOMPRESSED: Byte = 0x04
}
