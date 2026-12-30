package us.tractat.kuilt.session.admit

import us.tractat.kuilt.identity.DelegationVerdict
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.session.Principal
import us.tractat.kuilt.session.SessionInternalApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/**
 * The host's say on who gets into its room, and on how long each newcomer may come back without
 * being asked again.
 *
 * A device that knocks for the first time — or that has been away too long to be let straight back
 * in — is a newcomer, and only the app knows whether to let it in. kuilt asks this policy, and the
 * answer is either [AdmissionDecision.Admit], with the [GrantTerms] of the pass the newcomer gets, or
 * [AdmissionDecision.Reject] with a [RejectCode] the joiner sees.
 *
 * The policy sees **only** newcomers. A device the host is still holding a seat for, or one coming
 * back inside the pass it was given, is let back in by the room without asking: the room checks the
 * device's key against the seats it holds and the pass against its own key first. So a policy cannot
 * refuse a returning device; revoking its key in [HostAdmission.revocations] makes it a newcomer
 * again, and then the policy decides.
 *
 * Revoking is not a ban, so do not refuse on it: a revocation cannot be undone, and a policy that
 * refuses every revoked key keeps that device out for good. Refuse on the app's own blocked set,
 * which it can undo, and keep that set across restarts as you keep the revocations: a forgotten block
 * lets a revoked device back in as a newcomer. To keep a device out from its next return, block it
 * and revoke it: blocking alone leaves a held seat or a pass it holds working, and revoking alone
 * only sends it back to this policy. Neither removes a device that is in the room now.
 *
 * Every host entry point takes one inside a [HostAdmission]: `RoomFactory.host`, an `AdoptRole.Host`
 * adopt, and `ElectionLobby.start`. A newcomer is a device whose proven key holds no seat in the room:
 * a first visit, or a second tab of a device already in the room, which gets a membership of its own
 * and so is asked about like any other.
 *
 * [decide] suspends so a policy can look something up, but it must answer within the host's admit
 * timeout. A policy still deciding when the newcomer's challenge runs out is cancelled and the
 * newcomer hears nothing, so its own admit deadline ends the attempt; a later Hello is asked about
 * afresh. A policy that throws refuses the newcomer with [RejectCode.AdmissionPolicyFailed], which is
 * retryable, and the room keeps running. It may run concurrently with itself, for two joiners at once.
 *
 * It is asked once for each attempt to join, however often the network repeats the newcomer's Hello while
 * [decide] runs. A newcomer starts another attempt when the host saw it leave meanwhile and it comes back, or
 * when it comes back on a link attested as somebody else. Within one attempt the room asks again if the
 * newcomer turns out to act for somebody else than [decide] was told. Each time the answer before counts for
 * nothing. So take back what an answer spends, such as a one-use code, if no
 * [us.tractat.kuilt.session.MembershipEvent.Joined] follows it, or let the same key spend it again.
 *
 * @sample us.tractat.kuilt.session.hostAdmissionSample
 */
public fun interface AdmissionPolicy {
    /** Whether the newcomer described by [request] gets in, and on what terms. */
    public suspend fun decide(request: AdmissionRequest): AdmissionDecision

    public companion object {
        /**
         * Admits everyone, each with a pass back into this room on [GrantTerms] of [readmitFor] and
         * [GrantReach.ThisRoom]: a device away up to [readmitFor] after its last contact always gets
         * back in on its pass, and up to one and a half times it, depending on when it dropped. With
         * the default hour that is 60 to 90 minutes: the pass lasts 90 minutes and is renewed every 30
         * while the device stays connected. A renewal that fails to sign or to send is tried again,
         * more often as the device's pass nears its end (#3711). One the link took and then lost
         * costs nothing either: the host lets the device back in on the last pass it signed it
         * (#3745), unless the host restarted since or 256 later departures pushed that record out.
         *
         * [Duration.INFINITE] issues passes that never expire, and a host's [PersonaCache] keeps every
         * persona holding one for good: under this policy that is every persona anyone ever joined
         * as, throwaways included. Each counts against the cache's `revocationCap`.
         *
         * [readmitFor] is checked here, so a bad value throws when the host is configured rather than
         * on some joiner's admission.
         *
         * @throws IllegalArgumentException when [readmitFor] is not a valid [GrantTerms.readmitFor].
         */
        public fun open(readmitFor: Duration = 1.hours): AdmissionPolicy = OpenPolicy(GrantTerms(readmitFor))
    }
}

