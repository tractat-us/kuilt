# Proving a device to a server

A shared board lives on a server. Before it lets a browser tab into the board,
it wants to know which device is knocking. But the knock is a WebSocket
upgrade, and a browser sends that with no headers of its own. All it carries
is a web address.

So the device signs a one-time proof into the address. The server checks it,
and spends it so nobody can use it twice.

## The device's side {id="device"}

`DeviceProofDialer` in `:kuilt-websocket` does the whole client half. Hand it
to the loom as its `weft`, and every dial, reconnects included, fetches a
fresh number from the server, signs a proof, and puts it in the address:

<!-- verbatim from kuilt-websocket/src/commonSamples/kotlin/us/tractat/kuilt/websocket/WebSocketSamples.kt#sampleDeviceProofDialer -->
```kotlin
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
```

The proof goes in the query as `kuilt-proof`, and the pass, if the device has
one, as `kuilt-pass`. The app names the host whose pass to show. The server
never gets to choose, so it cannot fish for another host's pass.

## The server's side {id="server"}

On a Ktor server, one `DeviceProofGate` backs everything. Serve nonces from
it, and let it attest each hub link before the link joins the mesh:

<!-- verbatim from kuilt-websocket/src/jvmTest/kotlin/us/tractat/kuilt/websocket/KtorDeviceProofTest.kt#aGoodUpgradePutsTheProvenKeyOnTheHubRoster -->
```kotlin
val source = KtorConnectionSource(
    application,
    HUB_PATH,
    principalExtractor = KtorDeviceProof.principal(server.gate, { newcomers += it; false }, server.wall),
)
application.routing { deviceProofNonce(server.gate) }
```

`KtorDeviceProof.principal(gate, newcomer)` attests a key whose pass is good.
Every other proven key is a newcomer, and your `newcomer` predicate decides it.
An app that lets in only devices it knows answers `false`. A hub link has no
reply to carry a pass back in, so this predicate promises none. The `clock`
argument, `server.wall` here, is a test hook. Production passes none.

A plain request asks for the verdict itself, and answers a refusal with the
verdict's `refusalStatus`:

<!-- verbatim from kuilt-websocket/src/jvmTest/kotlin/us/tractat/kuilt/websocket/KtorDeviceProofTest.kt#anHttpCallAnswersEachStatusInTheTable -->
```kotlin
get(BOARD_PATH) {
    val verdict = call.deviceProof(server.gate, server.wall)
    when (val status = verdict?.refusalStatus) {
        null -> call.respondText(verdict?.toString() ?: "no proof", status = HttpStatusCode.OK)
        else -> call.respondText(verdict.toString(), status = status)
    }
}
```

A `null` verdict means the request carried no proof at all, so look for
another credential.

You can ask more than once. Every read of one request with the same gate and
the same clock gives the first verdict, so your own check and the hub can both
read one proof. The same proof on another request is refused as `Replayed`.

## The gate, without Ktor {id="gate"}

The gate itself lives in `:kuilt-identity` and needs no web framework. Build
one per server process:

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/IdentitySamples.kt#sampleDeviceProofGate -->
```kotlin
internal suspend fun sampleDeviceProofGate() {
    // The server, made once at start-up: its own key store, its rooms' revocations and persona
    // graphs, the origins it answers on, the nonces its nonce route serves, and the room a pass must
    // cover here.
    val server = InMemoryDeviceKeyStore() // a real server keeps its key with DeviceKeyStore.platform
    val personas = PersonaCache.inMemory(bound = 500) // PersonaCache.open on a real server
    val nonces = ProofNonces.create()
    val gate = DeviceProofGate(server, RevocationList.inMemory(), personas, setOf("https://boards.example"), nonces, roomId = "board-1")
    val now = 1_700_000_000_000L // epoch ms, from your clock: read only to check a pass

    // A device the server let in once, holding the pass it was given.
    val device = DeviceKey.generate()
    val pass = Grant.issue(server.deviceKey(), device.id, GrantScope.AnyRoomOfIssuer, issuedAt = now, notAfter = Grant.NO_EXPIRY)

    // It fetches a nonce, signs a proof for the URL it dials, and dials with both in the query.
    val proof = DeviceProof.sign(device, audience = "https://boards.example", resource = "/board", nonce = nonces.issue())
    val verdict = gate.verify(proof.wire, pass, resource = "/board", now = now)
    check(verdict is DeviceProofVerdict.Proven && verdict.key == device.id)
    check(verdict.pass == GrantVerdict.Valid) // only Valid means the server knows the device

    // The same proof again is a replay: a device fetches a fresh nonce for every dial.
    check(gate.verify(proof.wire, pass, resource = "/board", now = now) == DeviceProofVerdict.Replayed)

    // A device with no pass still proves its key, and is a newcomer: the app decides.
    val stranger = DeviceKey.generate()
    val knock = DeviceProof.sign(stranger, audience = "https://boards.example", resource = "/board", nonce = nonces.issue())
    val unknown = gate.verify(knock.wire, pass = null, resource = "/board", now = now)
    check(unknown is DeviceProofVerdict.Proven && unknown.pass == null)
}
```

