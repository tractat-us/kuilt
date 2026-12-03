package us.tractat.kuilt.identity

/**
 * A server's check on a [DeviceProof]: does the device knocking hold the key it names, and does
 * this server know that device?
 *
 * A device about to dial fetches a nonce from [nonces], signs a [DeviceProof] over it and dials with
 * the proof's [DeviceProof.wire] and, if it holds one, the pass this server gave it. [verify] answers
 * [DeviceProofVerdict.Proven] once, for a proof made out to this server, over a fresh nonce of its
 * own, under the subject's own signature. The same proof again is [DeviceProofVerdict.Replayed].
 *
 * [verify] runs its checks in a fixed order and answers with the first that fails:
 *
 * 1. [DeviceProofVerdict.Malformed] — the bytes are not a device proof, or its reserved
 *    channel-binding field is not empty.
 * 2. [DeviceProofVerdict.WrongAudience] — its audience is not one of [audiences], or its resource is
 *    not the path it was presented on.
 * 3. [DeviceProofVerdict.UnknownNonce] — its nonce is not one [nonces] issued under its current secret.
 * 4. [DeviceProofVerdict.ExpiredNonce] — its nonce is no longer good.
 * 5. [DeviceProofVerdict.BadSignature] — it is not signed by the key it names.
 * 6. The nonce is spent: [DeviceProofVerdict.Replayed] when it already was,
 *    [DeviceProofVerdict.ExpiredNonce] when it stopped being good since step 4, or
 *    [DeviceProofVerdict.Overloaded] when [nonces] holds as many live spent nonces as it can.
 * 7. [DeviceProofVerdict.Proven], carrying the [GrantTrust] verdict on the pass, if one came.
 *
 * The cheap checks come first, and nothing before the signature touches the spent set. So someone
 * who saw a nonce in flight cannot burn it with a garbage signature, and a proof made out to another
 * server is refused without reading the nonce at all.
 *
 * **A proven key is not a known device.** [DeviceProofVerdict.Proven] says only that the device
 * holds [DeviceProofVerdict.Proven.key]. Whether this server knows it is the pass's question: only a
 * pass verdict of [GrantVerdict.Valid] means it does. A revoked device still proves its key, and gets
 * [GrantVerdict.Revoked], so the app treats it as a newcomer, as it does a device with no pass or
 * with an expired one or another server's.
 *
 * **One source for the server's key.** The gate takes the server's [DeviceKeyStore], never a bare
 * key, and trusts the passes that store's own key issued, as a room built on it does. Signatures,
 * the proof's and the pass's, are checked in that store's [DeviceKeyStore.keyScheme], so a test on
 * a fake store stays on virtual time. The gate checks as that key ([GrantHost.Key]), and the device
 * presents as the key its proof names ([GrantPresenter.Key]): a proof names no persona, so a pass to
 * a persona, or one issued in a persona's name, is never [GrantVerdict.Valid] here.
 *
 * **It reads no clock.** The nonce checks run on [nonces]' own time source and wall clock; the
 * `now` passed to [verify] is read only by [GrantTrust]. That is why [nonces] must be the instance
 * the server's nonce route issues from: no other can check its nonces, and none other keeps its time.
 *
 * Holds no state of its own, so one gate is safe to share across threads: the spent set is
 * [nonces]', and two concurrent presentations of one proof meet there, at one insert.
 *
 * @param keyStore the server's own device key store: its key is the one issuer the gate trusts.
 * @param revocations the revocations the server's rooms use, consulted on every pass.
 * @param audiences the origins the server answers on, as `scheme://host[:port]`, each compared
 *   exactly with a proof's [DeviceProof.audience]. A proof's audience is mapped from `ws` to `http`
 *   and `wss` to `https`, so list the `http`/`https` form. Configure them; never derive them from a
 *   request's `Host` header, which a relaying server writes. A LAN host lists every address it
 *   prints a link for.
 * @param nonces the instance the server's nonce route issues from.
 * @param roomId the room a pass must cover here: a [GrantScope.Room] pass for another id is
 *   [GrantVerdict.WrongScope]. A [GrantScope.AnyRoomOfIssuer] pass covers every gate.
 * @throws IllegalArgumentException when [audiences] is empty.
 * @sample us.tractat.kuilt.identity.sampleDeviceProofGate
 */
