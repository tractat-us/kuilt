package us.tractat.kuilt.identity

import dev.whyoleg.cryptography.random.CryptographyRandom

/**
 * Where a [Grant] is good: in one room, or in any room its issuer hosts.
 *
 * The scope says only *where*; whether the room checking it is the right one is the checker's
 * question, since only it knows its own room id and key.
 */
public sealed interface GrantScope {
    /**
     * Good in the room named [roomId] and no other. A host that restarts and wants this kind of grant
     * to keep working must host under the same, stable room id.
     */
    public data class Room(
        /** The room's id, as the host named it. */
        public val roomId: String,
    ) : GrantScope

    /** Good in any room hosted under the issuer's key, including rooms that do not exist yet. */
    public data object AnyRoomOfIssuer : GrantScope
}

/**
 * A host's signed pass that lets a device back in without being vetted again.
 *
 * When a host admits a device, it can hand the device a grant: "[subject] may come back to [scope]
 * until [notAfter]", signed by [issuer]. The subject is one key ([GrantSubject.Key]) or every device
 * of one persona ([GrantSubject.Persona]). The issuer is the host's own key ([GrantAuthority.Key]),
 * or the host's persona with the device key that signed for it ([GrantAuthority.Persona]). The device
 * keeps the grant, and presents it when it returns. A grant is not a secret: it names a key or a
 * persona, so it is useless to anyone who cannot sign as one. Nor is it an invite: its subject is one
 * the host has already seen, so only a device that was admitted once can hold one.
 *
 * This type is the statement and its signature, and nothing more. Deciding whether a grant is good
 * *here, now, for this device* — the right issuer, subject and room, not expired, not revoked — is
 * the checker's job, not this type's: [isSignedByIssuer] checks the signature alone.
 *
 * **The wire form is the grant.** [wire] is the signed layout followed by the 64-byte signature, and
 * it is what a device stores and sends. Two grants are equal exactly when their wire bytes are.
 *
 * **One set of terms can carry more than one valid signature.** ECDSA signatures are malleable: if
 * `(r, s)` verifies, so does `(r, n − s)`, and nothing here insists on one of the two. So two grants
 * with the same [id] and the same terms can both verify and still be unequal. To deduplicate grants,
 * key on [id] and [issuer], never on `==`.
 *
 * [issue] writes version `1` of the layout for a key issuing to a key, and version `2` only when a
 * persona is the issuer or the subject. A build from before personas reads only version `1`, so a pass
 * between keys stays readable to a host rolled back to one, and to a device that has not upgraded yet.
 * [decode] reads both, and also a key-to-key pass written as version `2`. After the `kuilt/grant` tag
 * and version `2`:
 *
 * | Field | Bytes |
 * |---|---|
 * | issuer | `0x01` then the signer's 33-byte compressed point, for [GrantAuthority.Key]; `0x02`, the signer's point, then the persona's 32-byte inception hash, for [GrantAuthority.Persona] |
 * | subject | `0x01` then the key's 33-byte compressed point, for [GrantSubject.Key]; `0x02` then the persona's 32-byte inception hash, for [GrantSubject.Persona] |
 * | scope | `0x01` then the room id's UTF-8 for [GrantScope.Room]; `0x02` alone for [GrantScope.AnyRoomOfIssuer] |
 * | [issuedAt] | 8 bytes, big-endian epoch milliseconds |
 * | [notAfter] | 8 bytes, big-endian epoch milliseconds; [NO_EXPIRY] for none |
 * | [id] | [ID_SIZE] random bytes |
 * | parent grant | empty for a pass given to its subject as itself; `0x02`, the person's 32-byte inception hash, then the 32-byte SHA-256 of the scope field of the delegation shown, for one given to a persona as that person's agent ([basis]) |
 *
 * A build from before [basis] refuses to decode a pass that has one, so its host asks about the agent
 * rather than let it in on the pass alone. Such a pass is given only to an agent that showed a
 * delegation, so no older device is ever given one.
 *
 * Version `1` has the same seven fields, with a bare 33-byte point as the issuer and as the subject.
 * It decodes as a [GrantAuthority.Key] issuing to a [GrantSubject.Key].
 *
 * Times are the issuer's to supply; nothing here reads a clock. Every grant satisfies
 * `notAfter > issuedAt`.
 *
 * @sample us.tractat.kuilt.identity.sampleIssueGrant
 */
