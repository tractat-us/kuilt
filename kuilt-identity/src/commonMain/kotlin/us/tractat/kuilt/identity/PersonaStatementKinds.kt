package us.tractat.kuilt.identity

/**
 * A key a persona has endorsed, at [rank], with its [sealingKey]: the endorsed key now speaks for
 * the persona, if the endorser could say so where it signed.
 *
 * Signed by a valid trusted key, or by a recovery method. Whether this statement counts is the
 * persona's rules' question; decoding checks the bytes.
 *
 * The layout, after the `kuilt/persona-endorse` tag and version `1`: the persona (its inception's
 * 32-byte hash), the causal fields ([PersonaStatementCodec]), the endorsed key's 33-byte point, its
 * sealing key's 33-byte point, and one rank byte (`0x01` trusted, `0x02` ordinary).
 *
 * @sample us.tractat.kuilt.identity.sampleReadAStatement
 */
public class Endorsement private constructor(
    private val envelope: ScopedEnvelope,
    /** The key endorsed. */
    public val key: DidKey,
    /** The endorsed key's sealing key. */
    public val sealingKey: PersonaSealingKey,
    /** How far the persona trusts [key]. */
    public val rank: DeviceRank,
) : PersonaScopedStatement {
    override val persona: PersonaId get() = envelope.persona
    override val causal: CausalFields get() = envelope.causal
    override val hash: StatementHash get() = envelope.hash
    override val layout: ByteArray get() = envelope.layout()
    override val proposer: DidKey get() = envelope.proposer
    override val signatures: List<StatementSignature> get() = envelope.signatures
    override val wire: ByteArray get() = envelope.wire()

    /** This statement stored with [signature] alone, which must be its proposer's (ruling B on #3971). */
    internal fun withOnly(signature: StatementSignature): Endorsement = Endorsement(envelope.withOnly(signature), key, sealingKey, rank)

    override fun equals(other: Any?): Boolean = other is Endorsement && envelope == other.envelope

    override fun hashCode(): Int = envelope.hashCode()

    override fun toString(): String = "Endorsement(persona=$persona, key=${key.value}, rank=$rank, ${envelope.describe()})"

    internal companion object {
        const val TAG = "$PERSONA_TAG-endorse"
        private const val FIELDS = 3

        /**
         * [persona]'s endorsement of [key] at [rank], signed by [signers], the proposer first.
         *
         * @throws IllegalArgumentException as [ScopedEnvelope.sign] does.
         */
        suspend fun signed(
            persona: PersonaId,
            causal: CausalFields,
            key: DidKey,
            sealingKey: PersonaSealingKey,
            rank: DeviceRank,
            signers: List<StatementSigner>,
        ): Endorsement {
            return Endorsement(ScopedEnvelope.sign(TAG, persona, causal, arm(key, sealingKey, rank), signers), key, sealingKey, rank)
        }

        /** The unsigned layout [signed] would sign: what the persona writer composes. */
        fun layout(persona: PersonaId, causal: CausalFields, key: DidKey, sealingKey: PersonaSealingKey, rank: DeviceRank): ByteArray =
            ScopedEnvelope.layoutOf(TAG, persona, causal, arm(key, sealingKey, rank))

        private fun arm(key: DidKey, sealingKey: PersonaSealingKey, rank: DeviceRank): List<ByteArray> =
            listOf(StatementCodec.key(key), sealingKey.compressedPoint(), byteArrayOf(rankByte(rank)))

        fun decode(wire: ByteArray): Endorsement? {
            val (envelope, arm) = ScopedEnvelope.decode(wire, TAG, FIELDS) ?: return null
            val key = PersonaStatementCodec.introductionOrNull(arm[0]) ?: return null
            val sealingKey = PersonaSealingKey.introductionOrNull(arm[1]) ?: return null
            val rank = rankOrNull(arm[2]) ?: return null
            return Endorsement(envelope, key, sealingKey, rank)
        }

        private const val TRUSTED: Byte = 0x01
        private const val ORDINARY: Byte = 0x02

        private fun rankByte(rank: DeviceRank): Byte = when (rank) {
            DeviceRank.Trusted -> TRUSTED
            DeviceRank.Ordinary -> ORDINARY
        }

        private fun rankOrNull(bytes: ByteArray): DeviceRank? = when (bytes.singleOrNull()) {
            TRUSTED -> DeviceRank.Trusted
            ORDINARY -> DeviceRank.Ordinary
            else -> null
        }
    }
}

