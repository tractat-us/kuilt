package us.tractat.kuilt.session.admit

/**
 * Why a host refused a joiner's [AdmitMessage.Hello].
 *
 * The structured companion to [AdmitMessage.Reject.reason], which stays free text for humans
 * reading a log. Before this existed a consumer had to string-match the reason to tell a
 * transient refusal from a permanent one — and the two most consequential cases were not even
 * distinguishable in principle, because the host sent the same words for both.
 *
 * **Open hierarchy (interface, not enum)**, mirroring
 * [us.tractat.kuilt.core.discovery.DiscoveryKind]: a module outside `:kuilt-session` can supply
 * its own code without amending this file. A code kuilt does not recognise — including one from a
 * newer build, or from a peer that sends none at all — decodes as [Unknown].
 *
 * **[retryable] defaults to `true`, deliberately.** Retrying is what the joiner did before typed
 * codes existed, so an unrecognised code preserves that behaviour exactly; only a code that
 * explicitly declares itself terminal changes it. The dangerous direction is the other one:
 * treating an unknown refusal as terminal would end a joiner's reconnect on a refusal its host
 * meant as passing, such as [HostFailed], and the retry a moment later would have succeeded.
 *
 * @sample us.tractat.kuilt.session.classifyRejectCodeSample
 */
public interface RejectCode {
    /** Stable wire identifier. Travels in [AdmitMessage.Reject]; must not change once shipped. */
    public val id: String

    /**
     * Whether presenting the same credentials again could plausibly succeed.
     *
     * `true` (the default) means the refusal is transient — keep retrying to the deadline.
     * `false` means retrying is futile and the caller should surface the failure now.
     */
    public val retryable: Boolean get() = true

    /** The joiner named a room this host does not serve. Terminal. */
    public object RoomMismatch : RejectCode {
        override val id: String = "room-mismatch"
        override val retryable: Boolean = false
    }

    /**
     * The joiner declared an admit-protocol version this host cannot speak — outside
     * [ProtocolVersion.MIN_SUPPORTED]..[ProtocolVersion.MAX_SUPPORTED] (#1569). Terminal: retrying
     * a version you don't support is futile; the peer must upgrade or downgrade its build. A joiner
     * that sends *no* version (a peer predating the field) is refused with it too.
     */
    public object ProtocolMismatch : RejectCode {
        override val id: String = "protocol-mismatch"
        override val retryable: Boolean = false
    }

    /**
     * The joiner's proof of its device key failed (#3211): it was not signed by the key its `Hello`
     * named, or it answered another challenge, room or host. Terminal: the same device answering the
     * same way fails the same way.
     */
    public object BadProof : RejectCode {
        override val id: String = "bad-proof"
        override val retryable: Boolean = false
    }

    /**
     * The joiner claimed the peer id of a connected member under a different device key (#3159).
     * Terminal: another device is using that id.
     */
    public object KeyConflict : RejectCode {
        override val id: String = "key-conflict"
        override val retryable: Boolean = false
    }

    /**
     * The joiner said Hello under a peer id whose seat another id of the same device took over, and
     * under the key that was superseded (Decided 32, #3695). The `Reject` carries
     * the host's signed notice of it ([AdmitMessage.Reject.notice]), which names the successor. A joiner
     * that held that very seat ends `Left(self, LeaveReason.Superseded(by))`; to any other it is an ordinary
     * refusal of this join. Terminal: another process of this device holds the membership, and a Hello
     * from this one would take it back.
     */
    public object Superseded : RejectCode {
        override val id: String = "superseded"
        override val retryable: Boolean = false
    }

    /**
     * The host could not do its own half of the key-proving exchange (#3211): signing its challenge,
     * or checking the joiner's proof, failed on the host's platform. Retryable: the fault is the
     * host's, and nothing about the joiner's credentials was judged.
     *
     * Distinct from [Unspecified], which means a `Reject` carrying no code at all, so an app can tell
     * a host's passing failure from a peer that predates typed codes.
     */
    public object HostFailed : RejectCode {
        override val id: String = "host-failed"
    }

