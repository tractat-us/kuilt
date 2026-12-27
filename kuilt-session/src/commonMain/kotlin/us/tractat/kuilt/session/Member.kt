package us.tractat.kuilt.session

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.PersonaId
import kotlin.time.Instant

/**
 * An admitted member of a [Room].
 *
 * A peer is a [Member] only after completing the admit/identify handshake.
 * Raw [Seam][us.tractat.kuilt.core.Seam] peers that have connected but not yet
 * identified are not members.
 *
 * [identity] is *self-asserted* by the peer in its `Hello`; [principal] is the
 * host's *verified* identity for the connection (when the fabric authenticates it —
 * see [PrincipalAttested]). It is `null` for unauthenticated connections and on the
 * joiner side: a joiner has no fabric attestation of the host's principal. That is about the
 * principal only — the host's [key] is proved to a joiner, as below.
 *
 * [key] is the key the member signed its admission with. Joined as the device, it is the device key
 * from its [DeviceKeyStore][us.tractat.kuilt.identity.DeviceKeyStore]; joined as a stored persona,
 * it is that persona's key on that device ([StoredPersona.key][us.tractat.kuilt.identity.StoredPersona.key]);
 * joined as an [ActAs.Ephemeral], it is a fresh in-memory key. The first two are the same in every
 * room and under every peer id, so an app can recognise a device, or a persona on a device, again by
 * it. On the host it is the key the member named in its `Hello`; on a joiner it is the key the
 * host's `Welcome` carried.
 *
 * **What is proved, and by whom (#3211).** The host admits a joiner only once it has signed a proof
 * under the key its `Hello` named, so on the host every member's key is **verified**. On a joiner the
 * host's own entry is verified too: the host signed, under that key, the exchange whose `Welcome`
 * admitted the joiner (#4429). Every *other*
 * member's key on a joiner's roster is **host-asserted** — the host says so in its `Welcome`, and the
 * joiner has only the host's word for it.
 *
 * **The key binds the handshake, not later frames.** On a `Mesh`, a link that later takes a member's
 * peer id sends frames under that member's key, so do not treat the key as proof of who sent a
 * frame. A `HostedOverlay` deployment should use a binding `LinkAdmission` until #2387 lands.
 * [principal] has the same limit there. On a mux hub (`RoomHubSeam`) no link authenticated as someone
 * else can take the id while the member's link lives, but it can once that link has ended (#3790).
 *
 * **Not unique.** One device may hold several seats under one key (two tabs of one browser), so a
 * roster can name a key more than once; never look a member up by its key alone.
 *
 * [persona] is the persona the member joined as, or `null` when it joined as its device (personas
 * Task 5.2). A member joining as a persona signs its persona into its proof and shows the host the
 * statements that make [key] one of that persona's keys now; the host admits it only when they do,
 * and then names the persona to every member. So on the host it is **checked against what the joiner
 * showed and what the host's persona cache holds** ([HostAdmission.personas][us.tractat.kuilt.session.admit.HostAdmission.personas]):
 * a revocation of [key] or a retirement the host has merged for a persona it holds refuses it, even
 * when this joiner left it out. A room pins every persona it admits until the pass it issues it runs
 * out, and a revocation it heard pins the persona for good, so the revocation is never forgotten
 * (#4109, #4159). On every
 * other member it is **host-asserted**, like a member's [key]. It is how
 * an app recognises a *person* rather than a device: one person's phone and laptop are two keys of one
 * persona, and a key can be replaced, so merge a player's rows across rooms on `persona ?: key`. A
 * host acting as a persona proves it in the `Welcome` it signs, and a joiner's roster then names it.
 *
 * [actingFor] is the person this member acts for, or `null` when it acts for nobody (#4261). An AI
 * assistant joins as a persona of its own, and shows the host the delegation its person signed; the
 * host checks that when it seats the member. It says who sent the agent, not what the agent may do.
 * It is what held when the member was seated: a delegation that runs out or is revoked while the
 * member stays connected does not change it, so check one with
 * [DelegationTrust][us.tractat.kuilt.identity.DelegationTrust] before each action that needs it. The
 * host's policy vetted the person and the scopes, so a member that comes back without a good delegation
 * from the same person for the same scopes loses its seat, and the policy is asked about it afresh. A
 * member seated as itself that comes back with a delegation is asked about too: it gains its person if
 * the policy admits it, and keeps the seat it had if not. On every other member it is **host-asserted**,
 * like a member's [persona]: the host signs it in the roster entry, so nobody on the way can strip or change
 * it, and a member does not see the delegation itself. A host's own entry names nobody, since a host shows
 * its members no delegation.
 *
 * **What links one persona's rooms.** A device acting as one stored persona shows every room it
 * joins the same three values, and each host names them to every member there: [persona], [key] (the
 * persona's key on that device) and [MemberIdentity.deviceId] (the persona's
 * [StoredPersona.localDeviceId][us.tractat.kuilt.identity.StoredPersona.localDeviceId]). So anyone
 * who sits in two of its rooms can tell they hold one persona, whatever [id] each room shows: a peer
 * id derived per room hides none of the three, and over a hub link declared per hub the id is the
 * same in all its rooms there too. That is by design, and it is what the `persona ?: key` merge above
 * relies on. Two personas share none of the three, so they can't be linked to each other this way.
 * Rooms that must not be linked to each other need a fresh [ActAs.Ephemeral] each: a new persona and
 * key, and no device id. An agent's rooms are linked by its [actingFor] too, whatever persona it acts as. The anonymous-play decision record, `docs/architecture/personas.md`, says
 * who can link what.
 *
 * @sample us.tractat.kuilt.session.samplePeopleInRoom
 */
