package us.tractat.kuilt.identity

/**
 * A host's signed word that it let a joiner in: "I, the key that challenged you, admitted you, the key
 * that answered, to this room, as this persona, in the exchange these two nonces name." The joiner
 * checks it before it believes it was admitted, so a forged `Welcome` from anyone who can put a frame
 * on the joiner's link proves nothing (ProVerif finding F3, personas spec § Rooms).
 *
 * It names the room, both ends' keys and personas, and both nonces of the exchange: the
 * [joinerNonce] of the joiner's Hello and the [hostNonce] of the host's [Challenge]. A welcome from
 * one exchange is therefore worth nothing in another, nor for another joiner key, nor in another room.
 *
 * Its [wire] form is the layout below, then a signer list in the shape a [PersonaStatement] carries:
 * a `u16` count, which is always one here, then the signer's 33-byte point, a kind byte and a
 * `u16`-length-prefixed value. The value's width is the kind's to say, not the layout's, so the
 * signature is not pinned to P-256's 64 bytes the way a [Challenge]'s trailing signature is. The
 * signer must be [hostKey].
 *
 * ```
 * Layout tag "kuilt/welcome", version 1, seven fields in this order:
 *   room id (UTF-8) ‖ host key (33-byte compressed point) ‖ joiner key (33-byte compressed point) ‖
 *   host persona (the 32-byte hash its PersonaId names; empty when the host acts as its device) ‖
 *   joiner persona (the same; empty when the joiner was admitted as its device) ‖
 *   joiner nonce (16 bytes) ‖ host nonce (16 bytes)
 * ```
 *
 * **Version 2** (personas Task 5.5, spec § Crypto agility A9, #4094) also signs what the direct
 * `Welcome` otherwise carries beside the signature, where someone on the path could rewrite it: the
 * membership the joiner keeps, how it was seated, the peer id it held before, and which pass, if any,
 * the exchange gave it. Rewriting the membership alone would flip a joiner between resumed and
 * readmitted. A host signs version 2 for a joiner that declared protocol 13 or later, and version 1
 * for one that declared 12.
 *
 * ```
 * Layout tag "kuilt/welcome", version 2, eleven fields in this order:
 *   version 1's seven fields ‖
 *   membership (UTF-8; empty when the Welcome names none) ‖
 *   return kind (empty for an ordinary admission; one byte otherwise, one value per return kind) ‖
 *   previous peer id (empty, or 0x01 then UTF-8) ‖
 *   grant digest (empty when no grant rides; else SHA-256 of the grant's wire, 32 bytes)
 * then the signer list, as in version 1.
 * ```
 *
 * The grant is signed by its digest rather than its bytes. A grant verifies on its own, but nothing
 * ties it to this exchange, so someone on the path could strip it or swap in an older pass the same
 * host gave the same subject; the digest pins which grant this exchange gave, or that it gave none
 * ([signsGrant]).
 *
 * [decode] reads the layout and the signer list only; [isSignedByHost] checks the signature. Neither
 * says whether [hostKey] is valid in [hostPersona] now: that is the persona graph's question, which a
 * joiner asks of the statements the host shows beside this.
 */
