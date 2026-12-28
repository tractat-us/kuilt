package us.tractat.kuilt.identity

/**
 * A host's answer to a device asking to join: "prove you hold your key, and here is proof that I
 * hold mine." The host signs it, so the joiner learns the host's key from the host itself, and the
 * fresh [hostNonce] it carries is what the joiner's [AdmissionProof] must sign over.
 *
 * It names the room, both ends by their peer ids, and both nonces: the [joinerNonce] the joiner sent
 * in its Hello, so the joiner knows this challenge answers its own Hello and is not a replay, and the
 * [hostNonce] the host chose, so the proof answering it is good only once.
 *
 * Its [wire] form is the signed bytes themselves — the layout below, then the 64-byte signature —
 * and two challenges are equal when their wire bytes are. The arrays it hands out are copies.
 *
 * [signV3] writes it, and [decode] reads it, as version 3:
 *
 * ```
 * Layout tag "kuilt/challenge", version 3, ten fields in this order:
 *   host key (33-byte compressed point) ‖ room id (UTF-8) ‖ host peer id (UTF-8) ‖
 *   joiner peer id (UTF-8) ‖ joiner nonce (16 bytes) ‖ host nonce (16 bytes) ‖
 *   host persona (the 32-byte hash its PersonaId names; empty when the host acts as its device) ‖
 *   target room (empty for none; else 0x01, then the UTF-8 of the room the Hello asked for) ‖
 *   joiner versions ‖ host versions (each 8 bytes: the oldest, then the newest, as big-endian int32)
 * ```
 *
 * Version 1 was the first six fields alone, and signed no host persona and no target (ProVerif finding
 * F4). Version 2 was the first eight, and signed no versions (#4572). This build neither writes nor reads
 * them, so a joiner cannot be drawn into answering a challenge that leaves one of those out.
 *
 * The [hostPersona] is signed, not carried beside the signature, so nobody on the path can swap it
 * for a persona of their own that also lists the host's key. The [targetRoom] echoes the room the
 * joiner's Hello asked for, once the host has checked it against its own room, so a joiner that
 * compares it with its own Hello learns whether the host saw the target it sent and serves that room:
 * the Hello is unsigned, and a target rewritten on the way would otherwise go unseen.
 *
 * The [joinerVersions] echo the range the joiner's Hello stated, as the host heard it, for the same reason.
 * A joiner answers only a challenge that repeats its own, and its proof signs the [hostNonce] beside them,
 * so neither end takes a range that was changed on the way for the other's. The [hostVersions] turn nothing on:
 * they tell the joiner what this host knows. They are worth as much as the [hostKey], which anybody can put here on a
 * first join. So read them only once the `Welcome` over this same challenge has been checked.
 *
 * [decode] reads the layout only; it does not check the signature. [isSignedByHost] does that, under
 * the [hostKey] the challenge itself names — which proves the challenge came from whoever holds that
 * key, not that the key belongs to anyone in particular, nor that it is valid in [hostPersona]: that
 * is the persona graph's question.
 */
