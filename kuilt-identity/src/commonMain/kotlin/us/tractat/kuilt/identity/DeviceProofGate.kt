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
 * 7. [DeviceProofVerdict.Proven], carrying the persona the proof claims, unjudged, and the
 *    [GrantTrust] verdict on the pass, if one came, judged for the key alone.
 *
 * The cheap checks come first, and nothing before the signature touches the spent set. So someone
 * who saw a nonce in flight cannot burn it with a garbage signature, and a proof made out to another
 * server is refused without reading the nonce at all.
 *
 * **A persona is judged in a second step, [judgePersona].** A proof that names a
 * [persona][DeviceProof.persona] signs it, so the network cannot move a device's proof into another
 * persona (ProVerif finding F6). But anyone can make a persona whose graph lists a stranger's key, so
 * the name alone proves nothing, and [verify] only records it as
 * [DeviceProofVerdict.Proven.claimed]. The persona's statements arrive in the first frame after the
 * upgrade, after [verify] has spent the nonce, so the server passes them to [judgePersona] then. It
 * reads [personas]' graph of the persona, merges in what the device presented, and answers
 * [PersonaVerdict.Proven] only when that graph holds the key [valid][PersonaGraph.isValid] now, and
 * [PersonaVerdict.Unproven], a refusal, when it does not. A device whose persona the server already
 * holds presents nothing, and the cache's graph decides. A revocation in the cache counts whether or
 * not the device presents it, so a revoked key never proves its persona. Asked the other question,
 * [PersonaGraph.hasAuthorityAsDevice], a revoked key would still pass: it keeps authority in its own
 * context, which is how a revoked owner revokes a thief back.
 *
 * The gate writes nothing to [personas]: what the device presented is judged for this one check and
 * dropped. Keeping news, and caching a persona once the app admits it, is
 * [PersonaCache.merge]'s, with the `presenterAdmitted` only the app can answer.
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
 * a fake store stays on virtual time. The gate checks as that key ([GrantHost.Key]), so a pass
 * issued in a persona's name is never [GrantVerdict.Valid] here. The device presents as the key its
 * proof names ([GrantPresenter.Key]), or, once its persona is proven, as that persona's device
 * ([GrantPresenter.PersonaKey]) in [PersonaVerdict.Proven.pass]. [GrantTrust] judges a pass to a
 * persona against [personas] alone,
 * never against what the device presented, so a pass to a persona is good only for a persona the
 * server holds: one it issued a pass to records it ([PersonaCache.recordPassIssuedTo]). The gate checks
 * no delegation, so a pass given to an agent on its person's ([Grant.basis]) is
 * [GrantVerdict.DelegationNotShown] here, never [GrantVerdict.Valid].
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
 * @param personas the persona graphs the server's rooms keep, read by every [judgePersona] and on
 *   every pass to a persona, and never written. Built on [keyStore]'s [DeviceKeyStore.keyScheme].
 *   Required, so a revocation the server heard counts whether or not a device presents it.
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
 * @sample us.tractat.kuilt.identity.samplePersonaDeviceProofGate
 */
public class DeviceProofGate(
    private val keyStore: DeviceKeyStore,
    private val revocations: RevocationList,
    private val personas: PersonaCache,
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
        val verdict = pass?.let { trust().verify(it, GrantPresenter.Key(decoded.subject), roomId, now) }
        return DeviceProofVerdict.Proven(decoded.subject, verdict, decoded.persona, pass)
    }

    /**
     * Whether [proven]'s key speaks for the persona its proof [claimed][DeviceProofVerdict.Proven.claimed],
     * judged on [presented], the persona statements the device sent in the first frame after the
     * upgrade, over [personas]' graph of that persona. [now] is the wall clock in epoch milliseconds,
     * read only to check the pass again, now as the persona's device.
     *
     * Answers, in order:
     * 1. [PersonaVerdict.TooLarge] when [presented]'s wires come to more than
     *    [MAX_PRESENTED_BYTES], before any statement is read.
     * 2. [PersonaVerdict.Unproven], a refusal, when any statement in [presented] carries more than one
     *    signature, before any is checked. A graph stores one signature a copy, so no honest device
     *    sends more, and each extra one would be one more for the server to check. A room refuses the
     *    same.
     * 3. [PersonaVerdict.Unproven] when the graph does not hold the key
     *    [valid][PersonaGraph.isValid] now: a revoked key, a key the persona never endorsed, a persona
     *    the server does not hold and the device presented no inception for.
     * 4. [PersonaVerdict.Proven], with the pass judged for [GrantPresenter.PersonaKey].
     *
     * Only the statements about the claimed persona are merged; none is kept. Holding [proven] is
     * what lets a caller ask, so the nonce is already spent and no graph is merged for a key that has
     * not proven itself.
     *
     * @throws IllegalArgumentException when [proven]'s proof claimed no persona: there is nothing to judge.
     * @throws IllegalStateException when this platform's cryptographic provider cannot run here.
     */
    public suspend fun judgePersona(proven: DeviceProofVerdict.Proven, presented: Collection<PersonaStatement>, now: Long): PersonaVerdict {
        val claimed = requireNotNull(proven.claimed) { "a proof that claimed no persona has none to judge" }
        if (presented.sumOf { it.wire.size.toLong() } > MAX_PRESENTED_BYTES) return PersonaVerdict.TooLarge
        if (!presented.all { it.listsOneSignature }) return PersonaVerdict.Unproven(proven.key, claimed)
        if (!speaksFor(claimed, proven.key, presented)) return PersonaVerdict.Unproven(proven.key, claimed)
        val verdict = proven.presentedPass?.let { trust().verify(it, GrantPresenter.PersonaKey(proven.key, claimed), roomId, now) }
        return PersonaVerdict.Proven(proven.key, claimed, verdict)
    }

    /**
     * Whether [key] speaks for [persona] now: valid in [personas]' graph of it with [presented]'s
     * statements about it merged in, or, when [personas] holds none, in the graph those statements
     * build from the inception among them. [PersonaGraph.isValid], never
     * [PersonaGraph.hasAuthorityAsDevice].
     */
    private suspend fun speaksFor(persona: PersonaId, key: DidKey, presented: Collection<PersonaStatement>): Boolean {
        val own = presented.filter { (it as? PersonaScopedStatement)?.persona == persona }
        val scheme = keyStore.keyScheme
        val base = personas.graph(persona)
            ?: own.filterIsInstance<Inception>().firstNotNullOfOrNull { PersonaGraph.of(it, scheme) }
            ?: return false
        // An inception adds nothing to a graph that has one, and merging it would check it a second time.
        val rest = own.filterNot { it is Inception }
        val judged = if (rest.isEmpty()) base else base.merge(rest, scheme).graph
        return judged.isValid(key)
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
    private suspend fun trust(): GrantTrust = GrantTrust(GrantHost.Key(keyStore.deviceKey().id), revocations, personas, keyStore.keyScheme)

    override fun toString(): String = "DeviceProofGate(audiences=$audiences, roomId=$roomId)"

    public companion object {
        /**
         * The most persona statement bytes [judgePersona] reads for one proof, counted over each
         * statement's wire: 256 KiB, the ceiling a host puts on a minimal proof (personas spec,
         * Decided 32). Past it the answer is [PersonaVerdict.TooLarge]; the remedy is the persona's
         * compaction, never a cut path.
         */
        public const val MAX_PRESENTED_BYTES: Int = 256 * 1024
    }
}

