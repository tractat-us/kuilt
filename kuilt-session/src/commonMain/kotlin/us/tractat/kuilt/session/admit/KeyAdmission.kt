@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.session.admit

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.AdmissionProof
import us.tractat.kuilt.identity.Challenge
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.EchoedTarget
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
 * Since protocol 11 (personas Task 5.2) a joiner that declared 11 or later gets the version-2
 * challenge and answers with the version-2 proof, which carry the target room and the personas; an
 * older joiner gets version 1, the only one it reads ([ProtocolVersion.challengesV2]). A joiner
 * admitted as a persona shows the statements behind it beside the proof, and [judgePersona] is the
 * host's check of them.
 *
 * Since protocol 12 (personas Task 5.3) the host signs the direct `Welcome` to a joiner that
 * declared 12 or later ([ProtocolVersion.signsWelcome]), and shows its own persona statements beside
 * it; [checkWelcome] is the joiner's check of both, by the rule [judgeStatements] applies on the host.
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
     * device's [scheme], for an entry point to call before it opens a seam. Such a cache refuses every
     * statement a joiner signs, so it would cache nothing and refuse no revoked device, silently; and a
     * refusal after the seam is open would leave the seam behind.
     *
     * @throws IllegalArgumentException when the two schemes differ.
     */
    fun requirePersonaScheme(admission: HostAdmission?, scheme: KeyScheme) {
        require(admission?.personas?.checksSignaturesLike(scheme) != false) {
            "HostAdmission.personas checks signatures in another key scheme than this room's device ($scheme): " +
                "build it with that scheme, as PersonaCache.inMemory(bound, scheme) or PersonaCache.open(store, bound, scheme)"
        }
    }

    /**
     * Which challenge a joiner's Hello gets: [V1] for a joiner older than protocol 11, which reads no
     * other, and [V2] for every other, with the [target] the host checked inside the signed bytes
     * (ProVerif finding F4): the Hello's target when it equals the host's own room key, and `null`
     * otherwise.
     */
    internal sealed interface ChallengeForm {
        data object V1 : ChallengeForm

        class V2(val target: EchoedTarget?) : ChallengeForm
    }

    /**
     * The challenge form a host whose own room key is [hostRoomKey] signs for [hello], or `null` when
     * the Hello's target cannot be echoed: a v11 Hello whose target holds an unpaired surrogate or more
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
        if (!ProtocolVersion.challengesV2(hello.protocolVersion)) return ChallengeForm.V1
        val target = hello.targetRoom ?: return ChallengeForm.V2(null)
        val echoable = EchoedTarget.ofOrNull(target) ?: return null
        return ChallengeForm.V2(echoable.takeIf { target == hostRoomKey })
    }

    /**
     * The wire form of the challenge [host] signs for [joiner]'s Hello, which sent [joinerNonce]:
     * this room ([roomId]), this host's peer id ([hostPeerId]), and the fresh [hostNonce] the proof
     * must sign over, in [form]. A version-2 challenge also signs [hostPersona], the persona this host
     * acts as, and the target the Hello named.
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
    ): ByteArray = when (form) {
        ChallengeForm.V1 -> Challenge.sign(host, roomId, hostPeerId.value, joiner.value, joinerNonce, hostNonce)
        is ChallengeForm.V2 -> Challenge.signV2(host, hostPersona, roomId, form.target, hostPeerId.value, joiner.value, joinerNonce, hostNonce)
    }.wire

    /** Why a [checkProof] refused a proof. Logged, never sent: the joiner hears only `BadProof`. */
    internal enum class ProofFault {
        Undecodable,
        WrongRoom,
        WrongHostKey,
        WrongHostPeer,
        WrongJoinerPeer,
        WrongNonce,
        WrongDeviceId,
        WrongVersion,
        WrongHostPersona,
        BadSignature,
    }

    /**
     * Whether [statement] is the proof the pending challenge asked for: `null` when it is, else what
     * is wrong with it. The proof must name this room ([roomId]), this host by its key ([hostKey]) and
     * peer id ([hostPeerId]), the fabric [sender] it arrived from as the joiner, the device id the
     * joiner's Hello sent (`""` for none, as [AdmissionProof.sign] writes it), and the nonce this host
     * chose for [pending]; it must be the version the challenge was (version 2 for a joiner that
     * declared protocol 11 or later, [ProtocolVersion.challengesV2]), so a v11 joiner cannot answer
     * with a proof that signs neither persona; and it must be signed by the key that Hello named.
     *
     * A version-2 proof must also name [hostPersona], the persona this host acts as and so the one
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
        val expectedVersion = if (ProtocolVersion.challengesV2(pending.keyed.hello.protocolVersion)) 2 else 1
        return when {
            proof.version != expectedVersion -> ProofFault.WrongVersion
            proof.roomId != roomId -> ProofFault.WrongRoom
            proof.hostKey != hostKey -> ProofFault.WrongHostKey
            proof.hostPeerId != hostPeerId.value -> ProofFault.WrongHostPeer
            proof.joinerPeerId != sender.value -> ProofFault.WrongJoinerPeer
            !proof.hostNonce.contentEquals(pending.hostNonce) -> ProofFault.WrongNonce
            proof.deviceId != pending.keyed.hello.deviceId.orEmpty() -> ProofFault.WrongDeviceId
            proof.version == 2 && proof.hostPersona != hostPersona -> ProofFault.WrongHostPersona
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
     * **Version 2 (protocol 11).** The challenge echoes the target the joiner's Hello named, inside
     * the signed bytes, and the joiner answers only one echoing [helloTarget], its own Hello's
     * (`null` when it named none): the Hello travels unsigned, so the host's own target check guards
     * against accidents, and this is the check an attacker cannot pass (ProVerif finding F4). The
     * proof is version 2, signing [persona] (the persona this joiner asks to be admitted as, `null`
     * when it joins as its device) and the host persona the challenge named.
     *
     * **Version 1**, from a host older than protocol 11, is answered with a version-1 proof as before
     * when [persona] is `null` (spec Decided 30). Such a challenge signs no target, and the Hello's
     * protocol version travels unsigned, so an attacker on the path can make a v11 host send one by
     * rewriting the Hello to say v10: **F4 is not enforced for `ActAs.Device` against an active
     * attacker until version 1 is dropped.** A joiner asking to be admitted as a persona never
     * answers one, since a version-1 proof cannot carry the persona and the host would admit the key
     * alone, so a persona joiner is safe.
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
        if (challenge.version == 1 && persona != null) {
            return ChallengeAnswer.Ignored("a version-1 challenge cannot admit this joiner as its persona")
        }
        if (challenge.version != 1 && challenge.targetRoom != helloTarget) {
            return ChallengeAnswer.Ignored("it is signed for another room than this joiner's Hello named")
        }
        if (!challenge.isSignedByHost(scheme)) return ChallengeAnswer.Ignored("it is not signed by the key it names")
        val proof = if (challenge.version == 1) {
            AdmissionProof.sign(
                joiner = joiner,
                roomId = challenge.roomId,
                hostKey = challenge.hostKey,
                hostPeerId = sender.value,
                joinerPeerId = selfId.value,
                deviceId = deviceId,
                hostNonce = challenge.hostNonce,
            )
        } else {
            AdmissionProof.signV2(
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
        }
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
        /** Admitted, by a host acting as [hostPersona] (`null` for its device, or a version-1 exchange). */
        class Accepted(val hostPersona: PersonaId?) : WelcomeVerdict

        /** Not a `Welcome` to take, for [reason]: the joiner drops it and keeps waiting. */
        class Refused(val reason: String) : WelcomeVerdict
    }

    /**
     * The joiner's check of the direct [welcome] answering its latest Hello, against [challenge], the
     * challenge from that `Welcome`'s sender it answered ([ChallengeAnswer.Answer.challenge]):
     *
     * - **Version 1.** A host challenges with version 1 only a Hello that declared protocol 9 or 10,
     *   so a current joiner meets one only before 12, or when an attacker rewrote its Hello downward.
     *   Either way the exchange is [WelcomeVerdict.Accepted] unsigned, as it was, naming no host
     *   persona (spec Decided 30): **F3 is not enforced for `ActAs.Device` against an active attacker
     *   until version 1 is dropped.** A persona joiner never answers version 1 ([answerChallenge]), so
     *   it never reaches this arm.
     * - **Version 2.** The `Welcome` must carry a [HostWelcome] (ProVerif finding F3) that decodes,
     *   names the exchange the challenge did — its room, its host key and persona, both nonces — and
     *   this joiner as [joiner] and [joinerPersona], is signed by the challenge's key, and signs the
     *   very Hello nonce the `Welcome` answers ([AdmitMessage.Welcome.answers]), which travels
     *   unsigned beside it. This joiner declares protocol 13, so the signed welcome must be its
     *   version 2 (spec § A9), which also signs what the `Welcome` carries beside it: its membership,
     *   its return kind ([signedByte]), the previous peer id it names, and its pass, by digest. Any of
     *   them rewritten, stripped or swapped on the path is refused, so a pass the joiner keeps is the
     *   one its host signed for this exchange. So is a room, key or persona on the `Welcome` other
     *   than the signed one, since the joiner reads each off the `Welcome`. That is checked first,
     *   and only then are the host's statements read: when
     *   the challenge named a host persona, [judgeStatements] must find the challenge key valid in it
     *   now. A host acting as its device shows none, and anything beside its `Welcome` is not read.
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
        if (challenge.version == 1) return WelcomeVerdict.Accepted(hostPersona = null)
        val wire = welcome.hostWelcome ?: return WelcomeVerdict.Refused("it is unsigned, after a version-2 challenge")
        val signed = HostWelcome.decode(wire) ?: return WelcomeVerdict.Refused("its signed welcome does not decode")
        val fault = when {
            // This joiner declared 13 or later, so its host signs version 2 (spec § A9). A version-1
            // welcome means the Hello was rewritten downward on the path, or the host is broken.
            signed.version != 2 -> "it is signed as version ${signed.version}, not the version 2 this joiner asked for"
            signed.membership != welcome.membership -> "its membership is not the one it signs"
            signed.returnKind != signedByte(welcome.returnKind) -> "its return kind is not the one it signs"
            signed.previousPeerId != welcome.previousPeerId -> "its previous peer id is not the one it signs"
            !signed.signsGrant(welcome.grant) -> "its pass is not the one it signs"
            // The fields version 1 signed already, under other names: the joiner reads each off the
            // Welcome, so each must be the one signed, as well as the one its exchange expects.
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
