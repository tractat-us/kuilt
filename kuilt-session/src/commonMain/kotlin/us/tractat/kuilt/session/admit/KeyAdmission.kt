@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.session.admit

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.AdmissionProof
import us.tractat.kuilt.identity.Challenge
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.EchoedTarget
import us.tractat.kuilt.identity.HostRosterEntry
import us.tractat.kuilt.identity.HostWelcome
import us.tractat.kuilt.identity.IdentityInternalApi
import us.tractat.kuilt.identity.Inception
import us.tractat.kuilt.identity.KeyScheme
import us.tractat.kuilt.identity.PersonaGraph
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.identity.PersonaScopedStatement
import us.tractat.kuilt.identity.PersonaStatement
import us.tractat.kuilt.identity.StatementDecoding
import us.tractat.kuilt.identity.StatementRefusal
import us.tractat.kuilt.identity.merge
import us.tractat.kuilt.identity.requireSignableText
import us.tractat.kuilt.session.partition.RoomId

/**
 * The two checks of the key-proving exchange (#3211), kept out of `SeamRoom` so the room grows only
 * by its call sites:
 *
 * ```
 * joiner                                         host
 *   Hello(key, joinerNonce, …)            ─▶
 *                                          ◀─  Challenge(signed by the host's key)
 *   answerChallenge: check it, sign a proof
 *   Proof(signed by the joiner's key)     ─▶
 *                                              checkProof: against the pending challenge
 *                                          ◀─  Welcome   or   Reject(BadProof)
 * ```
 *
 * Both are pure apart from [KeyScheme]: they read no room state and send nothing. A scheme that
 * cannot run on this platform throws `IllegalStateException` out of either; a bad signature is never
 * a throw.
 *
 * The challenge and the proof are version 2 (personas Task 5.2), which carry the target room and
 * the personas; version 1 is neither signed nor read since protocol 17 (personas Task 10.1). A
 * joiner admitted as a persona shows the statements behind it beside the proof, and [judgePersona] is
 * the host's check of them.
 *
 * The host signs the direct `Welcome` (personas Task 5.3) and shows its own persona statements
 * beside it; [checkWelcome] is the joiner's check of both, by the rule [judgeStatements] applies on
 * the host.
 */
internal object KeyAdmission {

    /**
     * Refuses a [roomId] or [deviceId] the exchange could never sign, for an entry point to call
     * before it builds a room: a host signs its room id into every challenge, and a joiner signs its
     * device id into every proof. A value with an unpaired surrogate, or whose UTF-8 is longer than a
     * layout field, would otherwise fail inside the exchange — as a retryable refusal the joiner can
     * never get past, or as a join that times out — where the caller that passed it cannot see why.
     *
     * The rule is the statements' own ([requireSignableText]), so it cannot drift from what `sign`
     * accepts.
     *
     * @throws IllegalArgumentException when either value cannot be signed.
     */
    fun requireSignable(roomId: RoomId? = null, deviceId: String? = null) {
        if (roomId != null) requireSignableText(roomId.value, "roomId")
        if (deviceId != null) requireSignableText(deviceId, "deviceId")
    }

    /**
     * Refuses a host whose [HostAdmission.personas] checks signatures in another scheme than its
     * device's [scheme], or accepts other passkey origins ([KeyScheme.passkeyOrigins]), for an entry
     * point to call before it opens a seam. Such a cache refuses every
     * statement a joiner signs, so it would cache nothing and refuse no revoked device, silently; and a
     * refusal after the seam is open would leave the seam behind.
     *
     * @throws IllegalArgumentException when the two schemes differ.
     */
    fun requirePersonaScheme(admission: HostAdmission?, scheme: KeyScheme) {
        require(admission?.personas?.checksSignaturesLike(scheme) != false) {
            "HostAdmission.personas checks signatures in another key scheme, or accepts other passkey origins, than this " +
                "room's device ($scheme): build it from the room's key store, as PersonaCache.inMemory(bound, keys) or " +
                "PersonaCache.open(store, bound, keys)"
        }
    }

    /**
     * What a joiner's challenge signs beyond the exchange itself: the [target] the host checked,
     * inside the signed bytes (ProVerif finding F4), which is the Hello's target when it equals the
     * host's own room key, and `null` otherwise.
     */
    internal class ChallengeForm(val target: EchoedTarget?)

