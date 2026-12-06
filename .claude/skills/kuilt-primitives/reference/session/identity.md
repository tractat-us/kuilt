# kuilt-primitives — session: device identity and return

Routes for a device's own key: keeping and signing with it, proving it to a server, a server's one-time nonces, its pass back in, and the device id and peer id a join sends.
The other session routes are in `rejoin.md`, `personas.md`, `personas-store.md`, `liveness.md`, `frames.md`, `lobby.md` beside this file.
Each `Jump to` names a section of `docs/agent-cookbook/<file>`; fetch it by the ladder in this skill's `SKILL.md`.
Rows pair `;`-separated groups in order.

|You're about to write…|Use instead|Jump to|
|---|---|---|
|a device key/did:key kept across launches, a returning device, a member's device; signing app bytes with that key; a "remember this device" pass, revoked across restarts; revoking a lost device; a device back on its pass; who joins, testing it; wiping the device's identity (account deletion)|`DeviceKeyStore.platform` (`DeviceKeyStoreConformanceSuite`), `Member.key` (not unique) → `DeviceKey.signApp` + `DidKey.verifyApp` (never the raw `sign`); `Grant` + `GrantTrust`/`RevocationList.open` (back in up to `GrantTerms.readmitFor` after last contact, up to 1.5× it); `AdmissionPolicy`/`HostAdmission`/`admissionRequest`; `HostAdmission.revocations.revoke`; `Joined.returning` (`ReturningMark`); `DeviceKeyStore.forget`|`session.md#device-identity--return`|
|proving a device's key to a server before any room — a signed query param on a WebSocket upgrade, a "sign this nonce" endpoint, a `signApp` context of your own|`DeviceProof.sign` (audience from the dialled URL) → `wire`; server: `DeviceProofGate.verify` → `DeviceProofVerdict.Proven` (only `pass == GrantVerdict.Valid` is a known device)|`session.md#device-identity--return`|
|proving a persona to a server — a persona id beside the proof in the query, a graph in the URL, trusting the id the device names|`DeviceProof.sign(key, audience, resource, nonce, persona)` (signs the persona); server: `DeviceProofGate(store, revocations, personaCache, …)` → `verify` → `Proven.claimed`, then `judgePersona(proven, firstFrame, now)` → `PersonaVerdict` (`Unproven` refuses)|`session.md#device-identity--return`|
|a server's nonce table, a timestamp nonce, an unbounded "seen" set for one-time proofs|`ProofNonces.create` → `issue`, `check` → `NonceCheck.Fresh` → `spend` (`Spent`/`Replayed`/`Expired`/`Overloaded`)|`session.md#device-identity--return`|
|a device id passed per join, or a wrapper forcing one; a host-only device|`SeamRoomFactory(…, deviceId = { … })`; `SeamHostRoomFactory`|`session.md#device-identity--return`|
|a peer id per persona or room — a loom per persona for its id, a saved random id, a hash of persona and room name; the id a WebSocket host advertises; an id of your own|`SeamRoomFactory.derivedPeerId(actAs, tag, loom)` (`null` for the device; keyed under `KtorHubLinkLoom(keyedHub = true)`); `KtorRoomHost.advertisedPeerId(actAs)`; `join(tag, memberName, peerId)`, which always wins|`session.md#device-identity--return`|
