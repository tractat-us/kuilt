# Personas: one person, many faces, every device

Issue: #3907. Builds on the admission design,
`docs/superpowers/specs/2026-11-12-identity-key-bound-admission-design.md` (called *the admission
spec* below), and changes one of its decisions (Decided 5).

## The story

Iain plays cards under three names. One is his everyday self, one is the name he uses to try
silly conventions, and one he keeps for a club. He plays from his phone on the train and his
laptop at home, and whichever name he picks, the app on either device just knows it. Nobody at the
table can tell that the three names are one person unless he says so.

At work he and his Claude agent share a board. When he ticks a poll it shows *Iain*. When his agent
edits a card it shows *Iain's agent*, which he vouched for once and which can do only what he
allowed. On the day he buys a new phone he points it at a QR code on his laptop and everything is
there. On the day his phone is stolen, he revokes it from the laptop and his names are still his.

Today kuilt knows a **device**: one key per device, the same in every room. It cannot tell two of
your devices apart from two strangers, and it would link your three names to each other because
they all come from one phone. This design adds the **persona**, the face a room sees, and makes
devices the private machinery underneath it.

## Decided

Iain's statements are marked **(Iain)**, from the brainstorm of 2026-12-01 (also on #3907).
*My call* marks what I proposed and he has not yet ruled on.

1. **Rooms see personas (Iain).** A person holds any number of personas. Every device the person
   owns can act as any of them, and switching between them is free.
2. **Strangers by default (Iain).** Two personas are unlinkable unless the person signs a link.
   This overturns admission spec **Decided 5** (*"one P-256 key per device"*, and `Member.key` is
   *"the same across every room and peer id that device ever has"*). Under a persona, a room never
   sees the device key.
3. **A stolen device is revoked from another, and the personas stay safe (Iain).** So no device
   holds a key whose theft is the persona's theft (§ Keys).
4. **Use from an unknown device is something to notify about (Iain).**
5. **Special personas (Iain).** bee needs an **agent persona**: a separate persona the person vouches
   for, shown as theirs-but-separate ("Iain's agent"), carrying a delegated subset of rights. What
   the person does themselves shows as the person. fireworks-compose needs per-persona data, such as
   convention cards and session data.
6. **An identity card (Iain).** A persona can present a public card it signed, such as a name or a
   convention card. It is separate from the persona's **private store**, which only the person's own
   devices can read.
7. **Agents: approve once, then automatic (Iain).** An optional per-device **auto mode** approves
   agents started on that machine without asking. It is for trusted environments, and off by
   default.
8. **Pairing a new device (Iain):** scan a QR code shown by a device that is already yours, with no
   server involved; or log in to a server and confirm with a code, with the server relaying a hand-off
   it cannot open.
9. **Recovery methods outrank any single device (Iain).** They are pluggable, and kuilt runs no
   identity provider, token service or account system. Built in: a **recovery code**. First plug-in:
   **WebAuthn**, which covers a YubiKey and the iCloud and Google passkeys (the Apple and Android
   APIs). Server-bound plug-ins: TOTP, OAuth/OIDC, SPIFFE/SPIRE, Yubico OTP.
10. **Anonymous start (Iain, fireworks-compose).** The app mints a persona on first launch, with no
    sign-up and no prompt. A recovery method can be attached later, or never.
11. **Industry names (Iain):** *persona*, *persona key*, *recovery method*. Not *anchor*, which in
    PKI means the root a verifier is configured to trust.
12. **Phased (Iain):** (1) personas in rooms; (2) pairing; (3) delegation and agent personas;
    (4) recovery methods; (5) the identity card and the private store. Phase 1 is specified to build
    here; the rest are specified enough that phase 1 does not paint them into a corner.
13. **Each device holds its own key for each persona** (*my call*, follows from 2 and 3). A device
    key is never shown in a room once a persona is used. A per-persona device key differs per
    persona, so it links nothing.
14. **The persona's identifier is the digest of its first statement** (*my call*). It is
    self-certifying, needs no server, and does not change when keys come and go. It is not a
    `DidKey`, because no single key is the persona.