/** [AdmissionPolicy.open]: the same decision for everyone, built once. */
private class OpenPolicy(terms: GrantTerms) : AdmissionPolicy {
    private val decision = AdmissionDecision.Admit(terms)

    override suspend fun decide(request: AdmissionRequest): AdmissionDecision = decision

    override fun toString(): String = "AdmissionPolicy.open(readmitFor=${decision.grant.readmitFor})"
}

/**
 * A newcomer asking to be let in, as the host's [AdmissionPolicy] sees it.
 *
 * Only the room builds one in production, after the joiner has proved it holds [key]; that is why
 * the constructor is gated by [SessionInternalApi]. To test your own policy without a room, build one
 * with `admissionRequest` from `:kuilt-session-test`. The fields are not equally trustworthy:
 *
 * - [key] is **proved**: the joiner signed the host's fresh challenge with it. Key a decision on this.
 * - [principal] is **attested by the transport**: who the link the joiner came in on was
 *   authenticated as, before kuilt read a frame from it (a Ktor server's `principalExtractor`, say).
 *   It is the value the admitted [us.tractat.kuilt.session.Member.principal] will carry, and `null`
 *   on a link nothing authenticated. The room reads the principal of the joiner's peer id when it
 *   takes the joiner's Hello, and never again. The room asks the policy, and acts on its answer,
 *   only while the id's link is still attested as that principal. If it is attested as someone else
 *   first, the policy is not asked, or no part of its answer is acted on, and the attempt ends with
 *   nothing sent; the joiner is asked about afresh when it says Hello again.
 *   It vouches for the link, not the key: a policy that needs the two to agree, such as the key a
 *   gate checked before the upgrade and the key the joiner then proved, compares them itself.
 *   **On a hub it is the principal of whichever link held the joiner's peer id when the room took
 *   the Hello**, and that is not always the link that sent it. The room takes a Hello off a spool
 *   after the hub has delivered it. A mux hub refuses the id to anyone else while the sender's link
 *   lives (#3790), but if that link ends in between, a link authenticated as someone else that then
 *   takes the id is the one read. On a mesh it need not end first (#2387). The check above then
 *   passes whenever that link holds the id. Until a hub stamps each frame with its link's principal
 *   (#3808), a policy that needs the key and the
 *   principal to belong together binds them itself, as above.
 * - [deviceId] is **bound** to the key, since the joiner signed over it too, but it is still whatever
 *   the device chose to say. It tells you which id this key goes with, not that the id is unique.
 * - [displayName] is the joiner's **say-so** and nothing more. Show it; never decide on it. A joiner
 *   that gave no name is shown, and asked about, under its peer id.
 * - [persona] is **checked against what the joiner showed**: the joiner signed it into its proof,
 *   and the room asks the policy only once the statements the joiner showed hold [key] valid for
 *   that persona now, beside what [HostAdmission.personas] holds of it: a revocation of [key] or a
 *   retirement the host has merged for a persona it holds refuses the joiner at the latest when the
 *   host seats it, even when this joiner left it out. Decide about a *person* on it, and about a
 *   device on [key]. `null` for a joiner admitted as its device.
 * - [delegation] is **checked by the room** (#4261): a person signed that [persona] acts for them,
 *   through a device that speaks for the person now, and the delegation is in date and not revoked as
 *   far as this host has heard. It names the person, and every scope the person gave. The room asks for
 *   no scope, so decide on the ones you need. It is `null` for a joiner that showed none, and for one
 *   whose delegation did not hold, which the room logs and treats as a plain persona. If it stops
 *   holding while the policy decides, the answer is dropped and the policy is asked again without it.
 *   An agent let in on one comes back unasked only while it shows a good delegation from the same person
 *   for the same scopes. Its pass says so, inside the signed bytes, so this holds on a host that restarted
 *   too. Without one the policy is asked again, as at a first join, with [delegation] `null` or naming
 *   what the agent shows now: a revoked agent is turned away by a policy that turns away agents of nobody.
 *   The host remembers a person only once it has admitted them or an agent of theirs. While this policy
 *   decides about an agent, a revocation list the person's own device shows this room is kept, even when
 *   that device is refused, and counts before the agent is seated (#4458): the policy is then asked again.
 *   So does the person's retirement, or the revocation of one of their devices, whoever shows it (#4489).
 *   What the host hears at any other time before it holds the person is lost. An app that calls
 *   [PersonaCache.hear][us.tractat.kuilt.identity.PersonaCache.hear] itself must act on `NotCached`.
 *
 * **No device id is always `null`, never `""`.** The proof signs a missing device id as the empty
 * string, so a joiner that sends `""` and one that sends nothing sign the same bytes and cannot be
 * told apart. The constructor therefore reads `""` as `null`, which is what a policy branching on
 * `deviceId == null` sees whoever built the request: the room, or a test.
 */
