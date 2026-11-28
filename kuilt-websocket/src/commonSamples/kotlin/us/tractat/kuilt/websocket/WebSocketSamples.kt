package us.tractat.kuilt.websocket

import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DeviceProof
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.GrantScope
import us.tractat.kuilt.identity.InMemoryDeviceKeyStore

/** @suppress — sample only */
internal suspend fun sampleDeviceProofDialer() {
    // The device, and the pass the board's host gave it last time.
    val store = InMemoryDeviceKeyStore()
    val host = DeviceKey.generate()
    store.keepGrant(Grant.issue(host, store.deviceKey().id, GrantScope.AnyRoomOfIssuer, issuedAt = 0, notAfter = Grant.NO_EXPIRY))

    // The app names the host whose pass to show; the server never gets to choose it.
    // fetchNonce is a GET to the server's nonce route, base64url-decoded; here it is canned.
    var fetched = 0
    val dialer = DeviceProofDialer(store, issuer = host.id, roomId = "board-1") { _ ->
        fetched++
        "nonce $fetched".encodeToByteArray()
    }

    // Wire it in as the loom's weft, so every dial, reconnects too, proves the key afresh:
    //   KtorMeshClientLoom(httpClient, weft = { dialer.dialContext("wss://boards.example/board") })
    val first = dialer.dialContext("wss://boards.example/board")
    val second = dialer.dialContext("wss://boards.example/board")
    check(fetched == 2) // one nonce per dial: a replayed proof would be refused

    // The proof names the origin and path dialled, wss as https, and the device's own key.
    val proof = checkNotNull(DeviceProof.decode(DeviceProofDialer.WIRE_BASE64.decode(first.queryParams.getValue("kuilt-proof"))))
    check(proof.audience == "https://boards.example" && proof.resource == "/board")
    check(proof.subject == store.deviceKey().id && proof.isSignedBySubject())
    check("kuilt-pass" in second.queryParams) // and the host's pass rides beside it
}
