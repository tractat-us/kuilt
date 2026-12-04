package us.tractat.kuilt.identity

/**
 * A joiner's answer to a [Challenge]: "I hold this key, and I am asking to join this room, from this
 * host, right now." The joiner signs it with its own [DeviceKey], so a host that checks it with
 * [isSignedBy] knows the device asking is the device that holds that key.
 *
 * It binds everything a replay could vary: the room, the host's key and peer id, the joiner's own
 * peer id, the app's [deviceId], and the [hostNonce] from the challenge it answers. A proof captured
 * from one admission is therefore worth nothing in another room, to another host, or under another
 * nonce.
 *
 * Its [wire] form is the signed bytes themselves — the layout below, then the 64-byte signature —
 * and two proofs are equal when their wire bytes are. The arrays it hands out are copies.
 *
 * There are two [version]s, and [decode] reads both. Version 1 is what [sign] writes:
 *
 * ```
 * Layout tag "kuilt/admit-proof", version 1, seven fields in this order:
 *   room id (UTF-8) ‖ host key (33-byte compressed point) ‖ host peer id (UTF-8) ‖
 *   joiner peer id (UTF-8) ‖ device id (UTF-8, empty when absent) ‖ host nonce (16 bytes) ‖
 *   channel binding (reserved: always empty)
 * ```
 *
 * Version 2 is what [signV2] writes: version 1's seven fields, then the two personas, each the
 * 32-byte hash its [PersonaId] names, or empty when that end acts as its device.
 *
 * ```
 * Layout tag "kuilt/admit-proof", version 2, nine fields in this order:
 *   room id ‖ host key ‖ host peer id ‖ joiner peer id ‖ device id ‖ host nonce ‖
 *   channel binding (reserved: always empty) ‖ joiner persona ‖ host persona
 * ```
 *
 * Both personas are inside the signed bytes. The [joinerPersona] is the persona the joiner asks to
 * be admitted as, so nobody on the path can relabel the proof as another persona that also lists the
 * joiner's key. The [hostPersona] is the persona the joiner believes it is joining, as its verified
 * challenge named it: a host acting as another persona than the proof names refuses the proof, so a
 * thief holding the host's key cannot show the joiner one persona while the real host admits it as
 * another.
 *
 * The channel-binding field is reserved for a value tying the proof to the fabric connection it
 * travels on, such as the hash of a TLS-terminating host's certificate. Nothing fills it yet, so
 * [sign] writes it empty and [decode] refuses a proof where it is not. A binding would stop only an
 * active relay on a member's own link: it would not stop a bystander taking a partitioned member's
 * peer id under its own key, since that bystander binds its own link honestly.
 *
 * The proof does not carry the joiner's key: the host learns that from the joiner's Hello and checks
 * the proof under it with [isSignedBy]. Nor does it say whether that key is valid in
 * [joinerPersona]: that is the persona graph's question.
 */
