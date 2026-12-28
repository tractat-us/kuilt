package us.tractat.kuilt.session.admit

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import us.tractat.kuilt.core.BoundedCbor
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.identity.DeviceProofGate
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.IdentityInternalApi
import us.tractat.kuilt.identity.PublishedRevocations
import us.tractat.kuilt.identity.VersionRange
import us.tractat.kuilt.session.RoomFramePrefix
import us.tractat.kuilt.session.partition.RoomId
import us.tractat.kuilt.identity.Challenge as ChallengeStatement

/**
 * Wire messages that implement the admit/identify handshake.
 *
 * Framing: each [AdmitMessage] is CBOR-encoded and sent as a [us.tractat.kuilt.core.Swatch]
 * payload. The receiver detects admit frames by a discriminator prefix tag ([PREFIX_BYTE])
 * that application frames must not start with — this avoids a separate channel or
 * wrapper envelope.
 *
 * Handshake flow, in its first form:
 * ```
 * Joiner → Host : Hello(identity)
 * Host   → Joiner : Welcome(assignedId, identity)
 * Host   → all others : Welcome(assignedId, identity)   [roster broadcast]
 * ```
 * If the host refuses the joiner (a version it cannot admit, a room it does not serve, a proof that
 * fails, another device's key on a connected member's id):
 * ```
 * Host → Joiner : Reject(reason, code)
 * ```
 * The host-side runs this passively for incoming [Hello]s. The joiner
 * sends [Hello] immediately upon transport connection and waits for [Welcome] or [Reject].
 *
 * Since protocol v3 (#3210) every [Hello] and [Welcome] names a member's device key. Since v4
 * (#3211) the host admits only a joiner that proves it holds that key:
 * ```
 * Joiner → Host   : Hello(identity, key, joinerNonce)
 * Host   → Joiner : Challenge(signed by the host's key, echoing joinerNonce)
 * Joiner → Host   : Proof(signed by the joiner's key, over the challenge's hostNonce)
 * Host   → Joiner : Welcome(…)   or   Reject(BadProof)
 * ```
 *
 * Since v7 (#3215) a joiner's return after a dropped link is the same exchange: it says Hello again,
 * and there is no separate resume frame. The direct Welcome and every Reject name the Hello they
 * answer ([Welcome.answers], [Reject.answers]).
 *
 * Since v20 (#4425, #4426) the host signs everything it says about a member, and numbers it, so a
 * member can tell the host's word from a forgery and news from an old copy of it:
 * ```
 * Host   → Joiner : Welcome(…, answers = joinerNonce, hostWelcome)   signed: this seat, the host's name, who else is here
 * Host   → Joiner : Welcome(member, rosterEntry) …, Notice(member) … each member's entry, then its last notice
 * Host   → others : Welcome(joiner, rosterEntry)                     the roster copy
 * Host   → others : Notice(member)                                   it left, is away, is back, was superseded
 * Member → Host   : Goodbye(signed by the member)
 * ```
 * The rules by which a member judges them are `docs/architecture/host-statements.md`.
 *
 * **A message converts its own values (#4436).** A field that names a peer or a room travels as a
 * string, and each message builds the [PeerId] or [RoomId] from it as it is constructed, in an
 * `internal` property beside the field. So a string the type refuses fails [decode], which answers
 * `null` and costs that one frame. A handler reads the converted property and never converts the
 * string itself: a throw there is a handler's own, and ends the room.
 */
