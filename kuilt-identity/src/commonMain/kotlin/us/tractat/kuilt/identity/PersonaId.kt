package us.tractat.kuilt.identity

/**
 * The name of a persona: `persona:z` followed by the base58btc of its inception's [StatementHash].
 *
 * A persona is one face a person shows to rooms. Its name is fixed by its first statement, the
 * [Inception], so nobody can pick a name another persona already has, and only the holder of the
 * inception's first key could have signed the statement it names. The name says nothing about the
 * person or the device: it is a hash.
 *
 * Read a name from outside with [parse], which answers `null` for anything that is not exactly this
 * form. Two names are equal when their strings are; base58btc has one spelling per hash, so that is
 * the same as comparing hashes.
 *
 * @sample us.tractat.kuilt.identity.sampleCheckInception
 */
public class PersonaId private constructor(
    /** The name, `persona:z…`. */
    public val value: String,
) {
    override fun equals(other: Any?): Boolean = other is PersonaId && value == other.value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = value

    /**
     * The [StatementHash.SIZE] bytes of the inception hash this name spells: what a layout carries
     * where it names a persona. A fresh copy.
     */
    internal fun hashBytes(): ByteArray =
        checkNotNull(Base58.decode(value.substring(PREFIX.length), StatementHash.SIZE)) { "a PersonaId that passed parse no longer decodes" }

    public companion object {
        private const val PREFIX = "persona:z"

        /**
         * The persona [value] names, or `null` unless it is `persona:z` followed by the base58btc of
         * exactly [StatementHash.SIZE] bytes, spelled as base58btc spells them.
         *
         * Syntax only: whether such a persona exists is a question for its statements.
         */
        public fun parse(value: String): PersonaId? {
            if (!value.startsWith(PREFIX)) return null
            val digits = value.substring(PREFIX.length)
            val bytes = Base58.decode(digits, StatementHash.SIZE) ?: return null
            if (bytes.size != StatementHash.SIZE) return null
            // One spelling per hash: refuse any string base58btc would not write for these bytes.
            if (Base58.encode(bytes) != digits) return null
            return PersonaId(value)
        }

        /** The name of the persona whose inception's layout hashes to [inception]. */
        internal fun of(inception: StatementHash): PersonaId = PersonaId(PREFIX + Base58.encode(inception.bytesUnsafe()))
    }
}