public class AdmissionRequest @SessionInternalApi constructor(
    /** The device key the joiner proved it holds. */
    public val key: DidKey,
    /** The name the joiner asked to be shown under. Unverified. */
    public val displayName: String,
    deviceId: String?,
    /** Who the joiner's link was authenticated as, or `null` when nothing authenticated it. See above. */
    public val principal: Principal? = null,
    /** The persona the joiner asked to be admitted as and proved its key valid for, or `null` for a joiner admitted as its device. See above. */
    public val persona: PersonaId? = null,
    /** The person's delegation to [persona], checked, or `null` when the joiner acts for nobody. See above. */
    public val delegation: DelegationVerdict.Valid? = null,
) {
    /**
     * The app's own device id, if the joiner sent one; signed by [key]. Never empty: see above. For a
     * joiner admitted as a persona ([persona] non-null) it is that persona's id on its device, so one
     * device shows a different id under each persona, and `null` for an ephemeral persona, which sends
     * none.
     */
    public val deviceId: String? = deviceId?.takeUnless { it.isEmpty() }

    /**
     * Names the key, the name and the device id, and says only **whether** the link was attested. A
     * [principal] is whatever the app's authentication made of the link, which may be an account id
     * the app would not want in a log line, so a policy that logs one reads it on purpose.
     */
    override fun toString(): String =
        "AdmissionRequest(key=${key.value}, displayName=$displayName, deviceId=$deviceId, " +
            "principal=${if (principal == null) "none" else "attested"}${persona?.let { ", persona=${it.value}" }.orEmpty()}${delegation?.let { ", actingFor=${it.person.value}" }.orEmpty()})"
}

/**
 * The request the room asks its [AdmissionPolicy] about, for a joiner the key → seat table decided
 * is a [newcomer] and whose Hello and proven key are [keyed] (#3220).
 *
 * [newcomer] is read for nothing but its type: only the [SeatDecision.Newcomer] verdicts reach the
 * policy, so a caller holding a restore has nothing to pass here, and asking the policy about a
 * returning device does not compile. That holds for the room because this is the only place it builds
 * a request; the constructor itself is public under [SessionInternalApi], which this module opts into.
 *
 * The display name is the one the joiner's Hello carried: an unnamed kuilt joiner says its own peer
 * id there. The device id is the Hello's too, and the request reads an empty one as none, as the
 * proof does. [principal] is what the joiner's link was attested as: the value its member will carry.
 * [persona] is the persona the joiner's proof showed its key valid for, judged when the proof was.
 * [delegation] is the verdict on the delegation it showed, when that holds.
 */