@Serializable
@OptIn(ExperimentalSerializationApi::class)
public sealed interface AdmitMessage {
    /**
     * Sent by a joiner to the host immediately after transport connection.
     *
     * **To build one to send, pass a [key] and a [joinerNonce] and name no version**: that constructor
     * states [ProtocolVersion.SUPPORTED]. The other one, behind [HelloWireForm], is the wire
     * form the decoder fills in, where anything left out is `null` and gets the Hello refused (#2117).
     *
     * [displayName] — human-readable display name.
     * [sessionId] — joiner-minted session identifier (UUID-style).
     * [deviceId] — the app's own id for this device, optional. The joiner's device key signs it into
     *   its [Proof] (v4, #3211), and the host records it as the member's `MemberIdentity.deviceId`. A
     *   joiner acting as a persona sends that persona's id on its device instead, so one device sends a
     *   different id under each persona. It
     *   does not recognise a returning member: the device key does, through the host's key → seat
     *   table (#3159).
     * [targetRoom] — the host [us.tractat.kuilt.core.Pattern.roomKey] this joiner
     *   intends to enter, from [us.tractat.kuilt.core.Tag.roomKey]. `null` (the
     *   default) means the transport already bound the room, so the host admits
     *   without comparing; a non-null value that mismatches the host's own room key
     *   is rejected. Nullable + defaulted so it is wire-safe: an older build that
     *   never sends it decodes as `null` (see the shared [cbor] codec's
     *   `ignoreUnknownKeys`), and an old encoded frame with no `targetRoom` key
     *   still decodes to `null`.
     * [protocolVersion] — the newest admit-handshake version this joiner speaks
     *   ([ProtocolVersion.CURRENT]), and beside it [oldestVersion], the oldest (#4572). The two are
     *   [versions], and the host refuses a joiner whose range does not meet its own with
     *   [RejectCode.ProtocolMismatch] (#1569). **Additive**, exactly like [targetRoom]: nullable + defaulted, so a peer that predates the field decodes
     *   as `null` (kotlinx omits the defaulted null, so a version-less `Hello` is byte-identical to
     *   the pre-#1569 wire form). Since v2 the host refuses that `null` with
     *   [RejectCode.ProtocolMismatch] rather than admitting it as legacy ([ProtocolVersion]). So the
     *   decoder's default must stay `null`: defaulted to the current version, a legacy frame would
     *   decode as current and be let past the gate.
     * [oldestVersion] — see [protocolVersion]. `null` in a Hello from a build that stated one number
     *   only, which the host refuses the same way. The Hello travels unsigned, so the host signs the range
     *   it heard into its [Challenge], and the joiner answers no challenge that repeats another.
     * [key] — the joiner's device key, from its [us.tractat.kuilt.identity.DeviceKeyStore] (v3, #3210).
     *   The joiner proves it holds the key by answering the host's [Challenge] with a [Proof] (v4, #3211).
     * [joinerNonce] — [JOINER_NONCE_SIZE] fresh random bytes, drawn for every Hello (v3, #3210). The
     *   host's signed Challenge will echo it, which is what makes each answer single-use. Its width is
     *   checked here, in the constructor, so a wrong-width nonce is refused on every decode path and a
     *   [decode] of one returns `null`.
     *
     * **[key] and [joinerNonce] are nullable on the wire, though a v3 Hello must carry both.** A v2
     * Hello has neither. Were they required, a v2 Hello would fail to decode, [decode] would drop it as
     * malformed, and the version gate — which needs a decoded Hello to read [protocolVersion] from —
     * would never answer: the v2 joiner would wait out its admit deadline instead of hearing
     * [RejectCode.ProtocolMismatch]. So the requirement is the host's, enforced next to the version
     * gate, and a v3 Hello missing either is refused with that same code.
     */
    @Serializable
    @SerialName("hello")
    public data class Hello
    @HelloWireForm
    constructor(
        val displayName: String,
        val sessionId: String,
        val deviceId: String? = null,
        val targetRoom: String? = null,
        val protocolVersion: Int? = null,
        val key: DidKey? = null,
        val joinerNonce: ByteArray? = null,
        val oldestVersion: Int? = null,
    ) : AdmitMessage {
        /**
         * A Hello to send: it carries everything a host requires of one, and states the versions this
         * build speaks unless told others (#2117).
         *
         * Kotlin picks this constructor over the wire form whenever [key] and [joinerNonce] are non-null
         * by type and neither version is passed as a number. Anything else selects the wire form, which
         * does not compile without [HelloWireForm]. Pass the arguments by name: the two constructors order
         * them differently.
         */
        @OptIn(HelloWireForm::class)
        public constructor(
            displayName: String,
            sessionId: String,
            key: DidKey,
            joinerNonce: ByteArray,
            deviceId: String? = null,
            targetRoom: String? = null,
            versions: VersionRange = ProtocolVersion.SUPPORTED,
        ) : this(
            displayName = displayName,
            sessionId = sessionId,
            deviceId = deviceId,
            targetRoom = targetRoom,
            protocolVersion = versions.newest,
            key = key,
            joinerNonce = joinerNonce,
            oldestVersion = versions.oldest,
        )

        init {
            require(joinerNonce == null || joinerNonce.size == JOINER_NONCE_SIZE) {
                "the joiner nonce is ${joinerNonce?.size} bytes, not $JOINER_NONCE_SIZE"
            }
        }

        /**
         * The versions this joiner says it speaks, from [oldestVersion] to [protocolVersion], or `null`
         * when it names only one of the two, or names them upside down. A host refuses such a Hello by
         * name, so an upside-down one still decodes.
         */
        public val versions: VersionRange?
            get() {
                val oldest = oldestVersion ?: return null
                val newest = protocolVersion ?: return null
                return VersionRange.ofOrNull(oldest, newest)
            }

        /** Compares [joinerNonce] by content: a decoded Hello equals the one that was encoded. */
        override fun equals(other: Any?): Boolean =
            other is Hello &&
                displayName == other.displayName &&
                sessionId == other.sessionId &&
                deviceId == other.deviceId &&
                targetRoom == other.targetRoom &&
                protocolVersion == other.protocolVersion &&
                key == other.key &&
                joinerNonce.contentEquals(other.joinerNonce) &&
                oldestVersion == other.oldestVersion

        override fun hashCode(): Int {
            var result = displayName.hashCode()
            result = 31 * result + sessionId.hashCode()
            result = 31 * result + (deviceId?.hashCode() ?: 0)
            result = 31 * result + (targetRoom?.hashCode() ?: 0)
            result = 31 * result + (protocolVersion ?: 0)
            result = 31 * result + (key?.hashCode() ?: 0)
            result = 31 * result + joinerNonce.contentHashCode()
            result = 31 * result + (oldestVersion ?: 0)
            return result
        }

        /**
         * Says whether [targetRoom] is set, never what it is: it is the room key, on kuilt-nw the TLS
         * bearer secret (#4122).
         */
        override fun toString(): String =
            "Hello(displayName=$displayName, sessionId=$sessionId, deviceId=$deviceId, " +
                "targetRoom=${if (targetRoom == null) "null" else "<redacted>"}, oldestVersion=$oldestVersion, protocolVersion=$protocolVersion, " +
                "key=$key, joinerNonce=${joinerNonce?.contentToString()})"

        public companion object {
            /**
             * Width of [joinerNonce], in bytes: the width the signed Challenge requires of the nonce it
             * echoes, so a Hello this constructor accepts is always one a host can challenge.
             */
            @OptIn(IdentityInternalApi::class)
            public const val JOINER_NONCE_SIZE: Int = ChallengeStatement.NONCE_SIZE
        }
    }

