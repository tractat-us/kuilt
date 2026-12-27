package us.tractat.kuilt.identity

import dev.whyoleg.cryptography.random.CryptographyRandom
import us.tractat.kuilt.crdt.Dot

/**
 * One signed statement about a persona: which keys speak for it, and which no longer do.
 *
 * A persona is described by its statements alone. The first, the [Inception], names it; later ones
 * add and remove keys. Each is a [layout] (the bytes signed) followed by its [signatures], proposer
 * first, and [wire] is both together. A statement's [hash] covers the layout only, so every copy of
 * one statement has the same name however many keys signed it and whichever signature bytes they
 * produced.
 *
 * Decoding checks the bytes and nothing else. Which signatures are good is [verifiedSigners]'s
 * question, and whether the statement counts is the persona's rules', which read the whole graph.
 *
 * Two statements are equal when their wire bytes are: two copies of one layout with different
 * signatures are unequal but share a [hash].
 *
 * @sample us.tractat.kuilt.identity.sampleReadAStatement
 * @sample us.tractat.kuilt.identity.sampleIncept
 */
public sealed interface PersonaStatement {
    /** SHA-256 of [layout]: this statement's name. */
    public val hash: StatementHash

    /** A copy of the signed bytes. */
    public val layout: ByteArray

    /**
     * The key that proposed this statement, fixed by the layout: its dot's key (an inception's first
     * key), or the recovery key a recovery-signed layout names. Its signature is listed first, and
     * [verifiedSigners] accepts any listed signature by it.
     */
    public val proposer: DidKey

    /** Every signature listed, proposer first, as listed. A listed signature is not yet a checked one. */
    public val signatures: List<StatementSignature>

    /** A copy of the wire form: [layout], then the signer list. [decode] reads it back. */
    public val wire: ByteArray

    public companion object {
        /**
         * The statement [wire] holds, or `null` when it is not exactly a persona statement's layout
         * followed by a signer list of one or more signatures: an unknown tag or version, a field of
         * the wrong size or out of order, a non-empty reserved field, a dot that is not its
         * proposer's, a device-signed context that does not name exactly the proposer's previous
         * statement, an inception committing its own first key as a recovery method, or a signer
         * list that is cut short, empty, or runs on. Also when a key's first byte is a tag this build
         * cannot read there, or a signature's kind byte is one it does not know: a later build may
         * decode that statement, and [decodeOrRefusal] tells the two refusals apart.
         *
         * Checks the bytes only. Whether the signatures are good is [verifiedSigners]'s question.
         */
        public fun decode(wire: ByteArray): PersonaStatement? = (decodeOrRefusal(wire) as? StatementDecoding.Decoded)?.statement

        /**
         * What [decode] decides about [wire], with the reason when it refuses: [StatementRefusal.Malformed],
         * or [StatementRefusal.UnsupportedAlgorithm] when a key's tag or a signature's kind is one this
         * build cannot read there ([PersonaStatementCodec] gives the rule). Never throws.
         */
        @IdentityInternalApi
        public fun decodeOrRefusal(wire: ByteArray): StatementDecoding {
            // One copy, taken first: what is parsed is what is kept, whatever the caller does to [wire] after.
            val bytes = wire.copyOf()
            val read = PersonaStatementCodec.readTotally {
                when (Layout.tagOrNull(bytes)) {
                    Inception.TAG -> Inception.decode(bytes)
                    Endorsement.TAG -> Endorsement.decode(bytes)
                    Revocation.TAG -> Revocation.decode(bytes)
                    Amendment.TAG -> Amendment.decode(bytes)
                    Retirement.TAG -> Retirement.decode(bytes)
                    Abandoned.TAG -> Abandoned.decode(bytes)
                    else -> null
                }
            }
            return when (read) {
                is PersonaStatementCodec.Read.Value -> StatementDecoding.Decoded(read.value)
                is PersonaStatementCodec.Read.Refused -> StatementDecoding.Refused(read.reason)
            }
        }
    }
}

/** Why [PersonaStatement.decodeOrRefusal] refused a wire. */
@IdentityInternalApi
public enum class StatementRefusal {
    /** The bytes are not a statement: no version of the format writes them. */
    Malformed,