public class DeviceProofGate(
    private val keyStore: DeviceKeyStore,
    private val revocations: RevocationList,
    audiences: Set<String>,
    private val nonces: ProofNonces,
    private val roomId: String,
) {
    private val audiences: Set<String> = audiences.toSet()

    init {
        require(this.audiences.isNotEmpty()) { "a device proof gate answers on no audience" }
    }

    /**
     * The verdict on [proof], the [DeviceProof.wire] bytes a device presented on the request path
     * [resource], with the [pass] it presented beside it, or `null` when it presented none. [now] is
     * the wall clock in epoch milliseconds, read only to check the pass.
     *
     * Spends the proof's nonce when, and only when, every check up to the spend passes.
     *
     * Never throws on a bad proof or pass: every defect is a verdict.
     *
     * @throws IllegalStateException when this platform's cryptographic provider cannot run here, or
     *   when a pass came and the server's key store cannot give its key.
     */
    public suspend fun verify(proof: ByteArray, pass: Grant?, resource: String, now: Long): DeviceProofVerdict {
        val decoded = DeviceProof.decode(proof) ?: return DeviceProofVerdict.Malformed
        if (decoded.audience !in audiences || decoded.resource != resource) return DeviceProofVerdict.WrongAudience
        val fresh = when (val check = nonces.check(decoded.nonce)) {
            NonceCheck.Unknown -> return DeviceProofVerdict.UnknownNonce
            NonceCheck.Expired -> return DeviceProofVerdict.ExpiredNonce
            is NonceCheck.Fresh -> check
        }
        if (!decoded.isSignedBySubject(keyStore.keyScheme)) return DeviceProofVerdict.BadSignature
        when (nonces.spend(fresh)) {
            NonceSpend.Spent -> Unit
            NonceSpend.Replayed -> return DeviceProofVerdict.Replayed
            NonceSpend.Expired -> return DeviceProofVerdict.ExpiredNonce
            NonceSpend.Overloaded -> return DeviceProofVerdict.Overloaded
        }
        return DeviceProofVerdict.Proven(decoded.subject, pass?.let { trust().verify(it, GrantPresenter.Key(decoded.subject), roomId, now) })
    }

    /**
     * A fresh nonce from this gate's own [nonces], the one a device signs its next proof over: what
     * the server's nonce route serves. Issuing through the gate, rather than through a
     * [ProofNonces] held beside it, means a route cannot serve nonces this gate never accepts.
     *
     * @throws IllegalStateException when this platform's cryptographic provider cannot run here.
     */
    public suspend fun issueNonce(): ByteArray = nonces.issue()

    /** The trust a room on [keyStore] would hold: its own key the one issuer, checked in its scheme. */
    private suspend fun trust(): GrantTrust = GrantTrust(GrantHost.Key(keyStore.deviceKey().id), revocations, keyStore.keyScheme)

    override fun toString(): String = "DeviceProofGate(audiences=$audiences, roomId=$roomId)"
}

/**
 * What [DeviceProofGate.verify] made of a device's proof: [Proven], or the first reason it is not.
 * Every verdict but [Proven] means the request carries no proven key.
 */
public sealed interface DeviceProofVerdict {
    /**
     * The device holds [key]: the proof was made out to this server and path, over a fresh nonce of
     * its own, which it has now spent, under [key]'s signature.
     *
     * [pass] is the [GrantTrust] verdict on the pass the device presented, or `null` when it
     * presented none. Only [GrantVerdict.Valid] means this server knows the device; every other
     * value, and `null`, means a newcomer.
     *
     * Only [DeviceProofGate] makes one, so holding a [Proven] is holding a key a gate proved.
     */
    public class Proven internal constructor(
        /** The key the device proved it holds. */
        public val key: DidKey,
        /** The verdict on the pass the device presented beside the proof, or `null` when it presented none. */
        public val pass: GrantVerdict?,
    ) : DeviceProofVerdict {
        override fun equals(other: Any?): Boolean = other is Proven && key == other.key && pass == other.pass

        override fun hashCode(): Int = 31 * key.hashCode() + pass.hashCode()

        override fun toString(): String = "Proven(key=${key.value}, pass=$pass)"
    }

    /** Not a device proof, or one whose reserved channel-binding field is filled. A bug in the client: no retry. */
    public data object Malformed : DeviceProofVerdict

    /**
     * Made out to an origin this server does not answer on, or for another path. A configuration
     * fault, or a proof relayed through another server: no retry.
     */
    public data object WrongAudience : DeviceProofVerdict

    /** Over a nonce this server did not issue, or issued before a restart or a new secret. Fetch a nonce and retry once. */
    public data object UnknownNonce : DeviceProofVerdict

    /** Over a nonce that is no longer good, found at its check or at its spend. Fetch a nonce and retry once. */
    public data object ExpiredNonce : DeviceProofVerdict

    /** Not signed by the key it names. Its nonce is not spent, so the device holding it can still use it. No retry. */
    public data object BadSignature : DeviceProofVerdict

    /** Over a nonce already spent, whoever spent it. Fetch a nonce for every dial. */
    public data object Replayed : DeviceProofVerdict

    /** The server holds as many live spent nonces as it can, and refuses rather than forget one. Back off. */
    public data object Overloaded : DeviceProofVerdict
}