    /**
     * Sent by the host to confirm admission.
     *
     * Also broadcast to all other already-admitted members so they can update their rosters. Three
     * shapes, all minted by the host:
     * - the **direct** Welcome, to the member it names, the one that answers that member's [Hello];
     * - its **roster copy**, to every other member;
     * - a **bootstrap** Welcome per existing member, to the new member: that member's roster copy again.
     *
     * The host names itself in the direct Welcome's [hostWelcome], and has no Welcome of its own.
     *
     * [assignedPeerId] — the [us.tractat.kuilt.core.PeerId] value of the member this Welcome names.
     * [displayName], [sessionId], [deviceId] — the identity that member was admitted with.
     * [roomId] — the host's stable room identifier. A joiner learns `Room.roomId` from the direct
     *   Welcome. Checked in
     *   the constructor to be a value [RoomId] takes, so a frame naming a blank room fails to decode
     *   and is dropped, rather than throwing in a joiner's frame loop when it adopts the id (#4432).
     * [key] — the device key of the member [assignedPeerId] names (v3, #3210), as the host recorded it.
     *   The host signs it: in [hostWelcome] on the direct Welcome, and since v18 (#4123) in
     *   [rosterEntry] on the others. **Required on the wire**, unlike
     *   [Hello.key]: a v2 host, the only sender of a keyless Welcome, refuses a v3 Hello before it
     *   admits anyone, so a v3 joiner never receives one.
     * [returnKind] — set on the direct Welcome when the host restored a seat it was holding rather
     *   than admitting a new member (v5, #3212): under the same peer id, or, taking over a
     *   partitioned seat of the same key, under a new one (v6, #3213). [ReturnKind.Returning] (v9,
     *   #3222) marks a device let back in on its pass, and rides every Welcome naming that member, as
     *   its [rosterEntry] signs it. A member announces it only for one seated after itself, which it
     *   reads from the signed admission numbers. `null` is an ordinary admission. It describes the
     *   host's decision; a joiner reads a restore from the admission [hostWelcome] signs instead, since
     *   only that names *which* seat came back.
     * [answers] — the [Hello.joinerNonce] of the Hello this Welcome answers (v7, #3215), on the direct
     *   Welcome alone, where [hostWelcome] signs it. A joiner takes a direct Welcome as the answer to
     *   its Hello only when this equals the nonce of the latest Hello it sent, so a Welcome that answers
     *   an older Hello — the one before a reconnect, say — never closes the reconnect that followed it.
     *   Not read on any other Welcome (v20). Width [Hello.JOINER_NONCE_SIZE], checked in the constructor.
     * [grant] — the wire form of a signed [us.tractat.kuilt.identity.Grant] the host issued the
     *   member this Welcome admits (v8, #3221), on the direct Welcome only: its pass back in, which the
     *   joiner keeps in its [us.tractat.kuilt.identity.DeviceKeyStore]. The host renews it while the
     *   member stays connected ([GrantRenewal]). `null` when the host issued none: it withheld the
     *   pass from a device revoked since this membership was admitted, or it could not sign. Opaque here, like [Challenge.statement]: a grant is
     *   checked over exactly the bytes its issuer signed. Compared by content.
     * [previousPeerId] — on a Welcome marked [ReturnKind.Returning] (v9, #3222): the peer id this
     *   device last held a seat under in this room, while the host still remembers it. `null` when it
     *   does not: the host restarted since, or the last pass it gave that membership has run out.
     *   `null` on every other Welcome.
     * [persona] — the [us.tractat.kuilt.identity.PersonaId] value of the persona the member this
     *   Welcome names was admitted as (v11, personas Task 5.2), on the direct Welcome, its roster copy
     *   and the bootstrap Welcome naming that member: the host checked the member's [Proof] showed its
     *   key valid for that persona when it admitted it. `null` for a member admitted as its device. On
     *   every member's roster it becomes `Member.persona`, the host's assertion like [key]. The host's
     *   own persona is the one [hostWelcome] signs.
     * [hostWelcome] — the wire form of a signed `us.tractat.kuilt.identity.HostWelcomeV3`, on the
     *   direct Welcome only (v12, personas Task 5.3, ProVerif finding F3; version 3 of the statement
     *   since v20): the host's signature, with the key that signed its challenge, over the room, both
     *   keys, both personas and both nonces of the exchange, the joiner's own admission, how many
     *   admissions there have been and which are live, and the host's own name and session id. A joiner
     *   refuses a direct Welcome without a good one, so a frame forged on its link cannot admit it.
     *   `null` everywhere else. It also signs [returnKind], [previousPeerId] and [grant] by its SHA-256
     *   digest, and the joiner refuses a direct Welcome whose [roomId], [key], [persona], [answers] or
     *   any of those three is not the one signed. Of the rest, [assignedPeerId] only says which Welcome
     *   this is and [displayName], [sessionId] and [deviceId] echo the joiner's own Hello;
     *   `WelcomeSignedFieldsTest` holds every field to one list or the other. Opaque here, like
     *   [grant]. Compared by content.
     * [hostPersonaStatements] — the wire forms of the persona statements the host shows beside
     *   [hostWelcome] when it acts as a persona (v12, spec Decided 32): the minimal proof that the key
     *   which signed it is valid for the persona it names, then news within 16 KiB in all. The joiner
     *   trusts a statement only when it verifies and links by hash back to that persona, refuses a list
     *   over 256 KiB unread, and reads none of it unless [hostWelcome] verified first. The host sends
     *   it only once the joiner's own proof has verified, so a `Hello` never gets a graph back. Empty
     *   everywhere else. Compared by content, element by element.
     * [rosterEntry] — the wire form of a signed `us.tractat.kuilt.identity.HostRosterEntryV2` (v18,
     *   #4123; version 2 of the statement since v20), on the roster copy and on every bootstrap
     *   Welcome: the host's signature, with the key that signed its challenge, over the room, which
     *   admission this is, and everything a member writes into its roster entry for [assignedPeerId].
     *   A member reads the member from this and not from the fields beside it, and refuses a Welcome
     *   whose fields are not the ones signed, so a frame forged under the host's peer id cannot add a
     *   roster entry, nor an old one bring back somebody who left. The host signs each member's entry
     *   once, when it seats the member, and sends that entry on every Welcome naming the member after
     *   it. `null` on the direct Welcome. Opaque here. Compared by content.
     */
    @Serializable
    @SerialName("welcome")
    public data class Welcome(
        val assignedPeerId: String,
        val displayName: String,
        val sessionId: String,
        val key: DidKey,
        val deviceId: String? = null,
        val roomId: String? = null,
        val returnKind: ReturnKind? = null,
        val answers: ByteArray? = null,
        val grant: ByteArray? = null,
        val previousPeerId: String? = null,
        val persona: String? = null,
        val hostWelcome: ByteArray? = null,
        val hostPersonaStatements: List<ByteArray> = emptyList(),
        val rosterEntry: ByteArray? = null,
    ) : AdmitMessage {
        init {
            require(answers == null || answers.size == Hello.JOINER_NONCE_SIZE) {
                "a Welcome answers a ${Hello.JOINER_NONCE_SIZE}-byte joiner nonce, not ${answers?.size} bytes"
            }
            require(previousPeerId == null || returnKind == ReturnKind.Returning) {
                "only a Welcome marking a device returning names a previous id, not one marked $returnKind"
            }
        }

        /** [assignedPeerId], converted as the message is built. */
        @Transient
        internal val assigned: PeerId = PeerId(assignedPeerId)

        /** [roomId], converted as the message is built: one [RoomId] refuses fails the decode (#4432). */
        @Transient
        internal val room: RoomId? = roomId?.let(::RoomId)

        /** [previousPeerId], converted as the message is built. */
        @Transient
        internal val previous: PeerId? = previousPeerId?.let(::PeerId)

        /** Compares the byte fields by content: a decoded Welcome equals the one that was encoded. */
        override fun equals(other: Any?): Boolean =
            other is Welcome &&
                assignedPeerId == other.assignedPeerId &&
                displayName == other.displayName &&
                sessionId == other.sessionId &&
                key == other.key &&
                deviceId == other.deviceId &&
                roomId == other.roomId &&
                returnKind == other.returnKind &&
                answers.contentEquals(other.answers) &&
                grant.contentEquals(other.grant) &&
                previousPeerId == other.previousPeerId &&
                persona == other.persona &&
                hostWelcome.contentEquals(other.hostWelcome) &&
                hostPersonaStatements.size == other.hostPersonaStatements.size &&
                hostPersonaStatements.indices.all { hostPersonaStatements[it].contentEquals(other.hostPersonaStatements[it]) } &&
                rosterEntry.contentEquals(other.rosterEntry)

        override fun hashCode(): Int {
            var result = assignedPeerId.hashCode()
            result = 31 * result + displayName.hashCode()
            result = 31 * result + sessionId.hashCode()
            result = 31 * result + key.hashCode()
            result = 31 * result + (deviceId?.hashCode() ?: 0)
            result = 31 * result + (roomId?.hashCode() ?: 0)
            result = 31 * result + (returnKind?.hashCode() ?: 0)
            result = 31 * result + answers.contentHashCode()
            result = 31 * result + grant.contentHashCode()
            result = 31 * result + (previousPeerId?.hashCode() ?: 0)
            result = 31 * result + (persona?.hashCode() ?: 0)
            result = 31 * result + hostWelcome.contentHashCode()
            result = 31 * result + rosterEntry.contentHashCode()
            return hostPersonaStatements.fold(result) { hash, wire -> 31 * hash + wire.contentHashCode() }
        }
    }

