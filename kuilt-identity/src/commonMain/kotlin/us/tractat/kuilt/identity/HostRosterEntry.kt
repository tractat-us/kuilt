package us.tractat.kuilt.identity

/**
 * A host's signed word that a member is in its room: "I, this host key, seated the member with this
 * key, as this persona, under this peer id, in this room, and named it so." Every other member checks
 * it before it adds the entry to its roster, so a roster entry forged by anyone who can put a frame
 * on a member's link proves nothing (#4123).
 *
 * It is the roster's half of what [HostWelcome] is for the joiner. A [HostWelcome] tells one joiner
 * it was admitted, and is bound to that joiner's exchange by both nonces. This tells every other
 * member who was admitted, and names no exchange: the members never saw one. Its own tag keeps the
 * two apart, so a joiner's signed welcome cannot be shown to a member as a roster entry, nor the
 * reverse.
 *
 * It signs every field a member writes into its roster entry: the peer id, the key, the persona,
 * the identity the member was admitted with, and, for a device let back in on its pass, that it is
 * returning and the peer id it last held. So nobody on the path can move a real entry to another peer
 * id, swap its key, persona or name, or mark a stranger as a returning device.
 *
 * It names no time and no nonce, so it does not say *when*: an entry recorded while a member was
 * seated can be shown again after it has left. What a replay can add is a member the host really
 * seated in this room, with the identity it really had.
 *
 * Its [wire] form is the layout below, then a signer list in the shape a [PersonaStatement] carries,
 * as a [HostWelcome]'s is: a `u16` count, which is always one here, then the signer's 33-byte point,
 * a kind byte and a `u16`-length-prefixed value. The signer must be [hostKey].
 *
 * ```
 * Layout tag "kuilt/roster-entry", version 1, ten fields in this order:
 *   room id (UTF-8) ‖ host key (33-byte compressed point) ‖ peer id (UTF-8) ‖
 *   member key (33-byte compressed point) ‖
 *   member persona (the 32-byte hash its PersonaId names; empty when admitted as its device) ‖
 *   display name (UTF-8) ‖ session id (UTF-8) ‖ device id (empty, or 0x01 then UTF-8) ‖
 *   returning (empty, or the one byte 0x01 for a device let back in on its pass) ‖
 *   previous peer id (empty, or 0x01 then UTF-8; only when returning)
 * then the signer list.
 * ```
 *
 * [decode] reads the layout and the signer list only; [isSignedByHost] checks the signature. Neither
 * says whether [hostKey] is the host of the room a member is in: that is the member's to check,
 * against the key its host's challenge proved.
 */