@IdentityInternalApi
public class Challenge internal constructor(
    /** The key the host signed this with, and claims as its own. */
    public val hostKey: DidKey,
    /** The room the joiner is being admitted to. */
    public val roomId: String,
    /** The host's peer id on the fabric. */
    public val hostPeerId: String,
    /** The joiner's peer id: the fabric sender of the Hello this answers. */
    public val joinerPeerId: String,
    joinerNonce: ByteArray,
    hostNonce: ByteArray,
    /** The persona the host acts as, or `null` when it acts as its device. */
    public val hostPersona: PersonaId?,
    /**
     * The target room the joiner's Hello named, echoed by a host whose own room it is, or `null` when
     * it named none or the host has no room to check it against.
     */
    public val targetRoom: String?,
    /** The versions the joiner's Hello said it speaks, as the host heard them. */
    public val joinerVersions: VersionRange,
    /** The versions the host speaks. */
    public val hostVersions: VersionRange,
    wire: ByteArray,
) {
    private val joinerNonceBytes = joinerNonce.copyOf()
    private val hostNonceBytes = hostNonce.copyOf()
    private val wireBytes = wire.copyOf()

    init {
        require(joinerNonceBytes.size == NONCE_SIZE) { "the joiner nonce is ${joinerNonceBytes.size} bytes, not $NONCE_SIZE" }
        require(hostNonceBytes.size == NONCE_SIZE) { "the host nonce is ${hostNonceBytes.size} bytes, not $NONCE_SIZE" }
    }

    /**
     * The layout's version: always `3`, the only one this build writes or reads. A constant rather
     * than a constructor parameter, so no instance can claim another (personas Task 10.1).
     */
    public val version: Int get() = VERSION_3

    /** The nonce the joiner sent in its Hello, echoed back: a copy. */
    public val joinerNonce: ByteArray get() = joinerNonceBytes.copyOf()

    /** The nonce the host chose for this challenge, which the joiner's proof signs: a copy. */
    public val hostNonce: ByteArray get() = hostNonceBytes.copyOf()

    /** The layout followed by the host's signature: what is sent. A copy. */
    public val wire: ByteArray get() = wireBytes.copyOf()

    /**
     * Whether the signature on [wire] is [hostKey]'s over the layout. `false`, never a throw, for a
     * bad signature or a [hostKey] whose point is not on the curve.
     *
     * @throws IllegalStateException when this platform's cryptographic provider cannot run here.
     */
    public suspend fun isSignedByHost(): Boolean = isSignedByHost(KeyScheme.P256)

    /**
     * [isSignedByHost], checked in [scheme] rather than always in [KeyScheme.P256]. A room passes its
     * own [DeviceKeyStore.keyScheme], so a room on the real scheme checks with ECDSA whatever was sent.
     */
    public suspend fun isSignedByHost(scheme: KeyScheme): Boolean = StatementCodec.isSignedBy(wireBytes, hostKey, scheme)

    override fun equals(other: Any?): Boolean = other is Challenge && wireBytes.contentEquals(other.wireBytes)

    override fun hashCode(): Int = wireBytes.contentHashCode()

    /** Says whether [targetRoom] is set, never what it is: it is the room key, on kuilt-nw the TLS bearer secret (#4122). */
    override fun toString(): String =
        "Challenge(version=$version, hostKey=${hostKey.value}, hostPersona=$hostPersona, roomId=$roomId, " +
            "targetRoom=${if (targetRoom == null) "null" else "<redacted>"}, hostPeerId=$hostPeerId, joinerPeerId=$joinerPeerId, " +
            "joinerVersions=$joinerVersions, hostVersions=$hostVersions)"

    public companion object {
        /** The width of both nonces, in bytes. */
        public const val NONCE_SIZE: Int = 16

        private const val TAG = "kuilt/challenge"
        private const val VERSION_3 = 3
        private const val V3_FIELD_COUNT = 10
        private const val HOST_NONCE_FIELD = 5
        private const val HOST_PERSONA_FIELD = 6
        private const val TARGET_ROOM_FIELD = 7
        private const val JOINER_VERSIONS_FIELD = 8
        private const val HOST_VERSIONS_FIELD = 9

        /**
         * The version-3 challenge [host] signs for the joiner [joinerPeerId], answering the
         * [joinerNonce] it sent with a fresh [hostNonce], naming this room ([roomId]) and both ends by
         * their peer ids, plus the [hostPersona] the host acts as (`null` when it acts as its device)
         * and the [targetRoom] the joiner's Hello named, once the host has checked it against its own room (`null` when it named none, or
         * the host has no room), and the [joinerVersions] that Hello stated beside the [hostVersions] this
         * host speaks, all inside the signed bytes. The target comes from the
         * joiner's unsigned Hello, so it is taken as an [EchoedTarget], already checked: a host
         * refuses a Hello whose target [EchoedTarget.ofOrNull] refuses, and nothing about the target
         * can make this throw.
         *
         * @throws IllegalArgumentException when a nonce is not [NONCE_SIZE] bytes, or a string's
         *   UTF-8 is longer than a layout field can carry (65 535 bytes), or a string holds an
         *   unpaired surrogate, which has no UTF-8 and would otherwise be signed as a replacement.
         * @throws IllegalStateException when [host] cannot sign here.
         */
        public suspend fun signV3(
            host: DeviceKey,
            hostPersona: PersonaId?,
            roomId: String,
            targetRoom: EchoedTarget?,
            joinerVersions: VersionRange,
            hostVersions: VersionRange,
            hostPeerId: String,
            joinerPeerId: String,
            joinerNonce: ByteArray,
            hostNonce: ByteArray,
        ): Challenge {
            val fields = commonFields(host, roomId, hostPeerId, joinerPeerId, joinerNonce, hostNonce) +
                listOf(
                    StatementCodec.optionalPersona(hostPersona),
                    StatementCodec.optionalText(targetRoom?.value),
                    StatementCodec.versions(joinerVersions),
                    StatementCodec.versions(hostVersions),
                )
            return signed(host, Layout.encode(TAG, VERSION_3, fields))
        }

        /**
         * The challenge [wire] holds, or `null` when [wire] is not a version-3 `kuilt/challenge`
         * layout followed by 64 bytes: a challenge of an earlier version is `null` too. Checks the layout and every
         * field's form — the key's syntax, well-formed UTF-8, both nonces [NONCE_SIZE] bytes, a host
         * persona that is empty or one hash, a target room that is empty or marked, and two version ranges
         * that are not upside down — but not the signature: that is [isSignedByHost]. Never throws.
         */
        public fun decode(wire: ByteArray): Challenge? {
            val (layout, _) = Layout.split(wire) ?: return null
            val fields = Layout.decode(layout, TAG, VERSION_3, V3_FIELD_COUNT) ?: return null
            val (hostKey, roomId, hostPeerId, joinerPeerId, joinerNonce) = fields
            val hostNonce = fields[HOST_NONCE_FIELD]
            if (joinerNonce.size != NONCE_SIZE || hostNonce.size != NONCE_SIZE) return null
            val hostPersona = (StatementCodec.optionalPersonaOrNull(fields[HOST_PERSONA_FIELD]) ?: return null).value
            val targetRoom = (StatementCodec.optionalTextOrNull(fields[TARGET_ROOM_FIELD]) ?: return null).value
            return Challenge(
                hostKey = StatementCodec.keyOrNull(hostKey) ?: return null,
                roomId = StatementCodec.textOrNull(roomId) ?: return null,
                hostPeerId = StatementCodec.textOrNull(hostPeerId) ?: return null,
                joinerPeerId = StatementCodec.textOrNull(joinerPeerId) ?: return null,
                joinerNonce = joinerNonce,
                hostNonce = hostNonce,
                hostPersona = hostPersona,
                targetRoom = targetRoom,
                joinerVersions = StatementCodec.versionsOrNull(fields[JOINER_VERSIONS_FIELD]) ?: return null,
                hostVersions = StatementCodec.versionsOrNull(fields[HOST_VERSIONS_FIELD]) ?: return null,
                wire = wire,
            )
        }

        /** The six fields the challenge opens with: the host key, the room, both peer ids and both nonces. */
        private fun commonFields(
            host: DeviceKey,
            roomId: String,
            hostPeerId: String,
            joinerPeerId: String,
            joinerNonce: ByteArray,
            hostNonce: ByteArray,
        ): List<ByteArray> {
            require(joinerNonce.size == NONCE_SIZE) { "the joiner nonce is ${joinerNonce.size} bytes, not $NONCE_SIZE" }
            require(hostNonce.size == NONCE_SIZE) { "the host nonce is ${hostNonce.size} bytes, not $NONCE_SIZE" }
            return listOf(
                StatementCodec.key(host.id),
                StatementCodec.text(roomId),
                StatementCodec.text(hostPeerId),
                StatementCodec.text(joinerPeerId),
                joinerNonce,
                hostNonce,
            )
        }

        // Read back through decode, so a signed challenge and a received one are built one way.
        private suspend fun signed(host: DeviceKey, layout: ByteArray): Challenge =
            checkNotNull(decode(StatementCodec.signed(host, layout))) { "kuilt-identity: a challenge just signed does not decode" }
    }
}