15. **A persona's history is a set of signed statements, and its state is a pure function of that
    set** (*my call*). Order of arrival does not matter, so the set replicates like a `GSet`, with no
    server ordering it.
16. **`deviceId` is per persona** (*my call*). The admission proof signs the app's `deviceId`, and
    the host records it in `MemberIdentity.deviceId`. One id sent under two personas links them, so
    under a persona the provider is asked for the id *of this persona on this device*.
17. **A device with no persona joins as itself (*my call*)**, exactly as today. Nothing existing
    changes for an app that never mints a persona.
18. **Ephemeral personas for one-off use (Iain, bee).** "Set up a whiteboard and go": people open a
    link and are in, anonymously, with nothing saved anywhere. An ephemeral persona is minted in
    memory, is never written to any store, cannot be paired, endorsed or recovered, and is gone when
    the tab or process ends. A host running a one-off room keeps nothing durable either: its
    revocations and its persona cache are in memory. Joining is the room's existing open admission,
    so there is no step to add.
19. **Device ranks (Iain, after the builder check).** A persona device key is **trusted** or
    **ordinary**. Only a trusted key may endorse or revoke; an ordinary key can only act in rooms. A
    stolen ordinary device (typically the phone) can do nothing to the persona. The inception key is
    trusted; the person chooses each new device's rank when pairing it.
20. **Optional witnesses (Iain, after the builder check).** With no ordering, anyone who ever held a
    trusted key can later forge a "race" and destroy a persona that has no recovery method. A persona
    may list **witnesses**, servers or hosts whose signed receipts order its statements, so that a
    late forgery is recognised as late. A persona with no witness and no recovery method accepts that
    a stolen trusted device can destroy it, though never keep it.
21. **Adding a recovery method or a witness later takes every valid key's signature (Iain, after the
    builder check).** A thief holding one device cannot add their own.
22. **A persona can issue passes (Iain, after the builder check).** A pass issued by a persona is
    honoured by any valid device of that persona when it hosts, so people let in yesterday by the
    laptop get back in today through the phone. This overturns admission spec **Decided 11** for
    persona hosts; a device hosting as itself keeps today's per-device passes.
23. **Scoped personas (Iain, bee).** Iain's walk-through: he starts an anonymous whiteboard on his
    laptop, is prompted at once to protect it with Touch ID or a passkey, and, when he deletes the
    board, is asked whether to remove that passkey since nothing needs it now. So a persona may be
    **scoped** to something the app owns, a board here, and lives exactly as long as it. Its
    participants stay ephemeral (Decided 18); its owner holds a scoped persona, because control of
    the board is worth protecting. When to prompt for recovery is the app's policy: bee prompts at
    creation where one platform prompt makes a passkey, and fireworks-compose's zero-prompt start
    (Decided 10) is unchanged. A recovery method added at creation sits in the inception, so
    Decided 21 is met trivially. Ending the scope **retires** the persona: a retirement statement
    voids every key and every pass the persona issued or holds, wherever it is heard, and kuilt
    hands the app the recovery methods that served only this persona, so the app can offer to
    remove them.

## Goals

- An app can mint a persona, join and host rooms as it, and have a room recognise it again, on
  every target, with no new user-visible step.