/**
 * [key] no longer speaks for the persona. Every key [key] endorsed loses that endorsement, except
 * the keys in [keep], whose endorsement by [key] survives this revocation.
 *
 * Signed by a valid trusted key, or by a recovery method.
 *
 * The layout, after the `kuilt/persona-revoke` tag and version `1`: the persona, the causal fields,
 * the revoked key's 33-byte point, and [keep] as 33-byte points back to back, sorted by their bytes
 * with no repeats (it may be empty).
 *
 * @sample us.tractat.kuilt.identity.sampleReadAStatement
 */
public class Revocation internal constructor(
    private val envelope: ScopedEnvelope,
    /** The key revoked. */
    public val key: DidKey,
    /** The keys whose endorsement by [key] survives, sorted by their points. */
    public val keep: List<DidKey>,
) : PersonaScopedStatement {
    init {
        require(keep.zipWithNext().all { (a, b) -> compareUnsigned(a.compressedPoint(), b.compressedPoint()) < 0 }) {
            "keep is sorted by point with no repeats: ${keep.map { it.value }}"
        }
    }

    override val persona: PersonaId get() = envelope.persona
    override val causal: CausalFields get() = envelope.causal
    override val hash: StatementHash get() = envelope.hash
    override val layout: ByteArray get() = envelope.layout()
    override val proposer: DidKey get() = envelope.proposer
    override val signatures: List<StatementSignature> get() = envelope.signatures
    override val wire: ByteArray get() = envelope.wire()

    /** This statement stored with [signature] alone, which must be its proposer's (ruling B on #3971). */
    internal fun withOnly(signature: StatementSignature): Revocation = Revocation(envelope.withOnly(signature), key, keep)

    override fun equals(other: Any?): Boolean = other is Revocation && envelope == other.envelope

    override fun hashCode(): Int = envelope.hashCode()

    override fun toString(): String =
        "Revocation(persona=$persona, key=${key.value}, keep=${keep.map { it.value }}, ${envelope.describe()})"

    internal companion object {
        const val TAG = "$PERSONA_TAG-revoke"
        private const val FIELDS = 2

        /**
         * [persona]'s revocation of [key], sparing [keep]'s endorsements, signed by [signers], the
         * proposer first. [keep] is sorted and its repeats dropped.
         *
         * @throws IllegalArgumentException as [ScopedEnvelope.sign] does, or when [keep] does not fit
         *   one field.
         */
        suspend fun signed(
            persona: PersonaId,
            causal: CausalFields,
            key: DidKey,
            keep: List<DidKey>,
            signers: List<StatementSigner>,
        ): Revocation {
            val kept = sortedKeep(keep)
            return Revocation(ScopedEnvelope.sign(TAG, persona, causal, arm(key, kept), signers), key, kept)
        }

        /** The unsigned layout [signed] would sign: what the persona writer composes. */
        fun layout(persona: PersonaId, causal: CausalFields, key: DidKey, keep: Collection<DidKey>): ByteArray =
            ScopedEnvelope.layoutOf(TAG, persona, causal, arm(key, sortedKeep(keep)))

        private fun sortedKeep(keep: Collection<DidKey>): List<DidKey> =
            keep.distinct().sortedWith { a, b -> compareUnsigned(a.compressedPoint(), b.compressedPoint()) }

        private fun arm(key: DidKey, kept: List<DidKey>): List<ByteArray> =
            listOf(StatementCodec.key(key), kept.fold(ByteArray(0)) { out, k -> out + StatementCodec.key(k) })

        fun decode(wire: ByteArray): Revocation? {
            val (envelope, arm) = ScopedEnvelope.decode(wire, TAG, FIELDS) ?: return null
            val key = PersonaStatementCodec.referenceOrNull(arm[0]) ?: return null
            val keep = keysOrNull(arm[1]) ?: return null
            return Revocation(envelope, key, keep)
        }

        /**
         * The keys [bytes] holds, or `null` unless it is whole compressed points in strictly increasing
         * order. Each is a reference, read before the order is checked, so an unknown tag is the
         * reason given even where it also puts the list out of order.
         */
        private fun keysOrNull(bytes: ByteArray): List<DidKey>? {
            if (bytes.size % COMPRESSED_POINT_SIZE != 0) return null
            val points = (0 until bytes.size / COMPRESSED_POINT_SIZE).map {
                bytes.copyOfRange(it * COMPRESSED_POINT_SIZE, (it + 1) * COMPRESSED_POINT_SIZE)
            }
            val keys = points.map { PersonaStatementCodec.referenceOrNull(it) ?: return null }
            return if (points.zipWithNext().all { (a, b) -> compareUnsigned(a, b) < 0 }) keys else null
        }
    }
}