    /**
     * Sent by the host to refuse a joiner's [Hello], at the Hello gate or once its [Proof] was checked.
     *
     * [reason] is a human-readable rejection cause for debugging; [code] is its structured
     * counterpart, which is what a consumer should branch on (#1572).
     *
     * [codeId] is the wire form of [code]: nullable and defaulted, so a `Reject` carrying no code
     * decodes as [RejectCode.Unspecified], which is retryable.
     *
     * [answers] — the [Hello.joinerNonce] of the Hello this refuses (v7, #3215). A joiner acts on a
     * `Reject` only when this equals the nonce of the latest Hello it sent, so a refusal of some other
     * exchange — an impostor's, sent to the id it claimed, or a forgery — never ends this joiner's
     * admission or its reconnect. `null` only where the refused Hello carried no nonce: one that
     * predates v3, refused by the version gate. Width [Hello.JOINER_NONCE_SIZE], checked in the
     * constructor.
     *
     * [notice] — on a [RejectCode.Superseded] refusal and on no other: the wire form of the signed
     * `us.tractat.kuilt.identity.HostMemberNotice` that says who took the seat over (v20, #4426;
     * Decided 32, #3695). The host refuses that way a Hello under a superseded id and the key that was
     * superseded, while the successor holds the seat. A member whose own admission the notice names
     * ends `Left(self, LeaveReason.Superseded(by))`. Anybody else takes it as an ordinary terminal
     * refusal, a new process of the device reusing the old id included: it has no proven host yet whose
     * word could end it. A notice that does not verify is dropped with its frame. Both halves are
     * checked in the constructor, and a superseded refusal always names the Hello it answers. Compared
     * by content.
     *
     * [retryable] — whether the sender's [code] said retrying could succeed (v8, Decided 25, #3276).
     * A joiner reads it only for a code it does not know, which decodes as
     * `RejectCode.Unknown(id, retryable)`: an app's own terminal refusal then stays terminal, and a
     * joiner's reconnect stops saying Hello to a host that refused it for good. A code the joiner
     * knows keeps the retryability this build gives it, whatever this says: an app's policy may
     * refuse with its own code under one of kuilt's ids, and the frame still goes and still decodes.
     * `null` when the sender stated none, which leaves an unknown code retryable.
     *
     * Construct with the typed secondary constructor: `Reject(reason, RejectCode.RoomMismatch, nonce)`,
     * or [superseded] for a [RejectCode.Superseded] refusal.
     */
    @Serializable
    @SerialName("reject")
    public data class Reject(
        val reason: String,
        @SerialName("code") val codeId: String? = null,
        val answers: ByteArray? = null,
        val notice: ByteArray? = null,
        val retryable: Boolean? = null,
    ) : AdmitMessage {
        init {
            require(answers == null || answers.size == Hello.JOINER_NONCE_SIZE) {
                "a Reject answers a ${Hello.JOINER_NONCE_SIZE}-byte joiner nonce, not ${answers?.size} bytes"
            }
            require((codeId == RejectCode.Superseded.id) == (notice != null)) {
                "a ${RejectCode.Superseded.id} Reject carries a signed notice, and no other Reject does: code $codeId, notice ${notice?.size} bytes"
            }
            require(notice == null || answers != null) { "a ${RejectCode.Superseded.id} Reject names the Hello it answers" }
        }

        /** A refusal for [code] of the Hello whose nonce is [answers], stating whether [code] is retryable. */
        public constructor(reason: String, code: RejectCode, answers: ByteArray?) :
            this(reason, code.id, answers, retryable = code.retryable)

        /**
         * The structured cause: a code this build knows, or [RejectCode.Unknown] with the sender's
         * [retryable] when the sender named one it does not.
         */
        public val code: RejectCode get() = RejectCode.fromWire(codeId, retryable)

        /** Compares the byte fields by content: a decoded Reject equals the one that was encoded. */
        override fun equals(other: Any?): Boolean =
            other is Reject &&
                reason == other.reason &&
                codeId == other.codeId &&
                answers.contentEquals(other.answers) &&
                notice.contentEquals(other.notice) &&
                retryable == other.retryable

        override fun hashCode(): Int {
            var result = reason.hashCode()
            result = 31 * result + (codeId?.hashCode() ?: 0)
            result = 31 * result + answers.contentHashCode()
            result = 31 * result + notice.contentHashCode()
            result = 31 * result + (retryable?.hashCode() ?: 0)
            return result
        }

        public companion object {
            /**
             * The [RejectCode.Superseded] refusal of the Hello whose nonce is [answers], carrying
             * [notice], the signed statement of who holds that seat now.
             */
            public fun superseded(notice: ByteArray, answers: ByteArray): Reject =
                Reject("superseded: another process of this device holds the seat", RejectCode.Superseded.id, answers, notice, RejectCode.Superseded.retryable)
        }
    }

