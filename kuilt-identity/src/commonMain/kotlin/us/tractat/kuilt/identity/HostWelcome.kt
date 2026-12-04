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
) {
    private val joinerNonceBytes = joinerNonce.copyOf()
    private val hostNonceBytes = hostNonce.copyOf()
    private val layoutBytes = layout.copyOf()
    private val wireBytes = wire.copyOf()

    init {
        require(joinerNonceBytes.size == Challenge.NONCE_SIZE) { "the joiner nonce is ${joinerNonceBytes.size} bytes, not ${Challenge.NONCE_SIZE}" }
        require(hostNonceBytes.size == Challenge.NONCE_SIZE) { "the host nonce is ${hostNonceBytes.size} bytes, not ${Challenge.NONCE_SIZE}" }
        require(signature.signer == hostKey) { "a welcome is signed by its host key ${hostKey.value}, not ${signature.signer.value}" }
    }

    /** The nonce of the joiner's Hello: a copy. */
    public val joinerNonce: ByteArray get() = joinerNonceBytes.copyOf()

    /** The nonce of the host's challenge: a copy. */
    public val hostNonce: ByteArray get() = hostNonceBytes.copyOf()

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
        "HostWelcome(roomId=$roomId, hostKey=${hostKey.value}, hostPersona=$hostPersona, joinerKey=${joinerKey.value}, joinerPersona=$joinerPersona)"

    public companion object {
        private const val TAG = "kuilt/welcome"
        private const val VERSION = 1
        private const val FIELD_COUNT = 7

        /**
         * The welcome [host] signs for the joiner whose key is [joinerKey], admitted as
         * [joinerPersona] (`null` for its device) to [roomId], in the exchange of the joiner's
         * [joinerNonce] and the host's [hostNonce]. [hostPersona] is the persona the host acts as,
         * `null` for its device. Its [hostKey] is [host]'s [DeviceKey.id].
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
        ): HostWelcome {
            require(joinerNonce.size == Challenge.NONCE_SIZE) { "the joiner nonce is ${joinerNonce.size} bytes, not ${Challenge.NONCE_SIZE}" }
            require(hostNonce.size == Challenge.NONCE_SIZE) { "the host nonce is ${hostNonce.size} bytes, not ${Challenge.NONCE_SIZE}" }
            val layout = Layout.encode(
                TAG,
                VERSION,
                listOf(
                    StatementCodec.text(roomId),
                    StatementCodec.key(host.id),
                    StatementCodec.key(joinerKey),
                    StatementCodec.optionalPersona(hostPersona),
                    StatementCodec.optionalPersona(joinerPersona),
                    joinerNonce,
                    hostNonce,
                ),
            )
            val raw = host.sign(layout)
            check(raw.size == Layout.SIGNATURE_SIZE) {
                "kuilt-identity: a DeviceKey returned a ${raw.size}-byte signature; raw r‖s for P-256 is ${Layout.SIGNATURE_SIZE}"
            }
            val wire = PersonaStatementCodec.wire(layout, listOf(StatementSignature(host.id, SignatureKind.P256, raw)))
            // Read back through decode, so a signed welcome and a received one are built one way.
            return checkNotNull(decode(wire)) { "kuilt-identity: a welcome just signed does not decode" }
        }

        /**
         * The welcome [wire] holds, or `null` when it is not a version-1 `kuilt/welcome` layout
         * followed by a signer list of exactly one well-formed signature by the host key the layout
         * names. Checks every field's form — well-formed UTF-8, both keys' syntax, each persona empty
         * or one hash, both nonces [Challenge.NONCE_SIZE] bytes — but not the signature: that is
         * [isSignedByHost]. Never throws.
         */
        public fun decode(wire: ByteArray): HostWelcome? {
            val end = Layout.prefixLength(wire, FIELD_COUNT) ?: return null
            val layout = wire.copyOfRange(0, end)
            val fields = Layout.decode(layout, TAG, VERSION, FIELD_COUNT) ?: return null
            val (roomId, hostKeyBytes, joinerKey, hostPersona, joinerPersona) = fields
            val joinerNonce = fields[JOINER_NONCE_FIELD]
            val hostNonce = fields[HOST_NONCE_FIELD]
            if (joinerNonce.size != Challenge.NONCE_SIZE || hostNonce.size != Challenge.NONCE_SIZE) return null
            val hostKey = StatementCodec.keyOrNull(hostKeyBytes) ?: return null
            // The signer list is a persona statement's, whose readers signal an unknown kind or key tag
            // by throwing; a welcome has no typed refusal (yet, A9), so either one is a refusal here.
            val signature = try {
                PersonaStatementCodec.signaturesOrNull(wire, end, proposer = hostKey)?.singleOrNull()
            } catch (_: UnsupportedAlgorithmException) {
                null
            } ?: return null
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
            )
        }

        private const val JOINER_NONCE_FIELD = 5
        private const val HOST_NONCE_FIELD = 6
    }
}
