package us.tractat.kuilt.identity

import dev.whyoleg.cryptography.random.CryptographyRandom

/**
 * A person's signed word that an agent acts for them, and what it may do.
 *
 * Ana brings her AI assistant to a shared board. The assistant has a persona of its own, so the board
 * sees a separate face. Ana's persona signs a delegation naming that persona, and from then on anyone
 * shown the delegation can tell that the assistant is Ana's agent, and which [scopes] it holds. The person is
 * the [issuer], a [GrantAuthority.Persona] with the device key that signed for it; the agent is the
 * [subject], a [GrantSubject.Persona]. kuilt checks the signature; what each scope lets the agent do is
 * the app's to decide.
 *
 * This type is the statement and its signature, and nothing more. [isSignedByIssuer] checks the
 * signature alone. Whether the signer is still valid for the person, whether the delegation has been
 * revoked or has run out, and whether it holds the scopes an action asks for are the verifier's
 * questions, not this type's: [DelegationTrust] asks them.
 *
 * A person's device signs one with [PersonaStore.delegate], only after the app's [DelegationApprover]
 * says yes, and renews it on the strength of that yes. No other public call signs a delegation.
 *
 * **A delegation is never a pass.** It is a `kuilt/grant` version `2` layout, the seven fields a
 * [Grant] has, with the scope field on an arm of its own, `0x03`. That arm is inside the signed bytes:
 * [Grant.decode] refuses it, and [decode] refuses a pass's two arms, so a delegation never decodes as
 * a pass, nor a pass as a delegation. Being a separate type keeps a delegation out of every place a
 * pass goes. After the `kuilt/grant` tag and version `2`:
 *
 * | Field | Bytes |
 * |---|---|
 * | issuer | `0x02`, the signer's 33-byte compressed point, then the person persona's 32-byte inception hash: [GrantAuthority.Persona]'s encoding in a [Grant]. A key issuer, `0x01`, is refused: only a persona delegates. |
 * | subject | `0x02` then the agent persona's 32-byte inception hash: [GrantSubject.Persona]'s encoding. A key subject, `0x01`, is refused, and so is the issuer's own persona. |
 * | scope | `0x03`, then each scope as a `u8` length and 1 to [DelegatedScope.MAX_BYTES] bytes of UTF-8, sorted by their bytes, no two alike, at most [MAX_SCOPES] |
 * | [issuedAt] | 8 bytes, big-endian epoch milliseconds |
 * | [notAfter] | 8 bytes, big-endian epoch milliseconds; [Grant.NO_EXPIRY] for none |
 * | [id] | [Grant.ID_SIZE] random bytes |
 * | parent | empty, or `0x01` then the 32-byte SHA-256 of a parent delegation's signed layout |
 *
 * A parent names the delegation this one was signed on the strength of. Its hash is over the layout,
 * never the wire: ECDSA signatures are malleable, and a hash over one would give a parent two names.
 *
 * **The wire form is the delegation.** [wire] is the signed layout followed by the 64-byte signature,
 * and it is what an app stores and sends. Two delegations are equal exactly when their wire bytes are;
 * as with a [Grant], one set of terms can carry more than one valid signature, so deduplicate on [id]
 * and [issuer], never on `==`.
 *
 * Times are the issuer's to supply; nothing here reads a clock. Every delegation satisfies
 * `notAfter > issuedAt`.
 *
 * @sample us.tractat.kuilt.identity.sampleReadDelegation
 */
