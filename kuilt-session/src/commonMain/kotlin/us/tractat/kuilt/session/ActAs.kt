package us.tractat.kuilt.session

import us.tractat.kuilt.identity.EphemeralPersona
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.StoredPersona

/**
 * Who this device is in a room: itself, or one of its personas.
 *
 * One phone can be several people to the world. A person who plays as "work me" and "home me" keeps
 * a persona for each, and each persona has its own key on the phone. A room is entered as exactly
 * one of them, and stays that one for as long as it lasts.
 *
 * Every room factory and room host takes the choice as a required provider,
 * `actAs: suspend () -> ActAs`. There is no default: whether a room speaks as the device or as a
 * persona is the app's decision, never one kuilt makes quietly. A device that has no personas passes
 * `{ ActAs.Device }`. The provider may suspend, so an app whose persona store answers asynchronously,
 * as a browser's does, reads it there rather than blocking or guessing. Each entry point reads it
 * before it weaves anything, so a join or host cancelled while the provider waits leaves no seam behind.
 *
 * **Read once per room.** A factory calls the provider once at each `host`, `join`, `adopt` and
 * `electLobby`, the way it reads its device-id provider, and the room keeps the answer for its whole
 * life: every resume and every readmit of its seat speaks as the same one. So an app that switches
 * persona while a game runs changes the rooms it makes next, and never readmits a seat in a running
 * room as someone else. An election lobby reads it when the lobby is made, before the election
 * decides whether this device hosts or joins, so both outcomes speak as the same one.
 *
 * @sample us.tractat.kuilt.session.sampleActAs
 */
public sealed interface ActAs {
    /**
     * This device as itself, with the key its `DeviceKeyStore` holds: the behaviour every room had
     * before personas existed. Its rooms present the peer id the app gave its loom, never a derived one.
     */
    public data object Device : ActAs

    /**
     * One of this device's personas: the room signs with [persona]'s key on this device,
     * [StoredPersona.key], instead of the device's own, and is admitted as [persona] (personas
     * Task 5.2).
     *
     * [personas] is the store [persona] came from. Each time the room answers a host's challenge it
     * reads the persona's graph there, [PersonaStore.graph], and shows the host the statements that
     * make its key one of the persona's keys now: the minimal proof, then whatever news fits in
     * 16 KiB. Read at each answer, never kept, so a room shows what the device knows when it is asked,
     * and a reconnect shows any revocation learned since. A host admits the room as [persona] only
     * when those statements hold the key valid, and names the persona to every member
     * (`Member.persona`).
     *
     * [personas] must hold [persona] when this is built, or the constructor throws
     * [IllegalArgumentException]: a persona from another store, or one already forgotten, could show
     * a host nothing, and would otherwise surface only as a refusal at the end of the join. One the
     * store stops holding later proves nothing, and the host refuses the room.
     *
     * A host that predates personas (protocol 10 or older) can only admit a key. A persona room
     * never lets itself in that way: it does not answer such a host's challenge, so the join runs to
     * its admit deadline instead of entering as someone else.
     *
     * A room acting as a persona keeps the pass a host hands it beside the device's own, since the
     * device store keeps one per issuer, scope and subject, and it presents only the passes naming
     * the persona or its key, never the device's or another persona's.
     *
     * The room sends the persona's own device id, [StoredPersona.localDeviceId], in its `Hello` and
     * proof, never the factory's `deviceId`, whose provider it does not call. Each persona's id is
     * random and kept only in [personas], so a host cannot link two personas on this device, or a
     * persona to the device as itself, by their device id. Nor by the peer id every `Hello` carries
     * as its `sessionId`: unless the caller passes one, a room acting as a persona presents an id
     * derived from the persona's key on this device and the room it dials, so each persona has its own
     * in each room ([SeamRoomFactory.derivedPeerId]). Every fabric presents that id. An explicit id
     * the caller passes to [SeamRoomFactory.join] is sent as given, and links whatever it is shared
     * between. All of that keeps personas apart from each other, never one persona's rooms: each room
     * names the persona, its key and its device id to every member ([Member]), so rooms that must not
     * be linked take an [ActAs.Ephemeral] each.
     *
     * **Acting for a person.** A persona that is somebody's agent passes [actingFor], and the room
     * shows each host the delegation it answers. A host that finds it good knows whom this member acts
     * for ([Member.actingFor]), and tells every member. The constructor without one shows none.
     *
     * **A person who delegated.** When [personas] holds a delegation this persona gave, or an agent it
     * revoked, the room also shows each host the persona's signed revocation list
     * ([PersonaStore.publishRevocations]), so a host hears a revocation the next time the person joins
     * it. That list names every agent persona in it to the host.
     *
     * @property actingFor Where the room finds the delegation it shows; [DelegationSource.None] when it acts for nobody.
     */
    public class Persona(
        public val persona: StoredPersona,
        public val personas: PersonaStore,
        public val actingFor: DelegationSource,
    ) : ActAs {
        /** [persona] as itself, acting for nobody. */
        public constructor(persona: StoredPersona, personas: PersonaStore) : this(persona, personas, DelegationSource.None)

        init {
            require(personas.graph(persona.id) != null) { "ActAs.Persona: the store given does not hold ${persona.id.value}" }
        }

        override fun toString(): String = "ActAs.Persona(${persona.id.value})"
    }

    /**
     * A throwaway persona, [persona], that lives only in this process: a room for which nothing
     * should be saved (personas Task 8.1).
     *
     * The room signs with the persona's in-memory key and shows a host its inception, which is all
     * the proof the persona has, so a host admits it as a persona like any other. It sends no device
     * id: the factory's `deviceId` provider is never called, and the host's roster shows none. It
     * writes nothing to any store on this device: a pass a host hands it is dropped rather than kept,
     * since the device's store is the only place to keep one, and the device store's passes are never
     * read. So once its seat is gone it comes back on nothing of its own: on the last pass the host
     * signed it, while the host's record of its departure keeps that, and as a newcomer, vetted again,
     * once the host has forgotten it, after a restart or when that pass runs out. Hosting, it issues passes as
     * its one key rather than in its name, and keeps nothing of itself in its persona cache. A host that
     * admits it may still keep it there: a durable host's cache pins every persona it issues a pass to
     * until that pass runs out, and keeps it after while its bound has room.
     *
     * Its rooms present a peer id derived from its key and the room dialled, as a stored persona's do,
     * so it keeps one id in a room across reconnects within the process.
     *
     * One persona may act in several rooms, which a host can then link as one; mint one per room for
     * rooms that should not be linked. The factory still needs a `DeviceKeyStore`, for its key
     * scheme: [persona] must have been minted in that scheme, or the room's entry point throws
     * [IllegalArgumentException].
     *
     * A throwaway persona may be somebody's agent too: pass [actingFor], as for [Persona]. The
     * delegation is of no use once the persona is gone. Every member is then told whom it acts for, so
     * throwaway personas that act for one person can be linked to that person, and so to each other.
     *
     * @property actingFor Where the room finds the delegation it shows; [DelegationSource.None] when it acts for nobody.
     * @sample us.tractat.kuilt.session.sampleEphemeralRoom
     */
    public class Ephemeral(public val persona: EphemeralPersona, public val actingFor: DelegationSource) : ActAs {
        /** [persona] as itself, acting for nobody. */
        public constructor(persona: EphemeralPersona) : this(persona, DelegationSource.None)

        override fun toString(): String = "ActAs.Ephemeral(${persona.id.value})"
    }
}