    /**
     * The challenge form a host whose own room key is [hostRoomKey] signs for [hello], or `null` when
     * the Hello's target cannot be echoed: a Hello whose target holds an unpaired surrogate or more
     * than 65 534 bytes of UTF-8 ([EchoedTarget.ofOrNull]). The host refuses that Hello rather than
     * sign a challenge it cannot build.
     *
     * The host signs a target only when it has checked it against [hostRoomKey] (#4086). A host with no
     * room key has nothing to check it against, so it signs `null`, and a joiner that named a target
     * refuses the challenge: echoing it unchecked would vouch for a room this host never claimed, and
     * a joiner whose frames were redirected to it would be admitted believing it was in the room it
     * asked for. This is the host `admission-v2.pv` models, which goes on only for no target or its
     * own room.
     */
    fun challengeForm(hello: AdmitMessage.Hello, hostRoomKey: String?): ChallengeForm? {
        val target = hello.targetRoom ?: return ChallengeForm(null)
        val echoable = EchoedTarget.ofOrNull(target) ?: return null
        return ChallengeForm(echoable.takeIf { target == hostRoomKey })
    }

    /**
     * The wire form of the challenge [host] signs for [joiner]'s Hello, which sent [joinerNonce]:
     * this room ([roomId]), this host's peer id ([hostPeerId]), and the fresh [hostNonce] the proof
     * must sign over, as a version-2 challenge, which also signs [hostPersona], the persona this host
     * acts as, and [form]'s target.
     *
     * @throws IllegalArgumentException when a string cannot be signed (an unpaired surrogate, or
     *   longer than a layout field).
     * @throws IllegalStateException when [host] cannot sign here.
     */
    suspend fun signChallenge(
        host: DeviceKey,
        hostPersona: PersonaId?,
        form: ChallengeForm,
        roomId: String,
        hostPeerId: PeerId,
        joiner: PeerId,
        joinerNonce: ByteArray,
        hostNonce: ByteArray,
    ): ByteArray = Challenge.signV2(host, hostPersona, roomId, form.target, hostPeerId.value, joiner.value, joinerNonce, hostNonce).wire

    /** Why a [checkProof] refused a proof. Logged, never sent: the joiner hears only `BadProof`. */
    internal enum class ProofFault {
        Undecodable,
        WrongRoom,
        WrongHostKey,
        WrongHostPeer,
        WrongJoinerPeer,
        WrongNonce,
        WrongDeviceId,
        WrongHostPersona,
        BadSignature,
    }

    /**
     * Whether [statement] is the proof the pending challenge asked for: `null` when it is, else what
     * is wrong with it. The proof must name this room ([roomId]), this host by its key ([hostKey]) and
     * peer id ([hostPeerId]), the fabric [sender] it arrived from as the joiner, the device id the
     * joiner's Hello sent (`""` for none, as [AdmissionProof.signV2] writes it), and the nonce this
     * host chose for [pending]; and it must be signed by the key that Hello named. A version-1 proof,
     * which signs neither persona, does not decode (personas Task 10.1), so a joiner cannot answer with
     * one.
     *
     * The proof must also name [hostPersona], the persona this host acts as and so the one
     * its challenge named, or `null` when it acts as its device (ProVerif finding F1). The joiner signs
     * the host persona it was shown, so a thief holding this host's key, who showed the joiner another
     * persona listing that key, cannot have the joiner admitted here as though it had joined this one.
     *
     * The signature is checked last, so a proof that is wrong in any field costs no verify.
     */
    suspend fun checkProof(
        statement: ByteArray,
        pending: PendingChallenges.Pending,
        roomId: String,
        hostKey: DidKey,
        hostPersona: PersonaId?,
        hostPeerId: PeerId,
        sender: PeerId,
        scheme: KeyScheme,
    ): ProofFault? {
        val proof = AdmissionProof.decode(statement) ?: return ProofFault.Undecodable
        return when {
            proof.roomId != roomId -> ProofFault.WrongRoom
            proof.hostKey != hostKey -> ProofFault.WrongHostKey
            proof.hostPeerId != hostPeerId.value -> ProofFault.WrongHostPeer
            proof.joinerPeerId != sender.value -> ProofFault.WrongJoinerPeer
            !proof.hostNonce.contentEquals(pending.hostNonce) -> ProofFault.WrongNonce
            proof.deviceId != pending.keyed.hello.deviceId.orEmpty() -> ProofFault.WrongDeviceId
            proof.hostPersona != hostPersona -> ProofFault.WrongHostPersona
            !proof.isSignedBy(pending.keyed.key, scheme) -> ProofFault.BadSignature
            else -> null
        }
    }