public class Delegation private constructor(
    /** The person who delegated, and the key that signed for them. */
    public val issuer: GrantAuthority.Persona,
    /** The agent the delegation names. */
    public val subject: GrantSubject.Persona,
    /** Every scope on the wire, reserved ones included, in byte order. */
    internal val allScopes: List<DelegatedScope>,
    /** When the person delegated, in epoch milliseconds. */
    public val issuedAt: Long,
    /** The first epoch millisecond the delegation is no longer good, or [Grant.NO_EXPIRY]. Always after [issuedAt]. */
    public val notAfter: Long,
    private val idBytes: ByteArray,
    private val parentBytes: ByteArray?,
    private val wireBytes: ByteArray,
) {
    init {
        require(subject.persona != issuer.persona) { "a persona cannot delegate to itself: ${issuer.persona}" }
        require(allScopes.size <= MAX_SCOPES) { "a delegation holds at most $MAX_SCOPES scopes, not ${allScopes.size}" }
        require(idBytes.size == Grant.ID_SIZE) { "a delegation id is ${Grant.ID_SIZE} bytes, not ${idBytes.size}" }
        require(notAfter > issuedAt) { "notAfter ($notAfter) must be after issuedAt ($issuedAt)" }
        require(parentBytes == null || parentBytes.size == StatementHash.SIZE) { "a parent is a ${StatementHash.SIZE}-byte hash" }
    }

    /**
     * What the agent may do for the person: the app's scopes, in byte order. A scope in kuilt's
     * reserved namespace is never here, since it only ever adds to what the delegation allows.
     */
    public val scopes: Set<DelegatedScope> = allScopes.filterNotTo(LinkedHashSet()) { it.isReserved }

    /** A copy of this delegation's [Grant.ID_SIZE]-byte random id. */
    public val id: ByteArray get() = idBytes.copyOf()

    /** A copy of the wire form: the signed layout, then the 64-byte signature. [decode] reads it back. */
    public val wire: ByteArray get() = wireBytes.copyOf()

    /**
     * A copy of the SHA-256 of the parent delegation's signed layout, or `null` when the parent field
     * is empty.
     */
    internal fun parentHash(): ByteArray? = parentBytes?.copyOf()

    /**
     * Whether this delegation lives longer than [MAX_UNHEARD_LIFETIME_MILLIS], from [issuedAt] to
     * [notAfter]. A [notAfter] of [Grant.NO_EXPIRY] is long-lived, and so is one a millisecond short of
     * it: the lifetime decides, not the sentinel.
     */
    internal val isLongLived: Boolean
        // notAfter > issuedAt, so the true difference is in (0, 2^64) and its two's-complement bits read as unsigned are it.
        get() = (notAfter - issuedAt).toULong() > MAX_UNHEARD_LIFETIME_MILLIS.toULong()

    /**
     * Whether the signature on this delegation is its [issuer]'s [signer][GrantAuthority.signer]'s,
     * over exactly these terms. A delegation whose terms (any byte of the signed layout: its subject,
     * its scopes, its expiry) changed after signing answers `false`.
     *
     * Never throws on a bad delegation. It throws [IllegalStateException] only when this platform's
     * cryptographic provider cannot run at all.
     */
    public suspend fun isSignedByIssuer(): Boolean = isSignedByIssuer(KeyScheme.P256)

    /** [isSignedByIssuer], checked in [scheme] rather than always in [KeyScheme.P256]. */
    @OptIn(IdentityInternalApi::class)
    internal suspend fun isSignedByIssuer(scheme: KeyScheme): Boolean = StatementCodec.isSignedBy(wireBytes, issuer.signer, scheme)

    override fun equals(other: Any?): Boolean = other is Delegation && wireBytes.contentEquals(other.wireBytes)

    override fun hashCode(): Int = wireBytes.contentHashCode()

    override fun toString(): String =
        "Delegation(issuer=$issuer, subject=$subject, scopes=${allScopes.map { it.value }}, issuedAt=$issuedAt, " +
            "notAfter=$notAfter, id=${idBytes.toHexString()}, parent=${parentBytes?.toHexString()})"

    public companion object {
        /** The most scopes one delegation holds, reserved ones included. */
        public const val MAX_SCOPES: Int = 64

        /**
         * Seven days: the longest a delegation may live, from [issuedAt] to [notAfter], and still
         * count as short-lived. A short-lived delegation's own [notAfter] bounds how long it can be
         * honoured somewhere its person's revocations never reach; one that lives longer depends on
         * those revocations being heard.
         */
        public const val MAX_UNHEARD_LIFETIME_MILLIS: Long = 7L * 24 * 60 * 60 * 1000

        /**
         * [signer]'s delegation, in the name of [issuer], to [subject] for [scopes] from [issuedAt]
         * until [notAfter], with no parent. [signer]'s key must be [issuer]'s
         * [signer][GrantAuthority.signer]. The scopes are written in byte order.
         *
         * @throws IllegalArgumentException when [signer]'s key is not [issuer]'s signer, [subject] is
         *   [issuer]'s own persona, there are more than [MAX_SCOPES] scopes, [id] is not
         *   [Grant.ID_SIZE] bytes, or [notAfter] is not after [issuedAt].
         * @throws IllegalStateException when [signer] returns a signature that is not 64 bytes, or this
         *   platform's cryptographic provider cannot sign here.
         */
        internal suspend fun issue(
            signer: DeviceKey,
            issuer: GrantAuthority.Persona,
            subject: GrantSubject.Persona,
            scopes: Set<DelegatedScope>,
            issuedAt: Long,
            notAfter: Long,
            id: ByteArray = CryptographyRandom.Default.nextBytes(Grant.ID_SIZE),
        ): Delegation {
            require(signer.id == issuer.signer) {
                "the key that signs a delegation must be its issuer's signer: ${signer.id.value} is not ${issuer.signer.value}"
            }
            require(subject.persona != issuer.persona) { "a persona cannot delegate to itself: ${issuer.persona}" }
            require(scopes.size <= MAX_SCOPES) { "a delegation holds at most $MAX_SCOPES scopes, not ${scopes.size}" }
            require(id.size == Grant.ID_SIZE) { "a delegation id is ${Grant.ID_SIZE} bytes, not ${id.size}" }
            require(notAfter > issuedAt) { "notAfter ($notAfter) must be after issuedAt ($issuedAt)" }
            val sorted = scopes.sorted()
            val fields = with(Grant) {
                listOf(
                    issuer.encode(),
                    subject.encode(),
                    scopeField(sorted),
                    StatementCodec.time(issuedAt),
                    StatementCodec.time(notAfter),
                    id,
                    NO_PARENT,
                )
            }
            val layout = Layout.encode(Grant.TAG, Grant.VERSION, fields)
            return Delegation(issuer, subject, sorted, issuedAt, notAfter, id.copyOf(), null, StatementCodec.signed(signer, layout))
        }

        /**
         * The delegation [wire] holds, or `null` when it is not exactly a `kuilt/grant` v2 layout with
         * scope arm `0x03`, followed by a 64-byte signature: another tag or version, a pass's scope
         * arm, a key issuer or subject, a subject equal to the issuer's persona, a scope list out of
         * byte order, repeating a scope, holding an empty scope or one that is not UTF-8, or longer than
         * [MAX_SCOPES], a field of the wrong size, a parent that is neither empty nor `0x01` and one
         * hash, or `notAfter` not after `issuedAt`.
         *
         * A scope in kuilt's reserved namespace decodes, and is kept in [wire] but left out of [scopes].
         * Checks the layout only. Whether the signature is good is [isSignedByIssuer]'s question.
         */
        public fun decode(wire: ByteArray): Delegation? {
            // One copy, taken first: what is parsed is what is kept, whatever the caller does to [wire] after.
            val bytes = wire.copyOf()
            val (layout, _) = Layout.split(bytes) ?: return null
            val fields = Layout.decode(layout, Grant.TAG, Grant.VERSION, Grant.FIELD_COUNT) ?: return null
            val issuer = Grant.authorityOf(fields[0]) as? GrantAuthority.Persona ?: return null
            val subject = Grant.subjectOf(fields[1]) as? GrantSubject.Persona ?: return null
            val scopes = scopesOf(fields[2]) ?: return null
            val issuedAt = StatementCodec.timeOrNull(fields[3]) ?: return null
            val notAfter = StatementCodec.timeOrNull(fields[4]) ?: return null
            val id = fields[5]
            val parent = parentOf(fields[6]) ?: return null
            if (subject.persona == issuer.persona || id.size != Grant.ID_SIZE || notAfter <= issuedAt) return null
            return Delegation(issuer, subject, scopes, issuedAt, notAfter, id, parent.value, bytes)
        }

        private const val SCOPE_DELEGATED: Byte = 0x03
        private const val PARENT_BY_LAYOUT_HASH: Byte = 0x01
        private val NO_PARENT = ByteArray(0)

        /** The scope field listing [sorted]: a delegation's, and what a [GrantBasis] hashes. */
        internal fun scopeField(sorted: List<DelegatedScope>): ByteArray {
            val out = ByteArray(1 + sorted.sumOf { 1 + it.utf8Unsafe().size })
            out[0] = SCOPE_DELEGATED
            var at = 1
            for (scope in sorted) {
                val utf8 = scope.utf8Unsafe()
                out[at] = utf8.size.toByte()
                utf8.copyInto(out, at + 1)
                at += 1 + utf8.size
            }
            return out
        }

        /** The scopes [field] lists, or `null` unless it is arm `0x03` and a strict, sorted list. */
        private fun scopesOf(field: ByteArray): List<DelegatedScope>? {
            if (field.firstOrNull() != SCOPE_DELEGATED) return null
            val scopes = ArrayList<DelegatedScope>()
            var at = 1
            while (at < field.size) {
                if (scopes.size == MAX_SCOPES) return null
                val length = field[at].toInt() and 0xFF
                val end = at + 1 + length
                if (end > field.size) return null
                val scope = DelegatedScope.fromUtf8OrNull(field.copyOfRange(at + 1, end)) ?: return null
                // Strictly ascending: sorted, and no two alike, so one list has one encoding.
                if (scopes.isNotEmpty() && scopes.last() >= scope) return null
                scopes += scope
                at = end
            }
            return scopes
        }

        /** What [field] names as the parent: an empty [StatementCodec.Optional] for none, or `null` for a malformed field. */
        private fun parentOf(field: ByteArray): StatementCodec.Optional<ByteArray>? = when {
            field.isEmpty() -> StatementCodec.Optional(null)
            field[0] == PARENT_BY_LAYOUT_HASH && field.size == 1 + StatementHash.SIZE ->
                StatementCodec.Optional(field.copyOfRange(1, field.size))
            else -> null
        }
    }
}
