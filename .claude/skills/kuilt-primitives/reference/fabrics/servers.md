# kuilt-primitives — fabrics: servers

Routes for a link to a server: a server with many clients, a cancelled WebSocket dial, a host-minted TLS certificate, a key proof on a dial and its check at the server, a hub that proves a persona, a hub id bound to a key.
The other fabrics routes are in `nearby.md` and `seams.md` beside this file.
Each `Jump to` names a section of `docs/agent-cookbook/<file>`; fetch it by the ladder in this skill's `SKILL.md`.
Rows pair `;`-separated groups in order.

|You're about to write…|Use instead|Jump to|
|---|---|---|
|a `nextLink()` loop as a server's accept loop, clients timing out behind a silent one|`KtorServerLoom.links()`, each seam in its own coroutine|`fabrics.md#a-websocket-server-with-many-clients`|
|a bare `webSocketSession`; a socket a cancelled dial left open|`ownedWebSocketSession`|`fabrics.md#a-cancelled-dial`|
|a self-signed or trust-all TLS cert, a pin on the leaf, a leaf left to expire, a server sending its leaf alone, a restart to serve a renewed leaf|`HostCertificateAuthority` + `HostTlsIdentity.needsReissue`; serve with `hostTlsConnector`, or `renewableHostTlsConnector` (Netty, JVM; set `enableHttp2 = false` first); `caPinningTrustManager(CaPin, clock)` (JVM/Android)|`fabrics.md#a-host-minted-certificate`|
|a signed token in a dial's query, one proof cached for every reconnect, the origin to sign read from the server|`DeviceProofDialer` as the loom's `weft` (`dialContext(url)`)|`fabrics.md#proving-the-devices-key-on-every-dial`|
|a nonce `GET` of your own, `kuilt-proof` read by hand, a hub newcomer put to an `AdmissionPolicy`|`deviceProofNonce`, `call.deviceProof(gate)`, `KtorDeviceProof.principal(gate, newcomer)` (JVM/Android)|`fabrics.md#checking-a-devices-key-at-the-server`|
|a hub link's first frame read by hand, a persona id put on a hub link|session-aware `KtorConnectionSource` + `KtorDeviceProof.principal(gate, newcomer, graphFrameTimeout, judgements)`, `HubPrincipal`|`fabrics.md#a-hub-that-proves-a-persona`|
|a persona's graph sent first by hand, a loom per persona to dial a hub, a close code read off a torn handshake|`KtorHubLinkLoom` + `DeviceProofDialer.hubDialContext(url, actAs, label)`, `HubLinkRefusedException`|`fabrics.md#dialling-a-hub-as-a-persona`|
|a hub `LinkAdmission` matching a link's proven key to its peer id; another device's id taken on a hub|`KeyedPeerId` + `LinkAdmission.keyed()`|`fabrics.md#a-hub-id-only-its-own-key-can-claim`|
