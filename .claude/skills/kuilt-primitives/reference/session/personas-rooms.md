# kuilt-primitives — session: personas at a host

Routes for a persona as a host meets it: checking its passes, a host's cache of other people's personas, joining a room as one, one row per person, and an agent acting for one.
The other session routes are in `rejoin.md`, `identity.md`, `personas.md`, `personas-store.md`, `liveness.md`, `frames.md`, `lobby.md` beside this file.
Each `Jump to` names a section of `docs/agent-cookbook/<file>`; fetch it by the ladder in this skill's `SKILL.md`.
Rows pair `;`-separated groups in order.

|You're about to write…|Use instead|Jump to|
|---|---|---|
|checking a pass to or from a persona — a key list per person beside each pass, trusting a sibling device's pass by hand|`GrantTrust(GrantHost.Persona(persona), revocations, cache)` → `verify(grant, GrantPresenter.PersonaKey(key, persona), roomId, now)` (reads the cache at each check); a device host and presenter are `GrantHost.Key`, `GrantPresenter.Key`|`session.md#device-identity--return`|
|a host's record of other people's personas — a per-person key list, an unbounded map of strangers' statements, a room's "revoked keys" set|`PersonaCache.open(store, bound, scheme)` → `merge(persona, statements, presenterAdmitted, now)`, `recordPassIssuedTo(persona, notAfter)`, `graph(persona)?.isValid(key)`; a room takes it as `HostAdmission(…, personas)`|`session.md#device-identity--return`|
|joining a room as a persona or as the device — a factory per profile, a key swapped in before a join, a device id per profile passed by hand|`ActAs` (`Device`, `Persona(stored, personas)`): required `actAs` on every room factory and host, read once per room; one value on `clusterClient`; a persona room sends its `localDeviceId`|`session.md#device-identity--return`|
|one row per person, not device — a scoreboard keyed on a member's key or name|`Member.persona`; merge rows on `member.persona ?: member.key`|`session.md#device-identity--return`|
|an agent acting for a person — a signed "this bot is theirs" token, a bot-owner column, scopes in your own format|`Delegation.decode(wire)` (`null` for a pass) → `issuer` (the person), `subject` (the agent), `scopes` (`DelegatedScope`, app-named, never `kuilt/…`), `isSignedByIssuer()` (the signature alone); sign one with `PersonaStore.delegate(by, request) { approver }` (required hook, at most `Delegation.MAX_UNHEARD_LIFETIME_MILLIS`) → `DelegationOutcome`; accept one with `DelegationTrust(cache).verify(delegation, presenter, personStatements, agentStatements, scopes, now)` → `DelegationVerdict` (`Valid`, or the first refusal), then pin with `cache.recordDelegationFrom(person, notAfter)`|`session.md#device-identity--return`|
