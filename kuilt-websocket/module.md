# Module kuilt-websocket

Connect peers through a WebSocket relay, and let each device report when its own network becomes
unusable. The caller supplies a Ktor HTTP client; JVM and Android callers can also host the relay.

## A session of two

`KtorServerLoom` accepts and `KtorClientLoom` joins, and each gets a `Seam` with the other in it. The two ends greet each
other first. So `join` returns once the server's app has let this client in, and throws after 10 s without that. Collect `links()` to
let every client in as it comes, or call `nextLink()` for one. A peer that reads slowly is kept, and one that has stopped is let go after about 10 s. Both ends need kuilt 0.8
or later: anybody else is refused at the first message, with the reason in the Close frame.

## Dialling your own session

`HttpClient.ownedWebSocketSession` opens a session and hands it over, or gives it up. Ktor's
`webSocketSession` runs the handshake on the client's scope, so a cancelled caller can leave a live
socket with no owner. Use this one whenever you open a session yourself, on CIO or Darwin if a far end
might never answer: the OkHttp engine does not abort a dial, and its KDoc has the details.

## Proving the device's key on a dial

A server can ask which device is knocking before any room starts, on an upgrade that carries only a
URL. `DeviceProofDialer` answers it: pass it to `KtorMeshClientLoom` or `KtorClientLoom` as the
`weft`, and every dial, reconnects too, fetches a fresh nonce, signs a `DeviceProof` for the origin
and path being dialled, and puts it in the query with the pass from the host the app names. The
proof's origin comes from the URL, never from the server, so a server relaying another's nonce gets a
proof it cannot use.

## Hub ids that belong to a key

On a hub, a peer id is whatever a link announces, so a link signed in as one device can announce
another device's id and take its traffic. A `KeyedPeerId` is `<did:key>/<label>`: a device key, then
a label the device picks, one per tab. Give the hub `LinkAdmission.keyed()` as its `admission`, and
a link joins only when the key it proved is the key its id sits under, as `Principal(key.value)`.
An unattested link is refused, and so is an id that is not keyed. A room's peer ids stay
self-chosen.

## Device connectivity

Pass a caller-owned observer to `KtorClientLoom`'s `connectivity` parameter:
`appleConnectivityObserver()` on iOS/macOS, `androidConnectivityObserver(context)` on Android,
or `browserConnectivityObserver()` on wasmJs. Keep the observer and close it when its last consumer
is done. Closing a seam does not stop an observer shared with another loom.

The Apple observer starts a Network.framework path monitor. Before its first callback the reading
is `null`, so `Seam.capability` reports `Unknown`. Satisfied paths report `Available`; unsatisfied
paths report `Unavailable`; paths requiring a connection and invalid statuses report `Unknown`.
Closing the observer cancels the monitor and freezes the last reading, including when callbacks
arrive during cancellation. A new observer is needed to resume monitoring.

These readings describe the device's path, not relay health or guaranteed internet access. Leaving
`connectivity` unwired keeps capability unknown on every platform. The desktop JVM has no portable
OS observer and deliberately keeps that default.
