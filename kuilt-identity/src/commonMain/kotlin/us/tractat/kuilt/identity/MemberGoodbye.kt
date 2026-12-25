package us.tractat.kuilt.identity

/**
 * A member's signed word that it is leaving its host's room (#4426). The host tells every other member that
 * it left, over the host's own signature, so it must not take the word of anyone who can write the member's
 * peer id.
 *
 * It names the [admission] it gives up, and the [joinerNonce] of the last Hello the member said. The nonce
 * is there because a device keeps its peer id, and so its admission: one that leaves and returns before
 * the host has heard is given the same seat, and a goodbye held back on the way would otherwise end it.
 * A joiner that leaves before its Welcome tells it which admission it has names none, and the nonce says
 * which exchange it gives up.
 *
 * Its [wire] form is the layout below, then a signer list of one, as a [HostWelcomeV3]'s is. The signer
 * must be [memberKey].
 *
 * ```
 * Layout tag "kuilt/goodbye", version 1, six fields in this order:
 *   room id (UTF-8) ‖ host key (33-byte compressed point) ‖ member key (33-byte compressed point) ‖
 *   joiner nonce (16 bytes) ‖ run (16 bytes, or empty) ‖ admission (8 bytes, from 1, or empty)
 *     run and admission are both empty when the member knows no admission, and neither is otherwise
 * then the signer list.
 * ```
 *
 * Nothing sends one yet: it is part of the wire change for #4425 and #4426.
 *
 * [decode] reads the form only; [isSignedByMember] checks the signature. Neither says whether [memberKey]
 * holds that seat: that is the host's to check, against the key it seated.
 */
@IdentityInternalApi
public class MemberGoodbye private constructor(
    private val signed: SoleSigned,
    /** The room it leaves. */
    public val roomId: String,
    /** The key of the host it says so to. */
    public val hostKey: DidKey,
    /** The admission it gives up, or `null` when it leaves before it was told of one. */
    public val admission: AdmissionId?,
    joinerNonce: ByteArray,
) {
    private val nonceBytes = joinerNonce.copyOf()

    /** The key the member signed this with. */
    public val memberKey: DidKey get() = signed.signature.signer

    /** The nonce of the last Hello the member said: a copy. */
    public val joinerNonce: ByteArray get() = nonceBytes.copyOf()

    /** The layout followed by the signer list: what is sent. A copy. */
    public val wire: ByteArray get() = signed.wire

    /**
     * Whether the signature is [memberKey]'s over the layout, checked in [scheme]. `false`, never a
     * throw, for a bad one, a [memberKey] whose point is not on the curve, or a signature of a kind no
     * device signs with.
     *
     * @throws IllegalStateException when [scheme] cannot run on this platform at all.
     */
    public suspend fun isSignedByMember(scheme: KeyScheme): Boolean = signed.isSigned(scheme)

    override fun equals(other: Any?): Boolean = other is MemberGoodbye && signed == other.signed

    override fun hashCode(): Int = signed.hashCode()

    override fun toString(): String =
        "MemberGoodbye(roomId=$roomId, hostKey=${hostKey.value}, memberKey=${memberKey.value}, admission=$admission)"

    public companion object {
        private const val ROOM_FIELD = 0
        private const val HOST_KEY_FIELD = 1
        private const val MEMBER_KEY_FIELD = 2
        private const val NONCE_FIELD = 3
        private const val RUN_FIELD = 4
        private const val ADMISSION_FIELD = 5
        private val FORM = SoleSigned.Form("kuilt/goodbye", version = 1, fieldCount = 6, signerField = MEMBER_KEY_FIELD)

        /**
         * The goodbye [member] signs to the host whose key is [hostKey] in [roomId], giving up
         * [admission] (`null` when it was told of none), after the exchange its [joinerNonce] opened.
         *
         * @throws IllegalArgumentException when [joinerNonce] is not [Challenge.NONCE_SIZE] bytes, or
         *   [roomId] cannot be signed (an unpaired surrogate, or longer than a layout field).
         * @throws IllegalStateException when [member] cannot sign here, or returns a signature that is not
         *   64 bytes.
         */
        public suspend fun sign(
            member: DeviceKey,
            roomId: String,
            hostKey: DidKey,
            joinerNonce: ByteArray,
            admission: AdmissionId?,
        ): MemberGoodbye {
            require(joinerNonce.size == Challenge.NONCE_SIZE) { "the joiner nonce is ${joinerNonce.size} bytes, not ${Challenge.NONCE_SIZE}" }
            val fields = listOf(
                StatementCodec.text(roomId),
                StatementCodec.key(hostKey),
                StatementCodec.key(member.id),
                joinerNonce,
                admission?.run?.bytes ?: ByteArray(0),
                admission?.let { StatementCodec.int64(it.number) } ?: ByteArray(0),
            )
            return checkNotNull(of(FORM.sign(member, fields))) { "kuilt-identity: a goodbye just signed does not decode" }
        }

        /**
         * The goodbye [wire] holds, or `null` when it is not exactly what [sign] writes: this tag and
         * version, every field in its form, a run and an admission or neither, and one well-formed
         * signature by the member key the layout names. Does not check the signature: that is
         * [isSignedByMember]. Never throws.
         */
        public fun decode(wire: ByteArray): MemberGoodbye? = FORM.readOrNull(wire)?.let(::of)

        private fun of(signed: SoleSigned): MemberGoodbye? {
            val fields = signed.fields
            val nonce = fields[NONCE_FIELD]
            if (nonce.size != Challenge.NONCE_SIZE) return null
            val namesNone = fields[RUN_FIELD].isEmpty() && fields[ADMISSION_FIELD].isEmpty()
            return MemberGoodbye(
                signed = signed,
                roomId = StatementCodec.textOrNull(fields[ROOM_FIELD]) ?: return null,
                hostKey = StatementCodec.keyOrNull(fields[HOST_KEY_FIELD]) ?: return null,
                admission = if (namesNone) null else AdmissionId.ofOrNull(fields[RUN_FIELD], fields[ADMISSION_FIELD]) ?: return null,
                joinerNonce = nonce,
            )
        }
    }
}
