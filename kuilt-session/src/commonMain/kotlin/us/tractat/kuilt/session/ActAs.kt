package us.tractat.kuilt.session

import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.StoredPersona

/**
 * Who this device is in a room: itself, or one of its personas.
 *
 * One phone can be several people to the world. A person who plays as "work me" and "home me" keeps
 * a persona for each, and each persona has its own key on the phone. A room is entered as exactly
 * one of them, and stays that one for as long as it lasts.
 *
 * Every room factory and room host takes the choice as a required provider, `actAs: () -> ActAs`.
 * There is no default: whether a room speaks as the device or as a persona is the app's decision,
 * never one kuilt makes quietly. A device that has no personas passes `{ ActAs.Device }`.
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
     * before personas existed.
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
     * persona to the device as itself, by their device id. The peer id still links them: every
     * `Hello` carries it as its `sessionId`, and one peer id under two personas ties them together
     * until a peer id is derived per persona and room (#3954).
     */
    public class Persona(public val persona: StoredPersona, public val personas: PersonaStore) : ActAs {
        init {
            require(personas.graph(persona.id) != null) { "ActAs.Persona: the store given does not hold ${persona.id.value}" }
        }

        override fun toString(): String = "ActAs.Persona(${persona.id.value})"
    }
}