@Suppress("UNUSED_PARAMETER") // [newcomer]'s job is its type; see the KDoc.
internal fun newcomerRequest(newcomer: SeatDecision.Newcomer, keyed: KeyedHello, principal: Principal?, persona: PersonaId?, delegation: DelegationVerdict.Valid?): AdmissionRequest =
    AdmissionRequest(key = keyed.key, displayName = keyed.hello.displayName, deviceId = keyed.hello.deviceId, principal = principal, persona = persona, delegation = delegation)

/** An [AdmissionPolicy]'s answer for one newcomer. */
public sealed interface AdmissionDecision {
    /** Let the newcomer in, and give it a pass back on these terms. */
    public data class Admit(
        /** The terms of the [Grant] the newcomer is given on admission. */
        public val grant: GrantTerms,
    ) : AdmissionDecision

    /**
     * Turn the newcomer away with [code].
     *
     * The joiner sees the code's [RejectCode.id] and its [RejectCode.retryable]: the wire carries both
     * (v8, Decided 25), and the joiner rebuilds the code with [RejectCode.fromWire]. So kuilt's own
     * codes arrive whole, and an app's own code — [RejectCode] is open, so a policy may refuse with
     * one — arrives as [RejectCode.Unknown] with the same id and retryability: a terminal one stays
     * terminal, and a reconnecting device stops saying Hello. An app code that reuses one of kuilt's
     * ids arrives as kuilt's code, with kuilt's retryability.
     *
     * **Not [RejectCode.Superseded].** That code tells a joiner another process of its own device took
     * its seat, and the room sends it only with the successor that took it
     * ([AdmitMessage.Reject.notice]), so a policy cannot. Refusing it here, at construction,
     * keeps the room from building a refusal it could not send: a policy that tries throws inside
     * `decide`, and the joiner hears [RejectCode.AdmissionPolicyFailed]. It is refused by id, so an
     * app's own `RejectCode.Unknown("superseded")` is refused too.
     *
     * @throws IllegalArgumentException when [code]'s id is [RejectCode.Superseded]'s, whatever its type.
     */
    public data class Reject(
        /** Why, as the joiner will see it. */
        public val code: RejectCode,
    ) : AdmissionDecision {
        init {
            require(code.id != RejectCode.Superseded.id) {
                "a policy cannot refuse with \"${RejectCode.Superseded.id}\": the room sends it only with the successor that took the seat"
            }
        }
    }
}


/** Where a pass from [GrantTerms] is good. */
public enum class GrantReach {
    /** Only in the room that issued it: [us.tractat.kuilt.identity.GrantScope.Room]. */
    ThisRoom,

    /**
     * In any room the same host runs, now or later: [us.tractat.kuilt.identity.GrantScope.AnyRoomOfIssuer].
     * For a friend, say, so the pass outlives the room it was given in.
     */
    AnyRoomOfIssuer,
}

/**
 * What a host promises a newcomer it admits: how long the device may come back without being asked
 * again ([readmitFor]), and where ([reach]).
 *
 * [readmitFor] is a floor: a device away up to [readmitFor] after its last contact always gets back in
 * on its pass, and up to one and a half times it, depending on when it dropped, however long ago it
 * first joined. The pass itself lasts one and a half times [readmitFor] ([notAfter]), and the room
 * issues a fresh one every half of [readmitFor] while the member stays connected, so the pass a device
 * holds when it drops has at least [readmitFor] left. A renewal that fails to sign or to send is tried
 * again, more often as the device's pass nears its end (#3711). One the link took and then lost costs
 * nothing either: the host lets a device whose seat is gone back in on the last pass it signed it, as
 * on one the device presents (#3745). Only a host restart, or 256 later departures pushing that record
 * out, leaves the device with the pass before it.
 *
 * [Duration.INFINITE] means the pass never runs out, and so never lets go of its holder: a host's
 * [PersonaCache] pins every persona issued a pass on such terms for good, past its `bound`, and
 * counts each against its `revocationCap`. Under [AdmissionPolicy.open] that is every persona anyone
 * joins as.
 *
 * A grant is dated in whole epoch milliseconds and must end after it starts, so [readmitFor] is at
 * least one millisecond; a part millisecond beyond that is dropped.
 *
 * @property readmitFor How long after its last contact a device is sure to get back in on its pass.
 *   At least 1 ms, or infinite.
 * @property reach Where the pass is good. This room only, by default.
 * @throws IllegalArgumentException when [readmitFor] is under one millisecond, zero or negative.
 */