    /** What [answerChallenge] made of a challenge. */
    internal sealed interface ChallengeAnswer {
        /**
         * Answered: the [challenge] the host proved its key with, and the proof answering it. The
         * joiner keeps the challenge, since the `Welcome` that admits it must be signed over the same
         * exchange ([checkWelcome]).
         */
        class Answer(val challenge: Challenge, val proof: AdmissionProof) : ChallengeAnswer {
            val hostKey: DidKey get() = challenge.hostKey
        }

        /** Not one to answer, for [reason]; the joiner sends nothing. */
        class Ignored(val reason: String) : ChallengeAnswer
    }

    /**
     * The joiner's answer to the challenge in [statement] from the fabric [sender], or why it is not
     * one to answer: it does not decode, it names another joiner than [selfId], it does not echo
     * [latestNonce] (the nonce of this joiner's latest Hello, `null` before the first), or it is not
     * signed by the key it names.
     *
     * The challenge echoes the target the joiner's Hello named, inside the signed bytes, and the
     * joiner answers only one echoing [helloTarget], its own Hello's (`null` when it named none): the
     * Hello travels unsigned, so the host's own target check guards against accidents, and this is the
     * check an attacker cannot pass (ProVerif finding F4). The proof signs [persona] (the persona this
     * joiner asks to be admitted as, `null` when it joins as its device) and the host persona the
     * challenge named.
     *
     * A version-1 challenge, which signs no target, does not decode, so it is never answered
     * (personas Task 10.1): an attacker who rewrites a device joiner's Hello to an older version draws
     * a refusal, never a challenge this joiner would answer.
     *
     * The proof names [sender] as the host's peer id — never the id the challenge carries — so a
     * challenge forwarded from somewhere else proves nothing to the host it was forwarded to. Every
     * challenge is answered on its own merits: on a flat fabric a co-joiner's stray challenge is
     * answered too, and costs the real host's nothing.
     *
     * @throws IllegalArgumentException when [deviceId] cannot be signed (an unpaired surrogate, or
     *   longer than a layout field).
     */
    suspend fun answerChallenge(
        statement: ByteArray,
        latestNonce: ByteArray?,
        helloTarget: String?,
        selfId: PeerId,
        sender: PeerId,
        scheme: KeyScheme,
        joiner: DeviceKey,
        persona: PersonaId?,
        deviceId: String?,
    ): ChallengeAnswer {
        val challenge = Challenge.decode(statement) ?: return ChallengeAnswer.Ignored("it does not decode")
        if (latestNonce == null || !challenge.joinerNonce.contentEquals(latestNonce)) {
            return ChallengeAnswer.Ignored("it answers no Hello this joiner is waiting on")
        }
        if (challenge.joinerPeerId != selfId.value) return ChallengeAnswer.Ignored("it names another joiner")
        if (challenge.targetRoom != helloTarget) {
            return ChallengeAnswer.Ignored("it is signed for another room than this joiner's Hello named")
        }
        if (!challenge.isSignedByHost(scheme)) return ChallengeAnswer.Ignored("it is not signed by the key it names")
        val proof = AdmissionProof.signV2(
            joiner = joiner,
            joinerPersona = persona,
            roomId = challenge.roomId,
            hostKey = challenge.hostKey,
            hostPersona = challenge.hostPersona,
            hostPeerId = sender.value,
            joinerPeerId = selfId.value,
            deviceId = deviceId,
            hostNonce = challenge.hostNonce,
        )
        return ChallengeAnswer.Answer(challenge, proof)
    }

    /**
     * The most persona statement bytes a host reads beside one proof, counted over each statement's
     * wire: 256 KiB (personas spec, Decided 32). Past it the joiner is refused
     * [RejectCode.ProofTooLarge] unread.
     */
    const val MAX_PERSONA_PROOF_BYTES: Int = 256 * 1024

    /**
     * The news budget a joiner's proof is built to: 16 KiB in all, minimal proof included (personas
     * spec, Decided 32). A minimal proof larger than this still goes whole, and news that does not
     * fit is dropped, not sent later.
     */
    const val PERSONA_PROOF_BUDGET_BYTES: Int = 16 * 1024

