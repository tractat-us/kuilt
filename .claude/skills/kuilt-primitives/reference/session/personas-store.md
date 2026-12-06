# kuilt-primitives — session: the personas a device holds

Routes for the personas this device holds: minting and keeping them, binding keys another device endorsed, the recovery index, retiring one, forgetting one, all, or the whole device, and a throwaway one it never keeps.
The other session routes are in `rejoin.md`, `identity.md`, `personas.md`, `liveness.md`, `frames.md`, `lobby.md` beside this file.
Each `Jump to` names a section of `docs/agent-cookbook/<file>`; fetch it by the ladder in this skill's `SKILL.md`.
Rows pair `;`-separated groups in order.

|You're about to write…|Use instead|Jump to|
|---|---|---|
|a device's personas — a profile list, an identity with no sign-up, a per-profile device id, a graph saved by hand, deleting a key no profile names|`PersonaStore.open` → `mint` (`StoredPersona.localDeviceId`), `merge` (every write), `adopt` (a key another device endorsed), `graph`; `pending` → `reclaimPending`|`session.md#device-identity--return`|
|retrying a mint that threw — a "was it created?" check, a dedupe of profiles at launch, deleting the key a failed mint left|`PersonaStore.mint` again (it finishes the first on its key, never a second persona); on `UnfinishedMintException` mint with the first call's recovery, or `reclaimPending(handle)`, as on `UnreadableMintKeyException`|`session.md#device-identity--return`|
|forgetting a profile, every profile but the device, or everything on an account deletion — a loop deleting key files, a deletion that misses the passes, recovery keys written into a statement, which recovery key only one profile uses|`PersonaStore.forget` (a retired persona keeps its `tombstone`), `forgetPersonas` (keeps the device key and its key-host passes), `forgetAll` (the device key too); `recordRecovery` → `recoveryMethodsServingOnly`|`session.md#device-identity--return`|
|ending a persona for good, a board deleted — a "deleted" flag, a hand-kept list of servers to notify, deleting its passes yourself|`PersonaStore.retire(persona, by)` (a device; refused if a recovery method is committed) / `retireAsRecovery` → `RetirementOutcome.Retired` (`hostsToTell`, read once; `recoveryMethodsToOffer`; `tombstone`) or `Refused`; offline|`session.md#device-identity--return`|
|a throwaway room, nothing saved — a persona minted then forgotten, a key made and erased per room, a random device id per room, a flag that stops a room keeping its pass|`EphemeralPersona.mint(secureRandom)` → `actAs = { ActAs.Ephemeral(guest) }` (in memory only; no device id, no pass kept, no later writes)|`session.md#device-identity--return`|
|protecting a board with Touch ID or a passkey — a WebAuthn wrapper of your own, a passkey's rpId recorded by hand, a passkey on a LAN-IP or localhost board|`BrowserPasskeys.availability` → `recoveryKeySource` into `PersonaStore.mint` (records the rpId with the inception); `BrowserPasskey(recorded)` signs as recovery (wasmJs)|`session.md#device-identity--return`|
