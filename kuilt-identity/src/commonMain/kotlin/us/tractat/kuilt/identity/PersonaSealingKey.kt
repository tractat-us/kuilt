package us.tractat.kuilt.identity

/**
 * The public half of a persona device key's sealing key: a P-256 point the persona's other devices
 * can seal secrets to. It is a separate key from the signing one, so a signing key never doubles as
 * an encryption key. Nothing in this module seals to it yet; a statement carries it so that a later
 * version can.
 *
 * Holds a compressed point: 33 bytes led by `0x02` or `0x03`. Syntax only, as with a [DidKey] read
 * off the wire: whether the point is on the curve is for whatever seals to it to check.
 */
public class PersonaSealingKey(compressedPoint: ByteArray) {
    private val point: ByteArray = compressedPoint.copyOf()

    init {
        require(point.size == COMPRESSED_POINT_SIZE) {
            "a sealing key is a $COMPRESSED_POINT_SIZE-byte compressed point, not ${point.size} bytes"
        }
        require(point[0] == EVEN_Y || point[0] == ODD_Y) { "a compressed point starts 0x02 or 0x03" }
    }

    /** A copy of the 33-byte compressed point. */
    public fun compressedPoint(): ByteArray = point.copyOf()

    /** The point itself, for this module's encoders, which never write to it. */
    internal fun pointUnsafe(): ByteArray = point

    override fun equals(other: Any?): Boolean = other is PersonaSealingKey && point.contentEquals(other.point)

    override fun hashCode(): Int = point.contentHashCode()

    override fun toString(): String = "PersonaSealingKey(${point.toHexString()})"

    private companion object {
        const val EVEN_Y: Byte = 0x02
        const val ODD_Y: Byte = 0x03
    }
}
