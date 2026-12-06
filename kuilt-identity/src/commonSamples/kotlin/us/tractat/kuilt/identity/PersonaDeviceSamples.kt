package us.tractat.kuilt.identity

import us.tractat.kuilt.store.DurableStore
import kotlin.random.Random

/** @suppress — sample only */
internal suspend fun sampleAddADevice(phone: PersonaStore, laptopDurable: DurableStore, laptopKeys: DeviceKeyStore, secureRandom: Random): StoredPersona {
    // The phone holds the persona already.
    val me = phone.mint(secureRandom)

    // The laptop makes a key for it, and shows the phone the key and its sealing key: a QR code, say.
    val laptop = PersonaStore.open(laptopDurable, laptopKeys, KeyScheme.P256)
    val laptopKey = laptopKeys.newPersonaKey()

    // The phone endorses that key, and sends the laptop every statement the persona has.
    check(phone.endorse(me.id, by = me.key, key = laptopKey.id, sealingKey = laptopKey.sealingKey, rank = DeviceRank.Trusted) is PersonaWrite.Written)
    val sent: List<ByteArray> = checkNotNull(phone.graph(me.id)).statements.map { it.wire }

    // The laptop rebuilds the graph from the bytes, starting at the inception, and holds its key for
    // the persona. adopt answers null while the endorsement has not arrived.
    val received = sent.mapNotNull { PersonaStatement.decode(it) }
    val start = checkNotNull(PersonaGraph.of(received.filterIsInstance<Inception>().single(), KeyScheme.P256))
    val held = checkNotNull(laptop.adopt(laptopKey, start.merge(received, KeyScheme.P256).graph))

    // One persona on two devices, each with a device id of its own to send as it.
    check(held.id == me.id && held.localDeviceId != me.localDeviceId)
    return held
}