    /**
     * What a joiner's proof claims about its persona: that [key] speaks for [persona], shown by
     * [statements], the ones beside the proof that decode and are about [persona]. Read once, when the
     * proof arrives, and judged as often as the host's [PersonaCache][us.tractat.kuilt.identity.PersonaCache]
     * changes before it decides ([judgeClaim]). Nothing in it is trusted until judged: a statement in it
     * may not verify, and only a judgement checks.
     */
    class PersonaClaim(val persona: PersonaId, val key: DidKey, val statements: List<PersonaStatement>)

    /** What [judgePersona] or [judgeStatements] made of the persona a key is shown to speak for. */
    internal sealed interface PersonaJudgement {
        /** The proof asks to be admitted as the joiner's device: there is no persona to judge. */
        data object AsDevice : PersonaJudgement

        /**
         * The statements, beside [against], hold the proof's key valid for [claim]'s persona now.
         * [against] is what the host knew of that persona when it judged, read from its cache: `null`
         * when it knew nothing, or for a joiner judging a host, which keeps no cache.
         */
        class Proven(val claim: PersonaClaim, val against: PersonaGraph?) : PersonaJudgement {
            val persona: PersonaId get() = claim.persona
        }

        /**
         * They do not: refuse [RejectCode.PersonaUnproven]. [claim] is what was read, for the host to
         * keep the news in it once refused; `null` when nothing was, since a copy carried more than one
         * signature.
         */
        class Unproven(val claim: PersonaClaim?) : PersonaJudgement

        /**
         * They do not, and at least one statement presented was refused for a key or signature in an
         * algorithm this build cannot read: refuse [RejectCode.UnsupportedAlgorithm] (spec § Crypto
         * agility A1), so a persona holding a newer key than this host understands hears why. [claim]
         * is what was read, as for [Unproven].
         */
        class UnsupportedAlgorithm(val claim: PersonaClaim) : PersonaJudgement

        /** They come to more than [MAX_PERSONA_PROOF_BYTES]: refuse [RejectCode.ProofTooLarge], unread. */
        data object TooLarge : PersonaJudgement
    }

    /**
     * Whether [key], which signed the proof in [statement] (already checked by [checkProof]), speaks
     * for the persona that proof names, judged on [presented], the statement wires the joiner showed
     * beside it, and on [known], what the host's cache holds of that persona when it is asked. The rule
     * is [us.tractat.kuilt.identity.DeviceProofGate]'s `judgePersona`, the one a hub link's gate
     * applies:
     *
     * 1. A proof naming no persona is [PersonaJudgement.AsDevice], whatever came beside it: nothing
     *    presented is read, and [known] is not asked.
     * 2. Otherwise [judgeStatements], against what [known] answers for the persona the proof names.
     *
     * [known] is read here, once, so a judgement says which cache entry it was made against
     * ([PersonaJudgement.Proven.against]), and a host that finds its cache changed by the time it
     * decides judges again ([judgeClaim]) rather than seat on an older read (ProVerif finding F5).
     *
     * @throws IllegalStateException when [scheme] cannot run on this platform at all, which is not a
     *   verdict on any signature.
     */
    suspend fun judgePersona(
        statement: ByteArray,
        key: DidKey,
        presented: List<ByteArray>,
        scheme: KeyScheme,
        known: (PersonaId) -> PersonaGraph?,
    ): PersonaJudgement {
        val claimed = AdmissionProof.decode(statement)?.joinerPersona ?: return PersonaJudgement.AsDevice
        return judgeStatements(claimed, key, presented, scheme, known)
    }

