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
14. **The persona's identifier is the digest of its first statement's signed layout** (*my call*). It is
    self-certifying, needs no server, and does not change when keys come and go. It is not a
    `DidKey`, because no single key is the persona.
15. **A persona's history is a causal graph of signed statements, and its state is a pure function
    of that graph** (*my call*, revised after the Fable review). Each statement names the statements
    its signer had seen when it signed. Order of arrival does not matter, so the set replicates like a
    `GSet`, with no server ordering it, and every statement's authority is judged against what its
    signer had seen.
16. **`deviceId` is per persona, and kuilt owns it** (*my call*, revised after fireworks-compose's
    review). The admission proof signs the app's `deviceId`, and the host records it in
    `MemberIdentity.deviceId`, so one id under two personas links them. Each stored persona carries
    a random `localDeviceId`, kept in the persona store and forgotten with it, and every app reads
    that rather than building its own per-persona id store. fireworks-compose sends its device id in
    its own hello, server token and seat keys too; an app that keeps one id there links its personas
    above kuilt, whatever kuilt does.
17. **A device with no persona joins as itself (*my call*).** Its behaviour is today's. Its source
    is not: choosing who to act as becomes a required argument (§ Rooms). Its wire stays readable
    for the whole epic (Decided 30).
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
    remove them. A persona with a recovery method can be retired only by a recovery method, so a
    thief cannot retire it; deleting the board already asks for the passkey (Fable review; *my
    call*).
24. **Peer ids are per persona too (*my call*, Fable review).** A peer id is signed into the
    admission exchange and kept across reconnects, so one peer id under two personas links them as
    surely as one `deviceId` would. A device mints a peer id per (persona, room), and a keyed hub id
    is built from the persona device key.
25. **Persona statements carry no timestamps (*my call*, Fable review).** Causal order replaces
    them, and a millisecond stamp shared by statements of two personas, from one pairing or one theft,
    links them. Passes keep their `issuedAt` and `notAfter`, since expiry needs a clock.
26. **Recovery methods and witnesses are listed blinded (*my call*, Fable review).** A persona
    names each by a commitment salted with its own random bytes, and reveals the key the first time
    it signs. One recovery code protects every persona without linking them: each persona's key is
    derived from the code and that persona's salt.
27. **Causality by dots, integrity by hash chains (Iain, 2026-12-01).** Every signing key, device or
    recovery method, is a `ReplicaId` in `:kuilt-crdt`'s sense, and each statement it signs takes
    the next `Dot(replica, seq)`. A statement names its context as a `VersionVector`, and carries
    the hash of its signer's previous statement, so each key's statements form a hash chain.
    *Revised after the third Fable review:* each context entry also carries the hash of that
    replica's statement at that seq, so a context names exactly one prefix of each chain, never a
    slot that a later fork could fill. The graph is stored as a grow-only map keyed by layout hash,
    not as a `Causal<DotFun<…>>`, whose join keeps one value per dot and deletes what a peer's
    context claims to cover.
28. **Equivocation alerts; it does not remove (Iain, 2026-12-01).** Two statements under one dot are
    kept as evidence and reported to the person's devices, the same signal as an unknown device.
    With hash-pinned contexts a fork gives an attacker nothing two different seqs would not, so
    removal bought no safety and would have turned honest accidents (two tabs on one key, a restore
    from backup, a passkey used from two devices) into key loss.
29. **A recovery method added after creation makes a narrower promise (Iain, 2026-12-01).** Only a
    recovery method present in the inception protects fully. One added later protects against
    devices stolen after it was added; a device stolen earlier can understate its context and
    retire or destroy the persona. bee's scoped boards get theirs at creation (Decided 23).

