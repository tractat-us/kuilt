# Formal models of the persona rules

`personas.als` is a small Alloy 6 model of the six rules in
`docs/superpowers/specs/2026-12-01-personas-design.md`, § Persona graph (#3971 S1, #4002). It
searches the rules for counterexamples, so a rule change can be tried in minutes before the Kotlin
model checker and the engine take it. Gradle never builds it, and it proves nothing beyond the
scopes below. The engine and the Kotlin checker (`SixRulesModelCheckTest`) remain the gate.

The ten-rule model it replaces, with its rule variants and their findings (#3987), is in this file's
history before #4002.

The admission handshake and the device proof have their own ProVerif models, in
[a later section](#the-admission-handshake-and-the-device-proof-proverif), and so does a passkey
signing recovery statements, in
[the last section](#a-passkey-signing-recovery-statements-proverif).

## Running it

`.github/scripts/alloy-personas.py` runs every command and checks each verdict against
`personas.expected`, one line per command. The `alloy-personas` CI job runs it on every PR
that is not docs-only, and `ci-required` needs it to pass there. A change to any non-`.md` file in
this directory is never docs-only, so editing the model or its expected verdicts always runs it.
A spec-only `.md` edit to the persona rules is docs-only and does not run the model, so change the
model in the same PR as the rule. A full solve takes about 4 minutes
on CI and about 70 s on a 16-core laptop. The script downloads the pinned Alloy jar and checks its
SHA-256. It fails on a changed verdict, a timeout, or a command missing from either file. It also
fails when any of the seven positive controls below is missing or not SAT, which it checks apart
from the file. It needs Java 17 or newer.

```bash
JAVA_HOME=$HOME/.sdkman/candidates/java/25.0.2-tem python3 .github/scripts/alloy-personas.py
python3 .github/scripts/alloy-personas.py --only P5_six,P8_deviceRetires   # a few commands
```

**A PR that changes the persona rules updates `personas.als` and `personas.expected` together.**
`--write-expected` rewrites the file from a run. Read every line that moved, and say in the PR
body which verdicts changed and why.

To run one command by hand, download `org.alloytools.alloy.dist.jar` from the
[AlloyTools releases](https://github.com/AlloyTools/org.alloytools.alloy/releases) (the script
pins the version) to a scratch directory, then:

```bash
JAVA_HOME=$HOME/.sdkman/candidates/java/25.0.2-tem
timeout 1800 $JAVA_HOME/bin/java -jar /path/to/alloy.jar exec -f -s glucose -t text \
  -o /tmp/alloy-out/P5_six -c P5_six docs/superpowers/formal/personas.als
```

`exec` writes into a directory named after the model unless you pass `-o`, so point `-o` outside
the repo. A `check` that prints `SAT` found a counterexample, which the solution file lists. `UNSAT`
means none exists within the scope.

## What it models

- **Statements:** v1's inception (first key and recovery methods, no witnesses), endorse, revoke
  (with `keep`) and retire, each with one signer. Each has a context: a strict, down-closed prefix
  of the graph. Amendments, abandons, witnesses and receipts are phase 4.
- **`valid(X)`** is computed for every context, for each pair of contexts rule 3 joins, and for the
  whole graph. A statement stands when its signer had authority in its own context (rules 1, 2).
  A standing revocation kills an endorsement of its key that it saw, any endorsement when a
  recovery method signed it, or one whose contexts joined leave the revoker trusted (rule 3). Rules
  4–6 then give validity. Recovery methods are roots, never valid keys. `Device` and `Recovery`
  are disjoint by construction. The implementation enforces it for the first key only: since the
  ruling on #4019 an inception that commits its own first key as a recovery method is refused, and
  since #4025 the first key's passkey assertion opens no commitment, because a passkey commitment
  hides its key. An endorsed key whose passkey the inception commits can still be both (#4066).
  The model has no reveals: a recovery method is known from the inception on, so the first-key
  refusal is the implementation's to keep, and the Kotlin tests gate it.
- **Left out**, all of which only widens what the adversary can do: dots, `prev` chains, forks,
  holding, and the appearance rule for a revoked key (a thief may name a key before it sees it).
- **The honest write** is a union: the writer's own path, with authority, and maximal against
  adding one more statement it saw. The engine's greedy pass need not be maximal, so the Kotlin
  checker, which runs that pass, is the gate for it.
- **Not modelled from the rulings of 2026-12-02 on #3971.** Ruling A (the writer needs authority
  on its own path before any join) is not encoded: `honestCtx` asks for authority in the context it
  picks, so here a join may still lend it. That widens the honest writer, so a check of what the
  owner can do (theft, recovery) may hold here and not under A; the Kotlin checker gates A. Ruling B (signer arity per
  kind) needs nothing: every statement here has one signer, which is the stored form B fixes, and
  P12 runs only in the Kotlin checker, through its merge model.

### Scenarios

- **Theft (P3, P10):** the owner endorsed T as trusted, before the theft (no owner endorsement's
  context holds a thief statement), and T is stolen. The owner answers with one revocation of T by
  an owner device, written honestly. Every other statement is the thief's, who holds every key the
  owner never made but forges no owner signature. The check: no thief key is valid.
- **Recovery (P5, restated):** in any graph `X` that is not retired, a recovery method the thief
  does not hold revokes every adversary key valid in `X`, from all of `X`, then endorses a key
  nobody has named. The check: that key is trusted, and no thief key is valid.
- **K3:** the recovery method revokes T, then endorses N; the thief may name N afterwards. The
  check: N stays valid.
- **P4, P8:** standing and kills between nested contexts; a standing retirement is final, and with
  a recovery method no device retirement stands.
- **Fixed graphs from #3971:** item 2 (the honest write on the union), Q2's four-key graph and Q3
  (Reading 2).

### Mutants

Each `Flag` weakens one rule; with none set the model is the six rules.

| Flag | Weakens |
|---|---|
| `NoJoinedContext` | rule 3 judged in the revocation's own context only, so it kills every endorsement it did not see (the engine's `SixMutant` of that name) |
| `RecoveryKillsOnlyWhatItSaw` | rule 3 loses "a recovery method signed it" |
| `PerStatementWrite` | the honest write checks each statement alone, with its own path |
| `DeviceRetires` | rule 2 lets a trusted device retire when a recovery method is committed |

## Scope

- **Theft checks:** 6 statements, 5 keys (with 0 and with 1 recovery method), 28 judgement points;
  `P3P10_six_small` at 5 statements and 4 keys.
- **Recovery and K3 checks:** 7 statements, 5 keys, 24 points.
- **P4, P8:** 6 statements, 5 keys.

## Results (2026-12-02, Alloy 6.2.0, glucose)

Every counterexample below is the solver's own; none was hand-built. Times are on a 16-core Mac
at a 5-minute load of about 8.

| Command | Result | Meaning |
|---|---|---|
| `P3P10_six`, `P3P10_six_rec`, `P3P10_six_small` | UNSAT | after the owner's honest answer no thief key is valid, with and without a recovery method |
| `P5_six` | UNSAT | recovery establishes a trusted fresh key and leaves no thief key valid |
| `K3_six` | UNSAT | the thief naming N after recovery endorsed it cannot remove N |
| `P4_six`, `P8_six` | UNSAT | standing and kills hold in every superset; a retirement is final, and no device retires a persona with a recovery method |
| `FourKey_six`, `item2_union_neverFalls` | UNSAT | Q2's four-key graph keeps the stolen key out; the union write's answer in item 2 stands |
| `theftAnswerStands`, `recoveryAgainstAThief`, `k3ThiefNamesN`, `honestKeep`, `fourKeyExists`, `item2_union_answerStands` | SAT | non-vacuity: each scenario exists with its subject in play (a thief's revocation standing, a valid thief key for recovery to answer, the thief's revocation of N standing) |
| `q3_reading2_keptKeyValid` / `q3_reading2_keptKeyInvalid` | UNSAT / SAT | Reading 2: a `keep` on a lower device keeps nothing |
| `K3_noJoinedContext`, `K3_recoveryKillsOnlyWhatItSaw` | SAT | positive control: judging a revocation in its own context alone lets the thief's minted key remove N, and so does dropping rule 3's recovery arm (K3); the engine's `k3ReopensWithoutRule3sJoinedContext` agrees on the first |
| `item2_perStatement_answerFalls` | SAT | positive control: a per-statement honest write signs an answer that does not stand (#3971 item 2) |
| `P8_deviceRetires` | SAT | positive control: letting a device retire breaks P8 |

Every command finished in under 70 s.

Known gaps:
- The honest write is one-step-maximal here and greedy in the engine (see *What it models*).
- The theft scenario answers with one device revocation; P10's recovery answer is P5's scenario.
- P1, P2, P9 and P11 are the Kotlin checker's alone; forks and `prev` are not modelled.

## A short reason that a seen key is dead (#4068)

A host that has seen an honest device H must learn when H is dead. When the only reason is a
revocation by a stolen trusted key T, the host today needs that revocation's whole history, and the
thief decides how long that is (#4047, #4068). The candidate rule, option 2 on #4068, sends the
revocation with only part of its history: T's endorsement path. This section models that candidate.
The engine does not implement it, and nothing here changes the six rules.

### What it models

- **Where the history sits.** The engine judges a statement in its context's closure, never its
  `prev` chain: `stands` and `kills` read `ctx(...)` in `PersonaRules.kt`, and `prev` decides only
  when a statement stops being held. A thief whose context leaves out its own earlier statements
  is judged without them already. But a thief can name its own last statement in the context,
  which puts its whole history inside the revocation's context. So a short reason has to judge the
  revocation in **part of its context**, and that is what the model does.
- **`Short`** picks one revocation `sr` and a part `smem` of its context: closed under contexts,
  with the inception in it. The host judges `sr` in `smem` alone and every other statement as
  always. The presenter picks `smem`, and the host checks only that the signer has authority there.
  Nothing forces `smem` to be T's endorsement path, which widens what a lying presenter can do.
- **Kills.** A short reason kills an endorsement of H that `smem` holds (it saw it), or every one
  when a recovery method signed it. It never claims rule 3's joined-context kill. That arm left out
  can only cost the host a kill, never add one, and #4068's attack needs only the first.

### Results (2026-12-03, Alloy 6.2.0, glucose)

Scope for every command: 5 statements, 4 keys (devices and recovery methods together), 17 points,
6 pairs. Run by hand, the condition check (`short_underCondition`) is also UNSAT at 5 statements
and 5 keys (70 s), but at 6 statements and 5 keys it did not finish in 580 s on a 16-core laptop at
a 5-minute load near 13, so the gated scope stays at 5 and 4. Each new command takes under 90 s
here, and the earlier commands have scope `0 Short`, so their times do not move. The condition's soundness
does not rest on the scope: the argument below is general, and the check confirms it at the scope.

| Command | Result | Meaning |
|---|---|---|
| `short_sound` | SAT | **Question 1: no.** Judging a revocation in part of its context can make it stand when the whole graph says it does not |
| `short_selfCut` | SAT | positive control, the counterexample that matters: T first cuts its own chain, then revokes H. The solver has found both ways to cut it: T revokes itself (rule 3), or T revokes the first key without keeping itself (rule 5). H stays valid through a recovery method's endorsement, and T's revocation of H does not stand. A short reason that leaves out the cut shows that revocation standing and killing H's endorsement, so the host believes H is dead |
| `short_revokedSignerElided` | SAT | the owner revoked T, and T's context saw it. Leaving the owner's revocation out makes T's revocation of H stand |
| `short_ownRetirement` | SAT | T retired the persona (no recovery method), then revoked a key. Harmless for H: in the whole graph a retirement leaves no key valid anyway |
| `short_underCondition` | UNSAT | **Question 2.** The short reason never counts more than the whole graph when nothing it leaves out is a standing retirement, or a standing revocation of a key `smem` mentions |
| `short_condition_noRetireHalf`, `short_condition_noRevokeHalf` | SAT | positive controls: drop either half of the condition and the check finds a counterexample |
| `short_attackShape` | SAT | non-vacuity: #4068's attack meets the condition. T's left-out revocations name keys `smem` never mentions, and the short reason kills the owner's endorsement of H |
| `short_isAFork` | UNSAT | a short reason is judged exactly as a revocation T could sign itself from `smem` |
| `short_forkInPlay` | SAT | non-vacuity: a revocation that does not stand next to one by the same key, from the shown part, that does |

**Why the condition is sound in any scope.** Say T has authority in `smem` through a chain of
endorsements, each standing and unkilled there. Whether a revocation kills an endorsement depends
only on those two statements, never on the set around them. So in the whole context, only a standing
revocation of a key on that chain or of the first key can break the chain, or a standing retirement
can end it. Every such key appears in `smem`. A revocation of it inside `smem` would already have
broken the chain there, and the condition excludes one outside. A kill the short reason claims is of
an endorsement in `smem`, so in the whole context too, or by a recovery method, which kills there
as well.

**Can the host check it?** No. The condition is about the statements left out, so the host needs at
least their layouts, and to know the list is complete it needs T's `prev` chain. That is T's whole
history again, the size the thief sets. The presenter can check it, since it holds the whole graph,
but a lying presenter does not have to.

**What a lying presenter gains.** `short_isAFork` shows the short reason is judged as if T had
signed the same revocation from `smem` alone. The six rules already let a thief do that: a fork
stands or falls in its own context (Decided 28). So the short reason gives the thief no verdict it
could not get by forking. What it does cost is agreement. With a fork, every replica holding the
graph agrees that H is dead and reports the fork. With a short reason that fails the condition, the
host alone believes H is dead, and changes its mind when the rest of T's history arrives. So at the
host, standing is no longer permanent (P4).

### What an engine change would need

- A rule for which part of a context a short reason may show, and a holding exception so that a
  revocation shown that way is judged without the rest of its context and its `prev` chain.
- A decision on the disagreement above: accept that the host's verdict on H may flip back when the
  rest arrives, or change rule 1 so the whole graph agrees. That change would say a revocation stands
  when its signer had authority in **some** closed part of its context. Forks already give a thief
  that power, but the change weakens the self-cut (#4010 ruling D) and needs P3, P4, P5, K3 and P8
  re-checked here first. This slice does not model it.
- `short_selfCut` as an engine test: a fixed graph on which a host holding the short reason must
  either refuse it or agree with the whole graph.

Cost of this track: about 2 hours, most of it reading where the engine puts `prev`. Upkeep: one
`Short` signature and five predicates; a rule change to standing or kills touches `standsShort`
and `killsShort`.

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
commitment covers (#3991, part of #3987). Ruling K1 on #3924 then added the origin check: since
#4021 a signature counts only when `origin` is exactly `https://<rpId>`. The model's defaults are
what ships, `ORIGIN_IS_RP=true`; `ORIGIN_IS_RP=false` is 1.3's ruling alone, kept as the control
that must still find the origin attack (#4024). It asks whoever runs a page the passkey answers to: can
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
| `ORIGIN_IS_RP` | true | `origin` must be `https://<rpId>`, shipped since #4021 (ruling K1); false is the verifier before it |
| `ORIGIN_COMMITTED` | false | candidate fix: the commitment covers an origin, and `origin` must equal it |
| `DOMAIN_SEP` | false | candidate fix: the challenge hashes a kuilt-only prefix too |
| `ATTACKER_ON_RP` | true | the attacker serves a page on another origin that may claim the rpId; false is the ruling's "dedicated rpId" |
| `ATTACKER_ON_SIGN_ORIGIN` | false | the attacker serves the signing page itself |
| `AUTH_SCOPES_RP` | true | the authenticator uses a credential only under its own rpId; false is a buggy or hostile passkey provider |
| `SPC_ENABLED` | false | the passkey has the payment extension, so any origin may use it with type `payment.get` |

### Results (2026-12-02, ProVerif 2.05)

Every row is in `proverif-expected.txt`. A `true` holds for any number of passkeys, personas,
statements and pages, in the symbolic model, with the switches as set.

What ships, an attacker page on another origin that may claim the rpId included:

| Switches | Result | Meaning |
|---|---|---|
| the defaults | R1h, R1, R2 true | what ships since #4021: the attacker page still gets an assertion, and it no longer counts |
| `LAYOUT_HASH_CHECKED=false` | R1h, R1 false | positive control: with the layout hash unbound, one honest signature counts for any statement |
| `AUTH_SCOPES_RP=false` | R1h true, R1 false | against a non-conforming authenticator the person's own personas hold; an attacker persona's do not |
| `RP_ID_CHECKED=false,AUTH_SCOPES_RP=false` | R1h, R1 false | the same, without the rpId check |
| `SPC_ENABLED=true,TYPE_CHECKED=false` | all true | the origin check alone refuses a payment assertion from another origin |
| `ATTACKER_ON_SIGN_ORIGIN=true` | R1h, R1 false | under every fix: the signing page is the trust boundary |

The verifier before #4021, 1.3's ruling alone (`ORIGIN_IS_RP=false` in every row). Each row keeps the
verdict it had when this was the default:

| Switches, besides `ORIGIN_IS_RP=false` | Result | Meaning |
|---|---|---|
| none | R1h, R1 false | positive control: a page on any origin that may claim the rpId gets a recovery signature on a statement it wrote (K1) |
| `ATTACKER_ON_RP=false` | all true | with a dedicated rpId, the ruling holds |
| `LAYOUT_HASH_CHECKED=false`, dedicated rpId | R1h, R1 false | with the layout hash unbound, one honest signature counts for any statement |
| `PERSONA_IN_LAYOUT=false`, dedicated rpId | R1h, R1 false | an assertion for one persona would count for another the passkey protects |
| `ORIGIN_COMMITTED=true` | R1h true, R1 false | a committed origin protects the person's own personas only; an attacker persona commits its own origin (K2) |
| `DOMAIN_SEP=true` | R1h, R1 false | a prefix in the challenge does not help: the attacker computes it too |
| `RP_ID_CHECKED=false`, dedicated rpId | all true | the authenticator's own scoping carries it |
| `AUTH_SCOPES_RP=false`, dedicated rpId | R1h true, R1 false | the rpId check matters only against a non-conforming authenticator, and then for the person's own personas only |
| `RP_ID_CHECKED=false,AUTH_SCOPES_RP=false`, dedicated rpId | R1h, R1 false | the same, without the check |
| `SPC_ENABLED=true,TYPE_CHECKED=false`, dedicated rpId | R1h, R1 false | the `type` check is what stops a payment assertion from any origin |
| `UP_CHECKED=false` | R1h, R1, R2 false | an assertion nobody touched for counts |

`UP_CHECKED=false` and `RP_ID_CHECKED=false` stay on the old verifier because the shipped one
masks them: with the origin check on, each leaves every lemma true. In the model only the signing
page can produce `https://<rpId>`, and it always asks for a touch under the right rpId, so the
origin check alone carries R2 and the rpId. Their tests in `WebAuthnSignatureTest` still pin them.

The findings are written up on #3991. The K1 counterexample is a real assertion whose origin is
not `https://<rpId>`; `WebAuthnSignatureTest.foreignOriginIsRefused` pins that the verifier
refuses it, comparing the origin as a string with no URL parsing.

Known gaps:
- A credential's creation is not modelled. It makes a new key, which no persona has committed yet.
- Native passkeys (phase 4) are not modelled. Their `origin` differs by platform, and the shipped
  origin rule refuses them, so they need a rule of their own.
- A signing page that signs whatever the page embedding it asks is the signing page's design, not
  the verifier's, and is out of scope.