public data class Member(
    val id: PeerId,
    val identity: MemberIdentity,
    val key: DidKey,
    val liveness: Liveness,
    val principal: Principal? = null,
    val persona: PersonaId? = null,
    val actingFor: PersonaId? = null,
) {
    /**
     * Says which seat this is, its [liveness], and only **whether** each optional field is set. A room
     * logs a [MembershipEvent.Joined] on every device in it, and an app may send that log on, so the
     * text never says who the member is (#4566). To print a [key] or a [persona], read it on purpose.
     */
    override fun toString(): String =
        "Member(id=$id, identity=$identity, liveness=$liveness, " +
            "principal=${if (principal == null) "none" else "attested"}, " +
            "persona=${setOrNone(persona)}, actingFor=${setOrNone(actingFor)})"
}

/**
 * What a member says about itself: its display name and the ids its `Hello` carried.
 *
 * All of it is self-asserted, and none of it recognises a returning member. The member's device
 * [Member.key] does that, through the host's table of which key holds which seat (#3159).
 *
 * [deviceId] is the id the joiner sends for its device, which every joiner a [SeamRoomFactory] builds
 * sends except one acting as an ephemeral persona (`ActAs.Ephemeral`), which sends none. A room acting
 * as the device sends the app's own id, read from the factory's required provider
 * (#3868). A room acting as a persona sends the persona's
 * [us.tractat.kuilt.identity.StoredPersona.localDeviceId] instead, random per persona, so one device
 * shows a different id under each persona (personas Decided 16), and one persona shows the same id in
 * every room it joins, which links those rooms ([Member]). That keeps personas apart only at
 * kuilt's layer: an app that puts one id of its own for the device in its own frames, tokens or seat
 * keys links its personas above kuilt, whatever this field says. Such an app reads the persona's
 * `localDeviceId` instead. The joiner's key signs [deviceId] into the
 * admission proof, which binds the id to that key, and the host records it here. A host's own
 * [deviceId] is never sent, so it is null on every joiner's roster; it is null too for a joiner whose
 * `Hello` carried none, as an ephemeral persona's does. [sessionId] is minted by the joiner when it
 * joins.
 */
public data class MemberIdentity(
    val displayName: String,
    val sessionId: String,
    val deviceId: String? = null,
) {
    /** Says only whether a [deviceId] was sent: every value here names the player or the device, as [Member.toString] explains. */
    override fun toString(): String = "MemberIdentity(deviceId=${setOrNone(deviceId)})"
}

/** What a field that names someone prints as, here and in a `room.*` log line (#4566): whether it is there, never what it holds. */
internal fun setOrNone(value: Any?): String = if (value == null) "none" else "set"

/**
 * The liveness state of an admitted member.
 *
 * A **level**, and the authoritative one: [Room.roster] is a StateFlow, so a late subscriber reads
 * the current value and can never miss a partition the way an events collector can (#1618 Q2).
 * Prefer this over replaying [MembershipEvent]s — in particular, do not key a UI on
 * [MembershipEvent.Recovered] vs [MembershipEvent.Resumed], which differ by role and by recovery
 * path; the level clears on either.
 */
public sealed interface Liveness {
    /** The member's transport link is active. */
    public data object Connected : Liveness

    /**
     * The member's transport link has dropped and its seat is held open until [windowExpiresAt].
     *
     * [windowExpiresAt] is **non-null by construction** — it is written at the same site and
     * instant that sets this state, so a partitioned member whose window is unknown is not a state
     * this type can represent. That is deliberate: it was previously reachable only by replaying a
     * [MembershipEvent.WindowOpened] that some paths never emitted (#1723, #1724).
     *
     * On a member watching *another* member, this deadline **starts as a local estimate whenever
     * that member's own detector fires first, and is then replaced by the host's authoritative**
     * [notice][us.tractat.kuilt.session.admit.AdmitMessage.Notice] of the pause — in either arrival
     * order, and without re-announcing the partition. The host is the only holder of the enforced
     * window, so its number always wins. On a joiner watching its *host*, the joiner's own reconnect
     * budget is the authority and no refinement occurs.
     *
     * **A refinement is announced.** Moving this field emits a fresh
     * [MembershipEvent.WindowOpened][us.tractat.kuilt.session.MembershipEvent.WindowOpened] carrying
     * the new deadline, so the event stream and the roster cannot disagree — a silent move would
     * leave the last announcement a consumer heard permanently false. The corollary for a consumer
     * that *does* key on the event: a later `WindowOpened` for the same peer **supersedes** the
     * earlier one; hold the latest, do not assume the first is final. Keying on this level avoids
     * the question entirely, which is why it exists.
     *
     * Beware that the two fields can then come from **different clocks**. `markPartitioned` derives
     * both from the local clock, but the `Paused` path pairs a local [since] with the *host's*
     * [windowExpiresAt]. So treat [windowExpiresAt] as a deadline to compare the local clock
     * against — never as an interval to subtract from [since], which host↔member skew would distort.
     */
    public data class Partitioned(
        /**
         * When this partition was **first** detected — preserved across an idempotent re-detection
         * rather than advanced, so it agrees with the single [MembershipEvent.Partitioned] that was
         * actually emitted (that event fires only on the first detection). Do not "simplify" this to
         * overwrite on every detection: `since` would then drift forward while [windowExpiresAt]
         * stayed pinned, and could eventually exceed it.
         */
        val since: Instant,
        val windowExpiresAt: Instant,
    ) : Liveness
}