    /**
     * The host's [AdmissionPolicy] threw while deciding the joiner (#3220): the app's own lookup
     * failed, say, or its own timeout fired. Retryable: nothing about the joiner was judged, and the
     * policy may answer the next Hello. A policy that does not answer at all in time gets no `Reject`:
     * the joiner's own admit deadline ends that attempt.
     */
    public object AdmissionPolicyFailed : RejectCode {
        override val id: String = "admission-policy-failed"
    }

    /**
     * The joiner asked to be admitted as a persona, and the statements it showed do not hold its key
     * valid for that persona now (v11, personas Task 5.2): a key the persona never endorsed, one it
     * revoked, a persona that retired, a key valid only in another persona, or statements that do not
     * verify or link back to the persona its proof names. Terminal: a joiner shows the host the
     * minimal proof its own graph holds, so the same device showing it again fails the same way.
     */
    public object PersonaUnproven : RejectCode {
        override val id: String = "persona-unproven"
        override val retryable: Boolean = false
    }

    /**
     * The persona statements beside the joiner's proof come to more than 256 KiB (v11, personas
     * Task 5.2, spec Decided 32), and the host refused them unread. Terminal: a path is never cut to
     * fit, so the same proof is the same size next time; the remedy is the persona's compaction.
     */
    public object ProofTooLarge : RejectCode {
        override val id: String = "proof-too-large"
        override val retryable: Boolean = false
    }

    /**
     * The joiner asked to be admitted as a persona, its statements do not prove its key valid for it,
     * and among them is one this host cannot read because a key or signature in it uses an algorithm
     * this build does not know (v13, personas Task 5.5, spec § Crypto agility A1): a persona that holds
     * a newer key than the host understands. Terminal: the same statements fail the same way until
     * the host is upgraded. A peer older than v13 decodes it as [Unknown], carrying the terminal
     * [retryable] the `Reject` states beside it.
     */
    public object UnsupportedAlgorithm : RejectCode {
        override val id: String = "unsupported-algorithm"
        override val retryable: Boolean = false
    }

    /**
     * A code this build does not know: a peer that predates typed codes (empty [id]), a newer
     * build's addition, or another module's own code, such as one an app's [AdmissionPolicy] refused
     * with.
     *
     * [retryable] is what the sender's code said, carried on the wire beside its id
     * ([AdmitMessage.Reject.retryable], v8, Decided 25), so an app's own terminal refusal stays
     * terminal at the joiner and its reconnect stops saying Hello. `true` when the sender said
     * nothing, as a code-less `Reject` does — see the type KDoc.
     */
    public data class Unknown(override val id: String, override val retryable: Boolean = true) : RejectCode

    public companion object {
        /** The code of a [AdmitMessage.Reject] that carries none — an [Unknown] with an empty id. */
        public val Unspecified: Unknown = Unknown("")

        /**
         * Resolve a wire [id] to its code. A null id (the peer sent none) or an unrecognised one
         * yields [Unknown], never an error — an admit frame that fails to decode is dropped
         * silently, which would hang a handshake that has no timeout.
         *
         * A `when` over the ids rather than a lookup table over the objects: a companion-held
         * `listOf(RoomMismatch, …)` is initialised *before* those nested objects are, so it holds
         * nulls at first use.
         */
        public fun fromId(id: String?): RejectCode = knownOrNull(id) ?: Unknown(id.orEmpty())

        /**
         * Resolve a wire [id] and the [retryable] the sender stated beside it (Decided 25). A code
         * this build knows is itself, whose retryability is fixed here and never read off the wire. Any
         * other is [Unknown] with the stated [retryable], or retryable when none was stated.
         */
        public fun fromWire(id: String?, retryable: Boolean?): RejectCode =
            knownOrNull(id) ?: Unknown(id.orEmpty(), retryable ?: true)

        /** The code [id] names when this build knows it, else null. */
        private fun knownOrNull(id: String?): RejectCode? = when (id) {
            RoomMismatch.id -> RoomMismatch
            ProtocolMismatch.id -> ProtocolMismatch
            BadProof.id -> BadProof
            KeyConflict.id -> KeyConflict
            Superseded.id -> Superseded
            HostFailed.id -> HostFailed
            AdmissionPolicyFailed.id -> AdmissionPolicyFailed
            PersonaUnproven.id -> PersonaUnproven
            ProofTooLarge.id -> ProofTooLarge
            UnsupportedAlgorithm.id -> UnsupportedAlgorithm
            else -> null
        }
    }
}
