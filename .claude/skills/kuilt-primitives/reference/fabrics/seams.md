# kuilt-primitives — fabrics: seams

Routes for writing a fabric and using a seam: a peer id off the wire, framing a byte stream, TCP, sending to yourself, payload limits, long-lived pumps, a seam's terminal state, durable storage.
The other fabrics routes are in `nearby.md` and `servers.md` beside this file.
Each `Jump to` names a section of `docs/agent-cookbook/<file>`; fetch it by the ladder in this skill's `SKILL.md`.
Rows pair `;`-separated groups in order.

|You're about to write…|Use instead|Jump to|
|---|---|---|
|a peer-supplied id straight into a `Set<PeerId>`|`fabricMesh`/`peerMesh`, which greets and judges it|`fabrics.md#a-peer-id-off-the-wire-straight-into-a-setpeerid`|
|a `Seam` by hand for a transport of your own; a 4-byte length prefix, a reassembly loop over a socket|a `Connection` → `greeted()`; `framed()` → `greeted()`|`fabrics.md#your-own-transport`|
|that, over plain TCP|`TcpLoom.host`/`.join`|`fabrics.md#plain-tcp-is-already-assembled`|
|looping a frame back to yourself, a `peers.forEach { sendTo(it, …) }` fan-out|`broadcast`; `sendTo(selfId, …)` throws|`fabrics.md#sending-to-yourself`|
|a hard-coded chunk size, a `FrameTooLargeException`|64 KiB, or `Room`/`Seam.maxPayloadBytes` if less, then `PayloadTooLarge`/`WriteTooLarge`|`fabrics.md#payload-limits`|
|a `try` inside `onEach { … }.launchIn(scope)`, a pump that dies silently|`Flow.pumpIn` (`PumpFailure.ITEM`/`UPSTREAM`, `PumpVerdict`)|`fabrics.md#long-lived-pumps`|
|`collectLatest`, `mapLatest` before `pumpIn`, work the next item should cancel|`Flow.pumpLatestIn`|`fabrics.md#when-the-next-item-should-cancel-the-last-ones-work`|
|a `MutableStateFlow<SeamState>` or a `closed` flag|`SeamStateGate`|`fabrics.md#a-seams-terminal-state`|
|a `catch (IllegalStateException)` round a send that reads `state` to tell a tear from a bug|`SeamTorn`|`fabrics.md#a-send-that-a-torn-seam-refused`|
|a `MutableStateFlow<Set<PeerId>>` for a seam's `peers`; a closed seam that still lists peers; `others + selfId` by hand|`RosterGate` + `EmptyRoster`; `Roster`|`fabrics.md#who-a-seam-can-reach`|
|a drop counter or timestamp so that a hub drops the dead link and not the new one|a plain dial, which wins|`fabrics.md#a-peer-that-comes-back`|
|a redial of a peer still in `peers`, since the app came back or the network changed; closing the old link first|`Mesh.addLink(conn, redialOf = peer)`, and its `AddedLink`|`fabrics.md#a-peer-that-comes-back`|
|a timeout round `broadcast`, a queue in front of a mesh, a guess from `peers` why somebody left|`MeshLimits`, and `MeshEvent` in the mesh's `onEvent`|`fabrics.md#how-long-a-mesh-waits-and-what-it-did`|
|a map of links, dedup of two dials and a roster for a radio that finds its peers by itself|`fabricMesh`|`fabrics.md#a-radio-that-finds-its-peers-by-itself`|
|bytes outliving the process, an `fsync`-rename dance; wiping a browser store; which kuilt wrote them|`DurableStore` + `StoreKey` (`InMemoryDurableStore`, one per platform); `IndexedDbDurableStore.clear`, `.drop`; `KuiltVersion.VERSION` (`:kuilt-base`)|`fabrics.md#durable-storage`|