    /**
     * Whether [presented], statement wires shown beside a signed statement naming [claimed], hold [key]
     * [valid][PersonaGraph.isValid] in [claimed] now, beside what [known] holds of it: the trust rule of
     * spec Decided 32, one rule for a host judging a joiner ([judgePersona]) and a joiner judging a host
     * ([checkWelcome]), which knows nothing beforehand.
     *
     * 1. [PersonaJudgement.TooLarge] when [presented] comes to more than [MAX_PERSONA_PROOF_BYTES],
     *    before any statement is decoded.
     * 2. [PersonaJudgement.Unproven], reading nothing, when any copy carries more than one signature,
     *    before any is checked.
     * 3. Otherwise the statements about [claimed] alone are read into a [PersonaClaim], so every
     *    statement trusted links back by hash to [claimed], and judged by [judgeClaim] against what
     *    [known] answers for [claimed].
     * 4. A claim [judgeClaim] finds [PersonaJudgement.Unproven] is
     *    [PersonaJudgement.UnsupportedAlgorithm] instead when any presented wire was refused for an
     *    algorithm this build cannot read (spec § Crypto agility A1). Only then: a statement this
     *    build cannot read beside a proof that holds anyway costs nothing, since it may be news this
     *    host need not understand.
     *
     * Never [PersonaJudgement.AsDevice]: there is always a persona to judge here.
     *
     * @throws IllegalStateException when [scheme] cannot run on this platform at all.
     */
    suspend fun judgeStatements(
        claimed: PersonaId,
        key: DidKey,
        presented: List<ByteArray>,
        scheme: KeyScheme,
        known: (PersonaId) -> PersonaGraph?,
    ): PersonaJudgement {
        if (presented.sumOf { it.size.toLong() } > MAX_PERSONA_PROOF_BYTES) return PersonaJudgement.TooLarge
        val readings = presented.map(PersonaStatement::decodeOrRefusal)
        val decoded = readings.mapNotNull { (it as? StatementDecoding.Decoded)?.statement }
        // A copy a graph stores, and so every copy `proofFor` sends, carries one signature. A copy
        // carrying more is no honest joiner's, and each extra proposer signature on it is one more the
        // merge may check, up to 65 535 a copy: refused whole, before any is checked.
        if (decoded.any { it.signatures.size != 1 }) return PersonaJudgement.Unproven(claim = null)
        val own = decoded.filter { (it as? PersonaScopedStatement)?.persona == claimed }
        val judged = judgeClaim(PersonaClaim(claimed, key, own), known(claimed), scheme)
        val unreadable = readings.any { (it as? StatementDecoding.Refused)?.reason == StatementRefusal.UnsupportedAlgorithm }
        return if (judged is PersonaJudgement.Unproven && judged.claim != null && unreadable) PersonaJudgement.UnsupportedAlgorithm(judged.claim) else judged
    }

    /**
     * [claim] judged against [known], what the host holds of its persona (`null` for nothing): the
     * graph is [known], or, when that is `null`, the one the claim's own inception builds, and the
     * claim's other statements are merged into it, each checked there. [PersonaJudgement.Proven] only
     * when that graph holds the claim's key [valid][PersonaGraph.isValid] now: never `hasAuthority`,
     * which a revoked key keeps in its own context. So a revocation or retirement in [known] refuses a
     * key whose own statements leave it out, and a retired [known] (a tombstone) refuses every key.
     *
     * Nothing is kept here: the merged graph is judged and dropped, and [known] is not changed. What the
     * host keeps, it merges into its cache afterwards: a proven claim's revocations and retirements
     * before the host decides, and the rest once it has admitted the joiner ([HostAdmission.personas]).
     *
     * @throws IllegalStateException when [scheme] cannot run on this platform at all.
     */
    suspend fun judgeClaim(claim: PersonaClaim, known: PersonaGraph?, scheme: KeyScheme): PersonaJudgement {
        val base = known?.takeIf { it.persona == claim.persona }
            ?: claim.statements.filterIsInstance<Inception>().firstNotNullOfOrNull { PersonaGraph.of(it, scheme) }
            ?: return PersonaJudgement.Unproven(claim)
        val judged = base.merge(claim.statements.filterNot { it is Inception }, scheme).graph
        return if (judged.persona == claim.persona && judged.isValid(claim.key)) PersonaJudgement.Proven(claim, known) else PersonaJudgement.Unproven(claim)
    }

    /** What [checkWelcome] made of the direct `Welcome` answering this joiner's latest Hello. */
    internal sealed interface WelcomeVerdict {
        /** Admitted, by a host acting as [hostPersona] (`null` for its device). */
        class Accepted(val hostPersona: PersonaId?) : WelcomeVerdict

        /** Not a `Welcome` to take, for [reason]: the joiner drops it and keeps waiting. */
        class Refused(val reason: String) : WelcomeVerdict
    }

