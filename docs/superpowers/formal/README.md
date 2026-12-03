# Formal models of the persona rules

`personas.als` is a small Alloy 6 model of rules 1–10 in
`docs/superpowers/specs/2026-12-01-personas-design.md`, § Persona graph (#3988, part of #3987). It
searches the rules for counterexamples, so a rule change can be tried in minutes before the Kotlin
model checker (task 0.2, #3919) and the engine take it. Gradle never builds it, and it proves
nothing beyond the scopes below. The engine and 0.2's checker remain the gate.

The admission handshake and the device proof have their own ProVerif models, in
[a later section](#the-admission-handshake-and-the-device-proof-proverif), and so does a passkey
signing recovery statements, in
[the last section](#a-passkey-signing-recovery-statements-proverif).

## Running it

Alloy is a Java jar; nothing is installed. Download `org.alloytools.alloy.dist.jar` from the
[AlloyTools releases](https://github.com/AlloyTools/org.alloytools.alloy/releases) (6.2.0 was used)
to a scratch directory, then run one command headless:

```bash
JAVA_HOME=$HOME/.sdkman/candidates/java/25.0.2-tem
timeout 900 $JAVA_HOME/bin/java -jar /path/to/alloy.jar exec -f -s glucose -t text \
  -o /tmp/alloy-out/F2_asWritten -c F2_asWritten docs/superpowers/formal/personas.als
```

`exec` writes into a directory named after the model unless you pass `-o`, so point `-o` outside
the repo. A `check` that prints `SAT` found a counterexample, which the solution file lists. `UNSAT`
means none exists within the scope.

## What it models

- **Statements:** inception, endorse, revoke (with `keep`), amend (recovery and witness commitments
  added or removed), retire, and witness receipts with a clock. Each statement has a context: a
  strict, down-closed prefix of the graph.
- **`valid(X)`** is computed for every context, for every statement's own causal past, and for the
  whole graph. It follows the engine's strata (#3970): authorise each statement against its context;
  rule 8; rule 6; commitments; rule 7; then removal, cuts and paths. Recovery methods are roots but
  never valid keys (#3971 B).
- **Left out**, all of which only widens what the adversary can do: dots, `prev` chains, forks
  (rule 9), holding, and abandon statements.
- **The honest write** is modelled for the answering device: the largest context, over what it had
  seen, after dropping statements that show its key revoked.

### Scenarios

- **Theft (P3, P10):** the owner endorsed T as trusted, and T is stolen. The owner answers with one
  revocation of T, by a device key that was trusted in a context it had seen, using the honest-write
  rule. Every other statement is the thief's. The thief holds every key the owner never made, but
  forges no owner signature. The check: no thief key is valid.
- **Recovery (P5):** a recovery method in the inception revokes T, then endorses a new key N. Every
  other statement is the thief's. The check: N is valid.

Only these properties are encoded. Following the scope change on #3987, P1–P10 are not ported.

### Rule variants

Each `Flag` switches one rule. `Rulings` is Iain's rulings on #3971 plus F2's cascade.

| Flag | Rule |
|---|---|
| none | rules 1–10 as the engine merged them, Reading 2 of #3971 A |
| `Reading1` | #3971 A, Reading 1: validity passes through a removed key along kept edges |
| `F2Cascade` | F2's candidate fix: a recovery-signed statement counts only if its signer is committed in X itself. One pass; 0.2 iterates to a fixpoint |
| `F3InceptionOnly` | F3 ruling: rule 8 reads witnesses from the inception only |
| `F4NoLongerTrusted` | F4 ruling: drop statements whose own causal past shows the key trusted before and not now |
| `TrustedCoSigners` | ruling: an amendment needs every trusted key, not every valid key |
| `F4OwnPath` | proposed here: drop a statement when it, together with the writer's own endorsement path, leaves the key untrusted |
| `R7Narrow` | proposed here: rule 7 bars only a key that a recovery method revoked, and the keys it endorsed |
| `RecHonestWrite` | proposed here: a recovery method signs from the largest context in which it is still committed |
| `F2Grounded` | proposed here, in place of `F2Cascade`: a recovery-signed statement stands only if a signer is committed by the inception and the standing amendments in its own context |

`RulingsGrounded` swaps `F2Cascade` for `F2Grounded`. `Proposed` is `RulingsGrounded` plus
`RecHonestWrite`, `F4OwnPath` and `R7Narrow`.

## Scope

- **Recovery checks:** 7 statements, 5 keys, 15 judgement points, no receipts.
- **Theft checks:** 6 statements, 5 keys, 19 points, and up to 2 receipts.
- **Integers:** 4-bit (−8..7), which bounds the grace window and receipt times.

Every hole that #3971 recorded fits inside these scopes.

## Results (2026-12-01, Alloy 6.2.0, glucose)

Every counterexample below is the solver's own; none was hand-built. Each finding has its full
graph in a comment on #3987. A run "timed out" when it passed the 900 s fence on a loaded machine;
it has no verdict.

| Command | Result | Meaning |
|---|---|---|
| `F2_asWritten`, `F3_asWritten`, `F4_asWritten` | SAT | the positive control: all three holes reproduce |
| `F2_fixed`, `All_R2_P5`, `All_R1_P5` | SAT | F2's cascade leaves P5 open (N4) |
| `F2_grounded` | SAT | the recovery method has no honest-write rule (N5) |
| `F2_grounded_recHonest`, `Grounded_R1_P5`, `Grounded_R2_P5`, `Grounded_R2_P5_narrow` | UNSAT | the grounded F2 fix plus the recovery method's honest write closes P5 here |
| `F4_fixed` | SAT | F4's ruling, applied statement by statement, misses a concurrent endorsement (N2) |
| `F4_ownPath` | UNSAT | judging with the writer's own path closes it |
| `R7_recoveryEndorsedDevice` | SAT | rule 7 stops the inception device revoking a recovery-endorsed device (N1) |
| `R7_narrow` | UNSAT | narrowing rule 7 closes it |
| `W1_inceptionWitness`, `Q1_fix_P3` | SAT | with a witness, a thief who revokes first keeps the persona, under 0.2's rule 8 fix too (N3) |
| `Proposed_R2_P5`, `Proposed_R1_P5`, `Proposed_R2_P3P10` | UNSAT | every proposal together |
| `Proposed_R1_P3P10` | timed out | no verdict |
| `Q1_noReceipt`, `Q1_receipted`, `Q1_receipted_fix` | as on #3977 | rule 8 isn't monotone; 0.2's fix closes that graph |
| `Q1_v1_P4_*` | SAT | rule 7 un-removes a key in v1, under every rule set |
| `Q1_v1_P8_*` | SAT | each F2 fix un-counts a retirement in v1 |
| `Q3_reading1_keptKeyValid` / `Q3_reading2_keptKeyValid` | SAT / UNSAT | Reading 1 keeps X, Reading 2 drops it |

Known gaps:
- `F2Cascade` is applied in one pass, where 0.2 iterates it to a fixpoint. N4's two shapes hold
  under both.
- The honest write's own `prev` entry is not modelled.
- P1, P2, P6, P7, P9 and P11 are not encoded.

## The admission handshake and the device proof (ProVerif)

Two ProVerif models check the key-proving admission exchange and `DeviceProof` against an attacker
who owns the network and may steal any device's key (#3990, part of #3987).
`admission-v1.pv` is the exchange as it ships, read from the source, and is the positive control.
`admission-v2.pv` is the exchange as the personas spec changes it: Challenge and proof v2 (task
5.1), a joiner admitted as a persona (5.2), the host's persona in the Welcome (5.3), and
`DeviceProof` v2 (7.1). Gradle never builds them.

A ProVerif `true` is a proof for any number of devices, personas and sessions, but only of the
model: symbolic cryptography, the switches as set, the assumptions below. `false` comes with an
attack trace in the log. "Cannot be proved" is neither.

### Running them

Nothing is installed. ProVerif 2.05 was built from its source tarball in a throwaway OCaml
container, and each run uses the same image:

```bash
curl -LO https://proverif.inria.fr/proverif2.05.tar.gz && tar xzf proverif2.05.tar.gz -C $SCRATCH
timeout 900 docker run --rm -v $SCRATCH/proverif2.05:/w -w /w ocaml/opam:debian-12-ocaml-4.14 \
  sh -c 'sudo chown -R opam /w; ./build -nointeract'
printf '#!/bin/sh\nexec docker run --rm -v %s/proverif2.05:/pv:ro -v "$(dirname "$1")":/m:ro %s "/m/$(basename "$1")"\n' \
  "$SCRATCH" 'ocaml/opam:debian-12-ocaml-4.14 /pv/proverif' > $SCRATCH/pvd
chmod +x $SCRATCH/pvd
```

An opam switch rooted in scratch (`OPAMROOT=$SCRATCH/opam opam install proverif`) works as well.
Then run one model, with any switches flipped, or every recorded row:

```bash
PROVERIF=$SCRATCH/pvd OUT=$SCRATCH/out \
  docs/superpowers/formal/run-proverif.sh docs/superpowers/formal/admission-v2.pv WELCOME_SIGNED=true
PROVERIF=$SCRATCH/pvd OUT=$SCRATCH/out docs/superpowers/formal/check-proverif.sh
```

`run-proverif.sh` copies the model into `OUT`, flips the switches there, and prints one verdict
per query. `check-proverif.sh` runs every row of `proverif-expected.txt` and fails on any verdict
that moved. A row takes about a second; the whole file takes about 15 seconds.

### What they model

- **The attacker** owns the one channel. A frame's sender peer id is whatever it writes, so a peer
  id authenticates nothing. It may steal any device key, and it knows ECDSA's second key: from any
  signature it computes another public key the signature verifies under, which is why
  `DeviceProof` signs its subject.
- **Every abstraction widens the attacker**, and each model's header lists them. The attacker picks
  every honest parameter: peer ids, rooms, targets, device ids, audiences, paths. A host runs any
  number of rooms under one key, and a joiner answers every challenge that echoes its nonce.
- **The assumptions narrow it**, and are stated, not hidden: signatures are unforgeable; layouts
  with distinct tags are never confused; nonces never repeat; `ProofNonces` spends a nonce once.
  Time, expiry, passes and the returning-device path are left out.
- **Persona validity is a table**, `valid(persona, key)`. The graph rules belong to the engine,
  0.2's checker and `personas.als`. An honest persona's devices are in it. The attacker may put any
  key in a persona of its own, an honest device's key included, because an endorsement carries no
  signature from the key it endorses.
- **Revocation uses phases.** ProVerif cannot prove that a table lacks a row, and allows no time
  variable in a restriction. So one stolen device key of one honest persona is revoked at the move
  to phase 1, and a host's handshake that starts in phase 0 finishes in phase 1: the revocation
  lands mid-handshake.

### Lemmas

| Lemma | v1 | v2 | Says |
|---|---|---|---|
| Host-side agreement | A1 | B1 | each admission is of a proof that joiner made, for this room, host, challenge and (v2) both personas, and admits once; only the joiner's own key's theft excuses it |
| The same, network only | A1h | B1h | as above, the host's key also excused |
| Freshness | A2 | B2 | one challenge admits at most once, in any room or session |
| Joiner-side agreement | A3 | B3 | a proof the joiner signs answers a challenge that host key signed, for this room and (v2) host persona |
| Joiner freshness | A3n | | the challenge answered was made for this Hello |
| Injective A3 | A3i | | each proof answers its own challenge |
| Admission seen by the joiner | A4 | B4 | a Welcomed joiner was admitted by that host |
| The room asked for | A5 | B5 | a joiner whose Hello named a room is Welcomed only into it |
| Revocation | | BR | a thief holding a revoked key is not admitted as its persona, even on a handshake begun before |
| Device proof | D1 | D2 | a server accepts a proof once, only as the device made it out: subject, (v2) persona, audience, path, nonce |
| Rigs fire | S1–S3 | S1–S4 | each event a lemma speaks of is reached at all; `false` is the wanted verdict. v2's S4 is BR's control: the straddling host does admit, only not the revoked key |

Because B1 excuses only the admitted key's own theft, it is also the lemma that stealing one device
of a persona never lets the attacker be admitted as another device of it.

### Switches

`admission-v1.pv`: `SIGN_ROOM`, `SIGN_HOST_KEY`, `SIGN_HOST_PEER`, `SIGN_JOINER_PEER` and
`SIGN_HOST_NONCE` drop that field from the proof's signed bytes; `JOINER_CHECKS_NONCE` and
`JOINER_CHECKS_TARGET` are the joiner's checks of a challenge; `DP_SIGN_SUBJECT`,
`DP_SIGN_AUDIENCE` and `DP_SIGN_RESOURCE` drop a device-proof field; `SPEND_ONCE` is the spent set.
Every switch but `JOINER_CHECKS_TARGET` is `true` in the shipped code.

`admission-v2.pv`, where the spec is silent the default is a reading, not a fact:

| Switch | Default | Reading |
|---|---|---|
| `PERSONA_IN_CHALLENGE` | true | the host's persona id is inside the challenge's signed bytes; the spec says only that the challenge "carries" it |
| `PERSONA_IN_PROOF` | true | the joiner's persona id is inside the proof's signed bytes, as the spec says |
| `HOST_PERSONA_IN_PROOF` | false | the proof also names the host's persona; the spec does not say |
| `REVOCATION_AT_DECISION` | true | the host checks revocation when it decides, as the shipped code reads its revocations under the deciding lock; false checks at the Hello |
| `WELCOME_SIGNED` | false | proposed fix: the host signs the Welcome over room, both keys, both personas and both nonces |
| `JOINER_CHECKS_TARGET` | false | proposed fix: the joiner refuses a challenge for another room than its Hello named |
| `DP_SIGN_PERSONA`, `DP_SIGN_SUBJECT`, `DP_SIGN_AUDIENCE`, `DP_SIGN_RESOURCE` | true | the plan's "nonce signature" covers each field |

### Results (2026-12-02, ProVerif 2.05)

`proverif-expected.txt` holds every row, one letter per lemma. The rows that matter:

| Model, switches | Result | Meaning |
|---|---|---|
| v1 as shipped | A1, A1h, A2, A3, A3n, D1 true | the positive control: v1 gives what it is meant to |
| v1 as shipped | A3i false | a challenge delivered twice is signed twice; harmless, since the host spends a challenge once |
| v1 as shipped | A4, A5 false | the Welcome is unsigned, and the joiner never compares the challenge's room with the one it asked for (F3, F4) |
| v1 `SIGN_ROOM=false` | A1 false, A1h true | the planted weakening: with the host's key stolen, a joiner can be admitted to a room it never signed for. The room field matters only under host-key theft; the host nonce covers it otherwise |
| v1 `SIGN_HOST_KEY=false`, `SIGN_HOST_PEER=false`, `SIGN_HOST_NONCE=false` | A1h false | each is load-bearing against the network alone: a relaying host, a mismatched peer id, a replayed proof |
| v1 `SIGN_JOINER_PEER=false` | A1 false, A1h true | load-bearing only under host-key theft |
| v1 `JOINER_CHECKS_NONCE=false` | A3n false | the joiner would answer a replayed challenge |
| v1 any `DP_SIGN_*=false`, `SPEND_ONCE=false` | D1 false | each device-proof field, and the spent set, is load-bearing |
| v2 as specified | B1h, B2, B3, BR, D2 true; B1 false | with the host's key stolen, the joiner can be shown another host persona than the one admitting it (F1) |
| v2 `HOST_PERSONA_IN_PROOF=true` | B1 true | naming the host's persona in the proof closes F1 |
| v2 `PERSONA_IN_CHALLENGE=false` | B1h, B3 false | with no theft at all, the network can swap the host's persona (F2) |
| v2 `PERSONA_IN_PROOF=false` | B1h false | with no theft, the network can admit a joiner as the attacker's persona, which the spec's signed persona prevents |
| v2 `REVOCATION_AT_DECISION=false` | BR false | a revocation that lands mid-handshake is missed when the host checks at the Hello (F5) |
| v2 `DP_SIGN_PERSONA=false` | D2 false | a "nonce signature" that leaves out the persona lets the network re-label a device's hub link (F6) |
| v2 `WELCOME_SIGNED=true`, `JOINER_CHECKS_TARGET=true`, `HOST_PERSONA_IN_PROOF=true` | all true | every proposed fix together |

The findings F1–F6 are written up on #3990.

Known gaps:
- The joiner's own check of the host key against revocations it holds is not modelled.
- `DeviceProof` v2's revocation is not modelled; it has BR's shape.
- Passes (`Grant`), the returning-device path, and timing (ttl, expiry, the admission timeout) are
  out of scope.
- An endorsement by a stolen trusted device is the graph rules' problem, and out of scope here.

## A passkey signing recovery statements (ProVerif)

`passkey-recovery.pv` checks a WebAuthn passkey used as a persona's recovery method, under wall
1.3's amended ruling (#3924): the challenge is the layout's hash, `type` must be `webauthn.get`,
user presence is required, `origin` is ignored, and `rpIdHash` must match the rpId the persona's
commitment covers (#3991, part of #3987). The model's defaults are that ruling. Ruling K1 on #3924
has since added the origin check, so what ships is `ORIGIN_IS_RP=true` (#4021). It asks whoever runs a page the passkey answers to: can
it get a valid recovery signature over a statement it wrote, from a person who thinks they are
logging in? It runs the same way as the admission models, through `run-proverif.sh` and
`check-proverif.sh`.

### What it models

- **The authenticator** follows FIDO2Verif's (Guan et al., ESORICS 2022; `FIDO2.pvl` in
  `CactiLab/FIDO2Verif`). A credential is a private key and an rpId. An assertion signs the rpId's
  hash, the flags, then the hash of the client data, which the browser builds from the type, the
  challenge and the origin.
- **The browser** lets an origin ask only under its own rpId. An origin is `o(rpId, label)`: the
  label stands for a port, a host under the rpId, a related origin, or an associated app.
  `o(R, signL)` is the signing page.
- **The person** signs any statement on the signing page, and touches the key for any other page
  that asks. Every other page is the attacker's and picks its own challenge.
- **The verifier** is `WebAuthnSignature.verify` with the commitment lookup. The attacker's own
  personas may commit any key, an honest passkey's included.

FIDO2Verif's server chooses a fresh challenge, is honest, checks the origin, the TLS binding and
the signature counter, and is the only verifier. The ruling drops all five: the challenge is a
public hash, the page's owner is the adversary, there is no counter, and every peer verifies
offline. It keeps `rpIdHash`. The header lists the abstractions; each widens the attacker.

### Lemmas

| Lemma | Says |
|---|---|
| R1h | a recovery signature by the person's passkey counts on their own persona's statement only if they signed that statement, for that persona, on the signing page |
| R1 | the same for any persona, the attacker's included |
| R2 | every accepted recovery signature had a touch |
| S1, S2 | rigs: the honest path verifies; an attacker page gets an assertion from the passkey. `false` is "reached"; S2 is `true` only when no attacker page can reach the passkey |

### Switches

| Switch | Default | Meaning |
|---|---|---|
| `LAYOUT_HASH_CHECKED`, `RP_ID_CHECKED`, `TYPE_CHECKED`, `UP_CHECKED` | true | the shipped checks; `RP_ID_CHECKED=false` is the ruling before its amendment |
| `PERSONA_IN_LAYOUT` | true | the layout names its persona |
| `ORIGIN_IS_RP` | false | `origin` must be `https://<rpId>`; shipped since #4021 (ruling K1) |
| `ORIGIN_COMMITTED` | false | candidate fix: the commitment covers an origin, and `origin` must equal it |
| `DOMAIN_SEP` | false | candidate fix: the challenge hashes a kuilt-only prefix too |
| `ATTACKER_ON_RP` | true | the attacker serves a page on another origin that may claim the rpId; false is the ruling's "dedicated rpId" |
| `ATTACKER_ON_SIGN_ORIGIN` | false | the attacker serves the signing page itself |
| `AUTH_SCOPES_RP` | true | the authenticator uses a credential only under its own rpId; false is a buggy or hostile passkey provider |
| `SPC_ENABLED` | false | the passkey has the payment extension, so any origin may use it with type `payment.get` |

### Results (2026-12-02, ProVerif 2.05)

Every row is in `proverif-expected.txt`. A `true` holds for any number of passkeys, personas,
statements and pages, in the symbolic model, with the switches as set.

| Switches | Result | Meaning |
|---|---|---|
| `ORIGIN_IS_RP=true` | R1h, R1, R2 true | what ships since #4021: with origin binding on, the attack fails |
| `LAYOUT_HASH_CHECKED=false`, dedicated rpId | R1h, R1 false | positive control: with the layout hash unbound, one honest signature counts for any statement |
| `PERSONA_IN_LAYOUT=false`, dedicated rpId | R1h false | an assertion for one persona would count for another the passkey protects |
| 1.3's ruling, the defaults | R1h, R1 false | a page on any origin that may claim the rpId gets a recovery signature on a statement it wrote (K1) |
| `ATTACKER_ON_RP=false` | all true | with a dedicated rpId, the ruling holds |
| `ORIGIN_COMMITTED=true` | R1h true, R1 false | a committed origin protects the person's own personas only; an attacker persona commits its own origin (K2) |
| `DOMAIN_SEP=true` | R1h, R1 false | a prefix in the challenge does not help: the attacker computes it too |
| `RP_ID_CHECKED=false`, dedicated rpId | all true | the authenticator's own scoping carries it |
| `AUTH_SCOPES_RP=false`, dedicated rpId | R1h true, R1 false | the rpId check matters only against a non-conforming authenticator, and then for the person's own personas only |
| `RP_ID_CHECKED=false,AUTH_SCOPES_RP=false` | R1h, R1 false | the same, without the check |
| `SPC_ENABLED=true,TYPE_CHECKED=false`, dedicated rpId | R1h, R1 false | the `type` check is what stops a payment assertion from any origin |
| `UP_CHECKED=false` | R2 false | an assertion nobody touched for counts |
| `ATTACKER_ON_SIGN_ORIGIN=true` | R1h, R1 false | under every fix: the signing page is the trust boundary |

The findings are written up on #3991. The K1 counterexample is a real assertion whose origin is
not `https://<rpId>`; `WebAuthnSignatureTest.foreignOriginIsRefused` pins that the verifier
refuses it, comparing the origin as a string with no URL parsing. The `expected` file still
names the defaults `shipped`. The model's `ORIGIN_IS_RP=true` rows are the shipped behaviour.

Known gaps:
- A credential's creation is not modelled. It makes a new key, which no persona has committed yet.
- Native passkeys (phase 4) are not modelled. Their `origin` differs by platform, and the shipped
  origin rule refuses them, so they need a rule of their own.
- A signing page that signs whatever the page embedding it asks is the signing page's design, not
  the verifier's, and is out of scope.
