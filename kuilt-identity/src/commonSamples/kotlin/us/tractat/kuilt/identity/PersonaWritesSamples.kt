package us.tractat.kuilt.identity

import us.tractat.kuilt.store.DurableStore
import kotlin.random.Random

/** @suppress — sample only */
internal suspend fun samplePersonaWrites(durable: DurableStore, keys: DeviceKeyStore, secureRandom: Random, recoveryKey: DidKey): PersonaGraph {
    // A persona starts with this device's key and a recovery method: one written-down key.
    val personas = PersonaStore.open(durable, keys)
    val phone = personas.mint(secureRandom, recovery = listOf(RecoveryKeySource { RecordedRecovery.P256(recoveryKey) }))

    // The phone adds a laptop. The store signs through the key, which keeps it as its head first,
    // reads this device's recovery index so it never endorses a passkey's key, and keeps the result.
    val laptop = keys.newPersonaKey()
    when (val write = personas.endorse(phone.id, by = phone.key, key = laptop.id, sealingKey = laptop.sealingKey, rank = DeviceRank.Trusted)) {
        is PersonaWrite.Written -> check(personas.graph(phone.id)?.isValid(laptop.id) == true)
        is PersonaWrite.Refused -> error(write.reason)
    }

    // The laptop replaces the phone. Revoking the first key keeps the laptop's own chain, always,
    // and the store keeps the revocation before it returns, as it keeps an endorsement. The answer
    // names the hosts this device holds passes from: rejoin each as the persona to tell it.
    val revoked = personas.revoke(phone.id, by = laptop, key = phone.key.id)
    check(revoked is RevocationOutcome.Revoked && revoked.hostsToTell.isEmpty()) // no host has let this persona in yet
    val after = checkNotNull(personas.graph(phone.id))
    check(!after.isValid(phone.key.id) && after.isValid(laptop.id))

    // A device cannot retire a persona that has a recovery method: only the method can. Retire
    // through the store, which reads the hosts to tell before the retirement erases the passes.
    check(personas.retire(phone.id, by = laptop) is RetirementOutcome.Refused)
    return after
}
