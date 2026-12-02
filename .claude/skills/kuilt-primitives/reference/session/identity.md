# kuilt-primitives — session: device identity and return

Routes for a device's own key: keeping and signing with it, proving it to a server, a server's one-time nonces, its pass back in, the device id a join sends, a persona's name, its keys, and which of its devices still count.
The other session routes are in `rejoin.md`, `liveness.md`, `frames.md`, `lobby.md` beside this file.
Each `Jump to` names a section of `docs/agent-cookbook/<file>`; fetch it by the ladder in this skill's `SKILL.md`.
Rows pair `;`-separated groups in order.

|You're about to write…|Use instead|Jump to|
|---|---|---|
|a device key/did:key kept across launches, a returning device, a member's device; signing app bytes with that key; a "remember this device" pass, revoked across restarts; revoking a lost device; a device back on its pass; who joins, testing it; wiping the device's identity (account deletion)|`DeviceKeyStore.platform` (`DeviceKeyStoreConformanceSuite`), `Member.key` (not unique) → `DeviceKey.signApp` + `DidKey.verifyApp` (never the raw `sign`); `Grant` + `GrantTrust`/`RevocationList.open` (back in up to `GrantTerms.readmitFor` after last contact, up to 1.5× it); `AdmissionPolicy`/`HostAdmission`/`admissionRequest`; `HostAdmission.revocations.revoke`; `Joined.returning` (`ReturningMark`); `DeviceKeyStore.forget`|`session.md#device-identity--return`|
|proving a device's key to a server before any room — a signed query param on a WebSocket upgrade, a "sign this nonce" endpoint, a `signApp` context of your own|`DeviceProof.sign` (audience from the dialled URL) → `wire`; server: `DeviceProofGate.verify` → `DeviceProofVerdict.Proven` (only `pass == GrantVerdict.Valid` is a known device)|`session.md#device-identity--return`|
|a server's nonce table, a timestamp nonce, an unbounded "seen" set for one-time proofs|`ProofNonces.create` → `issue`, `check` → `NonceCheck.Fresh` → `spend` (`Spent`/`Replayed`/`Expired`/`Overloaded`)|`session.md#device-identity--return`|
|a device id passed per join, or a wrapper forcing one; a host-only device|`SeamRoomFactory(…, deviceId = { … })`; `SeamHostRoomFactory`|`session.md#device-identity--return`|
|a persona's name or signed statement off the wire — parsing a profile id by hand, a hash of a key, checking a record of which keys speak for someone|`PersonaId.parse`; `PersonaStatement.decode` + `verifiedSigners()` (empty unless a proposer signature checks out)|`session.md#device-identity--return`|
|a pass back in for a person rather than a device, or one signed in a persona's name|`Grant.issue(key, GrantAuthority.Persona(…), GrantSubject.Persona(…), …)`; `Grant.issuer`/`subject` are `GrantAuthority`/`GrantSubject`|`session.md#device-identity--return`|
|a persona's key kept per device — a key file per profile, a "last seq" counter, a hash chain of what the key signed, testing such a store|`PersonaKeyStore` (`newPersonaKey`, `personaKey(handle)`) → `PersonaDeviceKey.signNext` (seq, `prev` and head kept in one write); `InMemoryPersonaKeyStore`; `PersonaKeyStoreConformanceSuite`|`session.md#device-identity--return`|
|which of a persona's devices still count — a hand-merged valid-key set, a same-seq/fork check, a queue for statements whose parents haven't arrived|`PersonaGraph.of` → `merge` → `PersonaMerge` (`graph.validKeys`, `endorsementsNotBy`, `newForks`); `held` (at most `MAX_HELD`)|`session.md#device-identity--return`|