/** What a commitment in an [Amendment] commits to: a recovery method or a witness. */
public enum class CommitmentRole {
    /** A key that can recover the persona, ranked above every device. */
    Recovery,

    /** A server or host whose receipts order the persona's statements. */
    Witness,
}

/**
 * One commitment an [Amendment] adds or removes, with the [role] the committed key plays.
 *
 * Two are equal when both parts are. They sort by role (recovery first), then by commitment bytes,
 * which is the order their encoding sorts in: one role byte (`0x01` recovery, `0x02` witness), then
 * the 32 commitment bytes.
 */
public class AmendedCommitment(
    /** What the committed key is. */
    public val role: CommitmentRole,
    /** The blinded key. */
    public val commitment: Commitment,
) : Comparable<AmendedCommitment> {
    override fun compareTo(other: AmendedCommitment): Int {
        val byRole = role.compareTo(other.role)
        return if (byRole != 0) byRole else commitment.compareTo(other.commitment)
    }

    override fun equals(other: Any?): Boolean = other is AmendedCommitment && role == other.role && commitment == other.commitment

    override fun hashCode(): Int = role.hashCode() * 31 + commitment.hashCode()

    override fun toString(): String = "AmendedCommitment($role, $commitment)"
}

/**
 * A change to the recovery methods and witnesses a persona commits to: [added] and [removed].
 *
 * Signed by every key trusted in its context, or by a recovery method; removing a recovery commitment
 * needs a recovery method. Co-signers sign the same layout, which carries only the proposer's causal
 * fields, so co-signing never spends a co-signer's dot.
 *
 * The layout, after the `kuilt/persona-amend` tag and version `1`: the persona, the causal fields,
 * then the added and the removed commitments, each list its entries back to back (a role byte, then
 * 32 commitment bytes), sorted by those bytes with no repeats. Either list may be empty, and no
 * entry is in both: one that is does not decode. Moving a commitment from one role to the other is
 * two entries, so it is not refused.
 *
 * @sample us.tractat.kuilt.identity.sampleReadAStatement
 */