## The idea underneath {id="idea"}

The device asks the server for a **nonce**, a number used once. It then signs
four things with its key: its own public name, the origin it is dialling, the
path, and that nonce. The server checks the signature and spends the nonce, so
the same proof sent twice is refused the second time.

**Proven is not known.** A good proof shows the device holds the key it names,
and nothing more. Whether the server knows that key is a question for the pass
beside it. Only `pass == GrantVerdict.Valid` means the server knows the device.
A revoked, expired, foreign or missing pass still proves the key, and the app
treats that device as a newcomer.

**The origin comes from the address being dialled, never from the server.**
Suppose a hostile server relays a real server's nonce to a victim. The victim
signs the hostile server's origin, which the real server refuses. On the
server side, the gate compares the origin against a list you configure, never
against the request's `Host` header, which a relaying server writes.

**The order of checks is the security.** Nothing before the signature check
touches the record of spent nonces. So someone who saw a nonce in flight
cannot burn it by sending garbage over it. Each refusal gets its own verdict:

| Check, in order | Verdict | HTTP | What the device does |
|---|---|---|---|
| The proof or pass decodes; each is given once; the reserved field is empty | `Malformed` | 400 | A bug: no retry |
| The origin is in the configured set, and the path is this request's | `WrongAudience` | 401 | Configuration: no retry |
| The nonce is this server's own | `UnknownNonce` | 401 | Fetch a nonce, retry once |
| The nonce is inside its minute | `ExpiredNonce` | 401 | Fetch a nonce, retry once |
| The signature checks under the key the proof names | `BadSignature` | 401 | No retry. The nonce is not spent |
| Spending the nonce | `Replayed`, `ExpiredNonce` or `Overloaded` | 401, or 503 for `Overloaded` | Fetch a nonce and retry, or back off |
| The pass, as a room would check it | `Proven(key, pass)` | Your app's call | — |

## Hub ids that belong to a key {id="keyed-ids"}

On a hub, a peer id is whatever a link announces. So a link signed in as one
device could announce another device's id and take its traffic. A
`KeyedPeerId` puts the key into the id, `<did:key>/<label>`, with one label
per tab. `LinkAdmission.keyed()` admits a link only when the key it proved is
the key its id sits under:

<!-- verbatim from kuilt-websocket/src/commonSamples/kotlin/us/tractat/kuilt/websocket/KeyedPeerIdSamples.kt#sampleKeyedPeerId -->
```kotlin
internal suspend fun sampleKeyedPeerId() {
    // A device names each of its tabs under its own key, one label per tab.
    val device = DeviceKey.generate()
    val tab = KeyedPeerId(device.id, "tab-1")
    check(tab.peerId.value == "${device.id.value}/tab-1")

    // The hub reads the key back out of the id the link announced.
    check(KeyedPeerId.parse(tab.peerId) == tab)

    // A keyed hub admits a link only when the key its link proved is the key the id sits under.
    // Pass it as the `admission` of `hubMesh` or `hostedOverlay`.
    val admission = LinkAdmission.keyed()
    val proven = Principal(device.id.value)
    check(admission.admit(proven, tab.peerId))
    check(admission.admit(proven, KeyedPeerId(device.id, "tab-2").peerId)) // a second tab joins too

    val anotherKey = Principal(DeviceKey.generate().id.value)
    check(!admission.admit(anotherKey, tab.peerId)) // another key cannot take this device's id
    check(!admission.admit(null, tab.peerId)) // nor can a link that proved no key
    check(!admission.admit(proven, PeerId("tab-1"))) // and an id under no key is refused
}
```

On a Ktor hub the whole path is three arguments. The server passes
`KtorDeviceProof.principal(gate, newcomer)` as the `KtorConnectionSource`'s
`principalExtractor`, and `LinkAdmission.keyed()` as `hostedOverlay`'s
`admission`. The device dials a `KtorMeshClientLoom` with
`selfPeerId = KeyedPeerId(key, label).peerId` and the dialer as its `weft`.

Keyed ids cover hub links. Build a `KtorHubLinkLoom` with `keyedHub = true`
and a room joined as a persona over it uses one on its own: its per-room id
becomes the label under the persona's key. On a mesh hub, every spoke sees
every other spoke's id, so that shared key shows which rooms there are one
persona's. Without it, a room's peer ids stay self-chosen.

## The honest limits {id="limits"}

- **One server process.** Each gate's nonces are its own, so a nonce from one
  process is unknown to another. Behind a load balancer, send the nonce fetch
  and the dial to the same instance.
- **A restart forgets every nonce handed out.** The device fetches another,
  which is what it does for an unknown nonce anyway.
- **Revocation is read once, at a request's first read of its proof.** That is
  the upgrade, unless your own check read the proof earlier. A pass revoked
  after that read still counts as good for that request. A link that is up when
  its key is revoked stays up. Closing it is your app's call.
- **A proxy that logs URLs logs a proof the server has already spent.** The
  pass beside it is not a secret either, since it is useless without the key.

[What identity protects](identity-security.md#clocks) has the nonce's exact
timing, and the test behind each row of the table above.