    /**
     * The joiner's check of the direct [welcome] answering its latest Hello, against [challenge], the
     * challenge from that `Welcome`'s sender it answered ([ChallengeAnswer.Answer.challenge]).
     *
     * The `Welcome` must carry a [HostWelcome] (ProVerif finding F3) that decodes, names the exchange
     * the challenge did — its room, its host key and persona, both nonces — and this joiner as [joiner]
     * and [joinerPersona], is signed by the challenge's key, and signs the very Hello nonce the
     * `Welcome` answers ([AdmitMessage.Welcome.answers]), which travels unsigned beside it. The signed welcome must be its version 2 (spec § A9), which also signs what
     * the `Welcome` carries beside it: its membership, its return kind ([signedByte]), the previous
     * peer id it names, and its pass, by digest. Any of them rewritten, stripped or swapped on the path
     * is refused, so a pass the joiner keeps is the one its host signed for this exchange. So is a
     * room, key or persona on the `Welcome` other than the signed one, since the joiner reads each off
     * the `Welcome`. That is checked first, and only then are the host's statements read: when the
     * challenge named a host persona, [judgeStatements] must find the challenge key valid in it now. A
     * host acting as its device shows none, and anything beside its `Welcome` is not read.
     *
     * An unsigned `Welcome` admits nobody. Until protocol 17 a device joiner took one after a
     * version-1 challenge, which an attacker could draw by rewriting its Hello downward (ProVerif
     * finding F3); a version-1 challenge is no longer answered (personas Task 10.1), so every
     * exchange this joiner completes is a version-2 one.
     *
     * This check alone does not make a `Welcome` single-use. The caller ties [challenge] to the
     * joiner's latest Hello, takes one `Welcome` per Hello from each sender, and answers no second
     * challenge for a Hello that sender's `Welcome` already admitted. So a signed `Welcome` from an
     * earlier exchange cannot be replayed under a later Hello's nonce, nor taken twice for one Hello.
     *
     * A refused `Welcome` admits nothing and ends nothing: anyone who can put a frame on the link could
     * send one, so the joiner keeps waiting, and the real host's `Welcome`, or the admit deadline, ends
     * the attempt.
     *
     * @throws IllegalStateException when [scheme] cannot run on this platform at all.
     */
    suspend fun checkWelcome(
        welcome: AdmitMessage.Welcome,
        challenge: Challenge,
        joiner: DidKey,
        joinerPersona: PersonaId?,
        scheme: KeyScheme,
    ): WelcomeVerdict {
        val wire = welcome.hostWelcome ?: return WelcomeVerdict.Refused("it is unsigned, after a version-2 challenge")
        val signed = HostWelcome.decode(wire) ?: return WelcomeVerdict.Refused("its signed welcome does not decode")
        // Every host this joiner can meet signs version 2 (spec § A9), and version 2 is all that
        // decodes: a version-1 welcome, from a host before protocol 13 or a broken one, stopped above.
        val fault = when {
            signed.membership != welcome.membership -> "its membership is not the one it signs"
            signed.returnKind != signedByte(welcome.returnKind) -> "its return kind is not the one it signs"
            signed.previousPeerId != welcome.previousPeerId -> "its previous peer id is not the one it signs"
            !signed.signsGrant(welcome.grant) -> "its pass is not the one it signs"
            // The exchange's own fields, under other names: the joiner reads each off the Welcome, so
            // each must be the one signed, as well as the one its exchange expects.
            welcome.roomId != signed.roomId -> "its room is not the one it signs"
            welcome.key != signed.joinerKey -> "its key is not the one it signs"
            welcome.persona != signed.joinerPersona?.value -> "its persona is not the one it signs"
            signed.hostKey != challenge.hostKey -> "it names another host key than the challenge"
            signed.roomId != challenge.roomId -> "it names another room than the challenge"
            signed.hostPersona != challenge.hostPersona -> "it names another host persona than the challenge"
            signed.joinerKey != joiner -> "it admits another key"
            signed.joinerPersona != joinerPersona -> "it admits another persona"
            !signed.joinerNonce.contentEquals(challenge.joinerNonce) -> "it answers another Hello"
            !signed.joinerNonce.contentEquals(welcome.answers) -> "it answers another Hello than it signs"
            !signed.hostNonce.contentEquals(challenge.hostNonce) -> "it names another challenge"
            else -> null
        }
        if (fault != null) return WelcomeVerdict.Refused(fault)
        if (!signed.isSignedByHost(scheme)) return WelcomeVerdict.Refused("the challenge key did not sign it")
        val hostPersona = signed.hostPersona ?: return WelcomeVerdict.Accepted(hostPersona = null)
        // A joiner keeps no persona cache: it judges the host on what the host showed alone.
        return when (judgeStatements(hostPersona, challenge.hostKey, welcome.hostPersonaStatements, scheme, known = { null })) {
            is PersonaJudgement.Proven -> WelcomeVerdict.Accepted(hostPersona)
            PersonaJudgement.TooLarge -> WelcomeVerdict.Refused("its host statements come to more than $MAX_PERSONA_PROOF_BYTES bytes")
            is PersonaJudgement.UnsupportedAlgorithm ->
                WelcomeVerdict.Refused("its host statements use an algorithm this build cannot read, and do not hold the challenge key valid without it")
            is PersonaJudgement.Unproven, PersonaJudgement.AsDevice ->
                WelcomeVerdict.Refused("its host statements do not hold the challenge key valid for ${hostPersona.value}")
        }
    }