public class Amendment internal constructor(
    private val envelope: ScopedEnvelope,
    /** The commitments added, sorted. */
    public val added: List<AmendedCommitment>,
    /** The commitments removed, sorted. */
    public val removed: List<AmendedCommitment>,
) : PersonaScopedStatement {
    init {
        require(isStrictlyIncreasing(added) && isStrictlyIncreasing(removed)) { "each list is sorted with no repeats: added=$added, removed=$removed" }
        require(!sharesAnEntry(added, removed)) { "an amendment does not both add and remove one entry: added=$added, removed=$removed" }
    }

    override val persona: PersonaId get() = envelope.persona
    override val causal: CausalFields get() = envelope.causal
    override val hash: StatementHash get() = envelope.hash
    override val layout: ByteArray get() = envelope.layout()
    override val proposer: DidKey get() = envelope.proposer
    override val signatures: List<StatementSignature> get() = envelope.signatures
    override val wire: ByteArray get() = envelope.wire()

    override fun equals(other: Any?): Boolean = other is Amendment && envelope == other.envelope

    override fun hashCode(): Int = envelope.hashCode()

    override fun toString(): String = "Amendment(persona=$persona, added=$added, removed=$removed, ${envelope.describe()})"

    internal companion object {
        const val TAG = "$PERSONA_TAG-amend"
        private const val FIELDS = 2
        private const val ENTRY_SIZE = 1 + Commitment.SIZE
        private const val RECOVERY: Byte = 0x01
        private const val WITNESS: Byte = 0x02

        /**
         * [persona]'s amendment, signed by [signers], the proposer first. Each list is sorted and its
         * repeats dropped.
         *
         * @throws IllegalArgumentException as [ScopedEnvelope.sign] does, or when a list does not fit
         *   one field.
         */
        suspend fun signed(
            persona: PersonaId,
            causal: CausalFields,
            added: List<AmendedCommitment>,
            removed: List<AmendedCommitment>,
            signers: List<StatementSigner>,
        ): Amendment {
            val add = added.distinct().sorted()
            val remove = removed.distinct().sorted()
            require(add.none { it in remove }) { "an amendment does not both add and remove ${add.filter { it in remove }}" }
            val envelope = ScopedEnvelope.sign(TAG, persona, causal, listOf(entries(add), entries(remove)), signers)
            return Amendment(envelope, add, remove)
        }

        fun decode(wire: ByteArray): Amendment? {
            val (envelope, arm) = ScopedEnvelope.decode(wire, TAG, FIELDS) ?: return null
            val added = entriesOrNull(arm[0]) ?: return null
            val removed = entriesOrNull(arm[1]) ?: return null
            // Both lists are sorted, so one entry in each is found in one pass.
            if (sharesAnEntry(added, removed)) return null
            return Amendment(envelope, added, removed)
        }

        /** Whether sorted [a] and sorted [b] hold one entry in common. */
        private fun isStrictlyIncreasing(list: List<AmendedCommitment>): Boolean = list.zipWithNext().all { (a, b) -> a < b }

        private fun sharesAnEntry(a: List<AmendedCommitment>, b: List<AmendedCommitment>): Boolean {
            var i = 0
            var j = 0
            while (i < a.size && j < b.size) {
                val order = a[i].compareTo(b[j])
                when {
                    order == 0 -> return true
                    order < 0 -> i++
                    else -> j++
                }
            }
            return false
        }

        private fun entries(list: List<AmendedCommitment>): ByteArray {
            val out = ByteArray(list.size * ENTRY_SIZE)
            list.forEachIndexed { i, entry ->
                out[i * ENTRY_SIZE] = when (entry.role) {
                    CommitmentRole.Recovery -> RECOVERY
                    CommitmentRole.Witness -> WITNESS
                }
                entry.commitment.bytesUnsafe().copyInto(out, i * ENTRY_SIZE + 1)
            }
            return out
        }

        /** The entries [bytes] holds, or `null` unless it is whole entries with known roles, strictly increasing. */
        private fun entriesOrNull(bytes: ByteArray): List<AmendedCommitment>? {
            if (bytes.size % ENTRY_SIZE != 0) return null
            val list = (0 until bytes.size / ENTRY_SIZE).map { i ->
                val at = i * ENTRY_SIZE
                val role = when (bytes[at]) {
                    RECOVERY -> CommitmentRole.Recovery
                    WITNESS -> CommitmentRole.Witness
                    else -> return null
                }
                AmendedCommitment(role, Commitment(bytes.copyOfRange(at + 1, at + ENTRY_SIZE)))
            }
            return if (isStrictlyIncreasing(list)) list else null
        }
    }
}

/**
 * The persona is retired: once this counts, no key speaks for it again, and every pass it issued or
 * holds is void.
 *
 * Signed by a recovery method when its context holds one; otherwise by a valid trusted key.
 *
 * The layout, after the `kuilt/persona-retire` tag and version `1`: the persona and the causal
 * fields, and nothing else.
 *
 * @sample us.tractat.kuilt.identity.sampleReadAStatement
 */
public class Retirement private constructor(private val envelope: ScopedEnvelope) : PersonaScopedStatement {
    override val persona: PersonaId get() = envelope.persona
    override val causal: CausalFields get() = envelope.causal
    override val hash: StatementHash get() = envelope.hash
    override val layout: ByteArray get() = envelope.layout()
    override val proposer: DidKey get() = envelope.proposer
    override val signatures: List<StatementSignature> get() = envelope.signatures
    override val wire: ByteArray get() = envelope.wire()

