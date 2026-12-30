---
name: kuilt-primitives
description: Use BEFORE writing networking, sync, telemetry or scheduling code over kuilt. Fires on rejoin/reconnect/resume, grace window/held seat, room/lobby container, peer roster, agreed ids, presence/heartbeat/nearby, idle/empty-room reaping, own vs peer outage, host election, propose/commit turns, retry back-off, dedup, payload size, chunking, self-send, pre-subscribe frame loss, write lost on close, last-write-wins/sets/JSON, log trimming, app versions, conditional writes, mutually invisible guests, gossip past all-to-all, federated learning, server-held/one-voter log, peer discovery, ghosts, bad browse feed, writing a fabric (peer ids, seam end state, TCP, leaked dial sockets), long-lived flow pump, unpeekable dealing, fair randomness, fair-share scheduling, quota ledgers, non-wrapping totals, capability placement, blob cache, running peer code, on-device log capture, slow logging/metrics, per-session log context, durable storage, version stamp, public-key sealing, device-key proof, archives the replica forgets.
---

# kuilt primitives — check before you build

kuilt very likely ships the thing you are about to write. The five below are the ones
written by hand most often, so they route from here. For anything else, open the one
reference file your family names: it lists every route, row by row.

## The five everyone hand-rolls

|You're about to write…|Use instead|Jump to|
|---|---|---|
|a rejoin/reconnect loop, a resume token, a grace window|nothing to call: the room says Hello again; `DeviceKeyStore` on the factory|`session.md#rejoin--reconnect`|
|a last-write-wins register, a set; replicating a CRDT by hand|`LWWRegister`/`LWWMap`, `GSet`, `ORSet`/`ORMap`; `Quilter`|`replication.md#replicated-data`|
|a shared JSON document|`JsonCrdt.edit`|`replication.md#a-shared-document-people-edit`|
|a `try` inside `onEach { … }.launchIn(scope)`, a pump that dies silently|`Flow.pumpIn` (`PumpFailure.ITEM`/`UPSTREAM`)|`fabrics.md#long-lived-pumps`|
|a hard-coded chunk size, a `FrameTooLargeException`|64 KiB, or `Room`/`Seam.maxPayloadBytes` if less, then `PayloadTooLarge`/`WriteTooLarge`|`fabrics.md#payload-limits`|

## Everything else — read your family's file

Paths are relative to this skill's directory. Each file is a few rows; read it whole.

|Family|Read|What it routes, and its top symbols|
|---|---|---|
|Session|rejoin, why a drop happened, retry back-off, an id every peer agrees on: `reference/session/rejoin.md`; a device's key, its proof and one-time nonces, its pass back in, the device id a join sends, a host-only device: `reference/session/identity.md`; a persona: its name, graph, writes, keys, an agent your server holds: `reference/session/personas.md`; a persona at a host: its passes checked, a host's cache, joining a room as one, an agent acting for one: `reference/session/personas-rooms.md`; the personas a device holds, retiring or forgetting them, a throwaway one: `reference/session/personas-store.md`; liveness, and who is nearby: `reference/session/liveness.md`; per-member frames, a last frame: `reference/session/frames.md`; host election, a table's room on a channel of the lobby's seam, testing your own `RoomHost`: `reference/session/lobby.md`|rejoin and why a drop happened, a device's key, its proof to a server and its pass back in, a persona, liveness, who is nearby, per-member frames, a last frame, host election — `Room`, `DeviceKeyStore`, `Grant`, `DeviceProof`, `AdmissionPolicy`, `PersonaGraph`, `Delegation`, `HeartbeatPartitionDetector`, `LeasedPresence`, `JoinerReconnectController`, `Room.incomingFrom`, `Room.flush`, `SeamRoomFactory.electLobby`, `NamedMux.loom`|
|Replication|`reference/replication.md`|converging state, a room where people run different versions of your app, a room too big for all-to-all, dealing, fair random, dedup, overflow-safe totals, archives, sealed boxes — the CRDT zoo, `Quilter`, `GossipSeam`, `DealSession`, `FairRandom`, `mulDiv`/`WideSum`, `BoltDecorator`, `SealedBox`|
|Fabrics|discovery, nearby devices in one room, a lobby opened alone: `reference/fabrics/nearby.md`; a link to a server, its certificate and key proofs, a hub: `reference/fabrics/servers.md`; writing a fabric, using a seam, durable storage: `reference/fabrics/seams.md`|discovery, a lobby opened alone, a peer id off the wire, a hub id bound to a key, framing a stream, TCP, a desktop or Android in an iPhone's room, a cancelled dial, a key proof on every dial and its check at the server, sending to yourself, a seam's terminal state, durable storage, a host-minted TLS certificate — `discoveryRoster`, `desktopNwLoom`, `androidNwLoom`, `NwWeaveReturn`, `fabricMesh`, `KeyedPeerId`, `framed()`, `TcpLoom`, `ownedWebSocketSession`, `DeviceProofDialer`, `SeamStateGate`, `DurableStore`, `KuiltVersion`, `HostCertificateAuthority`|
|Consensus|`reference/consensus.md`|propose/commit turns, a server holding the log, Raft state across a restart — `GameSession`, `TurnSequencer`, `ClusterClient`, `ServerCluster`, `DurableStoreRaftStorage`|
|Heddle|`reference/heddle/scheduling.md`; editing the group tree: `reference/heddle/tree-editing.md`|fair-share scheduling and quota ledgers — `LocalHeddle`, `FairSharePool`, `HeddleNode`, `heddleGoverned`; an admin editing, previewing and saving the tree — `TopologyDocument`, `changesTo`, `previewApply`|
|Otel|`reference/otel.md`|log capture, log context, telemetry health, batched metrics — `installLogCapture`, `withLogContext`, `WarpTelemetry`, `WarpMetricExporter`|
|Warp|`reference/warp.md`|where a task may run, a blob cache, running code another peer sent — `Affinity`, `Creel`, `WasmRuntime`|

## Fetching a route

`<path>`: `docs/agent-cookbook/<jump-to file>` or the index `docs/agent-cookbook.md`.
In kuilt, read it directly; consumers take the first working rung:

1. `git -C ../kuilt fetch -q origin main && git -C ../kuilt show origin/main:<path>` (not the checkout)
2. `gh api -H 'Accept: application/vnd.github.raw' "repos/tractat-us/kuilt/contents/<path>?ref=main"`
3. `curl -fsSL https://raw.githubusercontent.com/tractat-us/kuilt/main/<path>`

`<path>` may also be `.claude/skills/kuilt-primitives/` plus a file the table names, on `main`, for a copy that lacks it.

**Editing this skill:** description ≤ 1,024 chars, this body ≤ 8 KiB, each `reference/` file ≤ 4 KiB.
A new route is a row in its family's file; past 4 KiB, split it into `reference/<family>/<section>.md`.
Name every reference file here. Move prose to `docs/agent-cookbook*`, never drop a route.