    /**
     * Sent by a joiner to the host on a deliberate [us.tractat.kuilt.session.Room.leave].
     *
     * Distinguishes a graceful leave from a bare transport close: on receipt the host
     * evicts the member immediately with [us.tractat.kuilt.session.LeaveReason.Normal],
     * rather than opening a reconnect window, and tells the others with a [Notice]. Best-effort — a
     * lost Goodbye degrades to the transport-close → reconnect-window path.
     *
     * [statement] is the wire form of a signed `us.tractat.kuilt.identity.MemberGoodbye` (v20, #4426),
     * opaque like [Challenge.statement]: the member's own signature over the room, the host's key, the
     * nonce of its latest Hello, and its admission once a Welcome has told it which. So nobody else can
     * end the seat, and a Goodbye kept back on the way does not end one its member has come back to.
     * Compared by content.
     */
    @Serializable
    @SerialName("goodbye")
    public class Goodbye(public val statement: ByteArray) : AdmitMessage {
        override fun equals(other: Any?): Boolean = other is Goodbye && statement.contentEquals(other.statement)

        override fun hashCode(): Int = statement.contentHashCode()

        override fun toString(): String = "Goodbye(statement=${statement.size} bytes)"
    }

    /**
     * Sent by the host to every other member when something happens to one: it left, its reconnect
     * window ran out, another process of its device took its seat, its link dropped and its seat is
     * held, or it is back (v20, #4425, #4426). It replaces the unsigned `Farewell`, `Paused` and
     * `Unpaused` of earlier versions.
     *
     * On a star or a relayed topology a member has no heartbeat edge to another member, so without
     * this it would never learn that one is away or gone (#1292, #1557).
     *
     * [statement] is the wire form of a signed `us.tractat.kuilt.identity.HostMemberNotice`, and
     * nothing travels beside it, so there is no unsigned copy of a field to believe by mistake. It
     * names the admission it is about and its own number among the notices about it, so an old copy, or
     * one about an earlier stay of the same member, changes nothing. A new joiner is sent each member's
     * latest one after that member's entry, and a superseded member is sent the one about itself.
     * Compared by content.
     */
    @Serializable
    @SerialName("notice")
    public class Notice(public val statement: ByteArray) : AdmitMessage {
        override fun equals(other: Any?): Boolean = other is Notice && statement.contentEquals(other.statement)

