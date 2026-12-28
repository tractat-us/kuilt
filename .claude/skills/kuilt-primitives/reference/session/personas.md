# kuilt-primitives — session: personas

Routes for a persona, one person across devices: its name and signed statements, a pass back in for it, its keys, which of its devices still count, writing to it, proving one of its keys, and holding an agent's on a server.
The other session routes are in `rejoin.md`, `identity.md`, `personas-rooms.md`, `personas-store.md`, `liveness.md`, `frames.md`, `lobby.md` beside this file.
Each `Jump to` names a section of `docs/agent-cookbook/<file>`; fetch it by the ladder in this skill's `SKILL.md`.
Rows pair `;`-separated groups in order.

|You're about to write…|Use instead|Jump to|
|---|---|---|
|a persona's name or signed statement off the wire — parsing a profile id by hand, a hash of a key, checking a record of which keys speak for someone|`PersonaId.parse`; `PersonaStatement.decode` + `verifiedSigners()` (empty unless a proposer signature checks out)|`session.md#device-identity--return`|
|a pass back in for a person rather than a device, or one signed in a persona's name; a pass list per profile|`Grant.issue(key, GrantAuthority.Persona(…), GrantSubject.Persona(…), …)`; `.issuer`/`.subject` are `GrantAuthority`/`GrantSubject`; a store keeps one per subject, `forgetGrants(persona, keys)`|`session.md#device-identity--return`|
|a persona's key kept per device — a key file per profile, a "last seq" counter, a hash chain of what the key signed, testing such a store|`PersonaKeyStore`, which every `DeviceKeyStore` is (`newPersonaKey`, `personaKey(handle)`) → `PersonaDeviceKey.signNext` (seq, `prev` and head kept in one write); `InMemoryDeviceKeyStore`; `DeviceKeyStoreConformanceSuite`|`session.md#device-identity--return`|
|which of a persona's devices still count — a hand-merged valid-key set, a same-seq/fork check, a queue for statements whose parents haven't arrived|`PersonaGraph.of` → `merge` → `PersonaMerge` (`graph.validKeys`, `endorsementsNotBy`, `newForks`); `held` (at most `MAX_HELD`); to sign, `authorityContext` + `hasAuthority`|`session.md#device-identity--return`|
|writing to a persona — minting one, adding/removing a device, a "last seq" bumped by hand, a revocation that keeps its own device|`PersonaStore.mint` → `endorse`/`endorseAsRecovery` (kept, passkey-guarded) → `PersonaWrite`, `revoke`/`revokeAsRecovery` (kept) → `RevocationOutcome` (`Revoked.hostsToTell`, the hosts to rejoin). Retiring: `PersonaStore.retire`, in `personas-store.md`|`session.md#device-identity--return`|
|proving one of a persona's keys to a host — sending every statement or every revocation, capping its size|`PersonaGraph.proofFor(key, hostHasSeen, budgetBytes)` → `PersonaProof` (never cut: over budget only when the minimal proof is)|`session.md#device-identity--return`|
|an agent with no machine of its own, held by your server — a users-table row, its persona minted beside the server's own|a second `PersonaStore.open(store, agentKeys, StoreKey(…))` over a `DeviceKeyStore` under its own name (two over one key store take and erase each other's personas) → `mint`; the person delegates to it and the server checks that at each action, in `personas-rooms.md`|`session.md#device-identity--return`|
