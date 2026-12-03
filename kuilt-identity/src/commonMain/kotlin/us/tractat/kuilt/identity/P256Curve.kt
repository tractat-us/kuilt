package us.tractat.kuilt.identity

import com.ionspin.kotlin.bignum.integer.BigInteger
import com.ionspin.kotlin.bignum.integer.Sign

/**
 * The P-256 constants this module needs, from SEC 2 v2.0 § 2.4.2 (secp256r1): the field prime `p` and
 * the curve coefficient `b` for point decompression, and the group order `n` that bounds a private
 * scalar. The curve is `y² = x³ − 3x + b` over the integers mod `p`.
 */
internal object P256 {
    val P: BigInteger = BigInteger.parseString("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16)
    val B: BigInteger = BigInteger.parseString("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b", 16)
    val N: BigInteger = BigInteger.parseString("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551", 16)

    private val EULER_EXPONENT: BigInteger = (P - BigInteger.ONE) / BigInteger.TWO

    /** `(p + 1) / 4`: since `p ≡ 3 (mod 4)`, a square `rhs` raised to it is one of its square roots. */
    private val ROOT_EXPONENT: BigInteger = (P + BigInteger.ONE) / BigInteger(4)
    private val THREE: BigInteger = BigInteger(3)

    /** `x³ − 3x + b mod p`: the `y²` a point at `x` must have. */
    private fun rhs(x: BigInteger): BigInteger = (x.pow(3) - THREE * x + B) mod P

    /**
     * Whether some point on P-256 has this [x], for `0 ≤ x < p`: Euler's criterion on
     * `rhs = x³ − 3x + b`, computed apart from [yAt]'s square-back so a test can hold one to the
     * other. A nonzero `rhs` is a square mod `p` exactly when `rhs^((p−1)/2) ≡ 1`; a
     * zero one is `y = 0`, which P-256 never reaches (its order is prime, so it has no point of order
     * two), and is allowed only because it is a square.
     */
    fun hasPointAt(x: BigInteger): Boolean = isSquare(rhs(x))

    /**
     * The `y` of parity [odd] of the point at [x], for `0 ≤ x < p`, or `null` when the curve has no
     * point there. The two roots of `rhs` are `r` and `p − r`, and exactly one is odd because `p` is.
     *
     * One exponentiation decides both questions. `r = rhs^((p+1)/4)` squares to `rhs^((p+1)/2)`, which
     * is `rhs · rhs^((p−1)/2)`: `rhs` itself when `rhs` is a square, and `−rhs` when it is not. So
     * `r² ≡ rhs` is Euler's criterion read off the root, with no second 256-bit exponentiation, which
     * on Kotlin/Native was most of the cost of a `DidKey.verify` (#4013). That comparison is the whole
     * refusal of an `x` with no point: without it every such `x` decodes to a point off the curve.
     */
    fun yAt(x: BigInteger, odd: Boolean): BigInteger? {
        val rhs = rhs(x)
        val modularRoot = rhs.toModularBigInteger(P).pow(ROOT_EXPONENT)
        if ((modularRoot * modularRoot).toBigInteger() != rhs) return null
        val root = modularRoot.toBigInteger()
        if (root.isZero()) return if (odd) null else root
        return if (root.isOdd() == odd) root else P - root
    }

    /**
     * Whether [y] is the `y` of parity [odd] of the point at [x], for `0 ≤ x < p`: below `p`, of that
     * parity, and squaring to `rhs`. A few multiplications, no exponentiation: it checks a `y`
     * someone else computed rather than computing one.
     */
    fun isYAt(x: BigInteger, y: BigInteger, odd: Boolean): Boolean =
        y < P && y.isOdd() == odd && (y * y) mod P == rhs(x)

    private fun isSquare(rhs: BigInteger): Boolean =
        rhs.isZero() || rhs.toModularBigInteger(P).pow(EULER_EXPONENT).toBigInteger() == BigInteger.ONE

    private fun BigInteger.isOdd(): Boolean = (this mod BigInteger.TWO) == BigInteger.ONE
}

/**
 * The 65-byte SEC 1 uncompressed form `0x04 ‖ x ‖ y` of a 33-byte compressed point, or `null` when
 * it does not name a point on P-256: a lead byte other than `0x02`/`0x03`, an `x` not below `p`, or
 * an `x` at which the curve has no point (`rhs`'s candidate root does not square back to it). `0x02` picks the even `y`, `0x03` the
 * odd one.
 *
 * kuilt expands the point before any provider sees it, rather than hand the provider 33 bytes, for
 * two reasons. Safari's and WebKit's WebCrypto refuse a compressed `importKey("raw")` with a
 * `DataError`, while the 65-byte form imports in every browser (#3232). And cryptography-kotlin
 * 0.6.0's JDK decoder takes `rhs^((p+1)/4)` without checking that it squares back to `rhs`, or that
 * `x < p`, so an off-curve `x` would decode there (#3201). On the JVM, Android and wasmJs kuilt takes
 * the root itself; on Apple it takes CryptoKit's `y` and checks it against `y² ≡ x³ − 3x + b` before
 * using it (#4032, see [expandPoint]). Every refusal is decided here, in common code, so every
 * provider gets the same bytes and the same answer.
 *
 * Each coordinate is exactly 32 bytes, big-endian, padded with leading zeros: about one point in 256
 * has a `y` below `2^248`, and a provider refuses a 64-byte point.
 *
 * A point already expanded comes from [expandedPoints]; a refusal is computed afresh every time.
 */
internal fun decompress(compressed: ByteArray): ByteArray? = expandedPoints.expand(compressed)

/**
 * The points [decompress] has expanded, shared by every caller: [DidKey.parse] and [DidKey.verify],
 * and each platform key store's read-back. A host checks the same few device keys again and again,
 * and on a debug Kotlin/Native binary each expansion costs tens of milliseconds (#4032).
 */
internal val expandedPoints: ExpandedPointCache = ExpandedPointCache(EXPANDED_POINT_CAPACITY, ::expandPoint)

/** [decompress] without the cache, taking the platform's offer of `y` where it makes one. */
internal fun expandPoint(compressed: ByteArray): ByteArray? = expandPoint(compressed, ::platformY, P256::yAt)

/**
 * [decompress] without the cache. [offeredY] is a platform library's `y` for the point, which is
 * cheap where the library is native code, and [root] is this module's arithmetic, which is not.
 *
 * Every refusal is decided here, in common code, so every platform refuses the same inputs: the
 * length, the lead byte and `x < p` before [offeredY] is asked, and a missing point by [root]. An
 * offered `y` is used only when it is exactly 32 bytes, below `p`, of the parity the lead byte asks
 * for, and squares to `x³ − 3x + b`. A `y` that does is the answer whoever computed it, since only two
 * values below `p` square to `rhs` and the parity picks one. Anything else falls to [root], so a
 * platform that offers nothing, or offers wrong, still gets the common answer.
 */
internal fun expandPoint(
    compressed: ByteArray,
    offeredY: (ByteArray) -> ByteArray?,
    root: (x: BigInteger, odd: Boolean) -> BigInteger?,
): ByteArray? {
    if (compressed.size != COMPRESSED_POINT_SIZE) return null
    val odd = when (compressed[0]) {
        0x02.toByte() -> false
        0x03.toByte() -> true
        else -> return null
    }
    val xBytes = compressed.copyOfRange(1, COMPRESSED_POINT_SIZE)
    val x = BigInteger.fromByteArray(xBytes, Sign.POSITIVE)
    if (x >= P256.P) return null
    val offered = offeredY(compressed.copyOf())
        ?.takeIf { it.size == COORDINATE_SIZE }
        ?.let { BigInteger.fromByteArray(it, Sign.POSITIVE) }
        ?.takeIf { P256.isYAt(x, it, odd) }
    val y = offered ?: root(x, odd) ?: return null
    return byteArrayOf(UNCOMPRESSED_LEAD) + xBytes + y.toCoordinate()
}

/**
 * The `y` a platform library expands a 33-byte compressed point to, as 32 big-endian bytes, or
 * `null` when the platform has no such library here or the library refuses the point.
 *
 * Never trusted: [expandPoint] checks what it returns. On Apple it is CryptoKit's; on the JVM,
 * Android and wasmJs it is always `null`. The JDK decoder takes a root without checking it (#3201),
 * which the check here would catch, but it is a JCA call for no measured gain; and Safari refuses a
 * compressed import outright (#3232).
 */
internal expect fun platformY(compressed: ByteArray): ByteArray?

/** Whether a 33-byte SEC 1 compressed point names a point on P-256; see [decompress]. */
internal fun isOnCurve(compressed: ByteArray): Boolean = decompress(compressed) != null

/** This coordinate as exactly [COORDINATE_SIZE] big-endian bytes, zero-padded on the left. */
private fun BigInteger.toCoordinate(): ByteArray {
    val magnitude = toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
    check(magnitude.size <= COORDINATE_SIZE) { "a coordinate below p does not fit in $COORDINATE_SIZE bytes" }
    return ByteArray(COORDINATE_SIZE - magnitude.size) + magnitude
}

internal const val COMPRESSED_POINT_SIZE: Int = 33

/** How many expanded points [expandedPoints] keeps: about 25 KiB of points, far more keys than a room has. */
internal const val EXPANDED_POINT_CAPACITY: Int = 256
private const val COORDINATE_SIZE = 32
private const val UNCOMPRESSED_LEAD: Byte = 0x04