/**
 * What [DeviceProofGate.judgePersona] made of a proven key's claim to speak for a persona.
 *
 * @sample us.tractat.kuilt.identity.samplePersonaDeviceProofGate
 */
public sealed interface PersonaVerdict {
    /**
     * [key] speaks for [persona] now, in the server's graph of it with what the device presented.
     * [pass] is the verdict on the pass the device presented, judged for the persona's device, or
     * `null` when it presented none. Only [DeviceProofGate] makes one.
     */
    public class Proven internal constructor(
        /** The key the device proved it holds. */
        public val key: DidKey,
        /** The persona [key] speaks for now. */
        public val persona: PersonaId,
        /** The verdict on the pass, judged for [key] as [persona]'s device, or `null` when none came. */
        public val pass: GrantVerdict?,
    ) : PersonaVerdict {
        override fun equals(other: Any?): Boolean = other is Proven && key == other.key && persona == other.persona && pass == other.pass

        override fun hashCode(): Int = 31 * (31 * key.hashCode() + persona.hashCode()) + pass.hashCode()

        override fun toString(): String = "Proven(key=${key.value}, persona=$persona, pass=$pass)"
    }

    /**
     * Refused: [key] claimed [claimed], and the graph does not hold it valid there now, or a statement
     * presented carries more than one signature, which no honest device's does. It is still
     * the key the device proved, but not as [claimed]'s device, and it is distinct from a device that
     * dialled as itself, whose [DeviceProofVerdict.Proven.claimed] is `null`.
     */
    public data class Unproven(
        /** The key the device proved it holds. */
        public val key: DidKey,
        /** The persona the proof claimed. */
        public val claimed: PersonaId,
    ) : PersonaVerdict

    /** The statements presented come to more than [DeviceProofGate.MAX_PRESENTED_BYTES]. Refused unread. */
    public data object TooLarge : PersonaVerdict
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
     * [claimed] is the persona the proof signs, unjudged, or `null` for a device that dialled as
     * itself. A claim proves nothing until [DeviceProofGate.judgePersona] answers
     * [PersonaVerdict.Proven] for it.
     *
     * [pass] is the [GrantTrust] verdict on the pass the device presented, judged for [key] alone,
     * or `null` when it presented none. Only [GrantVerdict.Valid] means this server knows the device;
     * every other value, and `null`, means a newcomer. A pass to a persona is judged for the persona
     * in [PersonaVerdict.Proven.pass].
     *
     * Only [DeviceProofGate] makes one, so holding a [Proven] is holding a key a gate proved.
     */
    public class Proven internal constructor(
        /** The key the device proved it holds. */
        public val key: DidKey,
        /** The verdict on the pass the device presented beside the proof, or `null` when it presented none. */
        public val pass: GrantVerdict?,
        /** The persona the proof claims, unjudged, or `null` when it claims none. */
        public val claimed: PersonaId?,
        /** The pass the device presented, kept for [DeviceProofGate.judgePersona]. */
        internal val presentedPass: Grant?,
    ) : DeviceProofVerdict {
        override fun equals(other: Any?): Boolean = other is Proven && key == other.key && pass == other.pass && claimed == other.claimed

        override fun hashCode(): Int = 31 * (31 * key.hashCode() + pass.hashCode()) + claimed.hashCode()

        override fun toString(): String =
            if (claimed == null) "Proven(key=${key.value}, pass=$pass)" else "Proven(key=${key.value}, claimed=$claimed, pass=$pass)"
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