    /** This statement stored with [signature] alone, which must be its proposer's (ruling B on #3971). */
    internal fun withOnly(signature: StatementSignature): Retirement = Retirement(envelope.withOnly(signature))

    override fun equals(other: Any?): Boolean = other is Retirement && envelope == other.envelope

    override fun hashCode(): Int = envelope.hashCode()

    override fun toString(): String = "Retirement(persona=$persona, ${envelope.describe()})"

    internal companion object {
        const val TAG = "$PERSONA_TAG-retire"
        private const val FIELDS = 0

        /**
         * [persona]'s retirement, signed by [signers], the proposer first.
         *
         * @throws IllegalArgumentException as [ScopedEnvelope.sign] does.
         */
        suspend fun signed(persona: PersonaId, causal: CausalFields, signers: List<StatementSigner>): Retirement =
            Retirement(ScopedEnvelope.sign(TAG, persona, causal, emptyList(), signers))

        /** The unsigned layout [signed] would sign: what the persona writer composes. */
        fun layout(persona: PersonaId, causal: CausalFields): ByteArray = ScopedEnvelope.layoutOf(TAG, persona, causal, emptyList())

        fun decode(wire: ByteArray): Retirement? = ScopedEnvelope.decode(wire, TAG, FIELDS)?.let { Retirement(it.first) }
    }
}

/**
 * The proposer of an amendment that never gathered its signatures gives it up: [abandoned] is that
 * amendment's hash. Signing this spends the proposer's dot in public, so the dot the next statement
 * takes is never one already used.
 *
 * Only the amendment's own proposer may abandon it. Decoding cannot check that, since it sees one
 * statement; [abandons] checks it once both are at hand. It is always device-signed: a recovery
 * method has no dot to spend, so a recovery-signed abandon does not decode.
 *
 * The layout, after the `kuilt/persona-abandon` tag and version `1`: the persona, the causal fields,
 * and the abandoned layout's 32-byte hash.
 *
 * @sample us.tractat.kuilt.identity.sampleReadAStatement
 */
public class Abandoned private constructor(
    private val envelope: ScopedEnvelope,
    /** The proposer's dot, spent here; always device-signed, since a recovery method has no dot to spend. */
    override val causal: CausalFields.Device,
    /** The hash of the amendment given up. */
    public val abandoned: StatementHash,
) : PersonaScopedStatement {
    override val persona: PersonaId get() = envelope.persona
    override val hash: StatementHash get() = envelope.hash
    override val layout: ByteArray get() = envelope.layout()
    override val proposer: DidKey get() = envelope.proposer
    override val signatures: List<StatementSignature> get() = envelope.signatures
    override val wire: ByteArray get() = envelope.wire()

    /**
     * Whether this gives up [target]: [target] is an [Amendment] of this persona whose hash is
     * [abandoned], whose proposer is this statement's, and which sits earlier on that proposer's
     * chain (a device-signed amendment at a lower seq), so an abandon never gives up a statement
     * signed after it. Signatures are not checked here.
     */
    internal fun abandons(target: PersonaStatement): Boolean =
        target is Amendment && target.hash == abandoned && target.persona == persona && target.proposer == proposer &&
            (target.causal as? CausalFields.Device)?.let { it.dot.seq < causal.dot.seq } == true

    override fun equals(other: Any?): Boolean = other is Abandoned && envelope == other.envelope

    override fun hashCode(): Int = envelope.hashCode()

    override fun toString(): String = "Abandoned(persona=$persona, abandoned=$abandoned, ${envelope.describe()})"

    internal companion object {
        const val TAG = "$PERSONA_TAG-abandon"
        private const val FIELDS = 1

        /**
         * [persona]'s abandonment of the amendment hashing to [abandoned], signed by [signers], the
         * proposer first.
         *
         * @throws IllegalArgumentException as [ScopedEnvelope.sign] does.
         */
        suspend fun signed(
            persona: PersonaId,
            causal: CausalFields,
            abandoned: StatementHash,
            signers: List<StatementSigner>,
        ): Abandoned {
            require(causal is CausalFields.Device) { "an abandon spends its proposer's dot, so it is device-signed, not $causal" }
            return Abandoned(ScopedEnvelope.sign(TAG, persona, causal, listOf(abandoned.bytes), signers), causal, abandoned)
        }

        fun decode(wire: ByteArray): Abandoned? {
            val (envelope, arm) = ScopedEnvelope.decode(wire, TAG, FIELDS) ?: return null
            val causal = envelope.causal as? CausalFields.Device ?: return null
            if (arm[0].size != StatementHash.SIZE) return null
            return Abandoned(envelope, causal, StatementHash(arm[0]))
        }
    }
}