public class Grant private constructor(
    /** Who issued this grant, and the key that signed it. */
    public val issuer: GrantAuthority,
    /** Who this grant lets back in. */
    public val subject: GrantSubject,
    /** Where it is good. */
    public val scope: GrantScope,
    /** When the issuer issued it, in epoch milliseconds. */
    public val issuedAt: Long,
    /** The first epoch millisecond it is no longer good, or [NO_EXPIRY]. Always after [issuedAt]. */
    public val notAfter: Long,
    /**
     * The delegation the [subject] was let in on, as some person's agent, or `null` when it was let in
     * as itself. A grant with one is good only beside a delegation that matches it: see
     * [GrantTrust.verify]. Only a [GrantSubject.Persona] has one.
     */
    public val basis: GrantBasis?,
    private val idBytes: ByteArray,
    private val wireBytes: ByteArray,
) {
    init {
        require(basisFits(subject, basis)) { "only a persona is let in as another persona's agent: subject=$subject, basis=$basis" }
        require(idBytes.size == ID_SIZE) { "a grant id is $ID_SIZE bytes, not ${idBytes.size}" }
        require(notAfter > issuedAt) { "notAfter ($notAfter) must be after issuedAt ($issuedAt)" }
    }

    /** A copy of this grant's [ID_SIZE]-byte random id. */
    public val id: ByteArray get() = idBytes.copyOf()

    /** A copy of the wire form: the signed layout, then the 64-byte signature. [decode] reads it back. */
    public val wire: ByteArray get() = wireBytes.copyOf()

    /**
     * Whether the signature on this grant is its [issuer]'s [signer][GrantAuthority.signer]'s, over
     * exactly these terms. A grant whose terms — any byte of the signed layout: its subject, its
     * scope, its expiry — changed after signing answers `false`. The signature bytes themselves are
     * another matter: see the note on malleability above.
     *
     * Never throws on a bad grant. It throws [IllegalStateException] only when this platform's
     * cryptographic provider cannot run at all.
     */
    public suspend fun isSignedByIssuer(): Boolean = isSignedByIssuer(KeyScheme.P256)

    /**
     * [isSignedByIssuer], checked in [scheme] rather than always in [KeyScheme.P256]. A room's
     * [GrantTrust] passes the room's own [DeviceKeyStore.keyScheme].
     */
    @IdentityInternalApi
    public suspend fun isSignedByIssuer(scheme: KeyScheme): Boolean = StatementCodec.isSignedBy(wireBytes, issuer.signer, scheme)

    override fun equals(other: Any?): Boolean = other is Grant && wireBytes.contentEquals(other.wireBytes)

    override fun hashCode(): Int = wireBytes.contentHashCode()

    override fun toString(): String =
        "Grant(issuer=$issuer, subject=$subject, scope=$scope, issuedAt=$issuedAt, " +
            "notAfter=$notAfter, basis=$basis, id=${idBytes.toHexString()})"

    public companion object {
        /** A [notAfter] meaning the grant never expires. */
        public const val NO_EXPIRY: Long = Long.MAX_VALUE

        /** The size of a grant [id], in bytes. */
        public const val ID_SIZE: Int = 16

        /**
         * [issuer]'s grant, in the name of [authority], letting [subject] back into [scope] from
         * [issuedAt] until [notAfter], with a fresh random [id] from the platform's cryptographically
         * secure source. [issuer] signs it, so its key must be [authority]'s
         * [signer][GrantAuthority.signer]. A key issuing to a key is written as version `1`, which
         * builds from before personas read; a persona on either side is written as version `2`.
         *
         * @throws IllegalArgumentException when [issuer]'s key is not [authority]'s signer, [notAfter]
         *   is not after [issuedAt], or a [GrantScope.Room] id holds an unpaired surrogate or is longer
         *   than 65 534 UTF-8 bytes.
         * @throws IllegalStateException when [issuer] returns a signature that is not 64 bytes, or
         *   this platform's cryptographic provider cannot sign here.
         * @sample us.tractat.kuilt.identity.sampleIssuePersonaGrant
         */
        public suspend fun issue(
            issuer: DeviceKey,
            authority: GrantAuthority,
            subject: GrantSubject,
            scope: GrantScope,
            issuedAt: Long,
            notAfter: Long,
        ): Grant = issue(issuer, authority, subject, scope, issuedAt, notAfter, CryptographyRandom.Default.nextBytes(ID_SIZE))

        /**
         * [issuer]'s grant, as itself, letting the device with key [subject] back into [scope]: [issue]
         * with [GrantAuthority.Key] of [issuer]'s key and [GrantSubject.Key] of [subject].
         *
         * @throws IllegalArgumentException when [notAfter] is not after [issuedAt], or a
         *   [GrantScope.Room] id holds an unpaired surrogate or is longer than 65 534 UTF-8 bytes.
         * @throws IllegalStateException when [issuer] returns a signature that is not 64 bytes, or
         *   this platform's cryptographic provider cannot sign here.
         */
        public suspend fun issue(issuer: DeviceKey, subject: DidKey, scope: GrantScope, issuedAt: Long, notAfter: Long): Grant =
            issue(issuer, GrantAuthority.Key(issuer.id), GrantSubject.Key(subject), scope, issuedAt, notAfter)

        /**
         * [issue] with a given [id] rather than a fresh random one: for a test that pins the layout,
         * and for a room that draws its pass ids from its own source, so a conformance rig can replay
         * a scene byte for byte (#4324). The id must be as unpredictable as [issue]'s own outside a
         * test, so [IdentityInternalApi] keeps it from apps.
         *
         * [basis] is the delegation [subject] was let in on, `null` when it was let in as itself.
         *
         * @throws IllegalArgumentException as [issue] does, and when [basis] is given for a subject that
         *   is a key, or names the subject itself.
         */
        @IdentityInternalApi
        public suspend fun issue(
            issuer: DeviceKey,
            authority: GrantAuthority,
            subject: GrantSubject,
            scope: GrantScope,
            issuedAt: Long,
            notAfter: Long,
            id: ByteArray,
            basis: GrantBasis? = null,
        ): Grant {
            require(basisFits(subject, basis)) { "only a persona is let in as another persona's agent: subject=$subject, basis=$basis" }
            require(id.size == ID_SIZE) { "a grant id is $ID_SIZE bytes, not ${id.size}" }
            require(notAfter > issuedAt) { "notAfter ($notAfter) must be after issuedAt ($issuedAt)" }
            require(issuer.id == authority.signer) {
                "the key that signs a grant must be its authority's signer: ${issuer.id.value} is not ${authority.signer.value}"
            }
            val terms = listOf(scope.encode(), StatementCodec.time(issuedAt), StatementCodec.time(notAfter), id, basis?.encode() ?: NO_PARENT)
            val layout = if (authority is GrantAuthority.Key && subject is GrantSubject.Key) {
                Layout.encode(TAG, VERSION_1, listOf(StatementCodec.key(authority.signer), StatementCodec.key(subject.key)) + terms)
            } else {
                Layout.encode(TAG, VERSION, listOf(authority.encode(), subject.encode()) + terms)
            }
            return Grant(authority, subject, scope, issuedAt, notAfter, basis, id.copyOf(), StatementCodec.signed(issuer, layout))
        }

        /**
         * The grant [wire] holds, or `null` when it is not exactly a `kuilt/grant` v2 or v1 layout
         * followed by a 64-byte signature: another tag or version, a field of the wrong size, a point
         * that is not compressed, an unknown issuer, subject or scope tag, a room id that is not UTF-8,
         * a parent that is neither empty nor a [GrantBasis], one on a pass to a key or naming the subject
         * itself, or `notAfter` not after `issuedAt`. A [Delegation] is one of these: its
         * scope field is arm `0x03`, so it decodes with [Delegation.decode] and never here.
         *
         * Checks the layout only. Whether the signature is good is [isSignedByIssuer]'s question.
         */
        public fun decode(wire: ByteArray): Grant? {
            // One copy, taken first: what is parsed is what is kept, whatever the caller does to [wire] after.
            val bytes = wire.copyOf()
            val (layout, _) = Layout.split(bytes) ?: return null
            val current = Layout.decode(layout, TAG, VERSION, FIELD_COUNT)
            if (current != null) {
                val issuer = authorityOf(current[0]) ?: return null
                val subject = subjectOf(current[1]) ?: return null
                return withTerms(issuer, subject, current, bytes)
            }
            val v1 = Layout.decode(layout, TAG, VERSION_1, FIELD_COUNT) ?: return null
            val issuer = StatementCodec.keyOrNull(v1[0]) ?: return null
            val subject = StatementCodec.keyOrNull(v1[1]) ?: return null
            return withTerms(GrantAuthority.Key(issuer), GrantSubject.Key(subject), v1, bytes)
        }

        /** The grant by [issuer] to [subject] whose other terms are [fields] 2 to 6, read from [wire], or `null`. */
        private fun withTerms(issuer: GrantAuthority, subject: GrantSubject, fields: List<ByteArray>, wire: ByteArray): Grant? {
            val scope = scopeOf(fields[2]) ?: return null
            val issuedAt = StatementCodec.timeOrNull(fields[3]) ?: return null
            val notAfter = StatementCodec.timeOrNull(fields[4]) ?: return null
            val id = fields[5]
            val basis = if (fields[6].isEmpty()) null else GrantBasis.decode(fields[6]) ?: return null
            if (id.size != ID_SIZE || notAfter <= issuedAt || !basisFits(subject, basis)) return null
            return Grant(issuer, subject, scope, issuedAt, notAfter, basis, id, wire)
        }

        /** Whether a grant to [subject] may have [basis]: none, or another persona's word for a persona. */
        private fun basisFits(subject: GrantSubject, basis: GrantBasis?): Boolean =
            basis == null || (subject is GrantSubject.Persona && subject.persona != basis.person)

        /** The layout tag of a pass and of a [Delegation]: one codec, one hash domain. */
        internal const val TAG = "kuilt/grant"

        /** The version [issue] writes when a persona is the issuer or the subject, and the only one a [Delegation] has. */
        internal const val VERSION = 2

        /**
         * The version before personas: a key issuing to a key. [issue] still writes it for a key-to-key
         * pass, which every build can read, and [decode] reads it.
         */
        private const val VERSION_1 = 1
        internal const val FIELD_COUNT = 7
        private const val SCOPE_ROOM: Byte = 0x01
        private const val SCOPE_ANY_ROOM_OF_ISSUER: Byte = 0x02
        private const val BY_KEY: Byte = 0x01
        private const val BY_PERSONA: Byte = 0x02
        private const val POINT_SIZE = 33
        private val NO_PARENT = ByteArray(0)

        /** The issuer field: what [authorityOf] reads. A [Delegation]'s issuer field is the same bytes. */
        internal fun GrantAuthority.encode(): ByteArray = when (this) {
            is GrantAuthority.Key -> byteArrayOf(BY_KEY) + StatementCodec.key(signer)
            is GrantAuthority.Persona -> byteArrayOf(BY_PERSONA) + StatementCodec.key(signer) + persona.hashBytes()
        }

        /** The subject field: what [subjectOf] reads. A [Delegation]'s subject field is the same bytes. */
        internal fun GrantSubject.encode(): ByteArray = when (this) {
            is GrantSubject.Key -> byteArrayOf(BY_KEY) + StatementCodec.key(key)
            is GrantSubject.Persona -> byteArrayOf(BY_PERSONA) + persona.hashBytes()
        }

        private fun GrantScope.encode(): ByteArray = when (this) {
            is GrantScope.Room -> byteArrayOf(SCOPE_ROOM) + StatementCodec.text(roomId)
            GrantScope.AnyRoomOfIssuer -> byteArrayOf(SCOPE_ANY_ROOM_OF_ISSUER)
        }

        /** The issuer [field] holds, or `null` unless it is exactly what [encode] writes for one. */
        internal fun authorityOf(field: ByteArray): GrantAuthority? = when (field.firstOrNull()) {
            BY_KEY -> keyIn(field, end = field.size)?.let(GrantAuthority::Key)
            BY_PERSONA -> {
                val signer = keyIn(field, end = 1 + POINT_SIZE)
                val persona = personaIn(field, start = 1 + POINT_SIZE)
                if (signer != null && persona != null) GrantAuthority.Persona(persona, signer) else null
            }
            else -> null
        }

        /** The subject [field] holds, or `null` unless it is exactly what [encode] writes for one. */
        internal fun subjectOf(field: ByteArray): GrantSubject? = when (field.firstOrNull()) {
            BY_KEY -> keyIn(field, end = field.size)?.let(GrantSubject::Key)
            BY_PERSONA -> personaIn(field, start = 1)?.let(GrantSubject::Persona)
            else -> null
        }

        /** The key whose point is [field] from just after its tag byte up to [end], or `null` unless that is one. */
        private fun keyIn(field: ByteArray, end: Int): DidKey? =
            if (end > field.size) null else StatementCodec.keyOrNull(field.copyOfRange(1, end))

        /** The persona whose inception hash is [field] from [start] to its end, or `null` unless that is exactly one hash. */
        private fun personaIn(field: ByteArray, start: Int): PersonaId? =
            if (field.size - start != StatementHash.SIZE) null else PersonaId.of(StatementHash(field.copyOfRange(start, field.size)))

        private fun scopeOf(field: ByteArray): GrantScope? = when {
            field.isEmpty() -> null
            field[0] == SCOPE_ANY_ROOM_OF_ISSUER -> if (field.size == 1) GrantScope.AnyRoomOfIssuer else null
            field[0] == SCOPE_ROOM -> StatementCodec.textOrNull(field, startIndex = 1)?.let(GrantScope::Room)
            else -> null
        }
    }
}
