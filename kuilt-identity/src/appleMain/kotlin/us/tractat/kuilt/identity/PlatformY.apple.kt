package us.tractat.kuilt.identity

import dev.whyoleg.cryptography.algorithms.EC
import dev.whyoleg.cryptography.algorithms.ECDSA

/**
 * CryptoKit's `y` for a compressed point: cryptography-kotlin's CryptoKit provider imports the
 * 33 bytes with `P256.Signing.PublicKey(compressedRepresentation:)`, and its raw export is the
 * 65-byte `0x04 ‖ x ‖ y`. That is native code, so it costs microseconds where this module's
 * arithmetic costs tens of milliseconds on a debug Kotlin/Native binary (#4032).
 *
 * Any failure is `null`, which sends [expandPoint] to that arithmetic, so a refusal is never
 * CryptoKit's to make. Nothing here suspends: both calls are the provider's blocking forms.
 */
internal actual fun platformY(compressed: ByteArray): ByteArray? = try {
    decoder.decodeFromByteArrayBlocking(EC.PublicKey.Format.RAW.Compressed, compressed)
        .encodeToByteArrayBlocking(EC.PublicKey.Format.RAW)
        .takeIf { it.size == UNCOMPRESSED_POINT_SIZE }
        ?.copyOfRange(COMPRESSED_POINT_SIZE, UNCOMPRESSED_POINT_SIZE)
} catch (e: Error) {
    throw e
} catch (_: Throwable) {
    null
}

private val decoder by lazy { platformProvider().get(ECDSA).publicKeyDecoder(EC.Curve.P256) }

private const val UNCOMPRESSED_POINT_SIZE = 65