@IdentityInternalApi
public class AdmissionProof internal constructor(
    /** The room the joiner asks to join. */
    public val roomId: String,
    /** The host's key, as the joiner's verified [Challenge] named it. */
    public val hostKey: DidKey,
    /** The host's peer id: the fabric sender of the challenge this answers. */
    public val hostPeerId: String,
    /** The joiner's own peer id. */
    public val joinerPeerId: String,
    /**
     * The app's own id for this device, or the empty string when the app supplied none. A proof that
     * names a [joinerPersona] carries that persona's id on this device instead, so one device signs a
     * different id under each persona.
     */
    public val deviceId: String,
    hostNonce: ByteArray,
    /**
     * The layout's version: `1` from [sign], `2` from [signV2]. Only a version-2 proof carries
     * [joinerPersona] and [hostPersona], so read this before taking a `null` in either to mean "none".
     */
    public val version: Int,
    /** The persona the joiner asks to be admitted as, or `null` when it joins as its device. Always `null` at version 1. */
    public val joinerPersona: PersonaId?,
    /**
     * The persona the host acts as, as the joiner's verified [Challenge] named it, or `null` when it
     * acts as its device. Always `null` at version 1.
     */
    public val hostPersona: PersonaId?,
    wire: ByteArray,
) {
    private val hostNonceBytes = hostNonce.copyOf()
    private val wireBytes = wire.copyOf()

    init {
        require(hostNonceBytes.size == Challenge.NONCE_SIZE) {
            "the host nonce is ${hostNonceBytes.size} bytes, not ${Challenge.NONCE_SIZE}"
        }
        require(version == VERSION_1 || version == VERSION_2) { "version $version is neither $VERSION_1 nor $VERSION_2" }
        require(version == VERSION_2 || (joinerPersona == null && hostPersona == null)) {
            "a version-1 proof carries no persona"
        }
    }

    /** The nonce from the challenge this proof answers: a copy. */
    public val hostNonce: ByteArray get() = hostNonceBytes.copyOf()

    /** The layout followed by the joiner's signature: what is sent. A copy. */
    public val wire: ByteArray get() = wireBytes.copyOf()

    /**
     * Whether the signature on [wire] is [joiner]'s over the layout. `false`, never a throw, for a
     * bad signature or a [joiner] key whose point is not on the curve.
     *
     * @throws IllegalStateException when this platform's cryptographic provider cannot run here.
     */
    public suspend fun isSignedBy(joiner: DidKey): Boolean = isSignedBy(joiner, KeyScheme.P256)

    /**
     * [isSignedBy], checked in [scheme] rather than always in [KeyScheme.P256]. A room passes its own
     * [DeviceKeyStore.keyScheme], so a room on the real scheme checks with ECDSA whatever was sent.
     */
    public suspend fun isSignedBy(joiner: DidKey, scheme: KeyScheme): Boolean = StatementCodec.isSignedBy(wireBytes, joiner, scheme)

    override fun equals(other: Any?): Boolean = other is AdmissionProof && wireBytes.contentEquals(other.wireBytes)

    override fun hashCode(): Int = wireBytes.contentHashCode()

    override fun toString(): String =
        "AdmissionProof(version=$version, roomId=$roomId, hostKey=${hostKey.value}, hostPersona=$hostPersona, " +
            "hostPeerId=$hostPeerId, joinerPeerId=$joinerPeerId, joinerPersona=$joinerPersona, deviceId=$deviceId)"

    public companion object {
        private const val TAG = "kuilt/admit-proof"
        private const val VERSION_1 = 1
        private const val VERSION_2 = 2
        private const val V1_FIELD_COUNT = 7
        private const val V2_FIELD_COUNT = 9
        private const val HOST_NONCE_FIELD = 5
        private const val CHANNEL_BINDING_FIELD = 6
        private const val JOINER_PERSONA_FIELD = 7
        private const val HOST_PERSONA_FIELD = 8

        /**
         * The version-1 proof [joiner] signs to answer a challenge from [hostKey] at [hostPeerId],
         * carrying that challenge's [hostNonce]. A `null` [deviceId] is written as the empty string,
         * so the two cannot be told apart afterwards.
         *
         * @throws IllegalArgumentException when [hostNonce] is not [Challenge.NONCE_SIZE] bytes, or
         *   a string's UTF-8 is longer than a layout field can carry (65 535 bytes), or a string
         *   holds an unpaired surrogate, which has no UTF-8 and would otherwise be signed as a replacement.
         * @throws IllegalStateException when [joiner] cannot sign here.
         */
        public suspend fun sign(
            joiner: DeviceKey,
            roomId: String,
            hostKey: DidKey,
            hostPeerId: String,
            joinerPeerId: String,
            deviceId: String?,
            hostNonce: ByteArray,
        ): AdmissionProof =
            signed(joiner, Layout.encode(TAG, VERSION_1, v1Fields(roomId, hostKey, hostPeerId, joinerPeerId, deviceId, hostNonce)))

        /**
         * The version-2 proof [joiner] signs to answer a challenge from [hostKey] at [hostPeerId]:
         * [sign]'s fields, plus the [joinerPersona] it asks to be admitted as (`null` when it joins as
         * its device) and the [hostPersona] the challenge named (`null` when the host acts as its
         * device), both inside the signed bytes.
         *
         * @throws IllegalArgumentException as [sign] does.
         * @throws IllegalStateException when [joiner] cannot sign here.
         */
        public suspend fun signV2(
            joiner: DeviceKey,
            joinerPersona: PersonaId?,
            roomId: String,
            hostKey: DidKey,
            hostPersona: PersonaId?,
            hostPeerId: String,
            joinerPeerId: String,
            deviceId: String?,
            hostNonce: ByteArray,
        ): AdmissionProof {
            val fields = v1Fields(roomId, hostKey, hostPeerId, joinerPeerId, deviceId, hostNonce) +
                listOf(StatementCodec.optionalPersona(joinerPersona), StatementCodec.optionalPersona(hostPersona))
            return signed(joiner, Layout.encode(TAG, VERSION_2, fields))
        }

        /**
         * The proof [wire] holds, or `null` when [wire] is not a version-1 or version-2
         * `kuilt/admit-proof` layout followed by 64 bytes. Checks the layout and every field's form —
         * the key's syntax, well-formed UTF-8, a [Challenge.NONCE_SIZE]-byte nonce, an empty channel
         * binding, and at version 2 two personas each empty or one hash — but not the signature: that
         * is [isSignedBy]. Never throws.
         */
        public fun decode(wire: ByteArray): AdmissionProof? {
            val (layout, _) = Layout.split(wire) ?: return null
            val v1 = Layout.decode(layout, TAG, VERSION_1, V1_FIELD_COUNT)
            val fields = v1 ?: Layout.decode(layout, TAG, VERSION_2, V2_FIELD_COUNT) ?: return null
            val (roomId, hostKey, hostPeerId, joinerPeerId, deviceId) = fields
            val hostNonce = fields[HOST_NONCE_FIELD]
            if (hostNonce.size != Challenge.NONCE_SIZE) return null
            if (fields[CHANNEL_BINDING_FIELD].isNotEmpty()) return null
            val joinerPersona: PersonaId?
            val hostPersona: PersonaId?
            if (v1 != null) {
                joinerPersona = null
                hostPersona = null
            } else {
                joinerPersona = (StatementCodec.optionalPersonaOrNull(fields[JOINER_PERSONA_FIELD]) ?: return null).value
                hostPersona = (StatementCodec.optionalPersonaOrNull(fields[HOST_PERSONA_FIELD]) ?: return null).value
            }
            return AdmissionProof(
                roomId = StatementCodec.textOrNull(roomId) ?: return null,
                hostKey = StatementCodec.keyOrNull(hostKey) ?: return null,
                hostPeerId = StatementCodec.textOrNull(hostPeerId) ?: return null,
                joinerPeerId = StatementCodec.textOrNull(joinerPeerId) ?: return null,
                deviceId = StatementCodec.textOrNull(deviceId) ?: return null,
                hostNonce = hostNonce,
                version = if (v1 != null) VERSION_1 else VERSION_2,
                joinerPersona = joinerPersona,
                hostPersona = hostPersona,
                wire = wire,
            )
        }

        private fun v1Fields(
            roomId: String,
            hostKey: DidKey,
            hostPeerId: String,
            joinerPeerId: String,
            deviceId: String?,
            hostNonce: ByteArray,
        ): List<ByteArray> {
            require(hostNonce.size == Challenge.NONCE_SIZE) {
                "the host nonce is ${hostNonce.size} bytes, not ${Challenge.NONCE_SIZE}"
            }
            return listOf(
                StatementCodec.text(roomId),
                StatementCodec.key(hostKey),
                StatementCodec.text(hostPeerId),
                StatementCodec.text(joinerPeerId),
                StatementCodec.text(deviceId.orEmpty()),
                hostNonce,
                NO_CHANNEL_BINDING,
            )
        }

        // Read back through decode, so a signed proof and a received one are built one way.
        private suspend fun signed(joiner: DeviceKey, layout: ByteArray): AdmissionProof =
            checkNotNull(decode(StatementCodec.signed(joiner, layout))) { "kuilt-identity: a proof just signed does not decode" }

        private val NO_CHANNEL_BINDING = ByteArray(0)
    }
}
