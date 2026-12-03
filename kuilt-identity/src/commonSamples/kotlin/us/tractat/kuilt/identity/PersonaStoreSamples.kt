package us.tractat.kuilt.identity

import us.tractat.kuilt.store.DurableStore
import kotlin.random.Random

/** @suppress — sample only */
internal suspend fun samplePersonaStore(durable: DurableStore, keys: PersonaKeyStore, secureRandom: Random): StoredPersona {
    // One store per device: which persona each key is for, and each persona's graph.
    val personas = PersonaStore.open(durable, keys, KeyScheme.P256)

    // An identity with no sign-up: a new persona, its first key made on this device.
    val me = personas.mint(secureRandom)

    // The device id to send as this persona: random, and never shared with another persona.
    val other = personas.mint(secureRandom)
    check(me.localDeviceId != other.localDeviceId)

    // Merge every write into the store, so the next launch reads it back.
    val laptop = keys.newPersonaKey()
    val graph = checkNotNull(personas.graph(me.id))
    val write = graph.endorse(by = me.key, key = laptop.id, sealingKey = laptop.sealingKey, rank = DeviceRank.Trusted)
    personas.merge(me.id, listOf((write as PersonaWrite.Written).statement))

    val nextLaunch = PersonaStore.open(durable, keys, KeyScheme.P256)
    check(nextLaunch.graph(me.id)?.isValid(laptop.id) == true)
    return nextLaunch.personas().single { it.id == me.id }
}
