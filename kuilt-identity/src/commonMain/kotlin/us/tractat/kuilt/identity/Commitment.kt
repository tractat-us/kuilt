package us.tractat.kuilt.identity

/**
 * A key a persona commits to, as its commitment covers it: the key, how it signs, and for a passkey
 * the relying party it belongs to.
 *
 * A passkey ([SignatureKind.WebAuthn]) is bound to one relying party, its [rpId], such as
 * `example.com`, and a browser will only use it there. Committing to the rpId alongside the key
 * means a recovery passkey is pinned to the site it was made for: the same key presented under
 * another rpId is a different commitment. Every other kind has no relying party, and its [rpId] is
 * empty.
 *
 * [rpId] is empty exactly when [kind] is [SignatureKind.P256], and otherwise holds at most
 * [MAX_RP_ID_SIZE] bytes of well-formed UTF-8.
 */
public class CommittedKey(
    /** The key committed to. */
    public val key: DidKey,
    /** How it signs. */
    public val kind: SignatureKind,
    /** The passkey's relying party id, or empty for a key that has none. */
    public val rpId: String,
) {
    /** [rpId] as UTF-8, which is how a commitment covers it. */
    internal val rpIdBytes: ByteArray = StatementCodec.text(rpId)

    init {
        when (kind) {
            SignatureKind.P256 -> require(rpId.isEmpty()) { "a P-256 key has no relying party, so its rpId is empty, not \"$rpId\"" }
            SignatureKind.WebAuthn -> {
                require(rpId.isNotEmpty()) { "a WebAuthn key is bound to a relying party, so its rpId is not empty" }
                require(rpIdBytes.size <= MAX_RP_ID_SIZE) { "an rpId is at most $MAX_RP_ID_SIZE UTF-8 bytes, not ${rpIdBytes.size}" }
            }
        }
    }

    override fun equals(other: Any?): Boolean = other is CommittedKey && key == other.key && kind == other.kind && rpId == other.rpId

    override fun hashCode(): Int = (key.hashCode() * 31 + kind.hashCode()) * 31 + rpId.hashCode()

    override fun toString(): String = "CommittedKey(${key.value}, $kind, \"$rpId\")"

    public companion object {
        /** The longest rpId, in UTF-8 bytes: a domain name has at most 253 characters, with room to spare. */
        public const val MAX_RP_ID_SIZE: Int = 255
    }
}

/**
 * A key a persona has committed to without naming it: SHA-256 of the key's introduction bytes, then
 * its rpId as a `u16` big-endian length and that many bytes of UTF-8 (just `0x0000` for a key with
 * none), then the inception's [Inception.SALT_SIZE] random bytes. For every key today the
 * introduction bytes are its 33-byte compressed point; a later algorithm's key is hashed the same way,
 * led by its own tag ([PersonaStatementCodec]), so it needs no new rule.
 *
 * A persona lists its recovery methods this way, blinded, so its statements do not say which keys can
 * recover it until one of them is used. The salt is the persona's own, so one recovery key committed
 * by two personas gives two unrelated commitments, and nobody can link them. A passkey's commitment
 * covers its rpId too, so one passkey under two relying parties gives two commitments
 * (see [CommittedKey]); every kind is hashed in the same shape, an empty rpId for the rest.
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
         * The commitment to [committed] under [salt], a persona's inception salt.
         *
         * @throws IllegalArgumentException when [salt] is not [Inception.SALT_SIZE] bytes.
         */
        public fun of(committed: CommittedKey, salt: ByteArray): Commitment {
            require(salt.size == Inception.SALT_SIZE) { "an inception salt is ${Inception.SALT_SIZE} bytes, not ${salt.size}" }
            val rpId = committed.rpIdBytes
            return Commitment(Sha256.digest(committed.key.compressedPoint() + Layout.u16(rpId.size) + rpId + salt))
        }

        /**
         * The commitment to the P-256 key [key] under [salt]: [of] for a [CommittedKey] of kind
         * [SignatureKind.P256], whose rpId is empty.
         *
         * @throws IllegalArgumentException when [salt] is not [Inception.SALT_SIZE] bytes.
         */
        public fun of(key: DidKey, salt: ByteArray): Commitment = of(CommittedKey(key, SignatureKind.P256, rpId = ""), salt)
    }
}
