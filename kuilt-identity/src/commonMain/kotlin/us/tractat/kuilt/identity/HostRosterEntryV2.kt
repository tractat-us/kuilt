package us.tractat.kuilt.identity

/**
 * A host's signed word that a member is in its room, as [HostRosterEntry] is, and which [admission] seated
 * it (#4425). A [HostRosterEntry] names no admission, so one signed while a member was seated can be shown
 * again after it has left, and brings it back. This one names the admission, so a member can tell it from
 * the one now.
 *
 * It also signs [actingFor], the person the member acts for, so nobody on the path can strip that by
 * itself. A version-1 entry says nothing of it, so a member that reads this one reads no version 1.
 *
 * Its [wire] form is the layout below, then a signer list of one, as a [HostWelcomeV3]'s is. The signer
 * must be [hostKey].
 *
 * ```
 * Layout tag "kuilt/roster-entry", version 2, thirteen fields in this order:
 *   the ten of version 1, as [HostRosterEntry] gives them ‖
 *   run (16 bytes) ‖ admission (8 bytes, from 1) ‖
 *   acting for (the 32-byte hash its PersonaId names; empty when the member acts for nobody)
 * then the signer list.
 * ```
 *
 * Nothing sends one yet: it is part of the wire change for #4425 and #4426, which takes its place beside
 * the version-1 entry that protocol 19 sends.
 *
 * [decode] reads the form only; [isSignedByHost] checks the signature. Neither says whether [hostKey] is
 * the host of the room a member is in: that is the member's to check, against the key its host proved.
 */
@IdentityInternalApi
public class HostRosterEntryV2 private constructor(
    private val signed: SoleSigned,
    /** The room the member is in: the one the host's challenge named. */
    public val roomId: String,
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
    /** The admission that seated the member. */
    public val admission: AdmissionId,
    /** The persona the host found the member to act for, or `null` when it acts for nobody. */
    public val actingFor: PersonaId?,
) {
    /** The key the host signed this with. */
    public val hostKey: DidKey get() = signed.signature.signer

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

    override fun equals(other: Any?): Boolean = other is HostRosterEntryV2 && signed == other.signed

    override fun hashCode(): Int = signed.hashCode()

    override fun toString(): String =
        "HostRosterEntryV2(roomId=$roomId, hostKey=${hostKey.value}, peerId=$peerId, memberKey=${memberKey.value}, " +
            "memberPersona=$memberPersona, displayName=$displayName, sessionId=$sessionId, deviceId=$deviceId, " +
            "returning=$returning, previousPeerId=$previousPeerId, admission=$admission, actingFor=$actingFor)"

    public companion object {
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
        private const val RUN_FIELD = 10
        private const val ADMISSION_FIELD = 11
        private const val ACTING_FOR_FIELD = 12
        private val FORM = SoleSigned.Form("kuilt/roster-entry", version = 2, fieldCount = 13, signerField = HOST_KEY_FIELD)

        private const val RETURNING: Byte = 0x01

        /**
         * The roster entry [host] signs for the member [admission] seated in [roomId] under [peerId],
         * whose key is [memberKey], admitted as [memberPersona] (`null` for its device) with
         * [displayName], [sessionId] and [deviceId] (`null` for none), and acting for [actingFor] (`null`
         * for nobody). [returning] marks a device let back in on its pass, and [previousPeerId] the id it
         * last held (`null` for none).
         *
         * @throws IllegalArgumentException when [previousPeerId] is given for a member not [returning],
         *   or a text field cannot be signed (an unpaired surrogate, or longer than a layout field).
         * @throws IllegalStateException when [host] cannot sign here, or returns a signature that is not
         *   64 bytes.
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
            admission: AdmissionId,
            actingFor: PersonaId?,
        ): HostRosterEntryV2 {
            require(previousPeerId == null || returning) { "only a returning member names a previous peer id" }
            val fields = listOf(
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
                admission.run.bytes,
                StatementCodec.int64(admission.number),
                StatementCodec.optionalPersona(actingFor),
            )
            return checkNotNull(of(FORM.sign(host, fields))) { "kuilt-identity: a roster entry just signed does not decode" }
        }

        /**
         * The roster entry [wire] holds, or `null` when it is not exactly what [sign] writes: this tag and
         * version, every field in its form, no previous peer id unless returning, and one well-formed
         * signature by the host key the layout names. A version-1 entry is `null` like any other
         * unreadable one. Does not check the signature: that is [isSignedByHost]. Never throws.
         */
        public fun decode(wire: ByteArray): HostRosterEntryV2? = FORM.readOrNull(wire)?.let(::of)

        private fun of(signed: SoleSigned): HostRosterEntryV2? {
            val fields = signed.fields
            val returning = when {
                fields[RETURNING_FIELD].isEmpty() -> false
                fields[RETURNING_FIELD].singleOrNull() == RETURNING -> true
                else -> return null
            }
            val previousPeerId = (StatementCodec.optionalTextOrNull(fields[PREVIOUS_PEER_FIELD]) ?: return null).value
            if (previousPeerId != null && !returning) return null
            return HostRosterEntryV2(
                signed = signed,
                roomId = StatementCodec.textOrNull(fields[ROOM_FIELD]) ?: return null,
                peerId = StatementCodec.textOrNull(fields[PEER_FIELD]) ?: return null,
                memberKey = StatementCodec.keyOrNull(fields[MEMBER_KEY_FIELD]) ?: return null,
                memberPersona = (StatementCodec.optionalPersonaOrNull(fields[PERSONA_FIELD]) ?: return null).value,
                displayName = StatementCodec.textOrNull(fields[DISPLAY_NAME_FIELD]) ?: return null,
                sessionId = StatementCodec.textOrNull(fields[SESSION_FIELD]) ?: return null,
                deviceId = (StatementCodec.optionalTextOrNull(fields[DEVICE_FIELD]) ?: return null).value,
                returning = returning,
                previousPeerId = previousPeerId,
                admission = AdmissionId.ofOrNull(fields[RUN_FIELD], fields[ADMISSION_FIELD]) ?: return null,
                actingFor = (StatementCodec.optionalPersonaOrNull(fields[ACTING_FOR_FIELD]) ?: return null).value,
            )
        }
    }
}
