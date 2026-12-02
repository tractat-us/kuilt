package us.tractat.kuilt.identity

/**
 * A key a persona has committed to without naming it: SHA-256 of the key's compressed point followed
 * by the inception's [Inception.SALT_SIZE] random bytes.
 *
 * A persona lists its recovery methods and witnesses this way, blinded, so its statements do not say
 * which keys can recover it until one of them is used. The salt is the persona's own, so one recovery
 * key committed by two personas gives two unrelated commitments, and nobody can link them.
 *
 * Two commitments are equal when their bytes are. They sort by their bytes, unsigned, which is the
 * order a statement lists them in.
 */
public class Commitment(bytes: ByteArray) : Comparable<Commitment> {
    private val value: ByteArray = bytes.copyOf()

    init {
        require(value.size == SIZE) { "a commitment is $SIZE bytes, not ${value.size}" }
    }

    /** A copy of the [SIZE] bytes. */
    public val bytes: ByteArray get() = value.copyOf()

    /** The bytes themselves, for this module's encoders, which never write to them. */
    internal fun bytesUnsafe(): ByteArray = value

    override fun compareTo(other: Commitment): Int = compareUnsigned(value, other.value)

    override fun equals(other: Any?): Boolean = other is Commitment && value.contentEquals(other.value)

    override fun hashCode(): Int = value.contentHashCode()

    override fun toString(): String = "Commitment(${value.toHexString()})"

    public companion object {
        /** The size of a commitment, in bytes: one SHA-256 digest. */
        public const val SIZE: Int = 32

        /**
         * The commitment to [key] under [salt], a persona's inception salt.
         *
         * @throws IllegalArgumentException when [salt] is not [Inception.SALT_SIZE] bytes.
         */
        public fun of(key: DidKey, salt: ByteArray): Commitment {
            require(salt.size == Inception.SALT_SIZE) { "an inception salt is ${Inception.SALT_SIZE} bytes, not ${salt.size}" }
            return Commitment(Sha256.digest(key.compressedPoint() + salt))
        }
    }
}