    /**
     * A key's first byte is a tag this build cannot read in that field (an unassigned byte, the
     * reserved digest reference `0x01`, or `0x04`), or a signature's kind byte is one it does not
     * know. A later build may decode it.
     */
    UnsupportedAlgorithm,
}

/**
 * Whether this copy lists one signature, its proposer's: the only form a graph stores, and so the only
 * form an honest proof sends. Whoever judges statements a stranger presented refuses the lot when any
 * copy fails this, before checking a signature. Each extra proposer signature on a copy is one more a
 * merge may check, up to 65 535 a copy. The one rule for a room, [DeviceProofGate.judgePersona] and
 * [DelegationTrust.verify].
 */
@IdentityInternalApi
public val PersonaStatement.listsOneSignature: Boolean get() = signatures.size == 1

/** What [PersonaStatement.decodeOrRefusal] decided: the statement, or why there is none. */
@IdentityInternalApi
public sealed interface StatementDecoding {
    /** [wire][PersonaStatement.wire] decoded as [statement]. */
    public class Decoded internal constructor(public val statement: PersonaStatement) : StatementDecoding

    /** The wire was refused, for [reason]. */
    public class Refused internal constructor(public val reason: StatementRefusal) : StatementDecoding
}

/**
 * A statement about one persona, as every statement but a later link between two personas is: it
 * names its [persona] and carries its [causal] fields.
 *
 * @sample us.tractat.kuilt.identity.sampleReadAStatement
 */
public sealed interface PersonaScopedStatement : PersonaStatement {
    /** The persona this statement is about. */
    public val persona: PersonaId

    /** What the statement had seen when it was signed. */
    public val causal: CausalFields
}

/**
 * A persona's first statement, which names it: the [persona]'s id is the hash of this layout.
 *
 * It names the persona's first key ([firstKey], always trusted) and its [firstSealingKey], the
 * recovery methods the persona commits to, blinded as [Commitment]s (the list may be empty), and
 * [salt], the [SALT_SIZE] random bytes that blind those commitments and make two personas with the
 * same first key different. It is signed by the first key, at that key's first dot:
 * `(firstKey.replica, 1)`, with no `prev` and an empty context.
 *
 * The first key is a device, so it is never one of the persona's recovery methods: an inception
 * committing it as a P-256 key under [salt] is refused when it is made and does not decode, and
 * the device and recovery roles stay disjoint.
 *
 * A persona cannot change its inception, so a setting a later version gives new personas goes in
 * the inception's reserved field, which is empty in this version: a statement with anything in it
 * does not decode.
 *
 * The layout, after the `kuilt/persona` tag and version `1`:
 *
 * | Field | Bytes |
 * |---|---|
 * | causal tag | `0x01`: device-signed |
 * | dot | the first key's 33-byte point, then seq `1` as 8 big-endian bytes |
 * | prev | empty |
 * | context | empty |
 * | first key | its 33-byte compressed point |
 * | first sealing key | its 33-byte compressed point |
 * | recovery commitments | 32 bytes each, sorted, no repeats |
 * | salt | [SALT_SIZE] bytes |
 * | reserved | empty |
 *
 * @sample us.tractat.kuilt.identity.sampleIncept
 */
