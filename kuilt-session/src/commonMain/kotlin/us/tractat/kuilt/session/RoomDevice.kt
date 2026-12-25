package us.tractat.kuilt.session

import io.github.oshai.kotlinlogging.KotlinLogging
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.KeyScheme
import us.tractat.kuilt.identity.PersonaGraph
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.proofFor
import us.tractat.kuilt.identity.signsLike
import us.tractat.kuilt.session.admit.KeyAdmission
import kotlin.time.Clock

private val logger = KotlinLogging.logger("us.tractat.kuilt.session.RoomDevice")

/**
 * This device as a [SeamRoom] holds it: where its passes are kept, and the key already read for it.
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
 * [passes] is where the room reads and keeps the passes hosts hand it: the device store for a room
 * acting as the device or a stored persona, and nowhere for an ephemeral one ([RoomPasses]).
 *
 * [actAs] is who the room speaks as, read once from the factory's provider, and it picks [key]: the
 * device's own key for [ActAs.Device], the persona's key on this device for [ActAs.Persona], and the
 * ephemeral persona's in-memory key for [ActAs.Ephemeral]. The room keeps both for its lifetime, so
 * every resume and readmit signs as the same one.
 *
 * [persona] is the persona the room asks to be admitted as, and [personaStatements] what it shows a
 * host to prove [key] is one of that persona's keys (personas Task 5.2).
 */
internal class RoomDevice private constructor(
    val passes: RoomPasses,
    val key: DeviceKey,
    val scheme: KeyScheme,
    val actAs: ActAs,
) {
    /** The persona this room asks to be admitted as, or `null` when it is admitted as the device. */
    val persona: PersonaId? = when (actAs) {
        ActAs.Device -> null
        is ActAs.Persona -> actAs.persona.id
        is ActAs.Ephemeral -> actAs.persona.id
    }

    /**
     * The persona this room, hosting, issues its passes in the name of and honours passes from: a
     * stored persona's, which any device valid for it then honours (personas Task 5.5). `null` for the
     * device, and for an ephemeral persona. An ephemeral persona's one key is the only device it will
     * ever have, so a pass as that key says all a pass in its name would; and a pass as the key is
     * checked with no graph in the host's persona cache, where the persona's inception, pinned, would
     * outlive the persona on a durable cache.
     */
    val passPersona: PersonaId? = (actAs as? ActAs.Persona)?.persona?.id

    /**
     * The persona's graph as this device knows it now: read from the persona's store at each call for
     * [ActAs.Persona], so a revocation learned since shows, and the ephemeral persona's inception for
     * [ActAs.Ephemeral], which never changes. `null` for [ActAs.Device], and for a persona its store no
     * longer holds.
     */
    fun personaGraph(): PersonaGraph? = when (actAs) {
        ActAs.Device -> null
        is ActAs.Persona -> actAs.personas.graph(actAs.persona.id)
        is ActAs.Ephemeral -> actAs.persona.graph
    }

    /**
     * The persona statements this room shows a host beside its proof: the minimal proof that [key] is
     * valid for the persona, as [personaGraph] holds it now, then news within
     * [KeyAdmission.PERSONA_PROOF_BUDGET_BYTES] in all ([proofFor], spec Decided 32). The host has seen
     * nothing this room knows of, so the proof assumes it has seen no key. For an ephemeral persona
     * that is its inception alone.
     *
     * Empty for [ActAs.Device], and for a persona the store no longer holds: that room proves nothing,
     * and the host refuses it. Read at each call, never kept, so every answer shows what the device
     * knows then.
     */
    fun personaStatements(): List<ByteArray> {
        val graph = personaGraph() ?: return emptyList()
        return graph.proofFor(key.id, hostHasSeen = emptySet(), budgetBytes = KeyAdmission.PERSONA_PROOF_BUDGET_BYTES)
            .statements.map { it.wire }
    }

    /**
     * The delegation this room shows a host beside its proof (#4261), or `null` for none: a device, a
     * persona acting for nobody, one whose source has none now, and one whose source answers with a
     * delegation to another persona, which no host would honour here and which would name two personas
     * nobody asked it about. Asked at each call, never kept.
     */
    suspend fun delegationShown(): PresentedDelegation? {
        val source = when (actAs) {
            ActAs.Device -> DelegationSource.None
            is ActAs.Persona -> actAs.actingFor
            is ActAs.Ephemeral -> actAs.actingFor
        }
        val shown = source.current() ?: return null
        if (shown.delegation.subject.persona == persona) return shown
        logger.warn { "room.delegation.not-ours persona=${persona?.value}: its source answered a delegation to another persona, so none is shown" }
        return null
    }

    /**
     * The revocation list this room shows a host (#4261): the stored persona's, signed now, when its
     * store holds a delegation it gave or an agent it revoked. An empty list is shown too: it tells the
     * host this person's revocations reach it. `null` for a persona that never delegated, and for a
     * device or an ephemeral persona, which cannot. Throws what [PersonaStore.publishRevocations] throws.
     */
    suspend fun publishedRevocations(clock: Clock): ByteArray? {
        val acting = actAs as? ActAs.Persona ?: return null
        val id = acting.persona.id
        if (acting.personas.delegations(id).isEmpty() && acting.personas.agentCutoffs(id).isEmpty()) return null
        return acting.personas.publishRevocations(id, acting.persona.key, clock).wire
    }

    internal companion object {
        /**
         * Reads the key [actAs] names and [store]'s scheme; a store that cannot produce the device's key
         * throws here, to the caller. A persona's key was read when the persona was, and an ephemeral
         * persona's was made with it, so neither reads a key from [store].
         *
         * @throws IllegalArgumentException for an [ActAs.Ephemeral] minted in another key scheme than
         *   [store]'s: the room would sign in one scheme and check in another. The passkey origins
         *   [store] lists do not count here: an ephemeral key signs no passkey assertion.
         */
        suspend fun of(store: DeviceKeyStore, actAs: ActAs): RoomDevice = when (actAs) {
            ActAs.Device -> RoomDevice(RoomPasses.Kept(store), store.deviceKey(), store.keyScheme, actAs)
            is ActAs.Persona -> RoomDevice(RoomPasses.Kept(store), actAs.persona.key, store.keyScheme, actAs)
            is ActAs.Ephemeral -> {
                require(actAs.persona.keyScheme.signsLike(store.keyScheme)) {
                    "ActAs.Ephemeral: ${actAs.persona.id.value} was minted in ${actAs.persona.keyScheme}, " +
                        "and this room's key store signs and checks in ${store.keyScheme}"
                }
                RoomDevice(RoomPasses.None, actAs.persona.key, store.keyScheme, actAs)
            }
        }
    }
}

