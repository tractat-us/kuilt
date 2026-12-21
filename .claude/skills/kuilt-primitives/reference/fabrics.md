# kuilt-primitives — fabrics

Routes for moving frames: discovery, a peer id off the wire, a hub id bound to a key, framing a byte stream, TCP, a desktop in a phone's room, a cancelled dial, a key proof on a dial and its check at the server, a hub dialled as a persona, sending to yourself, payload limits, long-lived pumps, a seam's terminal state, durable storage, a host-minted TLS certificate.
Each `Jump to` names a section of `docs/agent-cookbook/<file>`; fetch it by the ladder in this skill's `SKILL.md`.
Rows pair `;`-separated groups in order.

|You're about to write…|Use instead|Jump to|
|---|---|---|
|merging discovery feeds into one roster; a `try`/`catch` per browse feed|`discoveryRoster` (`onSourceFailure`)|`fabrics.md#discovery`|
|a sweeper over a discovery list — departed peers on screen|`PeerDiscoverySource.departures()` + `DiscoverySourceConformanceSuite`|`fabrics.md#peers-pile-up-and-are-never-removed`|
|a weave only to see who is nearby|`appleNwDiscoverySource`; JVM `desktopNwDiscoverySource`; Android `androidNwDiscoverySource`|`fabrics.md#who-is-nearby-before-anyone-joins`|
|a peer-supplied id straight into a `Set<PeerId>`|`PeerIdentityRegistry`|`fabrics.md#a-peer-id-off-the-wire-straight-into-a-setpeerid`|
|a 4-byte length prefix, a reassembly loop over a socket|`framed()` → `handshaking()`|`fabrics.md#your-own-transport`|
|that, over plain TCP|`TcpLoom.host`/`.join`|`fabrics.md#plain-tcp-is-already-assembled`|
|a relay so a desktop or Android can join an iPhone's room|Mac JVM: `appleNwLoom` (`:kuilt-nw`); `:kuilt-nw-sockets`: PC `desktopNwLoom`, Android `androidNwLoom`|`fabrics.md#a-mac-and-an-iphone-in-one-room`|
|a bare `webSocketSession`; a socket a cancelled dial left open|`ownedWebSocketSession`|`fabrics.md#a-cancelled-dial`|
|a self-signed or trust-all TLS cert, a pin on the leaf, a leaf left to expire, a server sending its leaf alone|`HostCertificateAuthority` + `HostTlsIdentity.needsReissue`; serve with `hostTlsConnector`; `caPinningTrustManager(CaPin, clock)` (JVM/Android)|`fabrics.md#a-host-minted-certificate`|
|a signed token in a dial's query, one proof cached for every reconnect, the origin to sign read from the server|`DeviceProofDialer` as the loom's `weft` (`dialContext(url)`)|`fabrics.md#proving-the-devices-key-on-every-dial`|
|a nonce `GET` of your own, `kuilt-proof` read by hand, a hub newcomer put to an `AdmissionPolicy`|`deviceProofNonce`, `call.deviceProof(gate)`, `KtorDeviceProof.principal(gate, newcomer)` (JVM/Android)|`fabrics.md#checking-a-devices-key-at-the-server`|
|a hub link's first frame read by hand, a persona id put on a hub link|session-aware `KtorConnectionSource` + `KtorDeviceProof.principal(gate, newcomer, graphFrameTimeout, judgements)`, `HubPrincipal`|`fabrics.md#a-hub-that-proves-a-persona`|
|a persona's graph sent first by hand, a loom per persona to dial a hub, a close code read off a torn handshake|`KtorHubLinkLoom` + `DeviceProofDialer.hubDialContext(url, actAs, label)`, `HubLinkRefusedException`|`fabrics.md#dialling-a-hub-as-a-persona`|
|a hub `LinkAdmission` matching a link's proven key to its peer id; another device's id taken on a hub|`KeyedPeerId` + `LinkAdmission.keyed()`|`fabrics.md#a-hub-id-only-its-own-key-can-claim`|
|looping a frame back to yourself, a `peers.forEach { sendTo(it, …) }` fan-out|`broadcast`; `sendTo(selfId, …)` throws|`fabrics.md#sending-to-yourself`|
|a hard-coded chunk size, a `FrameTooLargeException`|`Room`/`Seam.maxPayloadBytes`, then `PayloadTooLarge`|`fabrics.md#payload-limits`|
|a `try` inside `onEach { … }.launchIn(scope)`, a pump that dies silently|`Flow.pumpIn` (`PumpFailure.ITEM`/`UPSTREAM`, `PumpVerdict`)|`fabrics.md#long-lived-pumps`|
|a `MutableStateFlow<SeamState>` or a `closed` flag|`SeamStateGate`|`fabrics.md#a-seams-terminal-state`|
|bytes outliving the process, an `fsync`-rename dance; wiping a browser store; which kuilt wrote them|`DurableStore` + `StoreKey` (`InMemoryDurableStore`, one per platform); `IndexedDbDurableStore.drop`; `KuiltVersion.VERSION` (`:kuilt-base`)|`fabrics.md#durable-storage`|