    /**
     * A member's check of [welcome], a roster copy or bootstrap `Welcome` naming another member of the
     * room (#4123), against [challenge]: that of the exchange whose direct `Welcome` this member took
     * from its host, or before it took one, the challenge it answered. The key the host proved there,
     * and the room it named.
     *
     * The `Welcome` must carry a [HostRosterEntry] that decodes, names that host key and that room, is
     * signed by that key, and signs every field the member writes into its roster entry: the peer id
     * the `Welcome` names, its key, persona, display name, session id and device id, and the
     * [ReturnKind.Returning] mark with its previous peer id. The room the `Welcome` names beside it
     * must be the signed one, or none, as a bootstrap `Welcome` names none. A direct `Welcome`'s
     * signature carried as the entry does not decode as one, so it is refused like any other.
     *
     * A refused `Welcome` adds nobody and ends nothing: anyone who can put a frame on the link under the
     * host's peer id could send one.
     *
     * It names no time, so an entry the host signed while a member was seated can be shown again after
     * that member has left; this check does not tell the two apart.
     *
     * @throws IllegalStateException when [scheme] cannot run on this platform at all.
     */
    suspend fun checkRosterEntry(welcome: AdmitMessage.Welcome, challenge: Challenge, scheme: KeyScheme): RosterVerdict {
        val wire = welcome.rosterEntry ?: return RosterVerdict.Refused("it is unsigned")
        val entry = HostRosterEntry.decode(wire) ?: return RosterVerdict.Refused("its signed entry does not decode")
        val fault = when {
            entry.hostKey != challenge.hostKey -> "it names another host key than the challenge"
            entry.roomId != challenge.roomId -> "it names another room than the challenge"
            welcome.roomId != null && welcome.roomId != entry.roomId -> "its room is not the one it signs"
            welcome.assignedPeerId != entry.peerId -> "its peer id is not the one it signs"
            welcome.key != entry.memberKey -> "its key is not the one it signs"
            welcome.persona != entry.memberPersona?.value -> "its persona is not the one it signs"
            welcome.displayName != entry.displayName -> "its display name is not the one it signs"
            welcome.sessionId != entry.sessionId -> "its session id is not the one it signs"
            welcome.deviceId != entry.deviceId -> "its device id is not the one it signs"
            welcome.returnKind != ReturnKind.Returning.takeIf { entry.returning } -> "its return mark is not the one it signs"
            welcome.previousPeerId != entry.previousPeerId -> "its previous peer id is not the one it signs"
            else -> null
        }
        if (fault != null) return RosterVerdict.Refused(fault)
        if (!entry.isSignedByHost(scheme)) return RosterVerdict.Refused("the host key did not sign it")
        return RosterVerdict.Accepted
    }

    /** What [checkRosterEntry] made of a `Welcome` naming another member. */
    internal sealed interface RosterVerdict {
        /** Signed by the host, over the fields the `Welcome` carries. */
        data object Accepted : RosterVerdict

        /** Not an entry to add, for [reason]: the member drops it. */
        class Refused(val reason: String) : RosterVerdict
    }

    /**
     * The byte a version-2 [HostWelcome] signs for this return kind (spec § A9): none for an ordinary
     * admission, `1` for [ReturnKind.Restored] and `2` for [ReturnKind.Returning]. Fixed once
     * shipped: a joiner compares it with the one its host signed.
     */
    fun signedByte(kind: ReturnKind?): Byte? = when (kind) {
        null -> null
        ReturnKind.Restored -> 1
        ReturnKind.Returning -> 2
    }
}