        override fun hashCode(): Int = statement.contentHashCode()

        override fun toString(): String = "Notice(statement=${statement.size} bytes)"
    }

    /**
     * Sent by the host to a joiner whose [Hello] it received: a signed challenge the joiner answers
     * with a [Proof] (v3, #3210; sent since v4, #3211).
     *
     * [statement] is the wire form of a signed `us.tractat.kuilt.identity.Challenge` — its layout
     * followed by the host's signature — carried opaque here. The session layer never re-encodes it:
     * a statement is verified over exactly the bytes that were signed. Compared by content.
     */
    @Serializable
    @SerialName("challenge")
    public class Challenge(public val statement: ByteArray) : AdmitMessage {
        override fun equals(other: Any?): Boolean = other is Challenge && statement.contentEquals(other.statement)

        override fun hashCode(): Int = statement.contentHashCode()

        override fun toString(): String = "Challenge(statement=${statement.size} bytes)"
    }

    /**
     * Sent by a joiner to answer a [Challenge] (v3, #3210; sent since v4, #3211).
     *
     * [statement] is the wire form of a signed `us.tractat.kuilt.identity.AdmissionProof`, carried
     * opaque like [Challenge.statement]. [grants] are the wire forms of the grants this device holds
     * from the challenging host for the room the challenge named or for every room of that host's,
     * naming the key [statement] is signed by (a grant naming any other key would tie the two keys
     * together), each a signed `us.tractat.kuilt.identity.Grant`: two at most, and empty when it holds none. Sent
     * since v9 (#3222): a host that finds one good, and holds no seat for the device, lets it back in
     * without asking its admission policy. A host sets aside a grant whose fields rule it out before
     * checking any signature, and checks a few signatures at most. Compared by content, element by
     * element.
     *
     * [personaStatements] are the wire forms of the persona statements a joiner admitted as a persona
     * shows the host (v11, personas Task 5.2, spec Decided 32): the **minimal proof** that the key
     * [statement] is signed by is valid for the persona [statement] names, then whatever news fits in
     * 16 KiB in all, each a signed `us.tractat.kuilt.identity.PersonaStatement`. They ride beside the
     * signed [statement], never inside it, and the list is not signed as a whole: each statement
     * carries its own signature, and the host trusts one only when it verifies and links by hash back
     * to the persona [statement] names. Empty for a joiner admitted as its device. When [statement]
     * names a persona, a host refuses a list over 256 KiB unread ([RejectCode.ProofTooLarge]); when it
     * names none, the list is ignored whatever its size, never decoded or checked. Compared by
     * content, element by element.
     *
     * [delegation] is the wire form of a signed `us.tractat.kuilt.identity.Delegation` (v19, #4261): a
     * person's word that the persona [statement] names acts for them. [delegationStatements] are the wire
     * forms of that person's persona statements, its path to the key that signed the delegation, as
     * [personaStatements] are the joiner's own. The host checks both when it decides the joiner, and one
     * that does not hold leaves the joiner a plain persona, refused for nothing. Neither is inside the
     * signed [statement]: someone on the path can remove the delegation, or put in another one the same
     * agent holds, but cannot forge one.
     *
     * [revocations] is the wire form of a signed `us.tractat.kuilt.identity.PublishedRevocations` (v19,
     * #4261): the list of agents a joiner admitted as a person has stopped trusting, so the host hears
     * each revocation the next time the person joins. `null` for a persona that never delegated. It is
     * not inside the signed [statement] either: someone who can rewrite the person's frames can remove
     * it, or put in an older list the person signed, and the host then does not hear the newest
     * revocations from this join. An older list undoes nothing: the host keeps the latest cutoff it heard
     * for each agent.
     *
     * The host ignores all three when [statement] names no persona. Their limits are the constructor's,
     * so a frame past one fails to decode and is dropped: [MAX_DELEGATION_BYTES],
     * [MAX_DELEGATION_STATEMENT_BYTES] in all and none without a [delegation], and
     * `PublishedRevocations.MAX_BYTES`. No kuilt joiner sends one past them.
     *
     * @throws IllegalArgumentException when one of those limits is passed.
     */
    @Serializable
    @SerialName("proof")
    public class Proof(
        public val statement: ByteArray,
        public val grants: List<ByteArray> = emptyList(),
        public val personaStatements: List<ByteArray> = emptyList(),
        public val delegation: ByteArray? = null,
        public val delegationStatements: List<ByteArray> = emptyList(),
        public val revocations: ByteArray? = null,
    ) : AdmitMessage {
        init {
            require(delegation == null || delegation.size <= MAX_DELEGATION_BYTES) {
                "a delegation is at most $MAX_DELEGATION_BYTES bytes, not ${delegation?.size}"
            }
            require(delegation != null || delegationStatements.isEmpty()) { "a person's statements ride only beside a delegation" }
            require(delegationStatements.sumOf { it.size.toLong() } <= MAX_DELEGATION_STATEMENT_BYTES) {
                "a person's statements come to at most $MAX_DELEGATION_STATEMENT_BYTES bytes"
            }
            require(revocations == null || revocations.size <= PublishedRevocations.MAX_BYTES) {
                "a published revocation list is at most ${PublishedRevocations.MAX_BYTES} bytes, not ${revocations?.size}"
            }
        }

        override fun equals(other: Any?): Boolean =
            other is Proof &&
                statement.contentEquals(other.statement) &&
                grants.sameBytes(other.grants) &&
                personaStatements.sameBytes(other.personaStatements) &&
                delegation.contentEquals(other.delegation) &&
                delegationStatements.sameBytes(other.delegationStatements) &&
                revocations.contentEquals(other.revocations)

        override fun hashCode(): Int {
            val withGrants = grants.fold(statement.contentHashCode()) { hash, grant -> 31 * hash + grant.contentHashCode() }
            val withPersona = personaStatements.fold(withGrants) { hash, wire -> 31 * hash + wire.contentHashCode() }
            val withDelegation = 31 * withPersona + delegation.contentHashCode()
            val withPerson = delegationStatements.fold(withDelegation) { hash, wire -> 31 * hash + wire.contentHashCode() }
            return 31 * withPerson + revocations.contentHashCode()
        }

        override fun toString(): String =
            "Proof(statement=${statement.size} bytes, grants=${grants.size}, personaStatements=${personaStatements.size}, " +
                "delegation=${delegation?.size} bytes, delegationStatements=${delegationStatements.size}, revocations=${revocations?.size} bytes)"

        private fun List<ByteArray>.sameBytes(other: List<ByteArray>): Boolean =
            size == other.size && indices.all { this[it].contentEquals(other[it]) }

        public companion object {
            /** 32 KiB: the longest [delegation]. The longest version 2 allows, 64 scopes of 255 bytes, is about half that. */
            public const val MAX_DELEGATION_BYTES: Int = 32 * 1024

            /** 256 KiB: the most [delegationStatements] come to in all, the ceiling a joiner's own persona statements have. */
            public const val MAX_DELEGATION_STATEMENT_BYTES: Int = DeviceProofGate.MAX_PRESENTED_BYTES
        }
    }

