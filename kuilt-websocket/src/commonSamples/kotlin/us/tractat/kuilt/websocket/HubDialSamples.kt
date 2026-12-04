@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.websocket

import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DeviceProof
import us.tractat.kuilt.identity.IdentityInternalApi
import us.tractat.kuilt.identity.InMemoryDeviceKeyStore
import us.tractat.kuilt.identity.KeyScheme
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.store.InMemoryDurableStore
import kotlin.random.Random

/** @suppress — sample only */
internal suspend fun samplePersonaHubDial() {
    // A device with a persona of its own; the app chooses, per dial, who to dial as.
    val store = InMemoryDeviceKeyStore()
    val personas = PersonaStore.open(InMemoryDurableStore(), store, KeyScheme.P256)
    val work = ActAs.Persona(personas.mint(Random(1)), personas)
    var actAs: ActAs = work
    val host = DeviceKey.generate()
    val dialer = DeviceProofDialer(store, issuer = host.id, roomId = "board-1") { "a fresh nonce".encodeToByteArray() }

    // Wire it in as a KtorHubLinkLoom's weft: each weave reads actAs, so switching persona needs no new loom.
    //   KtorHubLinkLoom(httpClient, dispatcher, weft = { dialer.hubDialContext(url, actAs, label = "tab-1") })
    val dial = dialer.hubDialContext("wss://boards.example/board", actAs, label = "tab-1")

    // The proof is the persona's key on this device, naming the persona; the id is under that key.
    val proof = checkNotNull(DeviceProof.decode(DeviceProofDialer.WIRE_BASE64.decode(dial.dialContext.queryParams.getValue("kuilt-proof"))))
    check(proof.subject == work.persona.key.id && proof.persona == work.persona.id)
    check(dial.peerId == KeyedPeerId(work.persona.key.id, "tab-1").peerId)
    check(dial.sendsPersonaGraph) // the persona's statements go first on the link, before the MeshHello

    // Dialling as the device itself is the same call: its own key, no persona, no first frame.
    actAs = ActAs.Device
    check(!dialer.hubDialContext("wss://boards.example/board", actAs, label = "tab-1").sendsPersonaGraph)
}
