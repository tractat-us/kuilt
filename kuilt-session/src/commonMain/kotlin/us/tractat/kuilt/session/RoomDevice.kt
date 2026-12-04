package us.tractat.kuilt.session

import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.KeyScheme
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.identity.proofFor
import us.tractat.kuilt.session.admit.KeyAdmission

/**
 * This device as a [SeamRoom] holds it: its key store, and the key already read from that store.
 *
 * The key is read once, by [of], before the room exists, and the room never reads the store for it
 * again (#3210). A room's admit path — the joiner's `Hello`, the host's intro `Welcome` — runs inside
 * launched loops where a throw has nowhere to go: on the host it would escape a `scope.launch`, which
 * cancels sibling work or aborts a Kotlin/Native process and leaves the joiner with no answer; on the
 * joiner it would end the main loop before the admit deadline is armed. A platform store can fail on
 * any read (a Keychain item is unavailable while the phone is locked), so the one read happens where a
 * failure reaches the caller of `host`/`join`/`adopt`, and the room holds a value.
 *
 * [scheme] is the store's [DeviceKeyStore.keyScheme], read once here with the key: everything the
 * room signs and checks uses it, so one room never mixes two schemes (#3211).
 *
 * [store] is kept for what a room reads from it later: grants.
 *
 * [actAs] is who the room speaks as, read once from the factory's provider, and it picks [key]: the
 * device's own key for [ActAs.Device], the persona's key on this device for [ActAs.Persona]. The room
 * keeps both for its lifetime, so every resume and readmit signs as the same one.
 *
 * [persona] is the persona the room asks to be admitted as, and [personaStatements] what it shows a
 * host to prove [key] is one of that persona's keys (personas Task 5.2).
 */
internal class RoomDevice private constructor(
    val store: DeviceKeyStore,
    val key: DeviceKey,
    val scheme: KeyScheme,
    val actAs: ActAs,
) {
    /** The persona this room asks to be admitted as, or `null` when it is admitted as the device. */
    val persona: PersonaId? get() = (actAs as? ActAs.Persona)?.persona?.id

    /**
     * The persona statements this room shows a host beside its proof: for [ActAs.Persona], the
     * minimal proof that [key] is valid for the persona, as the persona's store holds the graph now,
     * then news within [KeyAdmission.PERSONA_PROOF_BUDGET_BYTES] in all ([proofFor], spec Decided 32).
     * The host has seen nothing this room knows of, so the proof assumes it has seen no key.
     *
     * Empty for [ActAs.Device], and for a persona the store no longer holds: that room proves nothing,
     * and the host refuses it. Read at each call, never kept, so every answer shows what the device
     * knows then.
     */
    fun personaStatements(): List<ByteArray> {
        val asPersona = actAs as? ActAs.Persona ?: return emptyList()
        val graph = asPersona.personas.graph(asPersona.persona.id) ?: return emptyList()
        return graph.proofFor(key.id, hostHasSeen = emptySet(), budgetBytes = KeyAdmission.PERSONA_PROOF_BUDGET_BYTES)
            .statements.map { it.wire }
    }

    internal companion object {
        /**
         * Reads the key [actAs] names and [store]'s scheme; a store that cannot produce the device's key
         * throws here, to the caller. A persona's key was read when the persona was, so [ActAs.Persona]
         * reads no key from [store].
         */
        suspend fun of(store: DeviceKeyStore, actAs: ActAs): RoomDevice = when (actAs) {
            ActAs.Device -> RoomDevice(store, store.deviceKey(), store.keyScheme, actAs)
            is ActAs.Persona -> RoomDevice(store, actAs.persona.key, store.keyScheme, actAs)
            is ActAs.Ephemeral -> TODO("ephemeral personas: not yet")
        }
    }
}