    /**
     * Sent by the host to a connected member: a fresh pass back in, renewing the one its direct
     * [Welcome] carried (v8, #3221).
     *
     * A pass is good for a fixed time after it was issued, and the host issues a new one every third of
     * that time while the member stays connected, so a member that drops off holds a pass good for at
     * most that time after its last contact and, provided the last renewal reached it, at least two
     * thirds of it, its term, however long ago it joined. A renewal that fails to sign or to send is
     * tried again, more often as the member's pass nears its end (#3711). One the link took and then
     * lost is never resent, and need not be: the host lets the device back in on the last pass it
     * signed it while it remembers the departure (#3745). A member the host holds as partitioned is sent nothing, and a
     * pass that never expires is never renewed. Nor is the pass of a member whose device the host
     * revoked after admitting it (Decided 14).
     *
     * [grant] is the wire form of a signed [us.tractat.kuilt.identity.Grant], opaque as on the
     * [Welcome]. A joiner keeps it only from its identified host, and only when it decodes, names that
     * host's proven key as issuer and this device's as subject, and carries the issuer's signature.
     * Compared by content.
     */
    @Serializable
    @SerialName("grant-renewal")
    public class GrantRenewal(public val grant: ByteArray) : AdmitMessage {
        override fun equals(other: Any?): Boolean = other is GrantRenewal && grant.contentEquals(other.grant)

