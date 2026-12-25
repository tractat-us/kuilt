package us.tractat.kuilt.identity

/**
 * A host's signed word that it let a joiner in, and who else is there: "I, the key that challenged you,
 * admitted you, the key that answered, to this room, as this persona, in the exchange these two nonces
 * name." The joiner checks it before it believes it was admitted, so a forged `Welcome` from anyone who can
 * put a frame on its link proves nothing (ProVerif finding F3), and one from another exchange, for another
 * key or in another room proves nothing here.
 *
 * It is the one host statement a joiner knows to be fresh, since it signs the [joinerNonce] of the joiner's
 * own Hello. So it carries what a joiner cannot learn from an entry or a notice, which may be old:
 * [live], every other admission still in the room when it was signed, with the last notice of each, and
 * [admitted], how many admissions the host had made. An entry for an admission no later than [admitted] and
 * not in [live] is somebody who has left. It also names the host.
 *
 * It names the joiner's own [admission]: the same run and admission mean the same seat. It also signs what
 * the `Welcome` carries beside it, where someone on the path could rewrite it: how the joiner was seated, the
 * peer id it held before, and which pass, if any, the exchange gave it. The pass is signed by its digest. It
 * verifies on its own, but nothing else ties it to this exchange ([signsGrant]).
 *
 * Its [wire] form is the layout below, then a signer list in the shape a [PersonaStatement] carries: a
 * `u16` count, which is always one here, then the signer's 33-byte point, a kind byte and a
 * `u16`-length-prefixed value. The signer must be [hostKey].
 *
 * ```
 * Layout tag "kuilt/welcome", version 3, sixteen fields in this order:
 *   room id (UTF-8) ‖ host key (33-byte compressed point) ‖ joiner key (33-byte compressed point) ‖
 *   host persona (the 32-byte hash its PersonaId names; empty when the host acts as its device) ‖
 *   joiner persona (the same; empty when the joiner was admitted as its device) ‖
 *   joiner nonce (16 bytes) ‖ host nonce (16 bytes) ‖
 *   run (16 bytes) ‖ the joiner's own admission (8 bytes, from 1) ‖
 *   return kind (empty for an ordinary admission; one byte otherwise, one value per return kind) ‖
 *   previous peer id (empty, or 0x01 then UTF-8) ‖
 *   grant digest (empty when no grant rides; else SHA-256 of the grant's wire, 32 bytes) ‖
 *   admissions so far (8 bytes; at least the joiner's own) ‖
 *   the live list (12 bytes each: an admission in 8, the number of its last notice in 4, 0 for none;
 *     strictly increasing by admission, none past the admissions so far, and not the joiner's own) ‖
 *   host display name (UTF-8) ‖ host session id (UTF-8)
 * then the signer list.
 * ```
 *
 * Version 3 is the only version [decode] reads. Version 2, which protocol 11 to 19 sent, named a random
 * membership id and no list.
 *
 * [decode] reads the form only; [isSignedByHost] checks the signature. Neither says whether [hostKey] is
 * valid in [hostPersona] now: that is the persona graph's question, which a joiner asks of the statements the
 * host shows beside this.
 */
