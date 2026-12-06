package us.tractat.kuilt.identity

/**
 * The public half of a persona device key's sealing key: a P-256 point the persona's other devices
 * can seal secrets to. It is a separate key from the signing one, so a signing key never doubles as
 * an encryption key. Nothing in this module seals to it yet; a statement carries it so that a later
 * version can.
 *
 * Holds a compressed point: 33 bytes led by `0x02` or `0x03`. Syntax only, as with a [DidKey] read
 * off the wire: whether the point is on the curve is for whatever seals to it to check.
 *
 * In a statement it is an introduction: its first byte is a tag from the registry shared with
 * `:kuilt-seal` ([PersonaStatementCodec] gives the rule), so a later sealing key takes a new tag at
 * its own length. A statement carrying any lead but `0x02`/`0x03` and the never-tags `0x00`,
 * `0x06`, `0x07` is refused as [StatementRefusal.UnsupportedAlgorithm], `0x04` included: it is
 * assigned, to the uncompressed point a `SealPublicKey` holds, and this build cannot read it here.
 *
 * @sample us.tractat.kuilt.identity.sampleIncept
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

    override fun equals(other: Any?): Boolean = other is PersonaSealingKey && point.contentEquals(other.point)

    override fun hashCode(): Int = point.contentHashCode()

    override fun toString(): String = "PersonaSealingKey(${point.toHexString()})"

    internal companion object {
        private const val EVEN_Y: Byte = 0x02
        private const val ODD_Y: Byte = 0x03

        /**
         * The sealing key a statement's sealing-key field holds, or `null` when it is empty, led by a
         * byte that is never a tag, or a compressed point not 33 bytes long.
         *
         * @throws UnsupportedAlgorithmException for any other lead (unassigned, `0x01` or `0x04`), at
         *   any length: the tag is read before the length.
         */
        fun introductionOrNull(bytes: ByteArray): PersonaSealingKey? {
            PersonaStatementCodec.requireReadableTag(bytes.firstOrNull() ?: return null)
            if (bytes.size != COMPRESSED_POINT_SIZE || (bytes[0] != EVEN_Y && bytes[0] != ODD_Y)) return null
            return PersonaSealingKey(bytes)
        }
    }
}
