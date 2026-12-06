package us.tractat.kuilt.identity

/**
 * The name of one persona statement: SHA-256 of its layout, and of its layout only.
 *
 * The signatures are left out on purpose. ECDSA signatures are malleable, so a hash over them would
 * give one statement many names; over the layout alone, every copy of a statement has one name
 * whoever signed it and however. A [PersonaId] is the hash of a persona's inception, and a
 * statement's context names the statements it had seen by these hashes.
 *
 * Two hashes are equal when their bytes are. They sort by their bytes, unsigned, which is the order
 * a context lists two entries that differ only in hash.
 */
public class StatementHash(bytes: ByteArray) : Comparable<StatementHash> {
    private val value: ByteArray = bytes.copyOf()

    init {
        require(value.size == SIZE) { "a statement hash is $SIZE bytes, not ${value.size}" }
    }

    /** A copy of the [SIZE] bytes. */
    public val bytes: ByteArray get() = value.copyOf()

    /** The bytes themselves, for this module's encoders, which never write to them. */
    internal fun bytesUnsafe(): ByteArray = value

    override fun compareTo(other: StatementHash): Int = compareUnsigned(value, other.value)

    override fun equals(other: Any?): Boolean = other is StatementHash && value.contentEquals(other.value)

    override fun hashCode(): Int = value.contentHashCode()

    override fun toString(): String = "StatementHash(${value.toHexString()})"

    public companion object {
        /** The size of a statement hash, in bytes: one SHA-256 digest. */
        public const val SIZE: Int = 32

        /** The hash of [layout], computed synchronously on every target, wasmJs included. */
        internal fun of(layout: ByteArray): StatementHash = StatementHash(Sha256.digest(layout))
    }
}

/** [a] against [b] byte by byte, each byte unsigned; a proper prefix sorts first. */
internal fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
    for (i in 0 until minOf(a.size, b.size)) {
        val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
        if (diff != 0) return diff
    }
    return a.size - b.size
}