/**
 * Where a room reads the passes it presents and keeps the ones a host hands it.
 *
 * A room acting as the device or a stored persona keeps them in the device's store, beside every other
 * room's ([Kept]). An ephemeral persona keeps none ([None]): the only store there is to keep one in is
 * the device's, which the persona promised to leave alone. So an ephemeral member whose seat is gone
 * presents nothing: it comes back on the last pass the host signed it while the host's departure
 * record holds that, and as a newcomer, vetted again, once the host has forgotten it.
 */
internal sealed interface RoomPasses {
    /** The passes this device holds, to filter for the one host and subject a proof presents to. */
    suspend fun held(): List<Grant>

    /** Keeps [grant], a pass already checked; [fresh] as [DeviceKeyStore.keepFreshGrant] says. */
    suspend fun keep(grant: Grant, fresh: Boolean)

    /** The device's store. */
    class Kept(private val store: DeviceKeyStore) : RoomPasses {
        override suspend fun held(): List<Grant> = store.grants()

        override suspend fun keep(grant: Grant, fresh: Boolean) {
            if (fresh) store.keepFreshGrant(grant) else store.keepGrant(grant)
        }
    }

    /** Nowhere: nothing is held, and a pass handed over is dropped, with a line in the log. */
    data object None : RoomPasses {
        override suspend fun held(): List<Grant> = emptyList()

        override suspend fun keep(grant: Grant, fresh: Boolean) {
            logger.debug { "room.grant.not-kept issuer=${grant.issuer.signer.value}: an ephemeral persona keeps no pass" }
        }
    }
}
