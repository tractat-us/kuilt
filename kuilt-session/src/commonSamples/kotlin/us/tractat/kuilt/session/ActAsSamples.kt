package us.tractat.kuilt.session

import kotlinx.coroutines.CoroutineScope
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.identity.DelegatedScope
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.EphemeralPersona
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.StoredPersona
import us.tractat.kuilt.session.admit.AdmissionDecision
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.GrantTerms
import us.tractat.kuilt.session.admit.RejectCode
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * Join a room as one of this device's personas, or as the device itself when the person has chosen
 * none. [playingAs] is the app's own setting, read once at each join, so changing it changes the next
 * room and never one already running. It may suspend, as a browser reading its persona store does,
 * and the join waits for it before it weaves anything. [personas] is the store the persona came from: the room reads
 * the persona's statements there each time it shows a host it is that persona.
 */
public suspend fun sampleActAs(
    loom: Loom,
    scope: CoroutineScope,
    clock: () -> Instant,
    keyStore: DeviceKeyStore,
    deviceId: () -> String,
    personas: PersonaStore,
    playingAs: suspend () -> StoredPersona?,
    tag: Tag,
): Room {
    val factory = SeamRoomFactory(
        loom = loom,
        scope = scope,
        clock = clock,
        deviceKeyStore = keyStore,
        // Required: a room never picks for the app. A device with no personas passes { ActAs.Device }.
        // The provider may suspend: playingAs can read the app's setting from an async store.
        actAs = { playingAs()?.let { ActAs.Persona(it, personas) } ?: ActAs.Device },
        deviceId = deviceId,
    )
    return factory.join(tag, memberName = "Ada")
}

/**
 * The people in [room], one list of members each: the members admitted as one persona are one person
 * however many of their devices are in the room, and a member admitted as its device is a person of
 * its own. A key a persona replaces stays the same person, which grouping by key would split.
 */
public fun samplePeopleInRoom(room: Room): Collection<List<Member>> =
    room.roster.value.groupBy { member -> member.persona ?: member.key }.values

/**
 * Join a throwaway room, one nothing about which is saved, as [guest]: an ephemeral persona minted for
 * this room alone, with `EphemeralPersona.mint(secureRandom)`. The host admits it as a persona and
 * sees no device id; the device keeps no pass and writes nothing.
 */
public suspend fun sampleEphemeralRoom(
    loom: Loom,
    scope: CoroutineScope,
    clock: () -> Instant,
    keyStore: DeviceKeyStore,
    deviceId: () -> String,
    guest: EphemeralPersona,
    tag: Tag,
): Room {
    val factory = SeamRoomFactory(
        loom = loom,
        scope = scope,
        clock = clock,
        deviceKeyStore = keyStore,
        // Signs with the guest's in-memory key. The deviceId provider is never called.
        actAs = { ActAs.Ephemeral(guest) },
        deviceId = deviceId,
    )
    return factory.join(tag, memberName = "Guest")
}

/**
 * The peer id [persona] will present in the room [tag] names over [loom], the loom [factory] was built
 * with, read before the join so the app can configure with it (a log context, a seat keyed on it),
 * then the join that presents it. The id is the same after a restart, different in every room (except
 * over a hub link declared per hub, where it is one for every room on that hub) and for every persona,
 * and starts `kp-`, or, over a hub link whose ids are keyed, is that id as a label under the persona's
 * key. Acting as the device derives nothing: `derivedPeerId` returns `null`, and the
 * room keeps the loom's own id.
 */
public suspend fun sampleDerivedPeerId(loom: Loom, factory: SeamRoomFactory, persona: ActAs.Persona, tag: Tag): Room {
    val peerId = checkNotNull(SeamRoomFactory.derivedPeerId(persona, tag, loom)) { "a persona always derives an id" }
    println("joining ${tag.sessionName} as $peerId")
    // The factory's actAs provider must answer `persona` at this join for the room to present peerId.
    val room = factory.join(tag, memberName = "Ada")
    if (room.selfId != peerId) {
        // A fabric that shows its own id instead breaks the loom's promise: leave, so no room is left behind.
        room.leave()
        error("${tag.sessionName} presents ${room.selfId}, not $peerId")
    }
    return room
}

/**
 * Join a room from one browser tab of several on one origin, as [persona]. The tabs share [keyStore],
 * so they hold the persona's one key, and the factory's instance name is what tells their ids apart.
 * [tabId] is the app's own: kept in `sessionStorage`, it survives a reload and differs in every tab.
 */
public suspend fun sampleTabInstance(
    loom: Loom,
    scope: CoroutineScope,
    clock: () -> Instant,
    keyStore: DeviceKeyStore,
    persona: ActAs.Persona,
    tabId: String,
    tag: Tag,
): Room {
    val factory = SeamRoomFactory(
        loom = loom,
        scope = scope,
        clock = clock,
        deviceKeyStore = keyStore,
        actAs = { persona },
        // Read only by a room acting as the device.
        deviceId = { "this-browser" },
        instance = tabId,
    )
    // Read with the instance the factory was built with, or it is another tab's id.
    val peerId = checkNotNull(SeamRoomFactory.derivedPeerId(persona, tag, loom, instance = tabId)) { "a persona always derives an id" }
    val room = factory.join(tag, memberName = "Ada")
    if (room.selfId != peerId) {
        room.leave()
        error("${tag.sessionName} presents ${room.selfId}, not $peerId")
    }
    return room
}

/**
 * Join a room as [agent], an assistant acting for Ana. [delegationFromAna] answers what her device
 * signed and sent: her delegation, with her own statements beside it. The room shows both to the host,
 * whose policy and roster then know the assistant is hers.
 */
public suspend fun sampleJoinActingForAPerson(
    loom: Loom,
    scope: CoroutineScope,
    clock: () -> Instant,
    keyStore: DeviceKeyStore,
    agent: StoredPersona,
    personas: PersonaStore,
    delegationFromAna: suspend () -> PresentedDelegation?,
    tag: Tag,
): Room {
    val factory = SeamRoomFactory(
        loom = loom,
        scope = scope,
        clock = clock,
        deviceKeyStore = keyStore,
        // Asked at the join and at every reconnect, so a renewed delegation is shown at the next one.
        actAs = { ActAs.Persona(agent, personas, actingFor = DelegationSource { delegationFromAna() }) },
        deviceId = { "assistant" },
    )
    return factory.join(tag, memberName = "Ana's assistant")
}

/** A host that lets in only the agents of [people], and only those trusted to write. Others get the app's own [notAnAgent] code. */
public fun sampleAdmitAgentsOf(people: Set<PersonaId>, notAnAgent: RejectCode): AdmissionPolicy = AdmissionPolicy { request ->
    // The host has checked the delegation: null means none held, whatever the joiner showed.
    // Asked again when an agent comes back without the one it was let in on, so a revoked agent stops here.
    val delegation = request.delegation
    if (delegation != null && delegation.person in people && DelegatedScope("board:write") in delegation.scopes) {
        AdmissionDecision.Admit(GrantTerms(readmitFor = 1.hours))
    } else {
        AdmissionDecision.Reject(notAnAgent)
    }
}