30. **Versions overlap until the wire chain ends (Iain, 2026-12-01, after both consumers' reviews).**
    Each wire PR still bumps `ProtocolVersion` by one, but the oldest accepted version stays at 9,
    and today's v1 `Challenge`, proof and `DeviceProof` stay readable for a device acting as itself,
    for the whole epic. One final bump drops them when the chain ends. This suspends admission spec
    Decided 10 (no mixed versions) for that span, so fireworks-compose's TestFlight builds and
    rarely-deployed server, and bee's installed bridges, are not stranded at every step.
31. **The browser creates and signs with a passkey in phase 1 (Iain, 2026-12-01).** bee's board
    owner is prompted at creation (Decided 23), so phase 1 adds a wasmJs WebAuthn path: create a
    passkey, turn its public key into a recovery key, and sign statements with it. Native passkeys
    stay in phase 4. A WebAuthn relying party cannot be an IP address, so a board served on a LAN
    IP can never hold a passkey. Since ruling K1 (#4021) a signature counts only when its
    `clientDataJSON.origin` is exactly `https://<rpId>`, so a `localhost` board cannot hold one
    either: only hosted boards on https can, and the app says so.
32. **The proof rides beside the signed proof, and is never chunked (Iain, 2026-12-03, #3944).**
    The measurements on #3944 (`PersonaProofSizeTest`) found every honest shape's minimal proof
    under 38 KB, and the hub request line at about 800 of 4,096 bytes. So:
    - **Where it goes.** The minimal proof travels as a list of statement wires added to
      `AdmitMessage.Proof`, outside the signed `Layout`. The list is not signed as a whole: each
      statement carries its own signature and links by hash back to the persona id the signed
      Proof v2 names.
    - **News.** `proofFor` gets `budgetBytes = 16_384` in all. News that does not fit is dropped,
      not chunked: devices present it again on every admission, and phase 2's sync is where news
      really travels.
    - **Ceiling.** The host refuses a minimal proof over 256 KiB with a typed reject. A path is
      never cut, so the remedy is the compaction statement this spec reserves.
    - **The host's graph part** in the `Welcome` follows the same three rules.
    - **Trust.** The host trusts only statements that verify and hash-link back to the persona id
      named in the signed Proof. Nothing from the list is cached until it has been judged. A
      left-out statement leaves the key unproven, so the host refuses it. A left-out revocation is
      defended by the host's own cache and, later, by sync (#4049), as it would be with the proof
      inside the signed fields.

    Rejected: one field inside Proof v2, which caps the minimal proof at 65,535 bytes (about 177
    statements) and pulls compaction into phase 1; and chunked frames after the Proof, which make
    a host buffer for each joiner before authenticating it. #4047 is fixed before 5.2, so a thief
    cannot choose the size of an honest key's proof.
33. **Post-quantum: future-proof only (Iain, 2026-12-03, #4088, #4089).** Change the formats now so
    that a later hybrid or ML-DSA signature, and a later hybrid sealing key, is an addition rather
    than a break. No ML-KEM or ML-DSA code, and no requests upstream. What that takes is in
    § Crypto agility (Decided 34).
34. **Crypto agility, A1–A9 (Iain, 2026-12-03, #4102; #4089, #4088, #4094).** Every item of
    § Crypto agility as written there:
    - **A1.** A persona key's first byte is its algorithm tag. Reference fields stay 33 bytes,
      introduction fields are framed, and `0x01` is reserved for a digest reference. Decoders give
      a typed `UnsupportedAlgorithm` reason. This is slice 1.4 (#4104), with no `ProtocolVersion`
      change. The new reject code goes in 5.5 (#3949).
    - **A2.** Sealing keys belong to device keys and rotate with their generation, so the inception
      does not change.
    - **A3.** No exchange format changes before the freeze. A post-quantum Hello is dropped by
      today's builds, and that is accepted.
    - **A4.** The budgets stay in bytes, unchanged.
    - **A5.** Naming a post-quantum key waits until such keys exist.
    - **A6.** Device keys go hybrid: P-256 in hardware, plus an ML-DSA seed wrapped at rest.
    - **A7.** A recovery method that has signed is recorded as a post-quantum residual.
    - **A8.** The quantum-attacker Alloy run stays outside the gated model.
    - **A9.** `HostWelcome` version 2 signs `membership`, `returnKind`, `previousPeerId` and a grant
      digest, in 5.5 (#3949), with the serializer-descriptor test as its enforcer.
35. **The delegation is the link (Iain, 2026-12-07, #4241).** Anyone who holds a delegation may
    treat its agent persona as its person's. `kuilt/persona-link` stays, but only as the opt-in
    public "Iain's agent" view, and bee needs only the delegation.
36. **Depth 1: an agent cannot re-delegate in phase 3 (Iain, 2026-12-07, #4241).** A verifier
    refuses a delegation whose parent is itself a delegation. A later, explicit exception is
    pictured (#4243): the person appoints a **coordinator**, which delegates to peer agents. Phase 3
    leaves room for it without building it (§ Phase 3, *Room for a coordinator*).
37. **Scopes are opaque (Iain, 2026-12-07, #4241).** kuilt checks only that the scopes asked of a
    delegation come from its list. What a scope means is the app's.
38. **The cut-off (Iain, 2026-12-07, #4241).** A delegation may carry no `notAfter` only when the
    person's persona publishes a revocation list. A retired person persona cuts every delegation it
    signed.

Anonymous play, who can link a player across rooms, is decided in `docs/architecture/personas.md`
(#4290), not here.

## Goals

- An app can mint a persona, join and host rooms as it, and have a room recognise it again, on
  every target, with no new user-visible step.
- A host can grant a pass to a **persona**, so any valid device of that persona comes back on it.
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
- Unlinkability above kuilt's layer. An app's own frames, account server, tokens and telemetry can
  link personas if they carry one id across them; kuilt's `localDeviceId` (Decided 16) gives the
  app a per-persona id to use instead.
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
- **Protected by a recovery method in the inception, or by a witness:** a stolen **trusted** device.
  Without either, its holder can at any later time revoke the owner's trusted devices as if in a
  race, which leaves the persona with no valid device: destroyed, not kept (Decided 20). A recovery
  method **added later** protects only against devices stolen after it was added (Decided 29).
- **The owner can always answer.** However a thief's statements arrive, some owner key with
  authority, a device still trusted or an inception recovery method, can still sign revocations
  that leave no thief key valid (property P10).
- **With a witness, a race inside the grace window is still mutual.** A thief who revokes first and
  is revoked within the window destroys the persona; past the window, its statements count against
  nobody.
- **Not protected:** a retirement reaches only the hosts that hear it. A copied persona device key
  with an unexpired pass is admitted by a host that never heard. The owner's devices keep the
  retirement and push it to every host they hold a pass from, and scoped personas get short passes.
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
| **Persona device key** | One P-256 signing key per (persona, device, generation), made on that device and never exported, with a rank, trusted or ordinary (Decided 19), and a separate P-256 sealing key for phase 5. | Rooms the device joins as that persona: it is `Member.key` there. |
| **Persona graph** | The signed statements about one persona (Decided 15). | The persona's devices hold all of it; a room sees the part a member presents. |
| **Recovery method** | A key the persona trusts above any device, listed blinded (Decided 26). | Revealed in the first statement it signs. |
| **Witness** | A server or host key whose receipts order the persona's statements (Decided 20). | Its receipts travel with the statements. |

## Statements

Same conventions as the admission spec's *Signed statements*: a length-prefixed ASCII tag, a
version byte, `u16`-length-prefixed fields.

- **Signatures are listed, with their signers.** A statement's wire form is its layout followed by
  a list of `(signer key, signature kind, signature)`. The first signer is the **proposer**. The
  kinds are raw P-256 and WebAuthn, whose signature is over
  `authenticatorData ‖ SHA-256(clientDataJSON)` with the layout's hash as the challenge. A statement
  with no valid signature by its proposer is dropped whole, and is never evidence of anything; an
  invalid co-signature is discarded on its own. The proposer is judged **by key, not by position**:
  the layout fixes it, and a statement stands if any listed signature by its proposer verifies, so
  a keyless copy listing a garbage signature first cannot drop a valid statement. A reveal reads
  the proposer's verified entry and nothing else.
- **A statement's hash is SHA-256 of its layout only.** ECDSA signatures are malleable, so a hash
  over them would give one statement many names. For the same reason, the stored form keeps one
  signature per **committed key** (a key whose signature the kind requires), chosen
  deterministically: the smallest bytes that verify.
- **How many signers a statement has is a property of its kind (#3971 ruling B).** The inception,
  endorse, revoke, retire and abandon each have one signer, the proposer. Their stored form is the
  layout plus the proposer's smallest verifying signature; any other entry in a copy is discarded,
  and is never a reason to refuse the copy. Merging two copies with one layout hash keeps the
  smaller verifying proposer signature, so every replica stores the same bytes whatever order the
  copies came in. A co-signature on an inception, endorse, revoke or retire means nothing, in this
  version and every later one: that is a permanent promise of the format. Amendments, the only
  kind with more than one signer, get their signer rule in phase 4.
- **Causal fields (Decided 27).** A device-signed statement carries `dot`, the proposer's
  `Dot(replica, seq)`, with the replica derived from the key and `seq` counting from 1; `prev`, the
  hash of the proposer's statement at `seq - 1`, empty at 1; and `context`, sorted
  `(replica, seq, hash)` entries, each naming the hash of that replica's statement at that seq:
  one per statement the honest write kept that nothing else it kept lies above. That is usually
  one per replica, but both sides of a fork, or two statements by one recovery method, give two. A **recovery-signed** statement has no counter to keep, so it
  carries its **signer** (the recovery key's 33-byte point) and a `context`, and no `dot` or `prev`:
  `0x02 · signer · context`. The signer is the proposer, fixed by the layout and covered by the
  hash, so two recovery keys signing one body make two statements. Co-signers sign the layout without advancing their
  own counters.
- **The first key is never a recovery method.** An inception does not commit its own first key as
  a recovery method, so the first key never holds both roles: an inception whose recovery
  commitments include `Commitment(first key, P-256, "", salt)` is refused when it is made and does
  not decode ([ruling on #4019](https://github.com/tractat-us/kuilt/pull/4019#issuecomment-7366624529), option a).
  A passkey commitment hides its key, so the inception cannot see one made to its first key; the
  reveal is refused instead. A recovery-form statement whose stored signature is the first key's
  opens no commitment: it is judged as signed by an uncommitted key and has no authority, and the
  writer refuses to sign it (Iain, 2026-12-03, #4025). Such a commitment can then never be opened,
  so it still counts as a recovery method, and no device retires the persona. For every other key
  the roles are disjoint by the reveal rules in § *Persona graph* (#4066): the rules settle a key
  holding both, and the reveal wins. An honest writer also never gives a committed passkey's key a
  device role at all (*The guard*, beside the rules in § *Persona graph*), so the rules settle that only
  for a writer that bypassed it, or one that never recorded the passkey.
- **An extension slot.** The inception carries one reserved field that must be empty in v1, so a
  later version can give new personas a per-persona setting, such as witnesses and their grace
  window, without a new statement tag. A persona cannot change its inception, so nothing is added
  to an existing one this way. That is why the v1 inception has no witness-commitments field of its
  own: v1 refuses witnesses, so such a field could only ever be empty, and the reserved field
  already covers that case (#3971, ruling S3).

| Statement | Tag | Fields | Signed by |
|---|---|---|---|
| Inception | `kuilt/persona` v1 | the first key's dot (seq 1, empty context and prev), first key (trusted) and its sealing key, recovery commitments (may be empty), 16 random bytes, reserved | the first key |
| Endorsement | `kuilt/persona-endorse` v1 | persona id, causal fields, endorsed key and its sealing key, rank | a valid trusted key, or a recovery method |
| Revocation | `kuilt/persona-revoke` v1 | persona id, causal fields, revoked key, `keep` (keys whose endorsement by the revoked key survives) | a valid trusted key, or a recovery method |
| Amendment | `kuilt/persona-amend` v1 | persona id, causal fields, commitments added, commitments removed | every key valid in its context (Decided 21), or a recovery method; removing a recovery commitment needs a recovery method |
| Retirement | `kuilt/persona-retire` v1 | persona id, causal fields | a recovery method when its context holds one; otherwise a valid trusted key |
| Abandoned | `kuilt/persona-abandon` v1 | persona id, causal fields, the abandoned layout's hash | the proposer of an amendment that never gathered its signatures, so its dot is spent publicly and never re-used |
| Receipt (phase 4) | `kuilt/persona-receipt` v1 | statement hash, witness sequence number, witness time | a listed witness |
| Link (phase 3) | `kuilt/persona-link` v1 | two persona ids, causal fields in each graph | one key of each persona |

`PersonaId` is `persona:z` + base58btc of the inception's hash. A commitment is
`SHA-256(point(33) ‖ u16 BE rpId length ‖ rpId UTF-8 ‖ salt(16))`, where the salt is the inception's
random bytes. The rpId is empty for a P-256 key and non-empty for a WebAuthn one (at most 255
bytes), so a verifier checks a passkey assertion's `rpIdHash` against the committed rpId. Every hash here is computed synchronously on every
target, wasmJs included, so persona tests stay on virtual time.

## Persona graph

**Status:** these are the six rules #3971 adopted (S1, 2026-12-02), and the properties after them
are normative. The model checker gates them against the properties on v1's statement space, and
the Alloy model (`docs/superpowers/formal/personas.als`) checks them past the checker's bound. Four
earlier rule sets were rejected; the checker's positive controls still find their holes.

**What v1 judges.** The format carries amendments, abandons, receipts, witness and grace-window
fields, and a signer list (§ Statements), so phase 4 can give them meaning without a new tag. The v1
rules refuse all of them (#3971 S2–S4): v1 refuses an amendment, an abandon, a receipt, an inception
that lists witnesses, and an inception with a grace window. A v1 device drops an amendment or an
abandon: it neither stores nor relays one. A refused statement never enters the graph, and a
statement whose context names one is held for ever. What is left is the inception, endorsements,
revocations and retirements, each with one signer. A copy listing extra signers is the statement
it copies: the extras are discarded before anything is judged (§ Statements), so a stranger's
co-signature can neither void a statement nor change a verdict. Their meaning when amendments
exist is in § Phase 4, below.

**What refusing amendments costs.** An amendment is the only statement that adds or removes a
recovery commitment after the inception, so until phase 4 a persona's recovery methods are fixed
when it is minted. A lost passkey cannot be replaced, and the persona goes on without recovery. A
compromised one cannot be removed, since nothing revokes a recovery method (rule 2): its holder
keeps recovery authority, which outranks every device, and when the inception commits a recovery
method only a recovery method can retire the persona. The owner's only remedy is to stop using it
and mint a new one. An app should
say so where it offers recovery. P6 (§ Phase 4) is the property that closes this.

The **context** of a statement is, for each entry `(r, n, h)`, replica `r`'s statements 1 to `n`,
where the statement at `n` must hash to `h`; with the per-key chain, that names one exact prefix.
A statement is **held** until every statement its context names, and its `prev`, has arrived and
is not itself held. A context naming a hash nobody holds keeps it held for ever, which costs the
forger, not the graph. Hash-pinning makes a cycle of contexts impossible, and a later fork never
enters an older context. A holder bounds how many held statements it keeps per persona.

A key **has authority** in a context that holds the inception and no standing retirement when it is
a recovery method the inception commits, or a device that context's verdict holds valid and
trusted. For a set `X` closed under contexts, `valid(X)` follows from six rules. Every verdict is a
recursion on contexts, which are strict prefixes, so it ends.

1. **Standing.** A statement stands when its signer had authority for it in its own context.
   Nothing that arrives later changes that, and nothing stands on top of a retirement.
2. **Who signs what.** Endorse and revoke: any key with authority. Retire: a recovery method when
   the inception commits one; otherwise any key with authority. Nothing endorses or revokes a
   recovery method, and a revocation keeps only keys its context mentions. An ordinary key signs
   nothing.
3. **Revocation.** A standing revocation of `K` kills an endorsement of `K` when it had seen that
   endorsement, when a recovery method signed it, or when its signer is trusted in the two
   statements' contexts joined. A killed endorsement stays killed: a revoked key is valid again
   only if a key with authority endorses it afresh, after its revoker has lost its own.
4. **Validity.** The carriers are the first key, the recovery methods, and every key a trusted,
   standing, unkilled endorsement from a carrier reaches. A key is valid when a standing, unkilled
   endorsement from a carrier reaches it, and trusted when a trusted one does, so its rank is the
   best any chain gives. A recovery method is never itself a valid key.
5. **Replacing the first key.** A standing revocation of the first key makes it never valid again,
   and cuts its endorsements, except those of the keys every such revocation keeps, which it still
   carries. *Reading 2 (#3971 Q5):* a revoked key may start a chain but never sit inside one, so
   `keep` has force only on the first key; to keep a lower device, re-endorse it.
6. **Retirement.** A standing retirement leaves no key valid, and voids every pass the persona
   issued or holds.

**Reveals: a device key is never a recovery key (Iain, 2026-12-03, #4066).** A passkey's key can
also be named as a device. A statement a passkey signs **reveals** that key, and the roles are kept
apart by three refusals and a kill, read like the rules above from each statement's own context. A
reveal of the first key never stands (#4025). A reveal does not stand when a standing endorsement
of its key is in its context, and an endorsement does not stand when a standing reveal of its key
is in its context. A standing reveal kills every endorsement of its key, in every set that holds
it, so an endorsement and a reveal that never saw each other resolve one way, whatever order they
arrive in: the reveal wins. A P-256 recovery method reveals nothing, since its key is the method
itself, which nothing endorses (rule 2). Once its key has revealed, a device refuses to sign as a
device: what it signed would stand only in a context that leaves the reveal out, so the writer
fails loudly instead.

**Beside the rules.**

- **How an honest device writes.** The honest write is a check on the **union** of what the device
  has seen and signed (#3971 S1). A device starts from what made it a key (the inception, and the
  endorsements it was paired through) and every statement it signed, and it needs authority there
  first: a join cannot grant authority the device lacked (#3971 ruling A). If it has none, it signs
  from that alone. Otherwise it takes each other statement it holds, in causal order, with
  everything below it, and keeps it only when the device still has authority in the union of what
  it has kept so far and that statement. It signs from what it kept. A context therefore has one
  entry per kept statement that nothing else kept lies above: usually one per replica, but both
  sides of a fork, or two statements by one recovery method, when the device kept both. A device
  a thief revoked therefore still revokes the thief, which keeps the race mutual. A device's contexts need not grow monotonically.
  It never endorses a key the persona commits as a passkey (*The guard*, below), and once its own
  key's passkey has revealed it, it signs nothing as a device (§ *Reveals*).
  Checking each statement on its own is not enough: two statements can each leave the device
  trusted and together leave it with no live chain (#3971's item 2).
- **How a recovery method writes (option B, Iain, 2026-12-03, #4066).** A recovery method writes
  the same way, with authority until a retirement, except that a passkey leaves out every
  statement that gives its own key a device role: every standing endorsement of that key, and
  everything that saw one, as a revoked device's write leaves out its revoker. Otherwise a thief
  holding a trusted device could endorse the passkey's key before its first reveal, every reveal
  after that would be refused, and recovery would be dead. A passkey nothing has revealed yet
  writes as the recovery method it signs as, never as the device its key may also be. A P-256
  method has no key behind it and writes all it holds. **The accepted cost:** when the owner
  endorses a key as a device and then signs with that key's passkey, the reveal wins and the key
  is never a device again. If that device was answering a theft, its revocation of the thief still
  counts (P4) but stops killing what it did not see, so P3 and P10 hold only for an owner that never endorses a key it committed as a
  passkey.
- **The guard: no honest writer endorses a committed passkey's key (Iain, 2026-12-03 on #4066;
  where the rpId comes from, 2026-12-04 on #4105).** Endorsing a key, as a device or as a recovery
  method, is refused when the persona commits a passkey over that key, so an honest app never pays
  the cost above. A passkey's commitment covers its rpId, and the key alone does not open it, so the
  writer tries every rpId it knows: those in this device's local recovery index, where the device
  that recorded the passkey keeps it (checked against the commitment when recorded, since the
  device holds the salt), and the rpId of every passkey signature in the graph, whether that
  statement counts or not. A passkey whose reveal was refused still proves whose key it is. The
  persona store's writer reads its own graph and index, so no caller can hand the guard the wrong
  one. This is local storage only, with no wire or statement change, and it has three limits. It
  guards only a device that holds the record or has seen an rpId: a device that never recorded the
  passkey, before any passkey under that rpId signs, endorses its key unrefused. The record can
  arrive after the endorsement it would have refused, here or on another device, and nothing
  checks a signed endorsement again. And a graph from a peer that bypassed the guard is judged by
  the rules alone, where the reveal still wins. In the theft above, the owner's device that answers
  a stolen T is then no device once its passkey reveals, so T stays trusted. Option B accepts that
  limitation; `PersonaRevealRulesTest` pins it, and a rule change that closes it updates this
  paragraph.
- **A device that cuts its own chain (#4010 ruling D).** Ruling A stands as written. A device that
  revokes a key on its own chain, the first key included, and keeps nothing cuts that chain. If a
  recovery method then re-endorses that ancestor, the device is valid again in the whole set, but
  it still cannot sign: its starting point has no authority, so it signs from that alone. It needs
  a fresh endorsement of its own first. **Client rule: a revocation always keeps the writer's own
  chain.** The writer refuses to sign a revocation that would leave its own key without a chain.
  When it revokes the first key, `keep` names the key its own chain passes through. Task 2.3's
  writer enforces this. The model checker still generates the self-cut shape and counts it as an
  intended reason a device cannot sign (*cut itself, an ancestor re-endorsed*), so the cause
  stays pinned rather than constrained away.
- **Equivocation is reported, never judged (Decided 28).** Two device-signed statements with one
  persona id and one dot but different layouts, or a `prev` that does not name the signer's
  statement at `seq - 1`, are kept together as evidence and reported. A statement at `seq` 2 or
  later with no `prev` is reported too, and is not held, since nothing could ever complete it. Each
  fork stands or falls in its own context like any other statement.

**Properties the model checker proves** (each phrased so a failure prints the graph that broke it).
P3, P4, P5 and P10 are stated as #3971's evidence restated them for the six rules.

- **P1, order:** `valid(X)` depends only on `X`. Checked through the real `merge`, by arrival
  order, and by uniqueness of the result; permuting an input the engine sorts proves nothing.
- **P2, ordinary devices:** no statement signed by an ordinary key changes `valid(X)`.
- **P3, never kept:** once the owner's devices have revoked every stolen key, no adversary key is
  valid, unless an owner key still standing endorsed it afresh after the owner's revocations: the
  owner trusted the thief again. The owner may lose the persona; the thief never keeps it.
- **P4, standing is permanent:** a statement that stands in `X` stands in every superset of `X`,
  and an endorsement killed in `X` is killed in every superset.
- **P5, recovery:** with a recovery method in the inception, recovery can always establish a live
  owner key. In any `X` where the persona is not retired, that method, signing each statement from
  its honest write (*How a recovery method writes*), can revoke every valid adversary key and endorse a fresh key, and the fresh
  key is then trusted and no adversary key is valid. (The key recovery endorsed earlier need not
  survive: a thief device it was revoking can revoke that key concurrently, and the thief device
  was trusted where it signed.)
- **P5, survival:** a key recovery established stays. When an inception recovery method has itself
  revoked every stolen key and then endorses an owner key `N` from a context where no adversary key
  is valid, and that endorsement counts, `N` stays trusted in every superset the owner has not
  revoked `N` or retired in, whatever an adversary signs: a revocation of `N` by a thief whose
  context never saw `N` included (#3971 K3).
- **P8, retirement:** once a retirement stands, `valid(X)` is empty in every superset. With a
  recovery method in the inception, no device-signed retirement stands.
- **P9, equivocation:** a fork never changes the verdict on any other key's validity by being a fork,
  and every fork and broken chain in `X` is reported.
- **P10, the owner answers:** for every `X` with a valid adversary key, some owner key with
  authority (a standing owner device, or a recovery method the inception commits) can add
  revocations, each signed from its authority context, that leave no adversary key valid.
- **P11, liveness:** on sequential honest runs (no adversary keys), `valid(X)` equals what an
  independently written reference computes, with recovery methods left out (#3971 B, C), so a
  rule set that answers "nobody" cannot pass.
- **P12, signer-blindness:** the verdict reads layouts only. Through the real merge, a copy of any
  statement co-signed by any key, a stranger's included, arriving first or replacing the original,
  leaves the verdict what it is on the layouts alone; every replica stores the same bytes whatever
  the order of arrival; and the stored form of each statement holds one signature.

**A known limit (#3971 ruling C).** A revoked thief that writes as if it never saw its revocation
can revoke the first key, or retire a persona that has no recovery method, and leave no valid key.
The thief never holds the persona (P3 holds); the owner loses it. v1 accepts this. Witnesses
(phase 4) are the defence, since a receipt shows the thief's statement came late.

P6 and P7 are about amendments and witnesses, which v1 refuses; they are in § Phase 4.

**Unknown devices (Decided 4):** every endorsement, and every fork (Decided 28), reaches all of the
persona's devices as the graph syncs (phase 2). A device seeing one it did not make tells the app,
which says "*a new device was added to <persona>*" or "*something odd happened on <device>*" in its
own words.

**Size.** A revoked key can sign many revocations of junk keys it endorsed earlier. What a member
presents is therefore a **minimal proof** (its own path, a retirement that counts, and for each key
on that path or that the host has seen which the graph holds invalid, the **cheapest reason** it is
invalid) plus prioritised news, never "every revocation". A reason breaks each endorsement of the
key, by a revocation that kills or cuts it or by showing its signer carries nothing, whichever adds
fewer bytes; a junk key is invalid through its revoked endorser, so a thief's chain behind its own
junk revocations never rides (#4047). **Accepted for phase 1 (#4068):** a key invalid only through
a thief's revocation brings the thief's chain, and a revoked thief can manufacture that, so for
now the thief chooses that proof's size. Nothing is chunked (Decided 32): news gets 16 KiB and the
rest is dropped, and a host refuses a minimal proof over 256 KiB.

### Phase 4: amendments, witnesses, and the rule that waits for them

Phase 4 gives the refused statements meaning. These were settled or proposed for the ten-rule
candidate and move here unchanged in intent, to be re-derived over the six rules with their own
model-checker gate (#3971 S2):

- **Amendments stand or fall with their signers** (the ten-rule set's rule 6). Every key valid in
  the amendment's context co-signs it; only a recovery method removes a recovery commitment; an
  amendment falls when one of its signers is revoked. Its riders:
  - *Q3:* a retirement by a recovery method an amendment added is final only once its signer's
    authority stands in the full graph.
  - *Q4's widening:* any authorised owner key's revocation of an amendment's signer voids the
    amendment, not only one in its context.
  - *Q6.1 (N5):* a recovery method signs from its honest write, which for a passkey leaves out
    its own key's device role (*How a recovery method writes*). The six rules' honest write
    already covers this for inception recovery methods.
  - *Q6.2:* "its signers" means the required signers, so an extra co-signature cannot strip a
    recovery method.
  - *Ruling D:* amendments are outside P11, and rest on their own properties and fixtures.
  - *Abandon:* spends the dot of an amendment that never gathered its signatures, and voids only an
    amendment that does not stand in the abandon's context.
  - The plan's task 2.4, signature collection for amendments.
  No rule 6 tried so far was both safe and usable: the wide form voids honest amendments, and the
  race-only form lets a thief's recovery method stand (#3971 S2).
- **Witness order** (the ten-rule set's rule 8), receipts and the grace window. v1 lists no
  witnesses (#3971 S3); the inception's reserved field can carry them later. Rule 8 is not
  monotone, and a witness cannot tell a late owner from a late forger (#3971 Q1).
- **P6, late recovery (Decided 29):** a recovery method added by a standing amendment satisfies P5
  against any key stolen after the amendment, and P3 against one stolen before it.
- **P7, witness:** with a witness, a statement by `T` receipted more than the grace window after a
  receipted revocation of `T` changes nothing.
- **P8 restated (Q3):** once a retirement stands and its signer's authority stands in the full
  graph, `valid(X)` is empty in every superset.
- **More than one signer.** Amendments are the only kind with more than one signer, and phase 4
  designs their signer rule with its own checker gate. A debt it inherits (ruling B): an
  amendment's standing grows with its signer set after other statements cite its hash, which the
  one-stored-form rule for every other kind forbids. Phase 4 designs around it.

## Rooms

The handshake requirements marked F1–F6 below were found by the ProVerif model of this exchange,
`docs/superpowers/formal/admission-v2.pv`, and adopted on #3990. Its README gives each one's attack.

- **New statement versions.** The admission `Challenge` and proof are fixed-count signed layouts,
  so carrying a persona means `kuilt/challenge` v2 and `kuilt/admit-proof` v2, plus
  `ProtocolVersion` + 1. Every field below is **inside** the signed bytes, never beside the
  signature:
  - **Challenge v2** signs the host's persona id (F2), and the target room from the joiner's `Hello`
    (F4) only when it equals the host's room key, else `null` (#4086). An id riding beside the
    signature lets the network swap the host's persona with no key stolen.
  - **Proof v2** signs the joiner's persona id and the **host's** persona id too (F1). Without the
    host's, a thief holding the host's device key can show the joiner one host persona while the
    host admits it as another.
  - **The joiner compares the challenge's target with its own `Hello`'s** (F4) and refuses a
    challenge for another room. `Hello.targetRoom` travels unsigned, so today's host-side target
    check guards against accidents, not attackers.
- **What a joiner presents:** its `PersonaId` and the **minimal proof** of § Persona graph, *Size*:
  the inception, its own endorsement path, a retirement that counts, and the cheapest reason each
  invalid key on that path or that the host has seen is invalid, closed under contexts, plus
  prioritised news. It rides as a list of statement wires beside the signed Proof v2, never inside
  it, under Decided 32's budget, ceiling and trust rule.
- **The host proves its persona without amplifying.** The `Challenge` carries only the host's
  `PersonaId` and persona device key. The host's graph part goes in the `Welcome`, after the
  joiner's proof has verified, so an unauthenticated `Hello` never gets a graph back. The joiner
  checks it there, under the same budget, ceiling and trust rule (Decided 32), and the `Welcome`
  carries the host's persona to every member.
- **The host signs the `Welcome`** (F3), with the key that signed the challenge, over the room, both
  persona device keys, both personas and both nonces. The joiner refuses a `Welcome` that key did
  not sign. Today's `Welcome` is unsigned and answers a nonce the `Hello` sends in the clear, and the
  host's graph part is public, so without the signature anyone who can forge a frame could Welcome
  the joiner with the host's real graph, and the joiner's check would pass for a host that never
  admitted it. A v1 exchange keeps today's unsigned `Welcome` until the wire chain ends
  (Decided 30).
- **Revocation is checked when the host decides, never at the `Hello`** (F5). A revocation that
  arrives mid-handshake must still refuse the proof that follows, so the check reads the host's
  revocations under the deciding lock, as `SeamRoom` already does for device keys. A check made at
  the `Hello` and remembered would admit a thief whose key was revoked in between.
- **The host keeps what it learns, within limits.** It merges presented statements into a cache
  per persona, but only for personas it has admitted or issued passes to, so a flood of throwaway
  inceptions buys no space. A revocation or retirement for a cached persona is merged even from a
  joiner the host refuses. Three kinds of entry are never evicted. A **retirement tombstone** (the
  statement and its signer's path) replaces the rest of that persona's entry. A bee server deleting
  many boards grows by one tombstone each; that is stated, not hidden. A persona the host issued a
  **pass** to is kept while the pass may be presented: until the latest pass recorded for it has
  run out by the clock-skew allowance, on the clock the host judges passes by (#4159). A room
  issues every persona it admits a pass, so a pin that never lapsed would keep every persona a
  room ever admitted, and a pass with no expiry (terms of `Duration.INFINITE`) pins its persona
  forever. A persona holding a **standing revocation**, one that counts in its graph, or
  a standing **reveal** that kills an endorsement of its key (#4066), is kept for the cache's
  lifetime or until it retires (#4109, #4159): a device key does not expire and an open host asks
  for no pass, so an evicted revocation would let the revoked device back in on its stale
  statements. Under an open policy one member can mint persona after persona and revoke a device in
  each, retire each, or join each on terms that never expire, so every entry the bound can never
  evict counts against a **revocation cap** (default 1,024): a standing revocation or reveal, a
  tombstone, and a pass with no expiry, whatever else it holds (#4109, #4159). Retiring a revoked
  persona keeps it counted. Each time their number reaches the cap from below, the host logs one
  warning. Reaching it evicts nothing and refuses nothing: it is the host's
  alarm that the cache is growing past honest use. (A bee host serves exactly one board and ends
  with it, so for bee retirement is local: it must work offline, telling no host.) The host records
  each persona it issued a pass to with that pass's `notAfter`, the latest one per persona, since
  it keeps no grants (`RevocationList.kt:28`), so the pin has something to read and a restarted
  host still knows when each pin lapses.
- **One persona's entry has no size limit in phase 1** (#4038, ruled 2026-12-03: accepted). Only the
  statements still waiting for context are capped, at `PersonaGraph.MAX_HELD`. A refused presenter
  adds only revocations and retirements that stand, but an admitted one is merged in full, so a
  device admitted and later revoked can grow a never-evicted entry until the host hears of its
  revocation. Every later merge judges the grown graph again and rewrites the cache. That costs
  memory and time, not authority. Phase 4 adds the cap.
- **The persona's devices carry its news.** Each presents the persona's revocations and retirement
  on every admission. After a retirement, the owner's devices keep the tombstone instead of
  forgetting it, and the app gets a call that pushes it to every host the persona holds a pass from.
- **`Member`** gains `persona: PersonaId?` (null when joining as itself). `Member.key` is the persona
  device key: still how a room recognises a seat, still never unique (admission spec, Decided 30).
  An app recognises a *person* by `Member.persona`. **`AdmissionRequest`** gains `persona` too.
- **Grant v2, designed once.** Today issuer and subject are both `DidKey`s (`Grant.kt:50–51`) and
  `decode` refuses a parent (`Grant.kt:180`). v2 has a subject tagged key-or-persona, an issuer that
  is a key, or a persona plus the key that signed for it, and the parent slot phase 3 needs. It is
  one ABI break, not two.
- **A persona pass counts only while its signing key is valid now** (Fable review). A stolen phone
  could otherwise sign a backdated pass that outlives its revocation. Revoking a hosting device
  therefore voids the passes it signed. That is the safe direction, and phase 2 lets the surviving
  devices re-sign them.
- **A persona hosts (Decided 22).** `GrantTrust` trusts a pass whose issuer is the hosting device's
  persona, signed by a key valid for it now. The host's tables are keyed three ways. Its trust in
  passes (`GrantTrust`) is keyed by the host's persona when it hosts as one, and by its key
  otherwise. Departed-member records and revocation cutoffs are keyed by the member's persona when it
  was admitted as one, and by its key otherwise. A v12 member admitted as a persona keeps only a pass
  naming its key; the host remembers which persona it signed that key's pass as, so revoking the
  persona voids the key pass too, even when the device comes back claiming no persona. That memory is
  in-memory, so after a host restart such a pass is checked against the key's own cutoff.
  A joiner picks the passes it presents by the host persona the challenge claims, before anything
  proves the host holds that persona: the host's persona statements are checked only with the
  `Welcome`. Someone posing as the host therefore sees which of the persona's passes the joiner
  holds. That leaks metadata only. Every pass names the joiner as its subject, so none admits
  anyone else, and the joiner shows them to whoever it dials as that persona anyway.
  Pass expiry and revocation cutoffs then compare two devices' clocks, which the existing
  future-dating allowance (admission spec, Decided 24) must cover. The `RevocationList` reaches every
  device that hosts as the persona only once phase 2 syncs it, so until then a persona hosts from
  one device. (An earlier draft cited fireworks-compose#3862 here; f-c has one server, and #3862
  puts cross-device out of scope, so Decided 22 rests on bee and on hosting from either of your own
  devices.)
- **Hub links.** `DeviceProof` gains a v2 with the persona, and the hub's principal becomes the
  persona (`KtorDeviceProof.kt:70`). A browser cannot set headers on a WebSocket upgrade, so the
  proof rides in the query string, and a server's request line is small (Netty's default is
  4 KiB). The URL therefore carries only the persona id, the key, the pass and the nonce signature;
  the graph part goes in the first frame after the upgrade, or comes from the host's cache. The v2
  signature covers the subject, the persona id, the audience, the path and the nonce (F6). A
  signature over the nonce alone would let the network move a victim's key into a persona of its
  own and re-label the victim's hub link, since an endorsement carries no signature from the key it
  endorses. v1
  stays readable through the epic (Decided 30), since bee's board gate is built on it. `DeviceProofDialer` proves the persona
  device key, the keyed peer id is built from it (Decided 24), and each persona gets its own link.
- **`deviceId` and peer ids are derived, not passed** (Decided 16 and 24). The `deviceId` is the
  persona's `localDeviceId`. An explicit peer id from the caller always wins, and the derived one
  is exposed before any configuration needs it (bee's claims link sets its Raft learner id to its
  peer id). On a keyed hub link the key part comes from the persona and the label stays the
  caller's, so bee can keep dialling every weave under a fresh label, which its gossip dedup needs.
  Otherwise a peer id is **deterministic per (persona, room)**, derived from the
  persona device key and the room, so it survives a process restart (fireworks-compose re-attaches
  after a relaunch by peer id), and it is chosen through `weave` per room rather than by one loom
  per persona, so switching persona does not tear down a fabric's advertiser or hub link. Elections
  take an explicit priority input, since a key-derived id removes the lever apps use today to bias
  an election by peer id.
- **Choosing a persona.** A room factory takes `actAs: () -> ActAs` (`Device`, a stored persona,
  or an ephemeral one), read at each `join`, `host` and `electLobby`, the way the device-id
  provider is read today; it is required, never defaulted (admission spec, Decided 8). The election
  fixes the choice before it decides host or joiner. A room keeps the `ActAs` it was made with for
  every adopt, resume and readmit, so switching persona mid-game never readmits a seat as someone
  else.
- **Every member sees `Member.persona`**, not only the host's `AdmissionRequest`: an app merges a
  player's rows across rooms on `persona ?: key`, since a key's generation can change.

## Storage

- **Keys per persona and generation**, in every platform store and its conformance suite. The label
  is a **random local handle**, never derived from the `PersonaId`. The id is the hash of a
  statement the key must sign first, and an Android Keystore alias cannot be renamed. A
  `DurableStore` maps handles to persona ids, and holds the graphs and this device's personas.
  A handle the map no longer names is marked pending and reclaimed only after a check, never
  deleted on absence: an iOS reinstall keeps the Keychain and loses the files, and a degraded
  store can omit what it holds.
- **The chain head lives with the key.** Each key's last signed statement is kept in the key store
  beside the key, in one write, before the statement leaves the device. A restore from backup then
  rewinds key and head together or neither, and a crash between signing and keeping cannot strand a
  `prev` nobody holds. Two processes on one key (two tabs, two JVMs) can still fork; under
  Decided 28 that is an alert, and stores lock across processes where the platform allows.
- **Passes per persona.** `keeping` is keyed by issuer and scope (`DeviceKeyStore.kt:128`), so two
  personas' passes from one host would overwrite each other. It becomes keyed by issuer, scope and
  subject. `passesFrom` and the dialer's `subject == signer` filters (`SeamRoom.kt:3703`,
  `DeviceProofDialer.kt:100`) learn about persona subjects. A retirement prunes passes naming the
  retired persona. A persona host's passes are kept one per signing device (#3949), so the slots
  are bounded by every device of the persona that has hosted this one and whose pass has not run out,
  revoked ones included: the store cannot see the graph. A revoked device's pass that never expires
  keeps its slot for good; the host sets it aside, unchecked, before its signature-check cap.
- **A local recovery index**, on the person's devices only, records which recovery methods serve
  which personas, with each passkey's rpId. It is how kuilt answers "the recovery methods that
  served only this persona" (Decided 23) without a shared key appearing in any inception (Decided
  26), and the rpIds are what the writer's guard reads (*The guard*, § *Persona graph*).
- **Ephemeral personas (Decided 18)** use an in-memory key and graph, and are a distinct type, so
  pairing, endorsement, and passes the persona would issue or keep durably refuse them by type. An
  ephemeral joiner still receives and holds a host's pass in memory, since a room gives newcomers
  one. A browser persona needs a secure context, an ephemeral one included: a page served over plain
  HTTP has no `SubtleCrypto`, so it can make no persona, and a board on a LAN is served over HTTPS
  (#4205, which ruled out a software-key fallback). A page reload ends the persona: a reload is a new stranger. Two browser tabs each mint their own, so in a
  one-off room two tabs are two strangers, unlike a stored persona, which every tab of an origin
  shares.
- **Forgetting (#3863)** gains a per-persona form that drops the persona's keys and graph and
  publishes nothing, except that a retired persona keeps its tombstone. The whole-device `forget()`
  keeps today's contract (`DeviceKeyStore.kt:68`): it erases every persona key and head, the handle
  map, pending handles, graphs, the recovery index, persona passes and tombstones too, so after an
  account deletion nothing on the device names any persona. The conformance suite covers it. Between the
  two, a forget-every-persona form erases what the per-persona form erases for each persona, and every
  persona key no persona names, and keeps the device key and the passes key hosts gave the device.
- **The graph only grows.** A persona with a long life gathers revocations. The host's 256 KiB
  ceiling on a minimal proof (Decided 32) bounds what one admission can carry, so a compaction
  statement, signed by a recovery method or by every valid key, is reserved now and designed when a
  persona first nears the ceiling. The proof rides outside the signed `Layout`, so the 64 KiB field
  cap (`Layout.kt:30`) does not bind it.

## Crypto agility (#4089, #4088 item 3, #4094)

Decided 34 (Iain, 2026-12-03, #4102). The options each item rejects are in § Rejected.

**What a quantum computer changes.** Once a large enough one exists, anyone who knows a P-256
public key can sign as it. A persona's graph publishes every device key it ever endorsed, and the
first key sits in the inception, which can never change. So the question for the freeze is not how
to sign with ML-DSA today. It is which bytes written today must keep one meaning for years, and
whether a later algorithm can fit beside them.

**The principle: agility goes where bytes persist.** Persona statements persist: they are named by
the hash of their layout, a `PersonaId` is the hash of an inception, and a graph lasts as long as
the person does. The exchange formats do not persist: `Challenge`, `AdmissionProof`, `HostWelcome`
and `DeviceProof` live for one handshake, and `ProtocolVersion` already negotiates their versions:
that is how `Challenge`, `AdmissionProof` and `DeviceProof` got a version 2 beside version 1. A
`Grant` is kept, but a host can stop honouring a version of it at a cutover (A3). So a later algorithm reaches
these formats as a new version under a `ProtocolVersion` bump, as version 2 did. The statements get
the rule now.

No persona format has reached Maven Central yet: `v0.7.8` (2026-11-29) holds no `PersonaStatement`,
and every persona PR merged after it. So "keep v1 readable" binds only the formats already
released: version 1 of `Challenge`, `AdmissionProof`, `Grant` and `DeviceProof`. The snapshots
published since are a different matter: bee and fireworks-compose may run them (Decided 30), so a
change to an exchange format's bytes still takes a `ProtocolVersion` bump.

### A1. Keys in a statement: the first byte names the algorithm

Every key in a persona layout is today a 33-byte SEC 1 compressed point, written by
`StatementCodec.key` and read by `StatementCodec.keyOrNull`, which refuses any first byte other
than `0x02` or `0x03`. That first byte is already an algorithm tag, by accident. It becomes one on
purpose, with no byte of today's encoding changed.

- **Two kinds of key field.** A *reference* names a key and is always 33 bytes: the dot's key, each
  context entry's key, a revocation's revoked key and its `keep` list, and the signer in each
  signer-list entry. All of them sit at a fixed width inside a field, so the width never changes.
  An *introduction* carries a key whole, in a field of its own, whose `u16` length frames it: the
  inception's first key, an endorsement's endorsed key, a recovery-signed statement's signer (the
  reveal), and every sealing key.
- **The first byte of either is a tag**, from one registry shared with `:kuilt-seal`
  (`SealPublicKey`'s KDoc, #4090):

  | First byte | Meaning |
  |---|---|
  | `0x02`, `0x03` | P-256, compressed point, 33 bytes. Today's every key, as reference and as introduction. |
  | `0x04` | P-256, uncompressed, 65 bytes: a `SealPublicKey`. Never a persona signing key. |
  | `0x01` | Reserved: a digest reference, `0x01 ‖ SHA-256(the key's introduction bytes)`, for any key longer than 33 bytes. |
  | `0x00`, `0x06`, `0x07` | Never a tag: SEC 1 and X9.62 point forms no key starts with, and a zero-filled buffer. Malformed. |
  | anything else | Unassigned. A later algorithm takes one, with its own length. Refused today as an unknown algorithm. |

  A later hybrid key (P-256 plus ML-DSA-65) is introduced whole once, in its endorsement or
  inception, and referenced by digest everywhere else. A context entry then stays 73 bytes, rather
  than growing to 2,026 with the key inline, and a hybrid endorsement is 6,835 bytes rather than
  12,694 (computed below).
- **A signature counts only in a kind its signer's algorithm allows.** Today
  `PersonaStatement.proposerKind` (`StatementSignature.kt`) fixes a device-signed statement's
  proposer to `SignatureKind.P256`, and `HostWelcome.isSignedByHost` counts only a P-256 value. The
  rule generalises that: a hybrid key's statement stands only on a hybrid signature, so a P-256
  signature alone, which a quantum computer could forge, never stands for a hybrid key. The kind
  byte stays, since one P-256 key signs two ways (raw and WebAuthn).
- **A commitment covers the key's introduction bytes.** `Commitment.of` hashes
  `point(33) ‖ u16 rpId length ‖ rpId ‖ salt`; read as "the key's introduction bytes", it is
  byte-identical for P-256 and covers any later key without a new rule.

**What the freeze needs, and nothing more:** the rule written down (this section, then the
`PersonaStatementCodec` KDoc), and today's decoders telling the two refusals apart. Today
`PersonaStatement.decode` answers `null` for both, and so does an unknown signature kind byte
(`PersonaStatementCodec.kindOrNull`). So an internal decode result carries a typed reason,
`Malformed` or `UnsupportedAlgorithm`, behind the unchanged public `decode`. An unknown key tag, an
unknown kind byte, or a reserved `0x01` reference is `UnsupportedAlgorithm`. A host that refuses a
joiner's proof for that reason answers with a new `RejectCode.UnsupportedAlgorithm`. An older peer
decodes an id it does not know as `RejectCode.Unknown` (`RejectCode.fromId`), so adding the code
breaks nobody. A build shipped without this can only say "malformed" to a persona that holds a
newer key, and that build is the one that will meet such personas.

- **Enforcer.** Golden vectors in `commonTest` that decode a statement with each unassigned lead
  byte in each key field, an unknown kind byte, and a `0x01` reference, and assert the typed
  reason. A codec test is the strongest tier here: the rule is about bytes, and a type cannot
  forbid a byte value.
- **Size and slice.** About 150–250 lines with tests, almost all in `:kuilt-identity`, in slice 1.4
  (#4104), before the freeze and with no `ProtocolVersion` change. The `RejectCode` half is a wire
  change, so it rides 5.5's bump (#3949).

### A2. The persona's sealing key (#4088 item 3)

`Inception` and `Endorsement` carry `PersonaSealingKey`, a bare 33-byte compressed point
(`PersonaSealingKey.kt`). **The premise of #4088 item 3, "a persona minted today would be P-256-only
for life", does not hold.** The sealing key belongs to a persona *device key*, not to the persona.
An endorsement brings each new key's own sealing key, and a device moves to a new sealing key the
way it moves to a new signing key: a new generation (§ Model), endorsed, with the old key revoked.
The first key is replaced the same way, by rule 5's revocation with `keep`. A persona minted today
can therefore move to hybrid sealing keys without changing its inception. It waits for phase 5,
which seals to "the sealing keys of the persona's valid devices".

The sealing-key field is an introduction under A1, in the shared registry, so `0x02`/`0x03`
already means compressed P-256 there: no byte changes. `PersonaSealingKey` refuses another lead
byte with the typed reason. When phase 5 seals to one, `SealPublicKey.decode` must first learn to
read the compressed P-256 form, which #4090 already reserves for exactly that. Size: inside slice
1.4 (#4104).

### A3. The exchange formats keep their trailing signature

`Challenge`, `AdmissionProof`, `Grant` and `DeviceProof` each end in a fixed 64-byte signature,
which `Layout.split` cuts off the end; `HostWelcome` already uses the signer-list form, whose value
is framed. **No change before the freeze.** A post-quantum version of each is a new
layout version, chosen by a `ProtocolVersion` bump, exactly as version 2 was added beside version 1
in 5.2. Changing version 2 now would itself need a bump, because snapshot builds at protocol 11 and
12 already speak it (Decided 30), and it would buy nothing that the later bump does not.

Three consequences to record:
- **A P-256 pass stops being evidence once a large quantum computer exists.** The build that adds
  post-quantum passes must stop honouring P-256 ones (`Grant` versions 1 and 2) at a cutover.
- **A post-quantum `DeviceProof` cannot ride in the URL.** An ML-DSA-65 signature is 3,309 bytes,
  4,412 characters in base64, against Netty's 4,096-byte initial line (§ Rooms, *Hub links*). Its
  version moves the proof to the first frame after the upgrade, where the graph part already goes.
- **A Hello carrying a post-quantum key is dropped by today's builds, not refused.**
  `AdmitMessage.decode` returns `null` when CBOR decoding throws, and `DidKey`'s `init` throws on
  any multicodec but `p256-pub`. So a new joiner meets an old host's silence, and its admission
  timeout ends the wait. This is accepted. Making `DidKey` read other algorithms is a public API
  change across every `compressedPoint()` caller, which a pre-1.0 minor release can make when
  post-quantum keys arrive, and the old host could only answer "upgrade" anyway.

### A4. Size budgets: keep them in bytes

Computed from the layouts (`Layout`, `PersonaStatementCodec`, `Inception`, `Endorsement`,
`Revocation`), with FIPS 204's ML-DSA-65 (public key 1,952 bytes, signature 3,309) and FIPS 203's
ML-KEM-768 (public key 1,184) for a hybrid sealing key, under A1's references. The P-256 column
reproduces `PersonaProofSizeTest`'s measurements (260 and 1,812 exactly; 37,949 against the
measured 37,986 for the churn shape, where real contexts vary):

| | P-256 | ML-DSA-65 | Hybrid (P-256 + ML-DSA-65) |
|---|---|---|---|
| Inception, no recovery method | 260 B | 6,577 B | 6,707 B |
| Endorsement at seq 2, one context entry | 388 B | 6,705 B | 6,835 B |
| Revocation at seq 2, one context entry | 351 B | 3,596 B | 3,660 B |
| Minimal proof, 5 devices in a star | 1,812 B | 33,397 B | 34,047 B |
| Minimal proof, owner adds and revokes 50 (103 statements) | 37,949 B | 531,928 B | 541,952 B |
| News budget (16 KiB) holds | 42 endorsements | 2 | 2 |
| Ceiling (256 KiB) holds, after the inception | 674 endorsements | 38 | 37 |

**Both budgets stay in bytes, and neither changes now.** They bound a host's memory and
frame size, and they are internal constants (`KeyAdmission.MAX_PERSONA_PROOF_BYTES`,
`KeyAdmission.PERSONA_PROOF_BUDGET_BYTES`, in an `internal object`), so a later build can retune
them without an ABI change. Hybrid costs 2% more than ML-DSA-65 alone. A post-quantum persona's
minimal proof is its inception plus its path, 6.7 KB plus 6.8 KB per hop. News carries two
statements, which is enough for a revocation or two, since news really travels by phase 2's sync.
The ceiling holds about 24 endorse-and-revoke pairs, so a long-lived post-quantum persona needs the
reserved compaction statement (§ Storage) far sooner than a P-256 one. #4084's cost moves the other
way: 674 statements in a ceiling become 37, and the rules engine's O(n²) down-closure shrinks with
them, while each statement takes one ML-DSA verification.

### A5. Naming a post-quantum key

`did:key` names a key by multicodec. The multicodec table (checked 2026-12-03) lists `mldsa-65-pub`
as `0x1211`, with `mldsa-44-pub` `0x1210` and `mldsa-87-pub` `0x1212`, all at status *draft*, and
the private-key seed form `mldsa-65-priv-seed` as `0x131b`. It lists no composite or hybrid key.
An ML-DSA-65 `did:key` is about 2,680 characters.

**The string name is decided when post-quantum keys arrive; the freeze does not depend on it.**
Layouts name keys by A1's bytes, never by a `did:key` string. A pure ML-DSA-65 key would take
`0x1211`. A hybrid key has no registered name, and the ruling forbids asking upstream for one
today. **Open:** a kuilt-local name for a hybrid key, or a registered composite code later.

### A6. Key stores

| Store | Holds ML-DSA in hardware or non-extractable? |
|---|---|
| Android Keystore | Not that we know of. *To verify.* |
| Apple (CryptoKit, Secure Enclave) | ML-DSA in CryptoKit on the OS 26 releases, per #4089. *To verify*, and whether the Secure Enclave holds it. |
| Browser (WebCrypto) | No: a WICG draft, a Chromium experiment and an Edge origin trial only (#4089). |
| JVM | JDK 24+ has ML-DSA (JEP 497). A software key either way. |
| Library | cryptography-kotlin 0.6.0 has no ML-DSA (#4089). |

**Device keys go hybrid, with the halves kept apart.** The P-256 half stays where it lives
today: hardware-bound or non-extractable. The ML-DSA half is a 32-byte seed, kept by the same
store and wrapped at rest by a key the platform keeps non-extractable (Android Keystore AES,
WebCrypto AES-GCM, a this-device-only Keychain item). Before a quantum computer exists, stealing
the software seed forges nothing, because the P-256 half is still needed. After one exists, the
seed is the only barrier, so malware that reads process memory can forge. That residual is
accepted. The key, both halves and its chain head are written together, as § Storage already
requires of a key and its head.

### A7. Passkeys and recovery methods (residual)

WebAuthn passkeys are P-256, and kuilt cannot change that (Decided 9, 31). A recovery commitment
is `SHA-256` of the key, its rpId and the salt, so a recovery key that has never signed is hidden
behind a hash preimage, where a quantum computer's best known attack (Grover's) still costs about
2^128 work. **Recorded residual:** after a recovery method's first signature reveals it, a quantum
attacker can sign as it. Recovery methods outrank devices, and nothing revokes one (rule 2), so P5
read from the attacker's side applies: that attacker can *keep* a persona whose P-256 or passkey
recovery method was ever used. (Not model-checked: `personas.als` gives the attacker no inception
recovery method, by its adversary fact.) It is the quantum form of the compromised recovery method
in § Persona graph, *What refusing amendments costs*: until phase 4's amendments, nothing removes
it, and the remedy is the same, a new persona. A recovery code is the seed of a key (§ Phases 2, 4 and 5), so a later build can derive a
hybrid key from it, but only for personas that commit to that hybrid key.

### A8. The formal models

- **ProVerif** (`admission-v2.pv`). Signatures are one abstract scheme: `sign`, `verify`, and
  `altpk`, which models ECDSA's weak key binding (a second key that verifies a given signature).
  Nothing in it is P-256 in particular, and the model is conservative for ML-DSA. It does not
  change for the freeze. When a second algorithm exists, the confusion between kinds is the
  codec's rule (A1), checked by golden vectors rather than by the model.
- **Alloy** (`personas.als`). Keys are abstract, so the rules assume no algorithm. **The adversary
  does:** `fact adversary` (`personas.als:222–225`) holds `no Inception.(first + incRec) & Adv` in
  every command, so neither the first key nor an inception recovery method is ever the thief's. A
  quantum computer breaks exactly that assumption for every P-256 persona.

  **Run on 2026-12-03** (`formal/personas-crqc.als.txt`: the fact relaxed to let the first key in,
  five commands, Alloy 6.2.0, 6 statements). The attacker holds the first key and every device but
  the owner's hybrid key `h`. The owner endorsed `h` from the first key, and `h` then revoked the
  first key, keeping `h`. Every other statement is the attacker's, with any context.

  | Command | Verdict | Meaning |
  |---|---|---|
  | `CRQC_neverKept` | UNSAT | No attacker key is ever valid: never kept. |
  | `CRQC_ownerHolds` | SAT | Not vacuous: `h` can survive the attacker's statements. |
  | `CRQC_destroyed` | SAT | With no recovery method, a retirement signed by the first key from the inception's context destroys the persona: ruling C's known limit, open now to anyone. |
  | `CRQC_rec_neverKept` | UNSAT | Never kept with an unused inception recovery method either. |
  | `CRQC_rec_retired` | UNSAT | With one, no retirement stands (P8). |

  So within this bound the six rules hold against a quantum attacker. Its added power is to destroy
  a persona that has no recovery method, which a thief holding a trusted key can do already. The
  migration of a P-256 persona is: endorse hybrid keys, revoke the first key keeping the hybrid
  chain, then revoke every P-256 device. An unused recovery method in the inception, or a witness
  (phase 4), keeps the persona from being destroyed as well. The relaxed fact changes what every
  other command means, so the run stays outside the gated model and its CI job.

### A9. What the signed `Welcome` covers (#4094)

`HostWelcome` (`HostWelcome.kt`) signs the room, both keys, both personas and both nonces. The
direct `AdmitMessage.Welcome` also carries `membership`, `returnKind`, `previousPeerId` and `grant`
outside it. Someone on the path can rewrite `membership` to flip the joiner between resumed and
readmitted, and the joiner then keeps a false membership id.

*Protocol 20 replaced `membership` with a numbered admission, in `HostWelcome` version 3
([`host-statements.md`](../../architecture/host-statements.md)).*

**`HostWelcome` version 2 signs them,** in 5.5 (#3949), which already bumps
`ProtocolVersion` to 13. The host signs version 2 for a joiner that declared 13 or later and
version 1 for one that declared 12, until 10.1 drops both older versions. After version 1's seven
fields:

```
Layout tag "kuilt/welcome", version 2, eleven fields in this order:
  room id ‖ host key ‖ joiner key ‖ host persona ‖ joiner persona ‖ joiner nonce ‖ host nonce ‖
  membership (UTF-8; empty when the Welcome names none) ‖
  return kind (empty for an ordinary admission; one byte otherwise: Restored = 0x01,
    Returning = 0x02) ‖
  previous peer id (empty, or 0x01 then UTF-8, as StatementCodec.optionalText writes it) ‖
  grant digest (empty when no grant rides; else SHA-256 of the grant's wire, 32 bytes)
then the signer list, as in version 1.
```

- **The grant is signed by its digest, not its bytes.** A grant verifies on its own, but nothing
  ties it to this exchange: someone on the path can remove it, or put in another grant the same host
  gave the same subject, which is older or shorter-lived. The digest pins which grant this exchange
  gave, or that it gave none, for 32 bytes.
- **The joiner refuses a version-2 `Welcome` whose outer fields differ from the signed ones,** and
  reads them only from the signed layout.
- **Enforcer.** A `commonTest` reads `AdmitMessage.Welcome.serializer().descriptor`'s element names
  and asserts they equal the fields `HostWelcome` signs, plus a listed set that stay unsigned on
  purpose, each with its reason. A new `Welcome` field then fails the build until someone decides.
  It runs on every target, and it is stronger than a text scan, since it reads the serializer the
  wire uses. Signed already, under other names: `roomId`, `key` (the joiner key), `persona` (the
  joiner persona) and `answers` (the joiner nonce). The 5.5 worker writes the reason for each field
  left unsigned (`assignedPeerId`, `displayName`, `sessionId`, `deviceId`, `hostWelcome`,
  `hostPersonaStatements`), or signs it.
- **The model.** `welcomeSigned` in `admission-v2.pv` gains the membership and the grant digest.
  It is one edit and a short run, and a query that a rewritten membership is refused.
- **Size.** About 150–250 lines plus tests in `:kuilt-identity` and `:kuilt-session`, inside 5.5.

### Summary of what lands before the freeze

| Change | Bytes changed today | Slice | Size |
|---|---|---|---|
| A1: lead-byte key rule, typed `UnsupportedAlgorithm` decode reason, `0x01` reserved | none | 1.4 (#4104), no `ProtocolVersion` | ~150–250 lines with tests |
| A1: `RejectCode.UnsupportedAlgorithm` | one new reject id | 5.5 (#3949) | small |
| A2: sealing-key field under A1's rule | none | inside 1.4 (#4104) | — |
| A9: `HostWelcome` version 2 | new version beside version 1 | 5.5 (#3949) | ~150–250 lines with tests |
| A3, A4, A5, A7: nothing | — | — | — |
| A8: the Alloy run | — | done here (`formal/personas-crqc.als.txt`) | — |
| A9's ProVerif edit (`welcomeSigned` gains membership and grant digest) | — | 5.5 | one short run |

## Phases 2, 4 and 5: shape only

These constrain phase 1; each gets its own design pass before building. Phase 3 has had its
pass, and is its own section below.

- **2. Pairing.** A device that is already yours shows a QR code holding a one-time 128-bit secret
  and a way to reach it (a kuilt `Tag`). The new device dials, both sides derive the channel key from
  ECDH plus the secret, and the old device endorses the new device's freshly made persona device
  keys, one per persona the person chooses to bring. The person's devices then share a private room
  among themselves that replicates the persona graphs, the hosting `RevocationList`s, passes, and
  the delegations the person issued with its published revocation list (§ Phase 3).
  The graph's replicated form is a grow-only map keyed by layout hash, treated as an untrusted
  mailbox from which each device derives its verified graph: `Quilter` applies deltas synchronously
  with no hook to verify a signature, trusts a delta's sender field, and carries no chunking, so a
  lying device can still add garbage, grow the state past one frame, or delay an honest delta,
  though never delete or alter a signed statement. Phase 2's design settles a validating front or
  the mailbox. The server path relays the same exchange and sees only sealed
  bytes. Endorsements across personas made in one pairing must not share anything a room can
  compare: no timestamps (Decided 25), and dots and contexts from each persona's own graph.
  `Quilter` assumes honest replicas, and a stolen device is not one: every statement is checked on
  arrival, and phase 2 tests a lying replica (equivocating, skipping a `seq`, claiming a context it
  does not hold) explicitly.
- **3. Delegation and agents.** Designed in full in § Phase 3, below.
- **4. Recovery methods and witnesses.** A recovery method or a witness is committed in the
  inception, or added (or removed) by an amendment that every valid key signs (Decided 21) or a
  recovery method signs. A WebAuthn credential is per persona, so a scoped persona per board means a
  passkey per board; that is why Decided 23's clean-up matters. A witness signs a receipt for each statement it is shown, with its own sequence
  number; a bee host or a fireworks-compose server is the natural witness, and kuilt ships the
  receipt check, not a witness service. A **recovery code** is the seed of a P-256 key, so
  writing it down is writing down a private key and any room can check its signature offline.
  **WebAuthn** signs over `authenticatorData ‖ SHA-256(clientDataJSON)`, so its statement wraps
  that shape, and it too verifies offline. Server-bound methods (TOTP, OAuth/OIDC, SPIFFE, Yubico
  OTP) are a server that holds a recovery key and signs when its own check passes; kuilt defines the
  interface and ships none of them. Phase 4 also caps how many judged statements a host keeps per
  persona, keeping those a verdict depends on (#4038, § Rooms).
- **5. Identity card and private store.** The card is a statement signed by a persona device key,
  presented on admission or on an app channel. The private store is a CRDT document per persona,
  replicated in the person's private device room (phase 2) and sealed with `:kuilt-seal` to the
  sealing keys of the persona's valid devices, so it never leaves the person's devices readable.
  A delegation (§ Phase 3) is signed in a persona's name, so a verifier of one must also hear that
  persona's retirement.

## Phase 3: delegation and agent personas

Epic #4195; the design pass is #4241, and its rulings are Decided 35–38. Calls marked *my call*
were made in this pass and have not been ruled on.

**The story.** Iain brings his Claude to a shared board. The Claude has a persona of its own, so the
board sees a separate face. Iain's persona signs a **delegation** naming that persona once, and from
then on anyone holding the delegation can tell that the Claude is *Iain's agent*, and what it may do
for him (Decided 35). When Iain is done with it, he revokes it, and every verifier that hears him
stops honouring it. kuilt checks the signatures, the person's standing and the cut-off. The app
decides what each scope lets the agent do (Decided 37).

### The delegation's wire form

A delegation is a `kuilt/grant` version 2 layout (`Grant.kt`), the seven fields phase 1 froze, with
no new field and no new version. It is a distinct Kotlin type, `Delegation`, never a `Grant`.

| Field | A delegation holds |
|---|---|
| issuer | `GrantAuthority.Persona`'s encoding: `0x02`, the signing key's point, the **person** persona's inception hash. A key issuer (`0x01`) is refused: only a persona delegates (Decided 5). |
| subject | `GrantSubject.Persona`'s encoding: `0x02`, the **agent** persona's inception hash. A key subject (`0x01`) is refused, and so is a subject equal to the issuer's persona. |
| scope | A new arm, `0x03`, then the scopes: each a `u8` length and 1 to 255 bytes of UTF-8, sorted by their bytes, no two alike, at most 64. |
| issuedAt | As in a pass. |
| notAfter | As in a pass. `Grant.NO_EXPIRY` only under Decided 38 (*The cut-off*). |
| id | 16 random bytes, as in a pass. |
| parent | Empty for every delegation phase 3 honours. A pass may hold `0x02` here, the delegation it was given on (*Carrying a delegation into a room*); `Delegation.decode` refuses that arm. The one other form it may hold is `0x01` then the 32-byte SHA-256 of the parent's signed layout (*Room for a coordinator*). |

The scope field tells the two apart, and it is inside the signed layout. `Grant.decode` already
refuses arm `0x03`, since its `scopeOf` knows only `0x01` and `0x02`, and `Delegation.decode`
refuses those two. So a delegation never decodes as a pass, and a pass never decodes as a
delegation, in this build or any build before it. A golden vector pins each direction. A separate
Kotlin type, rather than a new `GrantScope` arm, keeps a delegation out of every place a pass goes
(`GrantTrust`, `DeviceKeyStore.keeping`, `passesFrom`, the dialers) by the compiler, rather than by
a check at each of them (*my call*).

**Scopes are strings, and opaque.** kuilt compares them and never reads them (Decided 37). They are
UTF-8 rather than raw bytes because every app's scopes are names (`board:write`), and the reserved
prefix below is a string prefix. `DelegatedScope`'s public constructor refuses any value that
starts with `kuilt/`. That namespace is kuilt's, and only kuilt's own API mints a scope in it.
**A reserved scope only ever grants; it never restricts.** That is a permanent promise of the
format, so a build that meets a reserved scope it does not know can ignore it: it then honours less
than the delegation allows, never more. `Delegation.scopes` returns the app's scopes alone.

**Signer.** Any key valid for the person persona now, trusted or ordinary (*my call*). This reads
Decided 19 as drawing its line between two kinds of signature, and it needs no amendment on that
reading. Endorsing and revoking are statements that **change the persona's graph**, so they take
a trusted key (rule 2). Everything else a device signs in the persona's name is an **act the graph
judges**: a room proof, and a persona pass, which any valid key of a hosting device signs (§ Rooms,
Decided 22). A delegation, and the published list under *The cut-off*, are acts of the second
kind. Neither enters the graph, neither changes whether any key is valid, and each counts only
while its signer is valid now, as a persona pass does. So a stolen ordinary device still "can do
nothing to the persona": its delegations lend the agent only what the device could already do in
the person's name, and they die with the device's revocation wherever that is heard. Revoking a
device therefore cuts every delegation it signed, and the person's other devices re-sign the ones
they mean to keep. If Decided 19's "can only act in rooms" is meant narrowly, the change is one
line: verdict 3 asks for a trusted key, and an ordinary device (often the phone the person is
holding) can no longer delegate.

**Crypto agility.** A delegation is an exchange format, a `Grant` layout, so § Crypto agility A3
governs it: a trailing 64-byte signature, and a post-quantum delegation is a new layout version at
the cutover that ends P-256 passes. A1 does not reach it: A1's typed `UnsupportedAlgorithm` reason
comes from `PersonaStatementCodec`'s readers, which only persona statements use. `Delegation.decode`
reads its key field as `Grant.decode` does, through `StatementCodec.keyOrNull`, which answers
`null` for any lead byte but `0x02` or `0x03` and gives no reason. So a delegation signed by a key
this build cannot read decodes to `null`, like any malformed one. That is enough, because the key
inside a delegation never outlives its layout version: a new algorithm arrives with a new version,
which this build refuses as a whole.

### What a verifier checks

A **verifier** is whoever is shown a delegation: a host admitting the agent, a hub, or an app's
own channel (bee's Claude token). `DelegationTrust` does the check. It sits beside `GrantTrust`
rather than inside it, because `GrantTrust` trusts only passes its own host issued, and anyone may
be shown a delegation. It reads the verifier's own `PersonaCache` and the revocation lists the
verifier has heard (*The cut-off*). Its call takes a `GrantPresenter` that proved its key in this
exchange, the statements presented for each persona (below), and **the scopes the action asks for,
as a required parameter**, so no caller can skip the scope check.

**Judging both personas.** Each persona is judged as `KeyAdmission.judgeClaim` and
`DeviceProofGate.judgePersona` judge a joiner's: start from the cache's graph of that persona, or,
when the cache holds none, from the graph the presented inception builds, and merge the presented
statements on top. Only that judged graph answers the checks below. So a first presentation, where
the verifier has never met either persona, is judged on what came with it, and a revocation or a
tombstone the cache already holds still counts when the presenter leaves it out. The judged graphs
are dropped after the call; nothing presented is cached by judging it.

It answers with the first check that fails, in this order:

1. **`Redelegated`**: the parent is not empty (Decided 36). Only a delegation carries scopes to
   narrow, so a delegation's parent can only ever be a delegation, and "the parent is a
   delegation" and "the parent is not empty" are one check.
2. **`Retired`**: the person persona's judged graph is retired: the cache holds its tombstone, or a
   retirement among the presented statements stands. Retirement leaves no key valid (rule 6), so
   the next check would refuse it too; this verdict tells the app why (Decided 38).
3. **`SignerNotValid`**: the signer is not valid now in the person persona's judged graph: revoked,
   never endorsed, or a persona with no inception in the cache or among the presented statements.
   This asks `PersonaGraph.isValid`, never `hasAuthority`, exactly as `GrantTrust` asks of a
   persona pass's signer.
4. **`BadSignature`**: the signature is not the signer's, over these exact terms.
5. **`WrongSubject`**: the presenter is not a `GrantPresenter.PersonaKey` presenting as the agent
   persona, with a key valid now in the agent persona's judged graph.
6. **`Revoked`**: `issuedAt` is before the heard cutoff for this (person, agent) pair.
7. **`Unrevocable`**: this verifier has not heard the person persona, and the delegation is
   long-lived: its `notAfter` is `NO_EXPIRY`, or it is more than
   `Delegation.MAX_UNHEARD_LIFETIME_MILLIS` (new; seven days, *my call*) after its `issuedAt`
   (Decided 38). A lifetime just short of `NO_EXPIRY` is no-expiry in all but name, so the rule
   reads the lifetime, not the sentinel. It is measured from `issuedAt` rather than from `now`, so a
   delegation's verdict does not change as its clock runs. A signer cannot shrink the lifetime by
   dating `issuedAt` ahead, since verdict 8 refuses that past the skew allowance. So at a verifier
   that never hears the person, a revoked delegation counts for at most the ceiling and that
   allowance.
8. **`NotYetValid`**: `issuedAt` is more than `GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS` past `now`.
9. **`Expired`**: `now` is at or past `notAfter`.
10. **`NotDelegated`**: the scopes asked for are not all in the delegation's list.

**`Valid`** carries the person persona, the agent persona and the scopes. Like `GrantTrust`, the
check reads no clock and keeps no state of its own, and it reads the cache and the heard lists as
they are at the call, so a revocation that lands between a `Hello` and the decision still refuses
(§ Rooms, F5).

**Where the statements come from.** The agent presents the delegation with the person persona's
minimal proof for the signing key beside it, under Decided 32's three rules, with a budget of its
own. It presents its own persona's statements as any joiner does, and in a room those are the
joiner's own (Decided 32), judged once for both uses.

**What the verifier caches.** Judging caches nothing, so after a `Valid` verdict the verifier pins
the person persona, so that news about it is kept. `PersonaCache` has no call for that today:
`merge(presenterAdmitted = true)` is only for the persona of a device the host admitted, which the
person is not, and `merge(presenterAdmitted = false)` keeps nothing about a persona with no entry and
no pass. So slice 3 adds a pin beside `recordPassIssuedTo` (new; its name is the builder's), recorded
with the delegation's `notAfter`. While it holds, `merge(presenterAdmitted = false)` starts and keeps
the person's entry as it does for a pass holder: the inception and the revocations and retirements
that stand, never the rest. That is all verdicts 2 and 3 need from the cache, since the path to the
signing key comes with every presentation. The pin lasts until `notAfter` by the skew allowance, or
for good when there is no expiry, which counts against the revocation cap as a pass with no expiry
does (§ Rooms). The agent's persona reaches the cache as any presenter's does: in a room, the host
merges the admitted joiner's statements; elsewhere, the app decides whether it admits the agent, as
`DeviceProofGate` leaves it to.

**An app pins only the delegations it acts on** (#4260). Anyone can mint a person and an agent whose
delegation comes back `Valid`, so a verifier with open intake that pinned every one it checked would
keep a record per stranger for as long as each delegation lives. The pin call takes the verifier's
`now`, and each pin drops the pins, a pass's included, that have run out by then, as a merge does.

### The cut-off (Decided 38)

**What the person publishes.** Each stored person persona keeps a `RevocationList` of its own for
its delegations, in the persona store, forgotten with the persona. Revoking an agent is
`revoke(GrantSubject.Persona(agent), now + 1)` on that list. One cutoff voids every delegation the
persona gave that agent before it, as a host's cutoff voids its passes. The persona publishes the
list as one signed statement:

| Statement | Tag | Fields | Signed by |
|---|---|---|---|
| Published revocations | `kuilt/revocations` v1 | issuer (`GrantAuthority.Persona`'s encoding), the list (`RevocationListLayout`'s bytes, persona subjects only) | the issuer's signing key, as a trailing 64-byte signature (A3) |

A verifier merges a published list only when its signer is valid for the persona now. It merges
entry by entry and keeps the later cutoff, so lists merge in any order and an old list cannot undo
a newer one. Once merged, a cutoff stays even if its signer is revoked later, since revoking
delegations is the safe direction. A list the verifier cannot read whole, because a later build
used an arm this one does not know, merges nothing, and its persona counts as **not heard** from
then on, which fails closed. So does a later version of the statement (#4274 review): v1 freezes,
for every later version, field 0 as the issuer in this encoding and the trailing signature by its
signer, so a v1 verifier still checks whose a later list is. A writer writes v1 whenever what it
says fits v1. A change of signature scheme cannot be covered this way, and needs its own rule
before it ships.

**Who counts as heard.** A verifier **hears** a person persona once a device that proved a key
valid for that persona, in the same exchange, has shown it a published list. An empty list counts:
it says "my revocations reach you". A list shown by anyone else, the agent included, is still
merged, since more cutoffs are always safe, but it does not make the persona heard. Otherwise an
agent could carry an old, empty list to every verifier, and a revoked long-lived delegation would
look revocable there.

**How a list travels.** kuilt pushes nothing on its own, in phase 3 as in phase 1, where the app
moves `endorse` and `revoke`. The person's store hands the app the signed list (a new call on
`PersonaStore`, signed by this device's key for the persona), and the verifier takes it with a
`hear` call (new) that names the carrier as a `GrantPresenter.PersonaKey` the verifier proved in
this exchange: a joiner it admitted, or a device `DeviceProofGate.judgePersona` answered
`PersonaVerdict.Proven` for. A carrier that proved nothing is passed as nobody, and its list merges
without making anyone heard. `hear` also takes the person's statements that came with the list, its
path to the signing key, judged as verdict 3 judges the person's and kept nowhere (#4260): a verifier
that holds only the person's inception could not otherwise find the signer valid. Two carriers exist:
- **An app's own channel**, bee's server for one. The person's page sends the list over a channel
  on which it proved its key, after each revocation and whenever the app likes. kuilt records no
  list of where a list went: the app that carried it knows its verifiers.
- **A room** (slice 5). A joiner admitted as a person persona that keeps a delegation list carries
  that list beside its `Proof`, so a host hears every revocation at the person's next admission, as
  it hears the person's device news (§ Rooms).

**Where a verifier keeps it, and the bound.** The heard state is one entry per person persona: the
merged cutoffs and whether the person has been heard. It lives in the verifier's `PersonaCache`,
beside that persona's entry, in a new version of the cache's stored layout, so a restarted host
still knows it. It is kept only while the cache holds the person's entry, and goes when that entry
is evicted. Losing it fails closed: the person is not heard, and a long-lived delegation from it is
`Unrevocable` until the person's device reaches the verifier again. A delegation the verifier found
`Valid` pins its person (*What the verifier caches*), so the entry, and the list with it, stays
while that delegation may come back. A list for a persona the cache holds no entry for is dropped.
A published list over 16 KiB, 377 revoked agents, merges nothing and does not make its
person heard (*my call*, the news budget of Decided 32). Across lists, a verifier holds at most
that many cutoffs for one person (#4274 review): a list that would take it past them merges
nothing, keeps every cutoff held, and leaves the person not heard, so distinct lists cannot grow
the heard state without end. The writer keeps under it: a person's
store keeps the delegations it issued (slice 2), so it leaves out a cutoff once every delegation
it gave that agent has expired, since no delegation that cutoff voids can still count anywhere. A
no-expiry delegation never expires, so its agent's cutoff is always kept.

**So the rule bites at the verifier.** A writer cannot see where its list has been published, so
the issuing side asks only for a deliberate choice. `delegate` takes a `notAfter` at most
`Delegation.MAX_UNHEARD_LIFETIME_MILLIS` after the time it signs, and the only way to sign a
longer one is a separate `delegateUntilRevoked` call, which signs the lifetime the approver
grants, `NO_EXPIRY` included (#4260: the approver may still grant less, as it may for `delegate`).
Neither signs a delegation dated before its agent's cutoff, which every verifier that heard the
list would refuse from birth. The verifier
enforces the ruling: a long-lived delegation is `Unrevocable` wherever its person has not been
heard (verdict 7). A short one works anywhere, and its `notAfter` bounds a verifier that never
hears a thing. This reads Decided 38's "no `notAfter`" as "a lifetime past the ceiling", because a
`notAfter` a second short of `NO_EXPIRY` would otherwise get round it.

**Retirement** (Decided 23, 38) cuts every delegation the persona signed, wherever the retirement
is heard: verdict 2. The tombstone travels as § Rooms says, to every host the persona holds a pass
from. The app carries it, with the published list, to any other verifier it publishes to, and a
room host also hears it at the next admission of any device of the person.

### What a verifier must hear, and where it gets it

| What | Why | From |
|---|---|---|
| The person persona's path to the signing key | Verdict 3 | The agent, beside the delegation, under Decided 32's rules |
| Revocations of the person's devices | Verdict 3: a revoked signer's delegations die | The cache. The person's devices carry their news on every admission (§ Rooms). The agent can leave it out, as a joiner can leave out its own |
| The person persona's retirement | Verdict 2 | The cache's tombstones, never evicted, and whatever the agent presents |
| The person's revocations of agents | Verdicts 6 and 7 | The published list, carried by the person's devices (*How a list travels*) |
| The agent persona's path to the presenting key | Verdict 5 | The agent, as any joiner presents its own |

A verifier that is one of the person's own devices, hosting as that persona, has all of these
already, and hears its own persona by definition. Across the person's devices the list syncs in
phase 2; until then, a delegation can be revoked only from the device that keeps its list. **Phase 3
does not wait for phase 2** (#4195, Iain, 2026-12-06): a person who signs from one device needs
nothing carried to another.

### The agent's key: two homes

A delegation names the agent persona, never a machine. `GrantSubject`'s KDoc already says so: a
grant names a key or a persona, and a host may hold the key on someone else's behalf. Neither home
uses the parent slot, and neither needs a field of its own.

- **On the agent's own machine.** A stdio bridge, or any agent process, mints its persona in its
  own `PersonaStore` and keeps the key there. It asks the person's device for a delegation
  (*Approval and auto mode*), keeps the answer with the persona, and presents both.
- **Held by the host**, for an agent with no machine, such as a Claude reached over HTTP. The host
  mints the agent persona at the person's request, in a `PersonaStore` of its own, so the host's
  own personas and the agents it holds never mix in `personas()` or in a persona choice (*my
  call*). That store needs **a `DeviceKeyStore` of its own** as well as a store key of its own. A
  separate store key alone does not keep them apart: `PersonaStore.open` adopts every key in its
  `DeviceKeyStore` that no persona of its own names and whose last statement is an inception
  (`catchUp`), so two stores over one key store would each take the other's personas on open, and
  `forgetPersonas` in one would erase every key the other holds, since it erases every persona key
  no persona of its own names. The held agents' key store is a separate
  instance under its own name (a keychain service, a file, a store prefix), never the host's own.
  The person's page signs the delegation to that persona and hands it
  to the host. The HTTP agent authenticates to the host with the app's own token, and the host acts
  as the agent persona for it. The host is a **custodian**: it can act as the agent, and so, within
  the scopes, for the person. The person accepts that by delegating to a held agent, and the app
  says which host holds it. A held agent acts only through its custodian.
- **One agent persona per person persona** (*my call*). An agent persona delegated by two of
  Iain's personas links them for anyone holding both delegations (Decided 2). Nothing refuses it,
  but the writer's KDoc says so, and bee mints its agents per person persona anyway.

### Approval and auto mode (Decided 7)

The person's device signs only after a **hook the app answers**. It is a required parameter, so a
writer never signs without one, and auto mode is something the app builds, never a default. The
shape, with exact names left to the builder:

```kotlin
public class DelegationRequest(
    public val person: PersonaId,
    public val agent: PersonaId,
    public val scopes: Set<DelegatedScope>,
    public val notAfter: Long,
    public val origin: RequestOrigin, // what the channel that carried the request knows of it
)

public fun interface DelegationApprover {
    /** The scopes and expiry the person grants, at most those asked for, or `null` to refuse. */
    public suspend fun answer(request: DelegationRequest): DelegationAnswer?
}

public fun interface LocalAttestation {
    /** Whether [origin] is an agent started on this machine. kuilt ships the interface, no attester. */
    public suspend fun isLocal(origin: RequestOrigin): Boolean
}

/** Auto mode: yes, within [ceiling], when [attestation] calls a request local; otherwise [otherwise] answers. */
public class AutoMode(attestation: LocalAttestation, ceiling: DelegationAnswer, otherwise: DelegationApprover) : DelegationApprover

// On PersonaStore:
public suspend fun delegate(person: PersonaId, by: PersonaDeviceKey, request: DelegationRequest, approver: DelegationApprover): DelegationOutcome
public suspend fun delegateUntilRevoked(person: PersonaId, by: PersonaDeviceKey, request: DelegationRequest, approver: DelegationApprover): DelegationOutcome
```

- **Approve once, then automatic** (slice 7). The persona store keeps the delegations it issued,
  from slice 2 on, since the published list's writer reads them too. A request
  from an agent this persona has delegated to before, asking no more than it was last given, is
  re-signed without calling the hook, so a renewal is silent. Asking for more, or asking after a
  revocation, calls the hook again.
- **Auto mode is per device and off by default.** An app that offers it builds an `AutoMode` when
  its own setting is on. kuilt stores no setting.
- **`RequestOrigin`** is filled in by the channel that carried the request. A local-only channel
  (a Unix socket, or a loopback port with a peer-credential check) says what it saw, and the
  `LocalAttestation` plug-in judges it. A SPIFFE/SPIRE workload attester is one such plug-in, and
  kuilt ships none. A host-held agent's request is never local, so auto mode never approves one by
  itself.
- **Only a stored persona delegates, and only through the hook.** `delegate` and
  `delegateUntilRevoked` are on `PersonaStore`, so an ephemeral persona (Decided 18) cannot sign
  one, by type. They are kuilt's only public writers: the codec slice ships `Delegation.decode`
  and keeps its encoder `internal`, so no public call signs a delegation without an approver. A
  test in another module gets a delegation the way an app does, through `delegate` with an
  approver that says yes. An ephemeral agent persona can receive one, and the delegation ends with
  it.
- **`delegate` refuses a long lifetime.** A request whose `notAfter` is more than
  `Delegation.MAX_UNHEARD_LIFETIME_MILLIS` past the time of signing is refused before the hook is
  asked; `delegateUntilRevoked` is the only way to a long-lived delegation (*The cut-off*).
- **The request travels however the app likes.** It is a value, not a wire format, and it needs no
  signature: a delegation is useless to anyone who cannot prove a key of its agent persona, so a
  request naming someone else's agent gains its sender nothing.

### Carrying a delegation into a room

So that a room can show "Iain's agent" (Decided 5, 35), `AdmitMessage.Proof` gains the
delegation's wire and the person persona's statements for it, beside the signed Proof v2, as the
joiner's own statements ride (Decided 32). The host checks it under the deciding lock, like a
revocation (F5). `AdmissionRequest` gains the `Valid` verdict, and `Member` gains
`actingFor: PersonaId?`. It reaches every member the way `Member.persona` does, as a new
`Welcome` field on the direct `Welcome`, its roster copy and the bootstrap `Welcome`: the host's
assertion, which members take as they take the rest of the roster. A joiner admitted as a person
persona that keeps a delegation list carries its published list beside its `Proof` in the same
way, so the host hears it (*How a list travels*).

The delegation rides **unsigned** beside the signed Proof v2 (*my call*). Nothing on the path can
forge one, but whoever can rewrite the joiner's frames can strip it, leaving the agent a plain
persona, or swap it for another delegation to the same agent persona that is still valid at that
host. Several can exist: a renewal leaves the older delegation valid until it expires, with the
scopes it had then, and nothing stops two of a person's personas delegating one agent. So the swap
can change the scopes the host sees, or which person the room shows, which links that person to
the agent there against the agent's choice (Decided 35). It chooses only among delegations the
agent itself holds and could present, and only ones it has seen on some link. This is listed under
*Not protected*. Binding the delegation's layout hash into the signed proof closes it, but that is
an `AdmissionProof` version 3, which a v17 host cannot read, and nothing a joiner receives before
it signs (the `Challenge` included) says which version its host speaks (*Rejected*). A9's descriptor test (`WelcomeSignedFieldsTest`) makes
slice 5 put the new `Welcome` field on one of its two lists. This design lists it unsigned (*my call*): on
the direct `Welcome` it echoes the joiner's own delegation, and on a roster copy, which carries no
`HostWelcome`, it is the host's word like every other field there. Signing it would take a
`HostWelcome` version 3 for no reader who could check it. *Since #4123 (protocol 18) a roster copy
and a bootstrap `Welcome` carry a signed `HostRosterEntry`, and `WelcomeSignedFieldsTest` holds every
`Welcome` field to that entry's lists too: the new field is either signed by a version 2 of the
entry, which every member can check, or listed unsigned there with its reason.*

*Built (#4261): the `Proof` fields, the host's check, `AdmissionRequest.delegation` and
`Member.actingFor`. Every member's roster names the person since protocol 20, where version 2 of the
roster entry signs it (#4425 and #4426, ruled 2026-12-24). The design is in
[`host-statements.md`](../../architecture/host-statements.md). So the new field is on the signed list,
not the unsigned one this section first chose, and it is a field of the entry, not of the `Welcome`. A delegation that does not hold refuses nobody (my call): the joiner is
admitted or vetted as a plain persona, which is what stripping it gives anyway.*

*Coming back (ruled 2026-12-24, #4261): an agent let in on a delegation comes back on its pass only
beside a valid delegation from the same person. Otherwise the policy is asked, as for a first join. The
pass says which delegation it was given on, in Grant v2's parent field: `0x02`, the person's inception
hash, then the SHA-256 of the delegation's scope field. So the rule survives a host restart and every
renewal. An older host refuses to decode that form and asks its policy. A held seat follows the same
rule: the agent's own seat is given up at once, before the policy answers, so a refusal cannot leave it
naming the person. A partitioned seat of its key under another id is given up too, but on a best effort.
One that drops after the host last looked stays, still naming the person, until its window ends, or heals. Two orders do that: while
the host restores another seat of the same key on a spent window answer, and when the exchange ends
because the policy ran out or threw, or the pin failed. Both are accepted: neither seats anyone the
policy did not vet, and a connected seat, never given up, may drop a moment later just the same. My calls: other scopes from the same person are asked about too, narrower ones
included, since the policy saw the scopes. An agent seated as itself that comes back with a delegation
is asked about, and keeps its seat if refused. The host pins the person before it seats the agent, and
seats nobody when it cannot.*

*A list heard before the host holds the person (#4458): while the host decides about an agent, it keeps a
list the person's own device shows that room, even a device it refuses, and replays it once the person is
pinned. A list that revokes the agent then takes the delegation away before the seat, and the policy is
asked again. A replayed list does not make the person heard. It is kept beside the exchange and never in
the persona cache, at most four per person, and goes when the exchange ends. The person's retirement, and
the revocation of a device of theirs, travel as statements, and are kept the same way (#4489): whoever shows
them, since a retired device can prove nothing, once checked as standing news signed by the person, and at
most 64 KiB per person. Still lost: either, heard before the agent's first knock, or between two, or in
another room; a list another persona carries, or one the app hands `PersonaCache.hear` while ignoring
`NotCached`; and what was kept, when the write that replays it fails: the agent is refused, and its retry may
be seated. Holding news of people the host does not know would let strangers fill it.*

*Not protected: the person's published list rides unsigned beside the `Proof` too. Whoever rewrites the
person's frames can strip it, or swap in an older list the person signed, and the host then misses the
newest revocations from that join. It loses none it already heard, since cutoffs only move later.*

bee reaches its verifier through its own channel (the Claude token), with `DelegationTrust`, so
this carriage is not on bee's path.

### ProtocolVersion and the wire chain

Every wire change bumps `ProtocolVersion` by one. Phase 1's chain ended at 17, where
`MIN_SUPPORTED` rose to meet `CURRENT` (`ProtocolVersion.kt`, *Version 17*). *#4123 took 18 for
signed roster entries, and raised `MIN_SUPPORTED` with it, since a v17 member takes a forged entry,
so the numbers below are one higher than this section first said.*

- **Only the room carriage changes a wire**, to 19. The delegation codec, `DelegationTrust`, the
  published list and the approval hook put no byte on any message kuilt sends. Until the carriage
  slice, an app moves the bytes itself, as it does phase 1's `endorse` and `revoke`. A later slice
  that carries a delegation on a hub link changes the hub's wire, and bumps again.
- *Overruled 2026-12-24 (#4425): protocol 20 raises `MIN_SUPPORTED` to 20, since an older entry strips
  `actingFor` and brings back a member that left. The reasoning below held for 19 alone, and `actingFor`
  reaches the other members at 20, not 19 ([`host-statements.md`](../../architecture/host-statements.md)).*
- **`MIN_SUPPORTED` stays 18 through phase 3** (*my call*, Decided 30's reasoning). The new
  `Proof` fields and the new `Welcome` field are optional CBOR keys. A v18 joiner sends none, so a
  v19 host admits it as a plain persona, and as a member it reads `actingFor` on a roster copy as
  an unknown key, which `AdmitMessage`'s codec skips (`ignoreUnknownKeys`). Raising the minimum
  would strand fireworks-compose's TestFlight builds and bee's bridges for no safety gain. If a
  later phase 3 change makes a v18 peer unsafe, one bump raises it.

### Room for a coordinator (#4243)

Phase 3 builds none of this. It shows that the coordinator needs no new field, and decides where
its permission lives.

- **The permission is a reserved scope, `kuilt/delegate`**, not a flag. A coordinator's delegation
  carries it, and a delegation the coordinator signs names the coordinator's own delegation as its
  parent. The public `DelegatedScope` constructor refuses the prefix, so an app cannot grant it by
  accident: only an explicit `appointCoordinator` call can. As a scope it obeys the subset rule for
  free, so a coordinator can pass the permission on only if it holds it, and drops it to end the
  chain. A flag would need a narrowing rule of its own, and a home in the scope field's bytes,
  where the scopes already are.
- **The parent slot carries the chain.** It holds `0x01` then the SHA-256 of the parent's signed
  layout, never of its wire: ECDSA signatures are malleable, and a hash over one would give a parent
  two names, the rule statement hashes follow (§ Statements). A parent's 16-byte id is not unique
  across issuers. The parent travels beside the child, as the person's statements do. Phase 3's
  decoder already reads this form, so a phase 3 verifier answers `Redelegated`, a typed refusal,
  rather than calling a coordinator's delegation malformed.
- **What #4243 then checks, hop by hop:** every check above, at each hop; each child's parent hash
  matches the delegation above it; the child's issuer persona is the parent's agent; the parent
  holds `kuilt/delegate`; the child's scopes, reserved ones included, are a subset of the
  parent's; and the chain is good only while every hop is. Revoking or retiring any link cuts
  everything below it.
- **Phase 3's control arm.** A delegation that would pass every check but carries a parent naming a
  valid delegation is `Redelegated`; the same delegation with no parent is `Valid`.

### What this protects against, and what it does not

- **Protected:** a delegation is useless to anyone who cannot prove a key of its agent persona. A
  revoked signing device, a revocation the person published, or a retired person persona cuts it
  wherever that is heard. A stolen ordinary device can delegate only what it could already do
  itself, and only until it is revoked.
- **Not protected:** a verifier that has not heard a revocation or a retirement keeps honouring a
  short delegation until its `notAfter`, at most `Delegation.MAX_UNHEARD_LIFETIME_MILLIS` and the
  skew allowance after it was signed. A pass has the same gap, without the ceiling.
- **Not protected:** a verifier the person reached once keeps counting it as heard. A long-lived
  delegation then holds there until the person's devices reach it again. Decided 38 narrows where
  that can happen; nothing offline closes it.
- **Not protected:** in a room, whoever can rewrite the agent's frames can strip its delegation or
  swap it for another one to the same agent persona that is still valid there: an older renewal,
  or one from another persona of a person who delegated the agent twice (*Carrying a delegation
  into a room*). It cannot forge one.
- **Not protected:** an agent can hand its persona on. Depth 1 (Decided 36) limits signed
  delegations, not who holds the agent persona's keys: an agent with a trusted key can endorse a
  sub-agent's key into its own persona, and the sub-agent then *is* the agent, with every
  delegation it holds. No verifier can tell, because the persona graph records only that a valid key
  endorsed another. It is the agent doing what a person does by pairing a new device, and it needs
  no forgery, and kuilt cannot stop it, since the agent holds its own persona's keys. Revoking the
  agent's delegation, or the agent persona retiring, cuts the sub-agent with it.
- **Accepted:** a host-held agent's custodian can act as the agent, within its scopes.
- **Accepted:** a delegation links the agent persona to the person persona for everyone it is
  shown to. That is Decided 35, and the agent chooses where to present it.

### `kuilt/persona-link`

The statement table keeps its row. Since a delegation is the link (Decided 35), the link statement
is only the opt-in public view: a statement in both personas' graphs that anyone can read, with no
delegation in hand. It enters the persona graph, so the six rules must say it changes no verdict,
which is P2's shape, and the model checker gates that. It is the last slice, built when an app
asks for the public view.

### Phase 3 slices

Each is one PR, reviewed before it merges. #4241's plan had seven slices; this design has nine.
It moves the `ProtocolVersion` bump from slice 1, which puts nothing on a wire, to the room carriage
(slice 5). It turns the plan's "`GrantTrust` checks the chain" into `DelegationTrust` checking one
hop. And it builds the signing path, with its required hook, before anything that needs a signed
delegation, since a public writer without the hook would break *Approval and auto mode*.

1. **The delegation codec** (`:kuilt-identity`): `Delegation` and `DelegatedScope` over arm
   `0x03`, with `0x01`-hash parents decoded; golden vectors that `Grant.decode` refuses a
   delegation and `Delegation.decode` refuses a pass. The encoder is `internal`: no public call
   signs yet. No `ProtocolVersion` change; ABI dumps refreshed.
2. **Signing, through the hook**: `PersonaStore.delegate`, with `DelegationRequest`,
   `RequestOrigin`, `DelegationApprover` (a required parameter), `DelegationAnswer` and
   `DelegationOutcome`. `delegate` refuses a lifetime over `Delegation.MAX_UNHEARD_LIFETIME_MILLIS`,
   so nothing long-lived can be signed yet. The store keeps the delegations it issued. Every
   request asks the hook; approve-once waits for slice 7.
3. **`DelegationTrust`, one hop**: verdicts 1–5 and 7–10, with both personas judged as
   `KeyAdmission.judgeClaim` judges a joiner, and the `PersonaCache` pin for a delegating persona.
   Nothing is heard yet, so verdict 7 refuses every long-lived delegation as `Unrevocable`. Control
   arms: a revoked signer, a retired person, a parent present, a scope not delegated, a first
   presentation to an empty cache that is `Valid`, and a `notAfter` one millisecond short of
   `NO_EXPIRY` that is `Unrevocable`.
4. **The cut-off**: the persona's own delegation `RevocationList`, `kuilt/revocations` v1 and its
   codec, the call that hands the app the signed list, `hear` and the heard state in the cache's
   stored layout with its bound, verdict 6, verdict 7 reading what was heard, and
   `delegateUntilRevoked`. A conformance row that a revoked or retired delegation fails, and that a
   list the agent shows does not make its person heard.
5. **Room carriage**: the `Proof` fields (the delegation, the person's statements, and a person's
   own published list), the host's check, `AdmissionRequest`'s verdict and `Member.actingFor`;
   `ProtocolVersion` 19, `MIN_SUPPORTED` 18 (#4123 took 18).
6. **Host-held agents**: minting and holding an agent persona in a store and a `DeviceKeyStore` of
   their own, and the person's page delegating to it.
7. **Approve-once and auto mode**: re-signing silently from the issued delegations, `AutoMode` and
   the `LocalAttestation` interface. No attester.
8. **`kuilt/persona-link` v1**, when an app asks for it.
9. **The guide's page on agents.** Each slice before it updates the cookbook's session family and
   the `kuilt-primitives` route in its own PR, as `docs-sync.md` requires.

**Which slices a verifier needs.** It depends on how the delegation reaches it, and how long the
delegation lives:

| The verifier receives the delegation | A short delegation (up to the ceiling) | A long-lived one (`delegateUntilRevoked`) |
|---|---|---|
| **In a token**, over the app's own channel, as bee's server does | Slices 1–3 | Slices 1–4 |
| **In a room**, beside the agent's `Proof` | Slices 1–5 | Slices 1–5 |

A token-carried verifier needs no `ProtocolVersion` change at all: the app moves the bytes. A
room-carried one needs slice 5, the only slice that changes a wire and so the only one that bumps
`ProtocolVersion`, to 19. Slice 5 also carries the person's published list, so it lands after
slice 4 even for a room that sees only short delegations.
bee chose long-lived delegations (*Rejected*), so bee's path is slices 1–4. Slices 1–3 let it sign
and check short ones first.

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
- **Hash parents for the causal context** (Iain chose dots, Decided 27). Dots are smaller and
  already `:kuilt-crdt`'s; the per-key hash chain keeps the tamper-evidence hash parents had.
- **A bare `VersionVector` context** (third Fable review). A dot names a slot, so a later fork
  entered older contexts, contexts could form cycles, and a statement could be judged against
  history its signer never saw. Each entry now pins a hash.
- **Equivocation removes the key** (Iain, Decided 28).
- **`keep` re-roots kept keys** (third Fable review). A revoked thief re-rooted a key it made and
  kept the persona.
- **The graph as `Causal<DotFun<Statement>>`** (third Fable review). The join drops a fork and
  deletes statements a lying peer's context claims to cover.
- **Second-draft revocation rule, judged over an unordered set** (Fable review). Amendments had no
  single answer, a witness let the first mover keep the persona, revoked keys could jointly mint a
  live trusted key, and recovery-endorsed keys counted as everybody's descendants. Replaced by the
  causal graph, rules 1–10 and the model checker.
- **The ten-rule candidate** (model checker, Alloy model, two Fable reviews; #3971 S1). Rules 1–10
  with recovery outranking devices (rule 7), amendments voided by their signers' removal (rule 6),
  and a fixed order of strata. P1–P11 could not all hold under it, and every fix added a rider: by
  #3971's count, ten rules and about fourteen riders. Replaced by the six rules, which settle each
  statement's standing in its own context and let rule 3's joined-context kill do rule 7's job.
- **Retirement by any trusted key, judged over the whole set** (Fable review). It either looped or
  let a thief retire a persona protected by a recovery method.
- **A pass honoured because its signer was once valid** (Fable review). Backdatable by a stolen
  phone.
- **Statement hashes over the signature** (Fable review). ECDSA malleability gives two ids.
- **First-draft revocation rule** (builder check). A revocation removed every key outside its `keep`,
  so an unrelated revocation killed a device endorsed concurrently; a key removed by recovery kept
  its power over devices added afterwards; and nothing let an anonymous persona gain a recovery
  method without letting a thief add one. Replaced by descendant-scoped revocation, rule 5, and
  Decided 21. Its `seen` fields go with it, since nothing reads them.
- **Mandatory recovery method** (Iain). Breaks the zero-setup anonymous start (Decided 10).
- **Accept the destroy-not-keep risk for every device** (Iain). Ranks make a stolen phone harmless,
  and witnesses make a late forgery detectable.

- **A multicodec prefix on every key in a layout** (Decided 34, A1). It adds 2 bytes to every key
  mention, changes every golden vector and `PersonaId`, and needs a varint parse in each field. The
  lead byte gives the same agility with no byte changed, and `:kuilt-seal` already chose it (#4090).
- **Post-quantum keys inline, at their own length, everywhere** (Decided 34, A1). A hybrid key
  would repeat in the dot, every context entry and the signer list: a hybrid endorsement of 12,694
  bytes, against 6,835 with digest references.
- **A hybrid key named by its P-256 half**, with the ML-DSA half bound in by its endorsement
  (Decided 34, A1). A quantum attacker holding an old P-256 key could introduce the same 33-byte
  name again without the ML-DSA half, from a context before the honest introduction, and the two
  introductions would disagree on what that name needs. A digest reference commits to both halves.
- **A hybrid as two signer entries by two keys** (Decided 34, A1). A statement has one proposer, one
  dot and one hash chain per key (Decided 27), and ruling B stores one signature per committed key.
- **An amendment that rotates a persona's sealing key** (Decided 34, A2). There is no persona-level
  sealing key: sealing keys belong to device keys and rotate with their generation, and amendments
  wait for phase 4 (#3971 S2).
- **A framed signature on `Challenge` and `AdmissionProof` version 2 now** (Decided 34, A3). It
  costs a `ProtocolVersion` bump today to save one later, while the version-2 readers stay until
  10.1 anyway.
- **Widening `DidKey` before post-quantum keys exist** (Decided 34, A3). A public API change across
  every `compressedPoint()` caller, for a better error than silence in a mixed fleet.
- **Budgets counted in statements, or per algorithm** (Decided 34, A4). A statement is 260 B to
  6.8 KB by algorithm, so 674 hybrid statements would be 4.6 MB through a bound meant to protect a
  host's memory. A budget per algorithm is the same bound in more code.
- **ML-DSA alone, in software, for device keys** (Decided 34, A6). It gives up today's
  non-extractability for every device, years before the threat it answers.
- **Leaving the `Welcome`'s `membership` unsigned, with a note on why that is safe** (Decided 34,
  A9). It is not safe: the joiner persists it and acts on it.
- **Signing the grant's whole wire in `HostWelcome`** (Decided 34, A9). It repeats the grant, and
  its digest binds it just as firmly.

- **A delegation as a `Grant` with a new `GrantScope` arm** (phase 3). Every place a pass goes
  (`GrantTrust`, `DeviceKeyStore.keeping`, `passesFrom`, the dialers) would have to refuse it, and
  one missed site presents a delegation as a pass. A separate type makes the compiler refuse it.
- **A delegation under its own layout tag** (phase 3). Grant v2's seven fields already carry
  everything a delegation needs, the scope arm separates the two inside the signed bytes, and both
  decoders refuse the other's arm. One tag keeps one codec, and one hash domain for the chain #4243
  walks.
- **Checking delegations in `GrantTrust`** (phase 3). `GrantTrust` trusts only passes its own host
  issued; a delegation is checked by whoever it is shown to.
- **Passes in the person's name, issued by its agent, in phase 3** (a pass whose parent is the
  delegation, under a reserved `kuilt/pass` scope). No consumer asks for one. bee needs the
  delegation alone, and a room pass carries no app scopes for the subset rule to check. The
  reserved namespace and the parent slot leave room for it.
- **A flag for re-delegation** (phase 3, #4243). It needs its own narrowing rule and a home in the
  scope field's bytes; a reserved scope gets both from the subset rule.
- **A parent named by its id, by a hash of its wire, or carried inline** (phase 3, #4243). An id is
  not unique across issuers, a hash over an ECDSA signature gives one parent two names, and an
  inline parent nests and grows with depth, where a layout hash stays 33 bytes.
- **Delegating to a bare key** (phase 3). A key changes with its generation, and a room under a
  persona never sees a device key (Decided 2, 13). A persona subject survives both.
- **Revoking a delegation with a persona-graph statement** (phase 3). The six rules and the model
  checker would have to judge a new kind, and every revoked agent would ride in each minimal proof
  the person presents. A cutoff needs no causal order, since cutoffs only move later, so a signed
  list merged by the later cutoff is enough.
- **Revocations sent to a host over the person's session, unsigned** (phase 3). They reach only a
  host where the person has a session; a signed list reaches any verifier, and anyone may carry it.
- **Counting a person as heard from any copy of its list** (phase 3). An agent could carry an old,
  empty list everywhere and make its revoked no-expiry delegation look revocable.
- **Only trusted keys may delegate** (phase 3). A delegation is an act the graph judges, not a
  statement that changes it (Decided 19 as *Signer* reads it): it adds no power the signing device
  lacks, and it dies with that device's revocation. Requiring trust would send every person to the
  one device that holds it, for no safety.
- **Counting any finite `notAfter` as expiring** (phase 3). A `notAfter` a millisecond short of
  `NO_EXPIRY` would get round Decided 38. Verdict 7 reads the lifetime against a ceiling instead.
- **Binding the delegation into the signed proof in phase 3** (an `AdmissionProof` version 3 with
  the delegation's layout hash). It closes the swap *Not protected* lists, but a v17 host refuses
  the new version, and a joiner learns nothing of its host's version before it signs. The swap
  picks only among delegations the agent itself could present.
- **Holding agents in the host's own `DeviceKeyStore` under a second store key** (phase 3). Opening
  either `PersonaStore` adopts the other's unbound keys, and `forgetPersonas` in either erases them.
- **Caching a delegating person in full** (phase 3). The path to the signing key arrives with every
  presentation, so a pin that keeps the person's revocations and retirements is all the checks
  need, and a stranger's full graph never takes cache space.
- **Short delegations renewed only while the person's device is connected, with no cut-off**
  (bee, before phase 3's pass). Where no device of the person is reliably online, the agent stops
  working when its delegation runs out. bee chose revocation, which Decided 38 allows.
- **Auto mode on by default** (Decided 7). It is for trusted environments only.

## Testing

- **The model checker first** (§ Persona graph): every graph within a bound of keys and statements,
  every property, before any golden vector. A failing property prints its graph. Its positive
  control is the four earlier rule sets, which it must reject with the counterexamples the reviews
  found.
- Golden vectors for every new statement once the checker passes.
- A property suite over the real implementation, drawing graphs the checker's bound cannot reach,
  sorted before every draw (AGENTS.md on hash-ordered draws), on JVM, a native target and wasmJs,
  since cross-target coverage is the union.
- Room conformance: two personas on one device send nothing in common, checked by comparing the
  bytes each sends, not by listing fields; a revoked persona device key is refused once any device
  of the persona has carried the revocation; a persona pass admits a second device of that persona.

## Phase 1 slices (indicative)

0. The model checker and the validity rules it settles (`:kuilt-identity`, test-only first).
1. Statements, `PersonaId`, signer lists and WebAuthn's signature kind, with golden vectors.
2. The persona graph: `valid`, and public `endorse`, `revoke`, `retire` and `merge` calls whose
   bytes the app moves itself (`amend` waits for phase 4, #3971 S2). Phase 1 has no transport between a person's devices (that is
   pairing, phase 2), so multi-device behaviour is tested with fixtures, and a second device gets a
   persona pass only through the app (builder check; *my call*).
3. Keys per persona and generation in `DeviceKeyStore`, one slice per platform plus the
   conformance suite; passes per persona; the local recovery index; per-persona forgetting.
4. Grant v2 and `GrantTrust` for persona subjects and persona issuers.
5. The wire: Challenge v2, proof v2, the signed `Welcome` and its host graph, the host's cache
   and tombstones, `Member.persona`, `AdmissionRequest.persona`, persona-keyed host tables,
   `ProtocolVersion` + 1.
6. Per-persona `deviceId` and peer ids, and the required persona choice on join and host.
7. Hub links: `DeviceProof` v2, the dialer and keyed peer ids.
8. Ephemeral personas, and retirement with its tombstone push and recovery-method answer.
9. Docs: the guide's identity section, the cookbook's session family, and the
   `kuilt-primitives` skill route, in the same PRs as the primitives.

**1.4** (#4104, Decided 34), before the freeze and with no `ProtocolVersion` change: the
lead-byte key rule (§ Crypto agility, A1 and A2), `0x01` reserved, and the typed
`UnsupportedAlgorithm` decode reason. **5.5** (#3949) also carries `RejectCode.UnsupportedAlgorithm`
and `HostWelcome` version 2 (A9).

## Equivocation by accident

Under Decided 28 an accidental fork costs an alert, not a key, but the person sees the alert, so
the common causes are designed out: the chain head is kept with the key (§ Storage); a recovery
method signs without a counter (§ Statements); and an amendment's proposer spends its dot publicly
with an **abandoned** statement when the signatures never arrive.

## To verify before phase 4

- **Removing a passkey is not always the relying party's to do.** The app can stop trusting a
  credential at once. Whether it can also delete the credential from iCloud Keychain, Google
  Password Manager or a security key differs by platform; the WebAuthn Signal API covers part of it,
  with uneven support. Phase 4's design states, per platform, what "clean up the recovery" does,
  and where it can only say "remove it in your passwords app".

## Left to the builder

- The exact API for choosing a persona per room (§ Rooms), within the "required, never a default"
  rule.
- The host cache's bound and eviction, within the never-evict-a-tombstone and
  never-forget-a-revocation-for-a-persona-it-issued-passes-to rules.
- The model checker's bound, as long as it covers every counterexample the three reviews found.
- The grace window's default (phase 4).
- Encoding details beyond the field lists above.