        override fun hashCode(): Int = grant.contentHashCode()

        override fun toString(): String = "GrantRenewal(grant=${grant.size} bytes)"
    }

    public companion object {
        /** First byte of every admit frame. Reserved by [RoomFramePrefix.Admit] (#2007). */
        public val PREFIX_BYTE: Byte = RoomFramePrefix.Admit.byte

        /**
         * The shared CBOR codec for admit frames. `ignoreUnknownKeys = true` makes decode
         * **forward-compatible**: a frame minted by a newer build that carries an extra field
         * (a future addition to [Hello]/[Welcome]/…) still decodes on an older build instead of
         * throwing — which, given [decode]'s malformed-frame guard, would otherwise silently drop
         * the frame and hang the handshake (there is no admit timeout). Leniency affects decode
         * only; encoding output is byte-identical to the default codec, so the wire is unchanged.
         *
         * `alwaysUseByteString = true` writes every `ByteArray` — [Hello.joinerNonce], the
         * [Challenge] and [Proof] statements, each grant — as a CBOR byte string rather than an array
         * of integers (#3210). The `@ByteString` annotation cannot reach a list's elements, so the
         * setting is codec-wide. It changes no earlier frame because the codec takes the byte-string
         * path only for a field whose serial descriptor is a `ByteArray`'s, and before v3 no admit
         * message had one. The golden Hello vectors check that for the Hello alone; no other message
         * has an encoding vector.
         */
        @OptIn(ExperimentalSerializationApi::class)
        private val cbor = BoundedCbor(
            Cbor {
                ignoreUnknownKeys = true
                alwaysUseByteString = true
            },
        )

        /** Encode an [AdmitMessage] to bytes with the [PREFIX_BYTE] framing prefix. */
        @OptIn(ExperimentalSerializationApi::class)
        public fun encode(message: AdmitMessage): ByteArray {
            val encoded = cbor.encodeToByteArray(message)
            return ByteArray(encoded.size + 1).also { out ->
                out[0] = PREFIX_BYTE
                encoded.copyInto(out, destinationOffset = 1)
            }
        }

        /**
         * Attempt to decode bytes as an [AdmitMessage].
         *
         * Returns null if the payload does not start with [PREFIX_BYTE] (app frame),
         * or if decoding fails (malformed). Unknown fields are tolerated (see [cbor]) so a
         * newer sender's frame decodes rather than being dropped as malformed.
         */
        @OptIn(ExperimentalSerializationApi::class)
        public fun decode(bytes: ByteArray): AdmitMessage? {
            if (bytes.isEmpty() || bytes[0] != PREFIX_BYTE) return null
            return runCatchingCancellable {
                cbor.decodeFromByteArray<AdmitMessage>(bytes.copyOfRange(1, bytes.size))
            }.getOrNull()
        }

        /** Returns true if [bytes] looks like an admit frame (starts with [PREFIX_BYTE]). */
        public fun isAdmitFrame(bytes: ByteArray): Boolean = bytes.isNotEmpty() && bytes[0] == PREFIX_BYTE
    }
}

/**
 * Why a direct [AdmitMessage.Welcome] let its member in, when it was not an ordinary admission (#3159).
 */
@Serializable
public enum class ReturnKind {
    /**
     * The host was still holding a seat under the key this joiner proved, and gave it back rather
     * than admitting a new member. Under the same peer id nobody else is told anything new, and the
     * direct Welcome signs the admission the seat already had. Under a new one (v6, #3213) the
     * joiner took over a partitioned seat of its device, keeping that seat's identity, and every
     * other member was told the old id left, superseded, before it heard the new id join.
     *
     * It describes what the host decided, and **closes nothing on the joiner** (v7, #3215). A
     * returning joiner tells its own seat from a fresh admission by the admission its
     * [AdmitMessage.Welcome.hostWelcome] signs: the one it already holds means the seat came back, and
     * any other means it is a new member.
     */
    @SerialName("restored")
    Restored,

    /**
     * The seat was gone, and the joiner was let back in without vetting on a grant the host issued
     * it (v9, #3222): a new membership the host's admission policy was not asked about. Set on every
     * Welcome naming the member, so each of the others can tell the same
     * device returning from a stranger; [AdmitMessage.Welcome.previousPeerId] names the id it last
     * held, when the host remembers it.
     */
    @SerialName("returning")
    Returning,
}