@IdentityInternalApi
public class HostWelcomeV3 private constructor(
    private val signed: SoleSigned,
    /** The room the joiner was admitted to: the one the host's challenge named. */
    public val roomId: String,
    /** The key the joiner proved, which signed the proof this welcome admits. */
    public val joinerKey: DidKey,
    /** The persona the host acts as, or `null` when it acts as its device. */
    public val hostPersona: PersonaId?,
    /** The persona the joiner was admitted as, or `null` when it was admitted as its device. */
    public val joinerPersona: PersonaId?,
    joinerNonce: ByteArray,
    hostNonce: ByteArray,
    /** The joiner's own admission. */
    public val admission: AdmissionId,
    /**
     * How the joiner was seated, as the room numbers its return kinds; `null` for an ordinary admission.
     * The value is the room's to define; this type only signs it.
     */
    public val returnKind: Byte?,
    /** The peer id the joiner last held; `null` when the `Welcome` names none. */
    public val previousPeerId: String?,
    grantDigest: ByteArray?,
    /** How many admissions the host had made in this run when it signed this, the joiner's included. */
    public val admitted: Long,
    /** Every other admission still in the room when the host signed this, in order of number. */
    public val live: List<LiveAdmission>,
    /** The display name the host goes by. */
    public val hostDisplayName: String,
    /** The host's session id. */
    public val hostSessionId: String,
) {
    private val joinerNonceBytes = joinerNonce.copyOf()
    private val hostNonceBytes = hostNonce.copyOf()
    private val grantDigestBytes = grantDigest?.copyOf()

    /** The key the host signed this with, which signed the challenge it answers. */
    public val hostKey: DidKey get() = signed.signature.signer

    /** The nonce of the joiner's Hello: a copy. */
    public val joinerNonce: ByteArray get() = joinerNonceBytes.copyOf()

    /** The nonce of the host's challenge: a copy. */
    public val hostNonce: ByteArray get() = hostNonceBytes.copyOf()

    /**
     * Whether this welcome signs [grant], the wire of the grant the `Welcome` carries beside it, or
     * `null` for none: a digest equal to SHA-256 of [grant], or no digest when [grant] is `null`.
     */
    public fun signsGrant(grant: ByteArray?): Boolean = when (grant) {
        null -> grantDigestBytes == null
        else -> grantDigestBytes != null && grantDigestBytes.contentEquals(Sha256.digest(grant))
    }

    /** The layout followed by the signer list: what is sent. A copy. */
    public val wire: ByteArray get() = signed.wire

    /**
     * Whether the signature is [hostKey]'s over the layout, checked in [scheme]. `false`, never a throw,
     * for a bad one, a [hostKey] whose point is not on the curve, or a signature of a kind no host signs
     * with.
     *
     * @throws IllegalStateException when [scheme] cannot run on this platform at all.
     */
    public suspend fun isSignedByHost(scheme: KeyScheme): Boolean = signed.isSigned(scheme)

    override fun equals(other: Any?): Boolean = other is HostWelcomeV3 && signed == other.signed

    override fun hashCode(): Int = signed.hashCode()

    override fun toString(): String =
        "HostWelcomeV3(roomId=$roomId, hostKey=${hostKey.value}, hostPersona=$hostPersona, joinerKey=${joinerKey.value}, " +
            "joinerPersona=$joinerPersona, admission=$admission, returnKind=$returnKind, previousPeerId=$previousPeerId, " +
            "admitted=$admitted, live=$live, hostDisplayName=$hostDisplayName, hostSessionId=$hostSessionId)"

    public companion object {
        /** The most admissions [live] can name, which is what one layout field holds. */
        public const val MAX_LIVE: Int = LiveAdmission.MAX_LISTED

        private const val ROOM_FIELD = 0
        private const val HOST_KEY_FIELD = 1
        private const val JOINER_KEY_FIELD = 2
        private const val HOST_PERSONA_FIELD = 3
        private const val JOINER_PERSONA_FIELD = 4
        private const val JOINER_NONCE_FIELD = 5
        private const val HOST_NONCE_FIELD = 6
        private const val RUN_FIELD = 7
        private const val ADMISSION_FIELD = 8
        private const val RETURN_KIND_FIELD = 9
        private const val PREVIOUS_PEER_FIELD = 10
        private const val GRANT_DIGEST_FIELD = 11
        private const val ADMITTED_FIELD = 12
        private const val LIVE_FIELD = 13
        private const val HOST_NAME_FIELD = 14
        private const val HOST_SESSION_FIELD = 15
        private val FORM = SoleSigned.Form("kuilt/welcome", version = 3, fieldCount = 16, signerField = HOST_KEY_FIELD)

        private const val GRANT_DIGEST_SIZE = 32

        /**
         * The welcome [host] signs for the joiner whose key is [joinerKey], admitted as [joinerPersona]
         * (`null` for its device) to [roomId] as [admission], in the exchange of the joiner's
         * [joinerNonce] and the host's [hostNonce]. [hostPersona] is the persona the host acts as, `null`
         * for its device. It also signs how the joiner was seated ([returnKind], the room's own number for
         * it; `null` for an ordinary admission), the [previousPeerId] the `Welcome` names (`null` for
         * none), the [grant] wire it carries (`null` for none), by its SHA-256 digest, how many admissions
         * the host has made ([admitted]), the others [live] now, in any order, and the host's
         * [hostDisplayName] and [hostSessionId].
         *
         * @throws IllegalArgumentException when a nonce is not [Challenge.NONCE_SIZE] bytes; [admission] or
         *   one in [live] is past [admitted]; [live] names the joiner's own admission, names one twice, or
         *   names more than [MAX_LIVE]; or a text field cannot be signed (an unpaired surrogate, or longer
         *   than a layout field).
         * @throws IllegalStateException when [host] cannot sign here, or returns a signature that is not
         *   64 bytes.
         */
        public suspend fun sign(
            host: DeviceKey,
            roomId: String,
            joinerKey: DidKey,
            hostPersona: PersonaId?,
            joinerPersona: PersonaId?,
            joinerNonce: ByteArray,
            hostNonce: ByteArray,
            admission: AdmissionId,
            returnKind: Byte?,
            previousPeerId: String?,
            grant: ByteArray?,
            admitted: Long,
            live: Collection<LiveAdmission>,
            hostDisplayName: String,
            hostSessionId: String,
        ): HostWelcomeV3 {
            require(joinerNonce.size == Challenge.NONCE_SIZE) { "the joiner nonce is ${joinerNonce.size} bytes, not ${Challenge.NONCE_SIZE}" }
            require(hostNonce.size == Challenge.NONCE_SIZE) { "the host nonce is ${hostNonce.size} bytes, not ${Challenge.NONCE_SIZE}" }
            require(live.size <= MAX_LIVE) { "a welcome lists at most $MAX_LIVE admissions, not ${live.size}" }
            val listed = live.sortedBy { it.number }
            val problem = problemWith(admission.number, admitted, listed)
            require(problem == null) { "not a welcome's admissions: $problem" }
            val fields = listOf(
                StatementCodec.text(roomId),
                StatementCodec.key(host.id),
                StatementCodec.key(joinerKey),
                StatementCodec.optionalPersona(hostPersona),
                StatementCodec.optionalPersona(joinerPersona),
                joinerNonce,
                hostNonce,
                admission.run.bytes,
                StatementCodec.int64(admission.number),
                returnKind?.let { byteArrayOf(it) } ?: ByteArray(0),
                StatementCodec.optionalText(previousPeerId),
                grant?.let(Sha256::digest) ?: ByteArray(0),
                StatementCodec.int64(admitted),
                LiveAdmission.encode(listed),
                StatementCodec.text(hostDisplayName),
                StatementCodec.text(hostSessionId),
            )
            return checkNotNull(of(FORM.sign(host, fields))) { "kuilt-identity: a welcome just signed does not decode" }
        }

        /**
         * The welcome [wire] holds, or `null` when it is not exactly what [sign] writes: this tag and
         * version, every field in its form, a live list in order that names neither the joiner nor an
         * admission past the count, and one well-formed signature by the host key the layout names. An
         * earlier version's welcome is `null` like any other unreadable one. Does not check the signature:
         * that is [isSignedByHost]. Never throws.
         */
        public fun decode(wire: ByteArray): HostWelcomeV3? = FORM.readOrNull(wire)?.let(::of)

        private fun of(signed: SoleSigned): HostWelcomeV3? {
            val fields = signed.fields
            val joinerNonce = fields[JOINER_NONCE_FIELD]
            val hostNonce = fields[HOST_NONCE_FIELD]
            val returnKind = fields[RETURN_KIND_FIELD]
            val digest = fields[GRANT_DIGEST_FIELD]
            if (joinerNonce.size != Challenge.NONCE_SIZE || hostNonce.size != Challenge.NONCE_SIZE) return null
            if (returnKind.size > 1 || (digest.isNotEmpty() && digest.size != GRANT_DIGEST_SIZE)) return null
            val admission = AdmissionId.ofOrNull(fields[RUN_FIELD], fields[ADMISSION_FIELD]) ?: return null
            val admitted = StatementCodec.int64OrNull(fields[ADMITTED_FIELD]) ?: return null
            val live = LiveAdmission.decodeOrNull(fields[LIVE_FIELD]) ?: return null
            if (problemWith(admission.number, admitted, live) != null) return null
            return HostWelcomeV3(
                signed = signed,
                roomId = StatementCodec.textOrNull(fields[ROOM_FIELD]) ?: return null,
                joinerKey = StatementCodec.keyOrNull(fields[JOINER_KEY_FIELD]) ?: return null,
                hostPersona = (StatementCodec.optionalPersonaOrNull(fields[HOST_PERSONA_FIELD]) ?: return null).value,
                joinerPersona = (StatementCodec.optionalPersonaOrNull(fields[JOINER_PERSONA_FIELD]) ?: return null).value,
                joinerNonce = joinerNonce,
                hostNonce = hostNonce,
                admission = admission,
                returnKind = returnKind.singleOrNull(),
                previousPeerId = (StatementCodec.optionalTextOrNull(fields[PREVIOUS_PEER_FIELD]) ?: return null).value,
                grantDigest = digest.takeIf { it.isNotEmpty() },
                admitted = admitted,
                live = live,
                hostDisplayName = StatementCodec.textOrNull(fields[HOST_NAME_FIELD]) ?: return null,
                hostSessionId = StatementCodec.textOrNull(fields[HOST_SESSION_FIELD]) ?: return null,
            )
        }

        /** What stops [own], [admitted] and [live] from standing in one welcome, or `null` when nothing does. */
        private fun problemWith(own: Long, admitted: Long, live: List<LiveAdmission>): String? = when {
            own > admitted -> "the joiner's own admission $own is past the $admitted made"
            live.any { it.number == own } -> "the live list names the joiner's own admission $own"
            live.zipWithNext().any { (a, b) -> a.number >= b.number } -> "the live list is not strictly increasing"
            live.isNotEmpty() && live.last().number > admitted -> "the live list names ${live.last().number}, past the $admitted made"
            else -> null
        }
    }
}
