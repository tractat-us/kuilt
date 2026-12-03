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
     * Which challenge a joiner's Hello gets: [V1] for a joiner older than protocol 11, which reads no
     * other, and [V2] for every other, echoing the [target] its Hello named (`null` when it named
     * none) inside the signed bytes (ProVerif finding F4).
     */
    internal sealed interface ChallengeForm {
        data object V1 : ChallengeForm

        class V2(val target: EchoedTarget?) : ChallengeForm
    }

    /**
     * The challenge form for [hello], or `null` when its target cannot be echoed: a v11 Hello whose
     * target holds an unpaired surrogate or more than 65 534 bytes of UTF-8 ([EchoedTarget.ofOrNull]).
     * The host refuses that Hello rather than sign a challenge it cannot build.
     */
    fun challengeForm(hello: AdmitMessage.Hello): ChallengeForm? {
        if (!ProtocolVersion.challengesV2(hello.protocolVersion)) return ChallengeForm.V1
        val target = hello.targetRoom ?: return ChallengeForm.V2(null)
        return EchoedTarget.ofOrNull(target)?.let { ChallengeForm.V2(it) }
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

    /** What [judgePersona] or [judgeStatements] made of the persona a key is shown to speak for. */
    internal sealed interface PersonaJudgement {
        /** The proof asks to be admitted as the joiner's device: there is no persona to judge. */
        data object AsDevice : PersonaJudgement

        /** The statements hold the proof's key valid for [persona] now. */
        class Proven(val persona: PersonaId) : PersonaJudgement

        /** They do not: refuse [RejectCode.PersonaUnproven]. */
        data object Unproven : PersonaJudgement

        /** They come to more than [MAX_PERSONA_PROOF_BYTES]: refuse [RejectCode.ProofTooLarge], unread. */
        data object TooLarge : PersonaJudgement
    }

    /**
     * Whether [key], which signed the proof in [statement] (already checked by [checkProof]), speaks
     * for the persona that proof names, judged on [presented], the statement wires the joiner showed
     * beside it. The rule is [us.tractat.kuilt.identity.DeviceProofGate]'s `judgePersona`, the one a
     * hub link's gate applies:
     *
     * 1. A proof naming no persona is [PersonaJudgement.AsDevice], whatever came beside it: nothing
     *    presented is read.
     * 2. [PersonaJudgement.TooLarge] when [presented] comes to more than [MAX_PERSONA_PROOF_BYTES],
     *    before any statement is decoded.
     * 3. Otherwise the statements about that persona are taken in: the inception among them builds
     *    the graph ([PersonaGraph.of]), and the rest are merged into it. A statement that does not
     *    decode, is about another persona, or does not verify is dropped there and proves nothing, and
     *    an inception is that persona's only when its own hash names it, so every statement trusted
     *    links back by hash to the persona the signed proof names. [PersonaJudgement.Proven] only when
     *    the graph holds [key] [valid][PersonaGraph.isValid] now: never `hasAuthority`, which a
     *    revoked key keeps in its own context.
     *
     * Nothing here is kept: the graph is judged for this one admission and dropped. There is no host
     * cache yet, so a revocation the joiner leaves out is not defended here; keeping one, and reading
     * it when the host decides, is the persona cache's job (personas Task 5.4).
     *
     * Steps 2 and 3 are [judgeStatements], which a joiner applies to the host's statements too.
     *
     * @throws IllegalStateException when [scheme] cannot run on this platform at all, which is not a
     *   verdict on any signature.
     */
    suspend fun judgePersona(statement: ByteArray, key: DidKey, presented: List<ByteArray>, scheme: KeyScheme): PersonaJudgement {
        val claimed = AdmissionProof.decode(statement)?.joinerPersona ?: return PersonaJudgement.AsDevice
        return judgeStatements(claimed, key, presented, scheme)
    }

    /**
     * Whether [presented], statement wires shown beside a signed statement naming [claimed], hold [key]
     * [valid][PersonaGraph.isValid] in [claimed] now: the trust rule of spec Decided 32, one rule for
     * a host judging a joiner ([judgePersona]) and a joiner judging a host ([checkWelcome]).
     *
     * 1. [PersonaJudgement.TooLarge] when [presented] comes to more than [MAX_PERSONA_PROOF_BYTES],
     *    before any statement is decoded.
     * 2. [PersonaJudgement.Unproven] when any copy carries more than one signature, before any is
     *    checked.
     * 3. Otherwise the statements about [claimed] alone are taken in: its own inception builds the
     *    graph, and the rest are merged into it, so every statement trusted links back by hash to
     *    [claimed]. [PersonaJudgement.Proven] only when the graph holds [key] valid now.
     *
     * Never [PersonaJudgement.AsDevice]: there is always a persona to judge here.
     *
     * @throws IllegalStateException when [scheme] cannot run on this platform at all.
     */
    suspend fun judgeStatements(claimed: PersonaId, key: DidKey, presented: List<ByteArray>, scheme: KeyScheme): PersonaJudgement {
        if (presented.sumOf { it.size.toLong() } > MAX_PERSONA_PROOF_BYTES) return PersonaJudgement.TooLarge
        val decoded = presented.mapNotNull(PersonaStatement::decode)
        // A copy a graph stores, and so every copy `proofFor` sends, carries one signature. A copy
        // carrying more is no honest joiner's, and each extra proposer signature on it is one more the
        // merge may check, up to 65 535 a copy: refused whole, before any is checked.
        if (decoded.any { it.signatures.size != 1 }) return PersonaJudgement.Unproven
        val own = decoded.filter { (it as? PersonaScopedStatement)?.persona == claimed }
        val graph = own.filterIsInstance<Inception>().firstNotNullOfOrNull { PersonaGraph.of(it, scheme) }
            ?: return PersonaJudgement.Unproven
        val judged = graph.merge(own.filterNot { it is Inception }, scheme).graph
        return if (judged.persona == claimed && judged.isValid(key)) PersonaJudgement.Proven(claimed) else PersonaJudgement.Unproven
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
     *   unsigned beside it. That is checked first, and only then are the host's statements read: when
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
        return when (judgeStatements(hostPersona, challenge.hostKey, welcome.hostPersonaStatements, scheme)) {
            is PersonaJudgement.Proven -> WelcomeVerdict.Accepted(hostPersona)
            PersonaJudgement.TooLarge -> WelcomeVerdict.Refused("its host statements come to more than $MAX_PERSONA_PROOF_BYTES bytes")
            PersonaJudgement.Unproven, PersonaJudgement.AsDevice ->
                WelcomeVerdict.Refused("its host statements do not hold the challenge key valid for ${hostPersona.value}")
        }
    }
}