@IdentityInternalApi
public class HostRosterEntry internal constructor(
    /** The room the member is in: the one the host's challenge named. */
    public val roomId: String,
    /** The key the host signed this with. */
    public val hostKey: DidKey,
    /** The peer id the host seated the member under. */
    public val peerId: String,
    /** The key the member proved when the host admitted it. */
    public val memberKey: DidKey,
    /** The persona the member was admitted as, or `null` when it was admitted as its device. */
    public val memberPersona: PersonaId?,
    /** The display name the member was admitted with. */
    public val displayName: String,
    /** The session id the member was admitted with. */
    public val sessionId: String,
    /** The app's device id the member was admitted with, or `null` when it named none. */
    public val deviceId: String?,
    /** Whether the member is a device let back in on its pass. */
    public val returning: Boolean,
    /** The peer id a returning member last held, or `null` when the host names none. */
    public val previousPeerId: String?,
    /** The host's signature: by [hostKey], in its kind. */
    public val signature: StatementSignature,
    layout: ByteArray,
    wire: ByteArray,
) {
    private val layoutBytes = layout.copyOf()
    private val wireBytes = wire.copyOf()

    init {
        require(signature.signer == hostKey) { "a roster entry is signed by its host key ${hostKey.value}, not ${signature.signer.value}" }
        require(previousPeerId == null || returning) { "only a returning member names a previous peer id" }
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
        // A passkey recovers a persona; it never hosts a room, so its assertion seats nobody.
        is ParsedSignature.Assertion -> false
    }

    override fun equals(other: Any?): Boolean = other is HostRosterEntry && wireBytes.contentEquals(other.wireBytes)

    override fun hashCode(): Int = wireBytes.contentHashCode()

    override fun toString(): String =
        "HostRosterEntry(roomId=$roomId, hostKey=${hostKey.value}, peerId=$peerId, memberKey=${memberKey.value}, " +
            "memberPersona=$memberPersona, displayName=$displayName, sessionId=$sessionId, deviceId=$deviceId, " +
            "returning=$returning, previousPeerId=$previousPeerId)"

    public companion object {
        private const val TAG = "kuilt/roster-entry"
        private const val VERSION = 1
        private const val FIELD_COUNT = 10
        private const val RETURNING: Byte = 0x01

        /**
         * The roster entry [host] signs for the member it seated in [roomId] under [peerId], whose key
         * is [memberKey], admitted as [memberPersona] (`null` for its device) with [displayName],
         * [sessionId] and [deviceId] (`null` for none). [returning] marks a device let back in on its
         * pass, and [previousPeerId] the id it last held (`null` for none). Its [hostKey] is [host]'s
         * [DeviceKey.id].
         *
         * @throws IllegalArgumentException when [previousPeerId] is given for a member not [returning],
         *   or a text field cannot be signed (an unpaired surrogate, or longer than a layout field).
         * @throws IllegalStateException when [host] cannot sign here, or returns a signature that is
         *   not 64 bytes.
         */
        public suspend fun sign(
            host: DeviceKey,
            roomId: String,
            peerId: String,
            memberKey: DidKey,
            memberPersona: PersonaId?,
            displayName: String,
            sessionId: String,
            deviceId: String?,
            returning: Boolean,
            previousPeerId: String?,
        ): HostRosterEntry {
            require(previousPeerId == null || returning) { "only a returning member names a previous peer id" }
            val layout = Layout.encode(
                TAG,
                VERSION,
                listOf(
                    StatementCodec.text(roomId),
                    StatementCodec.key(host.id),
                    StatementCodec.text(peerId),
                    StatementCodec.key(memberKey),
                    StatementCodec.optionalPersona(memberPersona),
                    StatementCodec.text(displayName),
                    StatementCodec.text(sessionId),
                    StatementCodec.optionalText(deviceId),
                    if (returning) byteArrayOf(RETURNING) else ByteArray(0),
                    StatementCodec.optionalText(previousPeerId),
                ),
            )
            val raw = host.sign(layout)
            check(raw.size == Layout.SIGNATURE_SIZE) {
                "kuilt-identity: a DeviceKey returned a ${raw.size}-byte signature; raw r‖s for P-256 is ${Layout.SIGNATURE_SIZE}"
            }
            val wire = PersonaStatementCodec.wire(layout, listOf(StatementSignature(host.id, SignatureKind.P256, raw)))
            // Read back through decode, so a signed entry and a received one are built one way.
            return checkNotNull(decode(wire)) { "kuilt-identity: a roster entry just signed does not decode" }
        }

        /**
         * The roster entry [wire] holds, or `null` when it is not a version-1 `kuilt/roster-entry`
         * layout followed by a signer list of exactly one well-formed signature by the host key the
         * layout names. Checks every field's form — well-formed UTF-8, both keys' syntax, the persona
         * empty or one hash, the device id and previous peer id empty or present, the returning field
         * empty or `0x01`, and no previous peer id unless returning — but not the signature: that is
         * [isSignedByHost]. Never throws.
         */
        public fun decode(wire: ByteArray): HostRosterEntry? {
            val end = Layout.prefixLength(wire, FIELD_COUNT) ?: return null
            val layout = wire.copyOfRange(0, end)
            val fields = Layout.decode(layout, TAG, VERSION, FIELD_COUNT) ?: return null
            val returningField = fields[RETURNING_FIELD]
            val returning = when {
                returningField.isEmpty() -> false
                returningField.size == 1 && returningField[0] == RETURNING -> true
                else -> return null
            }
            val previousPeerId = (StatementCodec.optionalTextOrNull(fields[PREVIOUS_PEER_FIELD]) ?: return null).value
            if (previousPeerId != null && !returning) return null
            val hostKey = StatementCodec.keyOrNull(fields[HOST_KEY_FIELD]) ?: return null
            // The signer list is a persona statement's, read totally: an entry has no typed refusal,
            // so an unknown kind or key tag is a refusal here like any other.
            val signature = PersonaStatementCodec.readTotally {
                PersonaStatementCodec.signaturesOrNull(wire, end, proposer = hostKey)?.singleOrNull()
            }.orNull() ?: return null
            return HostRosterEntry(
                roomId = StatementCodec.textOrNull(fields[ROOM_FIELD]) ?: return null,
                hostKey = hostKey,
                peerId = StatementCodec.textOrNull(fields[PEER_FIELD]) ?: return null,
                memberKey = StatementCodec.keyOrNull(fields[MEMBER_KEY_FIELD]) ?: return null,
                memberPersona = (StatementCodec.optionalPersonaOrNull(fields[PERSONA_FIELD]) ?: return null).value,
                displayName = StatementCodec.textOrNull(fields[DISPLAY_NAME_FIELD]) ?: return null,
                sessionId = StatementCodec.textOrNull(fields[SESSION_FIELD]) ?: return null,
                deviceId = (StatementCodec.optionalTextOrNull(fields[DEVICE_FIELD]) ?: return null).value,
                returning = returning,
                previousPeerId = previousPeerId,
                signature = signature,
                layout = layout,
                wire = wire,
            )
        }

        private const val ROOM_FIELD = 0
        private const val HOST_KEY_FIELD = 1
        private const val PEER_FIELD = 2
        private const val MEMBER_KEY_FIELD = 3
        private const val PERSONA_FIELD = 4
        private const val DISPLAY_NAME_FIELD = 5
        private const val SESSION_FIELD = 6
        private const val DEVICE_FIELD = 7
        private const val RETURNING_FIELD = 8
        private const val PREVIOUS_PEER_FIELD = 9
    }
}
