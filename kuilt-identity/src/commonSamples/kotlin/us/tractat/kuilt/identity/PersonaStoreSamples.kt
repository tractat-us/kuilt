package us.tractat.kuilt.identity

import us.tractat.kuilt.store.DurableStore
import kotlin.random.Random

/** @suppress — sample only */
internal suspend fun samplePersonaStore(durable: DurableStore, keys: DeviceKeyStore, secureRandom: Random): StoredPersona {
    // One store per device: which persona each key is for, and each persona's graph.
    val personas = PersonaStore.open(durable, keys)

    // An identity with no sign-up: a new persona, its first key made on this device.
    val me = personas.mint(secureRandom)

    // The device id to send as this persona: random, and never shared with another persona.
    val other = personas.mint(secureRandom)
    check(me.localDeviceId != other.localDeviceId)

    // Write through the store: it keeps every write, so the next launch reads it back.
    val laptop = keys.newPersonaKey()
    check(personas.endorse(me.id, by = me.key, key = laptop.id, sealingKey = laptop.sealingKey, rank = DeviceRank.Trusted) is PersonaWrite.Written)

    val nextLaunch = PersonaStore.open(durable, keys)
    check(nextLaunch.graph(me.id)?.isValid(laptop.id) == true)
    return nextLaunch.personas().single { it.id == me.id }
}

/** @suppress — sample only */
internal suspend fun sampleForgetPersona(durable: DurableStore, keys: DeviceKeyStore, secureRandom: Random, recoveryKey: DidKey) {
    val personas = PersonaStore.open(durable, keys)
    // A written-down key is not a passkey, so it has no rpId. Each mint notes on this device alone
    // which recovery method serves which persona, in the same write as the persona itself.
    val recovery = listOf(RecoveryKeySource { RecordedRecovery.P256(recoveryKey) })
    val board = personas.mint(secureRandom, recovery)
    val home = personas.mint(secureRandom, recovery)
    check(personas.recoveryMethods(home.id) == listOf(RecordedRecovery.P256(recoveryKey)))

    // Before forgetting: what serves this persona and nothing else, for the app to offer to remove.
    check(personas.recoveryMethodsServingOnly(board.id).isEmpty()) // the key serves home too

    // Forget one persona: its keys, passes, graph and device id go, and no one is told.
    personas.forget(board.id)
    check(personas.graph(board.id) == null)

    // Deleting the account: every persona and the device key, but a profile the app keeps, such as a
    // guest's, with its keys and passes. `forgetAll()` keeps nothing.
    personas.forgetAll(keep = setOf(home.id))
    check(personas.personas().map { it.id } == listOf(home.id))
}

/** @suppress — sample only */
internal suspend fun sampleForgetPersonas(durable: DurableStore, keys: DeviceKeyStore, secureRandom: Random) {
    val personas = PersonaStore.open(durable, keys)
    personas.mint(secureRandom)
    personas.mint(secureRandom)
    val device = keys.deviceKey().id

    // End every room acting as a persona first. Then every persona goes, and the device stays.
    personas.forgetPersonas()
    check(personas.personas().isEmpty())
    check(keys.deviceKey().id == device)
}

/** @suppress — sample only */
internal suspend fun sampleWithheldPersonas(personas: PersonaStore, keys: DeviceKeyStore, keep: Set<PersonaId>): Boolean {
    // Forget every persona but the ones to keep, with the device's own key left alone. personas() leaves
    // out one whose key did not read, and one whose forget never finished; withheldPersonas() lists both.
    val held = personas.personas().map { it.id } + personas.withheldPersonas().map { it.id }
    held.filter { it !in keep }.forEach { personas.forget(it) }

    // A kept persona's keys, former ones included. One the key store no longer lists is lost.
    val listed = keys.personaKeyHandles().toSet()
    val lost = keep.flatMap { personas.keyHandles(it) }.filter { it !in listed }
    return lost.isEmpty() && personas.withheldPersonas().isEmpty()
}

/** @suppress — sample only */
internal suspend fun sampleRetryMint(personas: PersonaStore, secureRandom: Random, recovery: List<RecoveryKeySource>): StoredPersona {
    // A mint whose write failed is finished by the next mint, on the same key: never a second persona.
    // Pass the same source objects to every retry: a passkey source keeps the passkey it made, so a
    // retry whose first write never landed commits that passkey rather than making another.
    return try {
        personas.mint(secureRandom, recovery)
    } catch (unfinished: UnfinishedMintException) {
        // An earlier mint with no recovery methods signed a persona and failed to keep it.
        // Mint again with that call's recovery to finish it, or erase its key and mint anew.
        personas.reclaimPending(unfinished.handle)
        personas.mint(secureRandom, recovery)
    }
}

/** @suppress — sample only */
internal suspend fun sampleRetirePersona(personas: PersonaStore, secureRandom: Random, recoveryKey: StatementSigner): RetirementOutcome.Retired {
    // A board's owner holds a persona protected by a recovery method from the start.
    val board = personas.mint(secureRandom, listOf(RecoveryKeySource { RecordedRecovery.P256(recoveryKey.key) }))

    // Deleting the board retires its persona: on this device alone, with no host reachable. Only the
    // recovery method can, so a stolen device cannot.
    check(personas.retire(board.id, by = board.key) is RetirementOutcome.Refused)
    val retired = personas.retireAsRecovery(board.id, by = recoveryKey) as RetirementOutcome.Retired

    // What next: show the tombstone to each host that let the persona in (joining as it carries it),
    // and offer to remove the recovery methods nothing else needs.
    check(retired.recoveryMethodsToOffer == listOf(recoveryKey.key))

    // Forgetting a retired persona keeps its tombstone, to show a host that has not heard.
    personas.forget(board.id)
    check(personas.tombstone(board.id)?.isRetired == true)
    return retired
}
