package us.tractat.kuilt.identity

import kotlin.random.Random

/** @suppress — sample only */
internal suspend fun samplePersonaWrites(keys: PersonaKeyStore, secureRandom: Random, recoveryKey: DidKey): PersonaGraph {
    // A persona starts with this device's key and a recovery method: one written-down key.
    val phone = keys.newPersonaKey()
    var graph = incept(phone, recovery = listOf(RecoveryKeySource { recoveryKey }), random = secureRandom)

    // The phone adds a laptop. Every write signs through the key, which keeps it as its head first.
    val laptop = keys.newPersonaKey()
    when (val write = graph.endorse(by = phone, key = laptop.id, sealingKey = laptop.sealingKey, rank = DeviceRank.Trusted)) {
        is PersonaWrite.Written -> graph = graph.merge(listOf(write.statement), KeyScheme.P256).graph
        is PersonaWrite.Refused -> error(write.reason)
    }
    check(graph.isValid(laptop.id))

    // The laptop replaces the phone. Revoking the first key keeps the laptop's own chain, always.
    val replaced = graph.revoke(by = laptop, key = phone.id) as PersonaWrite.Written
    graph = graph.merge(listOf(replaced.statement), KeyScheme.P256).graph
    check(!graph.isValid(phone.id) && graph.isValid(laptop.id))

    // A device cannot retire a persona that has a recovery method: only the method can.
    check(graph.retire(by = laptop) is PersonaWrite.Refused)
    return graph
}
