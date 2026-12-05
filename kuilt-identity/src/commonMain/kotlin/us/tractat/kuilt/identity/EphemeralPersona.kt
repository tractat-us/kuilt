package us.tractat.kuilt.identity

import kotlin.random.Random

/**
 * A persona that lives in this process's memory and nowhere else: one key nobody can reach, one
 * inception, and nothing written to any store.
 *
 * It is for a throwaway room, where nothing should be saved: a one-off whiteboard, a demo, a guest
 * who wants no history. A host sees an ordinary persona, admitted on its inception alone, with no
 * device id. When the process ends the persona is gone, and nothing on this device or any other can
 * speak for it again. Two mints are strangers: each has its own key and its own inception, and
 * nothing in one names the other or the device that made them.
 *
 * **It can do nothing but speak.** Its key is held privately and handed to a room only as a plain
 * [DeviceKey], never as the [PersonaDeviceKey] that [PersonaGraph.endorse], [PersonaGraph.revoke]
 * and the other writes take, so nothing can endorse another key for it, pair a device to it or write
 * any statement after its inception. A room acting as one keeps no pass a host hands it, since there
 * is no store to keep one in.
 *
 * @sample us.tractat.kuilt.identity.sampleEphemeralPersona
 */
public class EphemeralPersona private constructor(
    /** The persona: the hash of its inception, as every persona's id is. */
    public val id: PersonaId,
    signingKey: DeviceKey,
    graph: PersonaGraph,
    scheme: KeyScheme,
) {
    /**
     * The persona's one key, as something that signs and no more: a room signs its proof with it.
     * Not a [PersonaDeviceKey], so no persona write accepts it.
     */
    @IdentityInternalApi
    public val key: DeviceKey = signingKey

    /** The persona's graph: its inception alone, which is all a host needs to hold [key] valid. */
    @IdentityInternalApi
    public val graph: PersonaGraph = graph

    /** The scheme [key] was made and [graph] checked in. A room acting as this persona must use the same. */
    @IdentityInternalApi
    public val keyScheme: KeyScheme = scheme

    override fun toString(): String = "EphemeralPersona(${id.value})"

    public companion object {
        /**
         * A new ephemeral persona: a new P-256 key made in memory, and an inception it signs with no
         * recovery method. [random] draws the inception's salt; pass a cryptographically secure source
         * outside a test. The key is made from the platform's own secure random source.
         *
         * Nothing is written anywhere, before, during or after.
         *
         * @throws IllegalStateException when the platform's provider cannot make or use the key.
         */
        public suspend fun mint(random: Random): EphemeralPersona = mint(random, InMemoryDeviceKeyStore.over(InMemoryDeviceKeyStore.Medium()), KeyScheme.P256)

        /**
         * A new ephemeral persona whose key is [scheme]'s, with a sealing key from [newSealingKey]: for
         * a room test on a fake scheme. Nothing is written anywhere.
         */
        @IdentityInternalApi
        public suspend fun mint(random: Random, scheme: KeyScheme, newSealingKey: suspend () -> PersonaSealingKey): EphemeralPersona =
            mint(random, InMemoryDeviceKeyStore.over(InMemoryDeviceKeyStore.Medium(), scheme, newSealingKey), scheme)

        /**
         * Incepts on a new key from [keys], a store of this mint's own that no one else holds and that
         * goes out of reach when this returns.
         */
        private suspend fun mint(random: Random, keys: InMemoryDeviceKeyStore, scheme: KeyScheme): EphemeralPersona {
            val key = keys.newPersonaKey()
            val graph = incept(key, recovery = emptyList(), random, scheme)
            return EphemeralPersona(graph.persona, SpeaksOnly(key), graph, scheme)
        }
    }

    /**
     * [key] as a plain [DeviceKey]: it signs, and a cast cannot recover the [PersonaDeviceKey] behind
     * it, so no persona write can take it.
     */
    private class SpeaksOnly(private val key: PersonaDeviceKey) : DeviceKey {
        override val id: DidKey get() = key.id

        @IdentityInternalApi
        override suspend fun sign(message: ByteArray): ByteArray = key.sign(message)

        override fun toString(): String = "EphemeralPersona.Key(${key.id.value})"
    }
}