- A host can grant a pass to a **persona**, so any valid device of that persona comes back on it
  (fireworks-compose#3862: one player across the nw mesh and the server pool).
- Two personas used from one device present nothing at kuilt's layer that links them.
- A device can be endorsed into a persona and revoked out of it, and every room that hears the
  revocation refuses that device from then on.
- A one-off room can run with nobody's identity written anywhere, on any device, host included
  (Decided 18).

## Non-goals

- An identity provider, account system or token service of kuilt's own (Decided 9).
- Unlinkability below kuilt's layer: IP addresses, a fabric's advertised service names, Bluetooth
  identifiers, timing. An app that needs those hidden needs a different transport, and this
  design says so rather than implying otherwise.
- Deciding who is trusted. kuilt checks statements; the app decides what a scope or a persona means.
- A social graph, a directory of personas, or discovery of a person by name.

## Anti-goals

- **A new step on join or return.** As in the admission spec, a persona reconnects with no prompt.
- **A secret that travels.** No private key ever leaves the device or the recovery method that made
  it. Pairing endorses a key; it never copies one.
- **A persona that one stolen device can keep.**

## What this protects against, and what it does not

- **Protected:** a room, or rooms comparing notes, cannot link two personas from kuilt's frames
  alone. A stolen **ordinary** device can do nothing to the persona, and once revoked cannot act as
  it in any room that has heard the revocation. A thief cannot keep a persona.
- **Protected only with a recovery method or a witness:** a stolen **trusted** device. Without
  either, its holder can at any later time revoke the owner's trusted devices as if in a race, which
  leaves the persona with no valid device: destroyed, not kept (Decided 20, § Revocation).
- **Not protected:** a room that has not heard a revocation still admits the revoked device, until
  it hears it or the pass expires. The person's other devices carry revocations to every host they
  meet (§ Rooms), but an offline room hears nothing. Short pass lifetimes bound the window.
- **Not protected:** linkage below kuilt's layer (Non-goals).
- **Unchanged from the admission spec:** everything in its *What this protects against* section,
  read with *persona device key* for *device key*.

---

The rest of this document is for the builder.

## Model

| Thing | What it is | Who sees it |
|---|---|---|
| **Device key** | Today's `DeviceKey`, one per device. | The person's own devices only (pairing, sealing). Rooms, only when a device joins as itself (Decided 17). |
| **Persona** | A face, named by a `PersonaId` (Decided 14). | Every room it joins. |
| **Persona device key** | One P-256 key per (persona, device), made on that device and never exported, with a rank: trusted or ordinary (Decided 19). | Rooms the device joins as that persona: it is `Member.key` there. |
| **Persona log** | The signed statements about one persona (Decided 15). | The persona's devices hold all of it; a room sees the subset a member presents. |
| **Recovery method** | A key the persona's log trusts above any device (phase 4). | Its statements appear in the log. |
| **Witness** | A server or host key whose receipts order the persona's statements (Decided 20, phase 4). | Its receipts travel with the statements. |

## Statements

Same conventions as the admission spec's *Signed statements*: layout bytes then a raw 64-byte
ECDSA P-256 signature, a length-prefixed ASCII tag, a version byte, `u16`-length-prefixed fields.
Every statement's **hash** is SHA-256 of its whole wire form.

| Statement | Tag | Fields | Signed by |
|---|---|---|---|
| Inception | `kuilt/persona` v1 | first persona device key (trusted), recovery method keys, witness keys (both may be empty), 16 random bytes, `createdAt` | the first persona device key |
| Endorsement | `kuilt/persona-endorse` v1 | persona id, endorsed key, rank, `issuedAt` | a valid trusted key, or a recovery method |
| Revocation | `kuilt/persona-revoke` v1 | persona id, revoked key, `keep` (the revoked key's descendants the signer vouches for), `issuedAt` | a valid trusted key, or a recovery method |
| Amendment | `kuilt/persona-amend` v1 | persona id, recovery method keys and witness keys added, `issuedAt` | every key valid when it is made (Decided 21), or a recovery method |
| Retirement | `kuilt/persona-retire` v1 | persona id, `issuedAt` | a valid trusted key, or a recovery method |
| Receipt (phase 4) | `kuilt/persona-receipt` v1 | statement hash, witness sequence number, witness time | a listed witness |
| Link (phase 3) | `kuilt/persona-link` v1 | two persona ids, `issuedAt` | one key of each persona (two signatures) |

`PersonaId` is `persona:z` + base58btc of the inception hash (Decided 14). The random bytes stop
two personas minted from similar inputs colliding. Anyone holding the inception statement can
check that it hashes to the id and is signed by the key it names.

## Revocation, with no server ordering it

The rule has to give one answer from any set of statements, in any order. Timestamps decide
nothing, since clocks are the attacker's. The builder check found three defects in the first draft
of this rule; the version below closes them, and § Rejected says what changed.

Endorsements form a graph: each endorsed key points at the key that signed its endorsement. A key's
**descendants** are the keys whose every endorsement path back to the inception key passes through
it. A key endorsed twice, along two paths, is a descendant of neither endorser alone.

1. **Ever-endorsed keys** `E`: the inception key, plus every key named in an endorsement signed by a
   **trusted** key in `E` or by a recovery method.
2. **A revocation counts** when its signer is a trusted key in `E` or a recovery method. A revocation
   signed by an ordinary key never counts.
3. **What a counted revocation removes:** the revoked key and its descendants, except the
   descendants named in `keep`. Nothing else. Revoking a lost tablet cannot touch a phone endorsed
   concurrently by the laptop. Replacing the first device names the others in `keep`, so they
   survive it.
4. **A revoked key's own revocations still count**, unless witness order (rule 6) says they came
   after it was revoked. So two trusted devices revoking each other both fall, which is the race
   Decided 20 accepts for a persona with no recovery method and no witness.
5. **A recovery method outranks every device.** A key a recovery method revokes, and its descendants
   outside that revocation's `keep`, lose all authority: none of their statements count, past or
   future, against any key. Two recovery methods' conflicting revocations both count, so that
   conflict leaves fewer keys valid, never more.
6. **Witness order (phase 4, Decided 20).** When the persona lists witnesses, a statement's position
   is its earliest receipt from any of them. A revocation whose signer was already revoked by an
   earlier-receipted revocation does not count. A statement with no receipt yet counts as a
   revocation, which is the safe direction, but never against a key whose earlier-receipted
   revocation of its signer already exists.
7. **Retirement is final.** Once a counted retirement is in the set, no key of the persona is valid
   and no pass naming it is honoured. A trusted key can retire, which a thief holding one could
   already achieve by revoking (Decided 20), so this adds no power.
8. **A fallen key never comes back.** A device whose key fell makes a new one and is endorsed afresh,
   so a device's key store holds keys per persona **and generation**.

What this leaves, stated plainly. A stolen ordinary device can do nothing. A stolen trusted device,
against a persona with neither a recovery method nor a witness, can destroy the persona at any time,
now or years later, since a later forgery looks exactly like a race. With a witness the forgery is
late and does not count; with a recovery method the owner restores the persona and the thief's key
loses all authority.

**Unknown devices (Decided 4):** every endorsement reaches all of the persona's devices as the log
syncs (phase 2). A device seeing an endorsement it did not make tells the app, which says
"*a new device was added to <persona>*" in its own words.

## Rooms

- **Wire.** A joiner acting as a persona adds to its proof: the `PersonaId`, and the **minimal
  subset** of its log that shows its key is valid. That is the inception, its endorsement path,
  every revocation and amendment it knows, and the endorsement path of every revocation's signer,
  since a host cannot tell whether a revocation counts without it. The proof is still signed by the key in `Member.key`. This is a wire
  change, so `ProtocolVersion` goes up by one in the PR that makes it.
- **The host keeps what it learns.** A host merges every persona-log subset it is shown into a
  per-persona cache, whether or not it admits the joiner who showed it, since every statement is
  checked on its own signatures and anchored to its inception. It keeps them so a revocation carried by your laptop also binds your phone's next visit. The
  cache is bounded, held in the host's `DurableStore` beside its `RevocationList`. Eviction is the
  builder's call; evicting must never forget a revocation while it still holds that persona's
  passes.
- **Every device of the persona carries its revocations.** It presents the persona's full
  revocation set on every admission, so a host hears of a stolen device at the next contact from any
  of the owner's devices.
- **`Member`** gains `persona: PersonaId?` (null when joining as itself). `Member.key` is the
  persona device key: still how a room recognises a seat, still never unique (admission spec,
  Decided 30). An app recognises a *person* by `Member.persona`.
- **`AdmissionRequest`** gains `persona: PersonaId?`, so an `AdmissionPolicy` can decide on it.
- **Passes.** `Grant.subject` may name a `PersonaId` as well as a `DidKey`. `GrantTrust` accepts a
  persona pass from any key the host's merged log holds valid for that persona. #3872's rule
  generalises: a device presents only passes naming its own key or its own current persona.
- **A persona hosts (Decided 22).** `Grant.issuer` may name a `PersonaId`, and `AnyRoomOfIssuer`
  then means any room that persona hosts. `GrantTrust` trusts a pass whose issuer is the hosting
  device's persona when the issuing key was valid for it. The host proves its persona the way a
  joiner does: the `Challenge` carries the host's `PersonaId` and log subset, signed by the host's
  persona device key, and the `Welcome` carries the host's persona to every member. The host's
  `RevocationList` for a persona must reach every device that may host as it; until pairing
  (phase 2) syncs it, a persona hosts from one device. A server pool, such as fireworks-compose's,
  can be one persona whose devices are the servers (*my call*: one way to serve #3862, not a
  requirement).
- **Hub links.** `DeviceProofDialer` proves `keyStore.deviceKey()` to a hub, and `KeyedPeerId`
  shows `<did:key>/<label>` to every member, so two personas behind one hub would share a visible
  device key. Under a persona, the dialer proves the persona device key, the keyed peer id is built
  from it, and each persona gets its own link (builder check; *my call*, follows from Decided 2).
- **`deviceId` (Decided 16).** The factory's provider takes the persona being joined as, or null
  when joining as itself. kuilt cannot check that the app's ids differ per persona; the KDoc says
  that a shared id links personas.
- **Choosing a persona** is per room. Which persona to act as is a **required** argument wherever
  a room is made or joined, never a default (admission spec, Decided 8: optional is not tuning).
  The exact shape (a parameter on `join`/`host`, or a factory per persona) is the builder's call.

## Storage

`DeviceKeyStore` holds one key today. Phase 1 needs one key per persona on every platform store:
a key **per label**, the label derived from the `PersonaId` and a generation number (rule 7). Every platform store, and the
`DeviceKeyStoreConformanceSuite`, gains this. Expect one slice per platform, as the admission spec
had. The persona logs and the list of this device's personas live in a `DurableStore`.

**Ephemeral personas (Decided 18)** use an in-memory key and an in-memory log, and are a distinct
kind, not a persona whose store happens to be in memory, so that pairing, endorsement and passes
refuse them by type. Two browser tabs each mint their own, so in a one-off room two tabs are two
strangers, unlike a stored persona, which every tab of an origin shares.

**Forgetting (#3863)** gains a per-persona form: forgetting a persona on this device drops its key
and its log copy, and publishes nothing. Revoking is the separate, deliberate act.

## Phases 2–5: shape only

These constrain phase 1; each gets its own design pass before building.

- **2. Pairing.** A device that is already yours shows a QR code holding a one-time 128-bit secret
  and a way to reach it (a kuilt `Tag`). The new device dials, both sides derive the channel key from
  ECDH plus the secret, and the old device endorses the new device's freshly made persona device
  keys, one per persona the person chooses to bring. The person's devices then share a private room
  among themselves that replicates the persona logs (a `GSet` under `Quilter`). The server path
  relays the same exchange and sees only sealed bytes.
- **3. Delegation and agents.** An agent persona is its own persona. The person's persona signs a
  delegation naming it, a list of opaque scopes, and a `notAfter`, in `Grant`'s reserved
  parent-grant-id slot (the capability chain). The agent's key stays on its machine; the delegation
  renews silently. Approval is a hook the app answers; auto mode answers yes for agents attested as
  local, through a local-only channel or a SPIFFE/SPIRE workload attestation plug-in. The linked
  view ("Iain's agent") is the link statement, published where the person chooses.
- **4. Recovery methods and witnesses.** A recovery method or a witness is a public key in the
  inception, or one added by an amendment that every valid key signs (Decided 21) or a recovery
  method signs. A witness signs a receipt for each statement it is shown, with its own sequence
  number; a bee host or a fireworks-compose server is the natural witness, and kuilt ships the
  receipt check, not a witness service. A **recovery code** is the seed of a P-256 key, so
  writing it down is writing down a private key and any room can check its signature offline.
  **WebAuthn** signs over `authenticatorData ‖ SHA-256(clientDataJSON)`, so its statement wraps
  that shape, and it too verifies offline. Server-bound methods (TOTP, OAuth/OIDC, SPIFFE, Yubico
  OTP) are a server that holds a recovery key and signs when its own check passes; kuilt defines the
  interface and ships none of them.
- **5. Identity card and private store.** The card is a statement signed by a persona device key,
  presented on admission or on an app channel. The private store is a CRDT document per persona,
  replicated in the person's private device room (phase 2) and sealed with `:kuilt-seal` to the
  persona's valid keys, so it never leaves the person's devices readable.

## Rejected

- **Copy the persona's key to every device.** A stolen phone keeps the persona for ever (Decided 3).
- **Persona key cached on every device, with a pre-rotated next key held by recovery methods**
  (KERI-style). Every theft needs a recovery method, so an anonymous persona (Decided 10) is lost to
  the first thief.
- **One device key across all personas.** Links them (Decided 2).
- **A log ordered by a server** (as Keybase does). Breaks serverless use.
- **Revocation by timestamp.** Clocks are the attacker's; a thief backdates.
- **TOTP or Yubico OTP as a built-in, serverless method.** Both need a verifier holding a shared
  secret or calling Yubico, so they are server-bound plug-ins. WebAuthn takes the YubiKey's place
  offline.
- **The name *anchor*** (Decided 11).
- **First-draft revocation rule** (builder check). A revocation removed every key outside its `keep`,
  so an unrelated revocation killed a device endorsed concurrently; a key removed by recovery kept
  its power over devices added afterwards; and nothing let an anonymous persona gain a recovery
  method without letting a thief add one. Replaced by descendant-scoped revocation, rule 5, and
  Decided 21. Its `seen` fields go with it, since nothing reads them.
- **Mandatory recovery method** (Iain). Breaks the zero-setup anonymous start (Decided 10).
- **Accept the destroy-not-keep risk for every device** (Iain). Ranks make a stolen phone harmless,
  and witnesses make a late forgery detectable.

## Testing

- Golden vectors for every new statement, as the admission spec has.
- A property suite over the persona log: one result for every arrival order of one statement set
  (sort before drawing; see AGENTS.md on hash-ordered draws), including the mutual-revocation and
  thief-endorsement cases. Run it on JVM, a native target and wasmJs, since cross-target coverage is
  the union.
- Room conformance: two personas on one device present no common field, checked by comparing the
  bytes each sends, not by listing fields; a revoked persona device key is refused once any device of
  the persona has carried the revocation; a persona pass admits a second device of that persona.

## Phase 1 slices (indicative)

1. Statements and `PersonaId`, with golden vectors (`:kuilt-identity`).
2. The persona log and its validity rule, with the order-independence property suite, and public
   `endorse`, `revoke`, `amend` and `merge` calls whose bytes the app moves itself. Phase 1 has no
   transport between a person's devices (that is pairing, phase 2), so multi-device behaviour is
   tested with fixtures (builder check; *my call*). Rule 6's receipts are a format only, until
   phase 4.
3. Keys per label in `DeviceKeyStore`, one slice per platform plus the conformance suite.
4. The wire: persona on the proof and on the `Challenge`/`Welcome`, the host's merged cache,
   `Member.persona`, `AdmissionRequest.persona`, `ProtocolVersion` + 1.
5. Persona passes in `Grant` and `GrantTrust`, as subject and as issuer.
6. `deviceId` per persona, and the required persona choice on join and host.
7. Hub links under a persona: `DeviceProofDialer` and `KeyedPeerId`.
8. Ephemeral personas (Decided 18), and retirement with its "recovery methods only this persona
   used" answer (Decided 23).
9. Docs: the guide's identity section, the cookbook's session family, and the
   `kuilt-primitives` skill route, in the same PRs as the primitives.

## To verify before phase 4

- **Removing a passkey is not always the relying party's to do.** The app can stop trusting a
  credential at once. Whether it can also delete the credential from iCloud Keychain, Google
  Password Manager or a security key differs by platform; the WebAuthn Signal API covers part of it,
  with uneven support. Phase 4's design states, per platform, what "clean up the recovery" does,
  and where it can only say "remove it in your passwords app".

## Left to the builder

- The exact API for choosing a persona per room (§ Rooms), within the "required, never a default"
  rule.
- The host cache's bound and eviction, within the never-forget-a-revocation rule.
- Encoding details beyond the field lists above.
- Whether a persona-log subset rides in the proof itself or in a frame beside it, if the proof's
  size limits force it.