/**
 * What every statement scoped to one persona after its inception shares: the persona, the causal
 * fields, the layout and the signer list. Each arm wraps one and adds its own fields.
 *
 * The layout is the arm's tag, version `1`, then the persona as its inception's 32-byte hash, then
 * the causal fields as [PersonaStatementCodec] writes them, then the arm's own fields. How many
 * fields the causal block takes is read off its tag, through [PersonaStatementCodec]'s field counts,
 * so the causal encodings (the recovery-signed one included) live in that one place.
 *
 * A device-signed statement's dot belongs to its proposer, and its context names the proposer's own
 * previous statement, `(proposer, seq - 1, prev)`, and no other statement of the proposer's; at seq
 * 1 it names none. A recovery-signed one has no dot, so neither rule applies to it.
 *
 * The [proposer] is the key the layout names ([PersonaStatementCodec.proposerOf]): the dot's key,
 * or the recovery signer. It is under the hash, so every copy of one statement has the same
 * proposer, and a signer list led by any other key does not decode.
 */
internal class ScopedEnvelope(
    val persona: PersonaId,
    val causal: CausalFields,
    private val layoutBytes: ByteArray,
    val signatures: List<StatementSignature>,
) {
    // Held here and not only in sign and decode, so a third way of making one (a merge that reorders
    // signer lists) cannot build a statement whose list is led by a key the layout does not name.
    init {
        require(signatures.isNotEmpty()) { "a statement has at least its proposer's signature" }
        require(signatures.first().signer == PersonaStatementCodec.proposerOf(causal)) {
            "the first signer is the proposer the layout names, ${PersonaStatementCodec.proposerOf(causal).value}, not ${signatures.first().signer.value}"
        }
        require(fits(causal)) { "a device-signed statement's context names exactly the proposer's previous statement: $causal" }
    }

    val hash: StatementHash = StatementHash.of(layoutBytes)

    val proposer: DidKey get() = PersonaStatementCodec.proposerOf(causal)

    fun layout(): ByteArray = layoutBytes.copyOf()

    fun wire(): ByteArray = PersonaStatementCodec.wire(layoutBytes, signatures)

    fun describe(): String = "signers=${signatures.map { it.signer.value }}"

    /** This envelope with [signatures] instead, through the init check: the proposer must still lead. */
    fun withOnly(signature: StatementSignature): ScopedEnvelope = ScopedEnvelope(persona, causal, layoutBytes, listOf(signature))

    override fun equals(other: Any?): Boolean =
        other is ScopedEnvelope && layoutBytes.contentEquals(other.layoutBytes) && signatures == other.signatures

    override fun hashCode(): Int = layoutBytes.contentHashCode() * 31 + signatures.hashCode()

    companion object {
        private const val VERSION = 1
        private const val CAUSAL_AT = 1

        /**
         * The envelope of [arm] under [tag], signed by each of [signers] in order, the first being the
         * proposer. A co-signer signs the same layout and spends no dot.
         *
         * @throws IllegalArgumentException when [signers] is empty or names one key twice, the first
         *   signer is not the key [causal] names (the dot's, or the recovery signer), a signer returns
         *   a signature naming another key, [causal] is device-signed with a context that does not
         *   name exactly the proposer's previous statement, or a field does not fit.
         */
        suspend fun sign(
            tag: String,
            persona: PersonaId,
            causal: CausalFields,
            arm: List<ByteArray>,
            signers: List<StatementSigner>,
        ): ScopedEnvelope {
            require(signers.isNotEmpty()) { "a statement has at least its proposer's signature" }
            require(signers.map { it.key }.distinct().size == signers.size) { "a signer is listed once: ${signers.map { it.key.value }}" }
            val proposer = PersonaStatementCodec.proposerOf(causal)
            require(signers.first().key == proposer) { "the first signer is the proposer the layout names, ${proposer.value}, not ${signers.first().key.value}" }
            val layout = layoutOf(tag, persona, causal, arm)
            val signatures = signers.map { signer ->
                val signature = signer.sign(layout)
                require(signature.signer == signer.key) { "${signer.key.value} returned a signature naming ${signature.signer.value}" }
                signature
            }
            return ScopedEnvelope(persona, causal, layout, signatures)
        }

        /**
         * The layout of [arm] under [tag], unsigned: what [sign] signs, and what a persona key's
         * `signNext` signs when the persona writer composes it.
         *
         * @throws IllegalArgumentException when [causal] is device-signed with a context that does not
         *   name exactly the proposer's previous statement, or a field does not fit.
         */
        fun layoutOf(tag: String, persona: PersonaId, causal: CausalFields, arm: List<ByteArray>): ByteArray {
            require(fits(causal)) { "a device-signed statement's context names exactly the proposer's previous statement: $causal" }
            return Layout.encode(tag, VERSION, listOf(StatementCodec.persona(persona)) + PersonaStatementCodec.causal(causal) + arm)
        }

        /**
         * The envelope [wire] holds under [tag] with [armFields] fields of the arm's own, and those
         * fields, or `null` unless the layout and signer list are well formed, the list is led by the
         * proposer the layout names, and the causal fields [fits]. [wire] is the caller's own copy.
         */
        fun decode(wire: ByteArray, tag: String, armFields: Int): Pair<ScopedEnvelope, List<ByteArray>>? {
            val causalFields = causalFieldCount(wire) ?: return null
            val count = CAUSAL_AT + causalFields + armFields
            val layoutSize = Layout.prefixLength(wire, count) ?: return null
            val layout = wire.copyOfRange(0, layoutSize)
            val fields = Layout.decode(layout, tag, VERSION, count) ?: return null
            val persona = StatementCodec.personaOrNull(fields[0]) ?: return null
            val causal = PersonaStatementCodec.causalOrNull(fields.subList(CAUSAL_AT, CAUSAL_AT + causalFields)) ?: return null
            if (!fits(causal)) return null
            val signatures = PersonaStatementCodec.signaturesOrNull(wire, layoutSize, PersonaStatementCodec.proposerOf(causal)) ?: return null
            return ScopedEnvelope(persona, causal, layout, signatures) to fields.subList(CAUSAL_AT + causalFields, count)
        }

        /** How many fields the causal block opening at field [CAUSAL_AT] takes, read off its one-byte tag. */
        private fun causalFieldCount(wire: ByteArray): Int? {
            val at = Layout.prefixLength(wire, CAUSAL_AT) ?: return null
            if (wire.size - at < Layout.U16_SIZE + 1 || Layout.u16At(wire, at) != 1) return null
            return when (wire[at + Layout.U16_SIZE]) {
                PersonaStatementCodec.CAUSAL_DEVICE -> PersonaStatementCodec.DEVICE_CAUSAL_FIELDS
                PersonaStatementCodec.CAUSAL_RECOVERY -> PersonaStatementCodec.RECOVERY_CAUSAL_FIELDS
                else -> null
            }
        }

        /**
         * Whether [causal]'s context fits its own proposer: always for a recovery-signed statement;
         * for a device-signed one, when the only entry its context has for the dot's key at seq 1 or
         * more is `(seq - 1, prev)`, with none at seq 1.
         */
        private fun fits(causal: CausalFields): Boolean = when (causal) {
            is CausalFields.Recovery -> true
            is CausalFields.Device -> {
                val own = causal.context.filter { it.replica == causal.dot.replica && it.seq >= 1 }
                val prev = causal.prev
                if (prev == null) own.isEmpty() else own.singleOrNull()?.let { it.seq == causal.dot.seq - 1 && it.hash == prev } == true
            }
        }
    }
}