public data class GrantTerms(
    public val readmitFor: Duration,
    public val reach: GrantReach = GrantReach.ThisRoom,
) {
    init {
        require(readmitFor >= 1.milliseconds) {
            "readmitFor must be at least 1 ms, or Duration.INFINITE; was $readmitFor"
        }
    }

    /**
     * The [Grant.notAfter] these terms stamp on a pass issued at [issuedAt], in epoch milliseconds:
     * [issuedAt] plus the pass's life, one and a half times [readmitFor] rounded up to the millisecond,
     * or [Grant.NO_EXPIRY] when [readmitFor] is infinite. The half is what keeps [readmitFor] a floor
     * when the pass held at a device's last contact was issued a renewal period earlier.
     *
     * Saturating: a finite term that would run past the end of a `Long` stamps [Grant.NO_EXPIRY],
     * which means the pass never expires. That is intended — such a pass would outlast any clock
     * anyway. Always after [issuedAt] when [issuedAt] is before [Grant.NO_EXPIRY].
     */
    public fun notAfter(issuedAt: Long): Long {
        if (readmitFor.isInfinite()) return Grant.NO_EXPIRY
        val end = issuedAt + GrantIssuer.lifetimeMillis(readmitFor.inWholeMilliseconds)
        // The term is positive, so the sum wrapped exactly when it came out smaller.
        return if (end < issuedAt) Grant.NO_EXPIRY else end
    }
}

/**
 * Everything a host needs to decide who comes in: the app's [policy] for newcomers, the host's
 * [revocations] for devices whose passes it no longer honours, and its [personas], what it has heard
 * about the personas its joiners act as.
 *
 * There is deliberately no host key here. The room checks every pass against its own device key,
 * the one it signs passes with, so the key that issues passes and the key that checks them cannot
 * differ.
 *
 * @property policy Decides every newcomer; never asked about a returning device.
 * @property revocations Per-device cutoffs. A device revoked after its seat was admitted does not get
 *   that seat back, and goes to the [policy] as a newcomer; while it stays connected it keeps its seat,
 *   but the room stops renewing its pass (Decided 14). A pass issued before its device's cutoff does not
 *   let it back in unvetted either (#3222). They void seats and passes; they do not keep a device out,
 *   which is the [policy]'s job.
 * @property personas What the host knows of other people's personas: their statements, merged from
 *   the joiners that showed them, so a revocation or retirement the host has merged for a persona it
 *   holds refuses every device it names, whatever that device shows (personas Task 5.4). Read when the
 *   host decides a joiner, never at its Hello, and written only once the statements it merges are
 *   judged: a joiner's revocations and retirements as soon as its proof is, the rest once it is
 *   admitted. The room issues a pass to every persona it admits, and a pass pins that persona's entry
 *   until it runs out, so the cache evicts an admitted persona, least recently admitted first past
 *   its bound, only once its last pass has lapsed (#4159). A revocation the host heard pins its
 *   persona for good, so it is never forgotten to make room. Keep it as you keep [revocations]:
 *   [PersonaCache.inMemory] forgets every revocation it heard on restart, and [PersonaCache.open] does
 *   not. The room refuses, when it is built, a cache that checks signatures in another key scheme
 *   than its device's: an app's own stores and caches are all P-256, and a test on fake stores builds
 *   its cache with `fakePersonaCache` from `:kuilt-identity-test`.
 * @sample us.tractat.kuilt.session.hostAdmissionSample
 * @sample us.tractat.kuilt.session.revokeALostDeviceSample
 */
public class HostAdmission(
    public val policy: AdmissionPolicy,
    public val revocations: RevocationList,
    public val personas: PersonaCache,
) {
    override fun toString(): String = "HostAdmission(policy=$policy)"
}
