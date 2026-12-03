# kuilt-primitives — session: personas

Routes for a persona, one person across devices: its name and signed statements, a pass back in for it, its keys, which of its devices still count, writing to it, and the personas this device holds.
The other session routes are in `rejoin.md`, `identity.md`, `liveness.md`, `frames.md`, `lobby.md` beside this file.
Each `Jump to` names a section of `docs/agent-cookbook/<file>`; fetch it by the ladder in this skill's `SKILL.md`.
Rows pair `;`-separated groups in order.

|You're about to write…|Use instead|Jump to|
|---|---|---|
|a persona's name or signed statement off the wire — parsing a profile id by hand, a hash of a key, checking a record of which keys speak for someone|`PersonaId.parse`; `PersonaStatement.decode` + `verifiedSigners()` (empty unless a proposer signature checks out)|`session.md#device-identity--return`|
|a pass back in for a person rather than a device, or one signed in a persona's name|`Grant.issue(key, GrantAuthority.Persona(…), GrantSubject.Persona(…), …)`; `Grant.issuer`/`subject` are `GrantAuthority`/`GrantSubject`|`session.md#device-identity--return`|
|a persona's key kept per device — a key file per profile, a "last seq" counter, a hash chain of what the key signed, testing such a store|`PersonaKeyStore` (`newPersonaKey`, `personaKey(handle)`) → `PersonaDeviceKey.signNext` (seq, `prev` and head kept in one write); `InMemoryPersonaKeyStore`; `PersonaKeyStoreConformanceSuite`|`session.md#device-identity--return`|
|which of a persona's devices still count — a hand-merged valid-key set, a same-seq/fork check, a queue for statements whose parents haven't arrived|`PersonaGraph.of` → `merge` → `PersonaMerge` (`graph.validKeys`, `endorsementsNotBy`, `newForks`); `held` (at most `MAX_HELD`); to sign, `authorityContext` + `hasAuthority`|`session.md#device-identity--return`|
|writing to a persona — minting one, adding/removing a device, retiring it, a "last seq" bumped by hand, a revocation that keeps its own device|`incept(firstKey, recovery, random)` → `PersonaGraph.endorse`/`revoke`/`retire(by)` (and `…AsRecovery`) → `PersonaWrite.Written`/`Refused`; merge the statement|`session.md#device-identity--return`|
|proving one of a persona's keys to a host — sending every statement or every revocation, capping its size|`PersonaGraph.proofFor(key, hostHasSeen, budgetBytes)` → `PersonaProof` (a `wireSize` over the budget: the minimal proof alone did not fit, and is never cut)|`session.md#device-identity--return`|
|a host's record of other people's personas — a per-person key list, a "seen" cache, an unbounded map of strangers' statements|`PersonaCache.open(store, bound, scheme)` → `merge(persona, statements, presenterAdmitted)`, `recordPassIssuedTo`; then `graph(persona)?.isValid(key)`, `isRetired`|`session.md#device-identity--return`|
|a device's personas — a profile list, a key-per-profile map, an identity with no sign-up, a per-profile device id, a graph saved by hand, deleting a key no profile names|`PersonaStore.open` → `mint` (`StoredPersona.localDeviceId`), `merge` (every write), `adopt` (a key another device endorsed), `graph`; `pending` → `reclaimPending` (the only delete)|`session.md#device-identity--return`|