public class Inception private constructor(
    /** The persona's first key: trusted, and the proposer of this statement. */
    public val firstKey: DidKey,
    /** The first key's sealing key. */
    public val firstSealingKey: PersonaSealingKey,
    /** The recovery methods the persona commits to, sorted. */
    public val recoveryCommitments: List<Commitment>,
    private val saltBytes: ByteArray,
    private val layoutBytes: ByteArray,
    override val signatures: List<StatementSignature>,
) : PersonaScopedStatement {
    init {
        require(saltBytes.size == SALT_SIZE) { "an inception salt is $SALT_SIZE bytes, not ${saltBytes.size}" }
        require(!commitsItsFirstKey(firstKey, recoveryCommitments, saltBytes)) {
            "an inception does not commit its own first key ${firstKey.value} as a recovery method"
        }
        require(signatures.isNotEmpty()) { "a statement has at least its proposer's signature" }
        require(signatures.first().signer == firstKey) {
            "an inception's dot is its first key's, so its proposer is ${firstKey.value}, not ${signatures.first().signer.value}"
        }
        require(isStrictlySorted(recoveryCommitments)) { "commitments are sorted, with no repeats" }
    }

    override val hash: StatementHash = StatementHash.of(layoutBytes)

    /** This persona: the hash of this very layout. */
    override val persona: PersonaId get() = PersonaId.of(hash)

    /** The first key's first dot, `(firstKey.replica, 1)`, with no `prev` and an empty context. */
    override val causal: CausalFields.Device = CausalFields.Device(Dot(firstKey.replica, 1), prev = null, context = emptyList())

    override val proposer: DidKey get() = firstKey

    /** A copy of the [SALT_SIZE] random bytes. */
    public val salt: ByteArray get() = saltBytes.copyOf()

    override val layout: ByteArray get() = layoutBytes.copyOf()

    override val wire: ByteArray get() = PersonaStatementCodec.wire(layoutBytes, signatures)

    /**
     * This inception stored with [signature] alone, which must be its first key's: the form a
     * persona graph keeps (ruling B on #3971). Built through the init-checked constructor, so a
     * signature by any other key throws rather than making a malformed statement.
     */
    internal fun withOnly(signature: StatementSignature): Inception =
        Inception(firstKey, firstSealingKey, recoveryCommitments, saltBytes, layoutBytes, listOf(signature))

    override fun equals(other: Any?): Boolean =
        other is Inception && layoutBytes.contentEquals(other.layoutBytes) && signatures == other.signatures

    override fun hashCode(): Int = layoutBytes.contentHashCode() * 31 + signatures.hashCode()

    override fun toString(): String = "Inception(persona=$persona, firstKey=${firstKey.value}, signers=${signatures.map { it.signer.value }})"

    public companion object {
        /** The size of an inception's salt, in bytes. */
        public const val SALT_SIZE: Int = 16

        internal const val TAG = PERSONA_TAG
        internal const val VERSION = 1
        internal const val FIELD_COUNT = 9
        private const val FIRST_KEY = 4
        private const val SEALING_KEY = 5
        internal const val RECOVERY = 6
        private const val SALT = 7
        private const val RESERVED = 8

        /**
         * A new persona whose first key is [first], committing to [recoveryKeys] (a passkey with its
         * rpId, see [CommittedKey]) under a fresh random salt from the platform's cryptographically
         * secure source.
         *
         * **Not a supported way to mint a persona.** It makes the statement and nothing more: it
         * does not store [first]'s chain head, its last signed statement, beside the key before the
         * statement leaves the device, which every persona statement requires, so a device that
         * restarts and signs again with [first] would reuse dot 1 and fork its own persona. An app
         * mints a persona through the persona store's write path (Task 2.3 of the personas plan),
         * which stores the head with the key in one write first. This exists for tests and samples.
         *
         * Behind [IdentityInternalApi] for that reason, and because it signs through
         * [StatementSigner.sign].
         *
         * @throws IllegalArgumentException when [first] returns a signature naming a key other than
         *   its own: the inception's dot is [first]'s, so its proposer must be too. Also when
         *   [recoveryKeys] holds [first]'s own key as a P-256 key: the first key is a device, never a
         *   recovery method.
         * @throws IllegalStateException when this platform's cryptographic provider cannot sign here.
         */
        @IdentityInternalApi
        public suspend fun create(
            first: StatementSigner,
            sealingKey: PersonaSealingKey,
            recoveryKeys: List<CommittedKey>,
        ): Inception {
            val salt = CryptographyRandom.Default.nextBytes(SALT_SIZE)
            return incept(
                first,
                sealingKey,
                recoveryKeys.map { Commitment.of(it, salt) },
                salt,
            )
        }

        /**
         * [first]'s inception with these commitments and [salt], so a test can pin the layout. The
         * commitments are sorted and their repeats dropped.
         *
         * @throws IllegalArgumentException when [salt] is not [SALT_SIZE] bytes, [first] returns a
         *   signature naming a key other than its own, or [recoveryCommitments] holds [first]'s own
         *   P-256 commitment under [salt].
         */
        internal suspend fun incept(
            first: StatementSigner,
            sealingKey: PersonaSealingKey,
            recoveryCommitments: List<Commitment>,
            salt: ByteArray,
        ): Inception {
            val recovery = recoveryCommitments.distinct().sorted()
            val layout = layout(first.key, sealingKey, recovery, salt)
            return Inception(first.key, sealingKey, recovery, salt.copyOf(), layout, listOf(first.sign(layout)))
        }

        /**
         * The unsigned layout of [firstKey]'s inception with these commitments and [salt]: what
         * [incept] signs, and what the persona writer composes at the first key's seq 1. The
         * commitments are sorted and their repeats dropped.
         *
         * @throws IllegalArgumentException when [salt] is not [SALT_SIZE] bytes, or
         *   [recoveryCommitments] holds [firstKey]'s own P-256 commitment under [salt].
         */
        internal fun layout(firstKey: DidKey, sealingKey: PersonaSealingKey, recoveryCommitments: List<Commitment>, salt: ByteArray): ByteArray {
            require(salt.size == SALT_SIZE) { "an inception salt is $SALT_SIZE bytes, not ${salt.size}" }
            val recovery = recoveryCommitments.distinct().sorted()
            require(!commitsItsFirstKey(firstKey, recovery, salt)) {
                "an inception does not commit its own first key ${firstKey.value} as a recovery method"
            }
            val causal = CausalFields.Device(Dot(firstKey.replica, 1), prev = null, context = emptyList())
            return Layout.encode(
                TAG,
                VERSION,
                PersonaStatementCodec.causal(causal) + listOf(
                    StatementCodec.key(firstKey),
                    sealingKey.compressedPoint(),
                    PersonaStatementCodec.commitments(recovery),
                    salt.copyOf(),
                    ByteArray(0),
                ),
            )
        }

        /**
         * The inception [wire] holds, or `null`; see [PersonaStatement.decode]. [wire] is the caller's own copy.
         *
         * @throws UnsupportedAlgorithmException as [PersonaStatementCodec]'s readers do.
         */
        internal fun decode(wire: ByteArray): Inception? {
            val layoutSize = Layout.prefixLength(wire, FIELD_COUNT) ?: return null
            val layout = wire.copyOfRange(0, layoutSize)
            val fields = Layout.decode(layout, TAG, VERSION, FIELD_COUNT) ?: return null
            val causal = PersonaStatementCodec.causalOrNull(fields.subList(0, PersonaStatementCodec.DEVICE_CAUSAL_FIELDS))
            if (causal !is CausalFields.Device || causal.dot.seq != 1L || causal.context.isNotEmpty()) return null
            val firstKey = PersonaStatementCodec.introductionOrNull(fields[FIRST_KEY]) ?: return null
            if (causal.dot.replica != firstKey.replica) return null
            val sealingKey = PersonaSealingKey.introductionOrNull(fields[SEALING_KEY]) ?: return null
            val recovery = PersonaStatementCodec.commitmentsOrNull(fields[RECOVERY]) ?: return null
            val salt = fields[SALT]
            if (salt.size != SALT_SIZE || fields[RESERVED].isNotEmpty()) return null
            if (commitsItsFirstKey(firstKey, recovery, salt)) return null
            // The dot belongs to its signer: an inception proposed by any key but its first is not one.
            val signatures = PersonaStatementCodec.signaturesOrNull(wire, layoutSize, PersonaStatementCodec.proposerOf(causal)) ?: return null
            return Inception(firstKey, sealingKey, recovery, salt, layout, signatures)
        }

        private fun isStrictlySorted(commitments: List<Commitment>): Boolean = commitments.zipWithNext().all { (a, b) -> a < b }

        /**
         * Whether [commitments] include [firstKey] itself, committed as a P-256 key under [salt]. An
         * inception never does: the first key is a device, and a key is a device or a recovery
         * method, never both (ruling on #4019, option a).
         */
        private fun commitsItsFirstKey(firstKey: DidKey, commitments: List<Commitment>, salt: ByteArray): Boolean =
            Commitment.of(firstKey, salt) in commitments
    }
}