@IdentityInternalApi
public class HostWelcome internal constructor(
    /** The room the joiner was admitted to: the one the host's challenge named. */
    public val roomId: String,
    /** The key the host signed this with, which signed the challenge it answers. */
    public val hostKey: DidKey,
    /** The key the joiner proved, which signed the proof this welcome admits. */
    public val joinerKey: DidKey,
    /** The persona the host acts as, or `null` when it acts as its device. */
    public val hostPersona: PersonaId?,
    /** The persona the joiner was admitted as, or `null` when it was admitted as its device. */
    public val joinerPersona: PersonaId?,
    joinerNonce: ByteArray,
    hostNonce: ByteArray,
    /** The host's signature: by [hostKey], in its kind. */
    public val signature: StatementSignature,
    layout: ByteArray,
    wire: ByteArray,
    /** The layout's version: `1` from [sign], `2` from [signV2]. Only version 2 signs the four fields below. */
    public val version: Int,
    /** The membership id the `Welcome` gives the joiner; `null` when it names none, and always in version 1. */
    public val membership: String?,
    /**
     * How the joiner was seated, as the room numbers its return kinds; `null` for an ordinary
     * admission, and always in version 1. The value is the room's to define; this type only signs it.
     */
    public val returnKind: Byte?,
    /** The peer id the joiner last held; `null` when the `Welcome` names none, and always in version 1. */
    public val previousPeerId: String?,
    grantDigest: ByteArray?,
) {
    private val joinerNonceBytes = joinerNonce.copyOf()
    private val hostNonceBytes = hostNonce.copyOf()
    private val grantDigestBytes = grantDigest?.copyOf()
    private val layoutBytes = layout.copyOf()
    private val wireBytes = wire.copyOf()

    init {
        require(joinerNonceBytes.size == Challenge.NONCE_SIZE) { "the joiner nonce is ${joinerNonceBytes.size} bytes, not ${Challenge.NONCE_SIZE}" }
        require(hostNonceBytes.size == Challenge.NONCE_SIZE) { "the host nonce is ${hostNonceBytes.size} bytes, not ${Challenge.NONCE_SIZE}" }
        require(signature.signer == hostKey) { "a welcome is signed by its host key ${hostKey.value}, not ${signature.signer.value}" }
        require(grantDigestBytes == null || grantDigestBytes.size == GRANT_DIGEST_SIZE) { "a grant digest is $GRANT_DIGEST_SIZE bytes, not ${grantDigestBytes?.size}" }
    }

    /** The nonce of the joiner's Hello: a copy. */
    public val joinerNonce: ByteArray get() = joinerNonceBytes.copyOf()

    /** The nonce of the host's challenge: a copy. */
    public val hostNonce: ByteArray get() = hostNonceBytes.copyOf()

    /**
     * SHA-256 of the wire of the grant the `Welcome` carries; `null` when it carries none, and always
     * in version 1. A copy.
     */
    public val grantDigest: ByteArray? get() = grantDigestBytes?.copyOf()

    /**
     * Whether this welcome signs [grant], the wire of the grant the `Welcome` carries beside it, or
     * `null` for none: version 2 with a digest equal to SHA-256 of [grant], or with no digest when
     * [grant] is `null`. Always `false` for version 1, which signs no grant either way.
     */
    public fun signsGrant(grant: ByteArray?): Boolean = when {
        version == VERSION_1 -> false
        grant == null -> grantDigestBytes == null
        else -> grantDigestBytes != null && grantDigestBytes.contentEquals(Sha256.digest(grant))
    }

    /** The layout followed by the signer list: what is sent. A copy. */
    public val wire: ByteArray get() = wireBytes.copyOf()

    /**
     * Whether [signature] is [hostKey]'s over the layout, checked in [scheme]. `false`, never a throw,
     * for a bad signature, a [hostKey] whose point is not on the curve, or a signature of a kind no
     * host signs with: a host signs with its device key, so only a [SignatureKind.P256] one counts.
     *
     * @throws IllegalStateException when [scheme] cannot run on this platform at all.
     */
    public suspend fun isSignedByHost(scheme: KeyScheme): Boolean = when (val value = signature.parsed) {
        is ParsedSignature.RawP256 -> scheme.verify(hostKey, layoutBytes, value.rs)
        // A passkey recovers a persona; it never hosts a room, so its assertion admits nobody.
        is ParsedSignature.Assertion -> false
    }

    override fun equals(other: Any?): Boolean = other is HostWelcome && wireBytes.contentEquals(other.wireBytes)

    override fun hashCode(): Int = wireBytes.contentHashCode()

    override fun toString(): String =
        "HostWelcome(v$version, roomId=$roomId, hostKey=${hostKey.value}, hostPersona=$hostPersona, joinerKey=${joinerKey.value}, " +
            "joinerPersona=$joinerPersona, membership=$membership, returnKind=$returnKind, previousPeerId=$previousPeerId)"

    public companion object {
        private const val TAG = "kuilt/welcome"
        private const val VERSION_1 = 1
        private const val VERSION_2 = 2
        private const val V1_FIELD_COUNT = 7
        private const val V2_FIELD_COUNT = 11
        private const val GRANT_DIGEST_SIZE = 32

        /**
         * The welcome [host] signs for the joiner whose key is [joinerKey], admitted as
         * [joinerPersona] (`null` for its device) to [roomId], in the exchange of the joiner's
         * [joinerNonce] and the host's [hostNonce]. [hostPersona] is the persona the host acts as,
         * `null` for its device. Its [hostKey] is [host]'s [DeviceKey.id]. Version 1: what a host
         * signs for a joiner that declared protocol 12.
         *
         * @throws IllegalArgumentException when a nonce is not [Challenge.NONCE_SIZE] bytes, or
         *   [roomId] cannot be signed (an unpaired surrogate, or longer than a layout field).
         * @throws IllegalStateException when [host] cannot sign here, or returns a signature that is
         *   not 64 bytes.
         */
        public suspend fun sign(
            host: DeviceKey,
            roomId: String,
            joinerKey: DidKey,
            hostPersona: PersonaId?,
            joinerPersona: PersonaId?,
            joinerNonce: ByteArray,
            hostNonce: ByteArray,
        ): HostWelcome =
            signed(host, Layout.encode(TAG, VERSION_1, v1Fields(host, roomId, joinerKey, hostPersona, joinerPersona, joinerNonce, hostNonce)))

        /**
         * [sign]'s welcome as version 2, for a joiner that declared protocol 13 or later: version 1's
         * fields, then the [membership] the `Welcome` gives the joiner (`null` for none), how it was
         * seated ([returnKind], the room's own number for it; `null` for an ordinary admission), the
         * [previousPeerId] it names (`null` for none), and the [grant] wire it carries (`null` for
         * none), signed by its SHA-256 digest.
         *
         * @throws IllegalArgumentException as [sign] does, and when [membership] is empty, which would
         *   read back as none, or [membership] or [previousPeerId] cannot be signed.
         * @throws IllegalStateException as [sign] does.
         */
        public suspend fun signV2(
            host: DeviceKey,
            roomId: String,
            joinerKey: DidKey,
            hostPersona: PersonaId?,
            joinerPersona: PersonaId?,
            joinerNonce: ByteArray,
            hostNonce: ByteArray,
            membership: String?,
            returnKind: Byte?,
            previousPeerId: String?,
            grant: ByteArray?,
        ): HostWelcome {
            require(membership == null || membership.isNotEmpty()) { "an empty membership id reads back as none" }
            val fields = v1Fields(host, roomId, joinerKey, hostPersona, joinerPersona, joinerNonce, hostNonce) + listOf(
                membership?.let(StatementCodec::text) ?: ByteArray(0),
                returnKind?.let { byteArrayOf(it) } ?: ByteArray(0),
                StatementCodec.optionalText(previousPeerId),
                grant?.let(Sha256::digest) ?: ByteArray(0),
            )
            return signed(host, Layout.encode(TAG, VERSION_2, fields))
        }

        private fun v1Fields(
            host: DeviceKey,
            roomId: String,
            joinerKey: DidKey,
            hostPersona: PersonaId?,
            joinerPersona: PersonaId?,
            joinerNonce: ByteArray,
            hostNonce: ByteArray,
        ): List<ByteArray> {
            require(joinerNonce.size == Challenge.NONCE_SIZE) { "the joiner nonce is ${joinerNonce.size} bytes, not ${Challenge.NONCE_SIZE}" }
            require(hostNonce.size == Challenge.NONCE_SIZE) { "the host nonce is ${hostNonce.size} bytes, not ${Challenge.NONCE_SIZE}" }
            return listOf(
                StatementCodec.text(roomId),
                StatementCodec.key(host.id),
                StatementCodec.key(joinerKey),
                StatementCodec.optionalPersona(hostPersona),
                StatementCodec.optionalPersona(joinerPersona),
                joinerNonce,
                hostNonce,
            )
        }

        private suspend fun signed(host: DeviceKey, layout: ByteArray): HostWelcome {
            val raw = host.sign(layout)
            check(raw.size == Layout.SIGNATURE_SIZE) {
                "kuilt-identity: a DeviceKey returned a ${raw.size}-byte signature; raw r‖s for P-256 is ${Layout.SIGNATURE_SIZE}"
            }
            val wire = PersonaStatementCodec.wire(layout, listOf(StatementSignature(host.id, SignatureKind.P256, raw)))
            // Read back through decode, so a signed welcome and a received one are built one way.
            return checkNotNull(decode(wire)) { "kuilt-identity: a welcome just signed does not decode" }
        }

        /**
         * The welcome [wire] holds, or `null` when it is not a version-1 or version-2 `kuilt/welcome`
         * layout followed by a signer list of exactly one well-formed signature by the host key the
         * layout names. Checks every field's form — well-formed UTF-8, both keys' syntax, each persona
         * empty or one hash, both nonces [Challenge.NONCE_SIZE] bytes, and in version 2 a membership
         * of well-formed UTF-8, a return kind of at most one byte, a previous peer id empty or present,
         * and a grant digest empty or 32 bytes — but not the signature: that is [isSignedByHost].
         * Never throws.
         */
        public fun decode(wire: ByteArray): HostWelcome? =
            decodeAs(wire, VERSION_2, V2_FIELD_COUNT) ?: decodeAs(wire, VERSION_1, V1_FIELD_COUNT)

        private fun decodeAs(wire: ByteArray, version: Int, fieldCount: Int): HostWelcome? {
            val end = Layout.prefixLength(wire, fieldCount) ?: return null
            val layout = wire.copyOfRange(0, end)
            val fields = Layout.decode(layout, TAG, version, fieldCount) ?: return null
            val (roomId, hostKeyBytes, joinerKey, hostPersona, joinerPersona) = fields
            val joinerNonce = fields[JOINER_NONCE_FIELD]
            val hostNonce = fields[HOST_NONCE_FIELD]
            if (joinerNonce.size != Challenge.NONCE_SIZE || hostNonce.size != Challenge.NONCE_SIZE) return null
            val hostKey = StatementCodec.keyOrNull(hostKeyBytes) ?: return null
            // The signer list is a persona statement's, read totally: a welcome has no typed refusal,
            // so an unknown kind or key tag is a refusal here like any other.
            val signature = PersonaStatementCodec.readTotally {
                PersonaStatementCodec.signaturesOrNull(wire, end, proposer = hostKey)?.singleOrNull()
            }.orNull() ?: return null
            val extra = if (version == VERSION_2) v2FieldsOrNull(fields) ?: return null else V2Fields.NONE
            return HostWelcome(
                roomId = StatementCodec.textOrNull(roomId) ?: return null,
                hostKey = hostKey,
                joinerKey = StatementCodec.keyOrNull(joinerKey) ?: return null,
                hostPersona = (StatementCodec.optionalPersonaOrNull(hostPersona) ?: return null).value,
                joinerPersona = (StatementCodec.optionalPersonaOrNull(joinerPersona) ?: return null).value,
                joinerNonce = joinerNonce,
                hostNonce = hostNonce,
                signature = signature,
                layout = layout,
                wire = wire,
                version = version,
                membership = extra.membership,
                returnKind = extra.returnKind,
                previousPeerId = extra.previousPeerId,
                grantDigest = extra.grantDigest,
            )
        }

        /** Version 2's last four fields, read; `null` when any is malformed. */
        private fun v2FieldsOrNull(fields: List<ByteArray>): V2Fields? {
            val membership = fields[MEMBERSHIP_FIELD]
            val returnKind = fields[RETURN_KIND_FIELD]
            val digest = fields[GRANT_DIGEST_FIELD]
            if (returnKind.size > 1 || (digest.isNotEmpty() && digest.size != GRANT_DIGEST_SIZE)) return null
            return V2Fields(
                membership = if (membership.isEmpty()) null else StatementCodec.textOrNull(membership) ?: return null,
                returnKind = returnKind.singleOrNull(),
                previousPeerId = (StatementCodec.optionalTextOrNull(fields[PREVIOUS_PEER_FIELD]) ?: return null).value,
                grantDigest = digest.takeIf { it.isNotEmpty() },
            )
        }

        /** What version 2 signs beyond version 1; [NONE] for a version-1 welcome. */
        private class V2Fields(val membership: String?, val returnKind: Byte?, val previousPeerId: String?, val grantDigest: ByteArray?) {
            companion object {
                val NONE = V2Fields(null, null, null, null)
            }
        }

        private const val JOINER_NONCE_FIELD = 5
        private const val HOST_NONCE_FIELD = 6
        private const val MEMBERSHIP_FIELD = 7
        private const val RETURN_KIND_FIELD = 8
        private const val PREVIOUS_PEER_FIELD = 9
        private const val GRANT_DIGEST_FIELD = 10
    }
}
