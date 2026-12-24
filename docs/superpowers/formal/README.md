# Formal models of the persona rules

`personas.als` is a small Alloy 6 model of the six rules in
`docs/superpowers/specs/2026-12-01-personas-design.md`, § Persona graph (#3971 S1, #4002),
#4066's reveal rules and option B's honest write included. The spec states those, and since #4105
the engine implements them, with the model's `RevealUnchecked` and `RecoveryWritesAll` as the
engine's mutants of the same names. #4066's guard (no honest writer endorses a committed passkey's
key) is in the engine's writer since #4105, but it sees a passkey only through the rpId the
endorsing device recorded, or one a passkey signature shows. So the theft scenario's assumption holds
in the engine only for an owner whose *endorsing* device recorded the passkey, and the model still
assumes it. The engine's model checker (`SixRulesModelCheckTest`) enumerates a passkey recovery
method in its `PasskeyRecovery` scenario (#4124), where the owner or a thief may endorse the key
behind it. There `RevealUnchecked` reds its `Disjoint` property and `RecoveryWritesAll` reds P5.
The checker does not test the theft assumption either. It cannot build the graph that assumption
rules out (the owner endorses K, the passkey's statement reveals K, the owner endorses T having seen
it, and K revokes T), and its P3 and P10 do not see that graph when handed it: the engine leaves T
trusted, P3 excuses it as a fresh owner sponsor, and P10 asks only that some key answers. That hole
shows only in this model and in `PersonaRevealRulesTest`'s pin of it. The fixed-graph tests
(`PersonaRevealRulesTest`, `PersonaRevealWritesTest`) pin this model's commands. It
searches the rules for counterexamples, so a rule change can be tried in minutes before the Kotlin
model checker and the engine take it. Gradle never builds it, and it proves nothing beyond the
scopes below. The engine and the Kotlin checker (`SixRulesModelCheckTest`) remain the gate.

The ten-rule model it replaces, with its rule variants and their findings (#3987), is in this file's
history before #4002.

The admission handshake and the device proof have their own ProVerif models, in
[a later section](#the-admission-handshake-and-the-device-proof-proverif), and so does a passkey
signing recovery statements, in
[a later section](#a-passkey-signing-recovery-statements-proverif). The grace window, witness
receipts racing a late revocation, has a TLA+ model, in
[the last section](#the-grace-window-tla).

Three models here are not about personas, and all are TLA+. [`publish/`](publish/README.md) is how a
replicator publishes its state to collectors without holding a lock (#4128).
[`nw-link-order/`](nw-link-order/README.md) is the order of what `NwSeam` writes on one link (#4369).
[`election/`](election/README.md) is how a lobby elects a host and hands over to its room (#4335).

## Running it

`.github/scripts/alloy-personas.py` runs every command and checks each verdict against
`personas.expected`, one line per command. The `alloy-personas` CI job runs it on every PR
that is not docs-only, and `ci-required` needs it to pass there. A change to any non-`.md` file in
this directory is never docs-only, so editing the model or its expected verdicts always runs it.
A spec-only `.md` edit to the persona rules is docs-only and does not run the model, so change the
model in the same PR as the rule. A full solve takes about 4 minutes
on CI and about 6 minutes one command at a time on a loaded 16-core laptop. The script downloads the pinned Alloy jar and checks its
SHA-256. It fails on a changed verdict, a timeout, or a command missing from either file. It also
fails when any of the six positive controls below is missing or not SAT, which it checks apart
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
  4–6 then give validity. Recovery methods are roots, never valid keys.
- **Reveals (#4066).** A recovery method committed as a passkey hides the device key behind it
  (`pk`) until a statement it signs reveals it. The roles are disjoint by the rules: a reveal of
  the first key opens nothing (#4025); a reveal does not stand when a standing endorsement of its
  key is in its context; an endorsement does not stand when a standing reveal of its key is in its
  context; and a standing reveal kills every endorsement of its key, which is the only way two
  concurrent statements resolve in either arrival order.
- **Option B (ruled 2026-12-03 on #4066).** A passkey's honest write (`writable`) leaves out every
  standing endorsement of the key behind it, and everything that saw one, as a revoked device's
  write leaves out its revoker. Without it a thief's endorsement of that key, made before the
  passkey's first reveal, refuses every later reveal, and recovery is dead. The accepted cost:
  after the owner's own endorse-then-reveal, the reveal wins and the key stops being a device.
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
  does not hold revokes every adversary key valid in `X`, then endorses a key nobody has named,
  each written honestly from all it has seen (option B). The check: that key is trusted, and no
  thief key is valid.
- **K3:** the recovery method revokes T, then endorses N, each written honestly; the thief may
  name N afterwards. The check: N stays valid.
- **The owner's passkey misuse.** Each scenario assumes only what dropping it shows it needs.
  Recovery and K3 assume the owner commits no passkey to its first key, since #4025 refuses that
  passkey's every reveal; under option B the owner, like the thief, may endorse the key behind a
  committed passkey. Theft assumes instead that no passkey whose key the owner endorsed ever
  signs: that passkey's own reveal kills the endorsement, so the device answering the theft can stop
  being one (`P3P10_six_rec` and `_small` go SAT without it). The narrowest form is assumed: the
  owner may endorse such a key, which is checked, but that passkey then never signs. #4066's
  guard, in the engine's writer since #4105, makes this hold by refusing the endorsement outright on
  a device that recorded the passkey's rpId. A graph from a writer that bypassed it leaves T trusted,
  which `PersonaRevealRulesTest` pins on the engine.
- **#4066 in either order:** endorse then reveal, reveal then endorse, the two concurrent, and the
  owner's honest endorse-then-reveal under option B.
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
| `RevealUnchecked` | the engine before #4105: a device key may reveal as a recovery method and stays a device, and a passkey writes all it saw |
| `RecoveryWritesAll` | option A: the #4066 rules, but a passkey's honest write keeps the endorsements of its own key |

## Scope

- **Theft checks:** 6 statements, 5 keys (with 0 and with 1 recovery method), 28 judgement points;
  `P3P10_six_small` at 5 statements and 4 keys.
- **Recovery and K3 checks:** 7 statements, 5 keys, 24 points.
- **P4, P8:** 6 statements, 5 keys.
- **#4066:** `Disjoint` at 6 statements, 22 points; the order checks at 4 statements, 12 points.

## Results (2026-12-03, Alloy 6.2.0, glucose)

Every counterexample below is the solver's own; none was hand-built. Times are on a 16-core Mac
at a 5-minute load of about 25.

| Command | Result | Meaning |
|---|---|---|
| `P3P10_six`, `P3P10_six_rec`, `P3P10_six_small` | UNSAT | after the owner's honest answer no thief key is valid, with and without a recovery method |
| `P5_six` | UNSAT | recovery establishes a trusted fresh key and leaves no thief key valid, even after the thief endorses the key behind the passkey |
| `K3_six` | UNSAT | the thief naming N after recovery endorsed it cannot remove N |
| `Disjoint_six` | UNSAT | no key a standing reveal names is a valid device, at any point (#4066) |
| `endorseThenReveal_bothRoles` | UNSAT | a reveal over a context holding its key's endorsement never leaves both roles |
| `P4_six`, `P8_six` | UNSAT | standing and kills hold in every superset; a retirement is final, and no device retires a persona with a recovery method |
| `FourKey_six`, `item2_union_neverFalls` | UNSAT | Q2's four-key graph keeps the stolen key out; the union write's answer in item 2 stands |
| `theftAnswerStands`, `recoveryAgainstAThief`, `recoveryPastAThiefsEndorsement`, `k3ThiefNamesN`, `k3PastAThiefsEndorsement`, `honestKeep`, `fourKeyExists`, `item2_union_answerStands` | SAT | non-vacuity: each scenario exists with its subject in play (a thief's revocation standing, a valid thief key for recovery to answer, a thief's endorsement of the passkey's key standing before its first reveal, the thief's revocation of N standing) |
| `recoveryByAP256Method`, `recoveryAgainstTwoThiefDevices`, `k3SecondThiefDevice`, `theftWithAP256MethodSigning` | SAT | scope pins: P5 and K3 keep room for a P-256 recovery method and for two thief devices in play (two valid for recovery to answer; a second one signing a standing statement in K3), and in theft a P-256 method may sign beside a standing answer. The first three were UNSAT under an adversary fact that put every recovery method with no key behind it in the thief's hands; the fourth was UNSAT under a theft assumption that kept P-256 methods from signing. Both read an empty `r.pk` as inside a set, so every predicate over `r.pk` now guards `some r.pk` |
| `endorseThenReveal_revealRefused`, `revealThenEndorse_endorseRefused`, `concurrent_revealKills` | SAT | #4066 in each order: the later statement is refused; concurrent, the reveal kills the endorsement |
| `honestEndorseThenReveal_revealWins` / `honestEndorseThenReveal_kNeverValid` | SAT / UNSAT | option B's accepted cost: after the owner endorses K and then writes honestly with K's passkey, the reveal wins and K is never a valid device |
| `q3_reading2_keptKeyValid` / `q3_reading2_keptKeyInvalid` | UNSAT / SAT | Reading 2: a `keep` on a lower device keeps nothing |
| `K3_noJoinedContext`, `K3_recoveryKillsOnlyWhatItSaw` | SAT | positive control: judging a revocation in its own context alone lets the thief's minted key remove N, and so does dropping rule 3's recovery arm (K3); the engine's `k3ReopensWithoutRule3sJoinedContext` agrees on the first |
| `item2_perStatement_answerFalls` | SAT | positive control: a per-statement honest write signs an answer that does not stand (#3971 item 2) |
| `P8_deviceRetires` | SAT | positive control: letting a device retire breaks P8 |
| `P5_recoveryWritesAll`, `K3_recoveryWritesAll` | SAT | positive control: under option A a thief's endorsement of the key behind the passkey refuses every later reveal, so recovery is dead. `P5_recoveryWritesAll` assumes the owner endorses no passkey's key, so the hole is the thief's. K3 has no seen set, so `K3_recoveryWritesAll` shows only that a context keeping the endorsement is refused |
| `endorseThenReveal_bothRoles_unchecked`, `Disjoint_revealUnchecked` | SAT | the engine before #4105 (`RevealUnchecked`): a key holds both roles (#4066's gap) |

Run one at a time, every command finished in under 130 s; the suite took about 5 to 7 minutes.

Known gaps:
- The honest write is one-step-maximal here and greedy in the engine (see *What it models*).
- The theft scenario answers with one device revocation; P10's recovery answer is P5's scenario.
- P1, P2, P9 and P11 are the Kotlin checker's alone; forks and `prev` are not modelled.

## The admission handshake and the device proof (ProVerif)

Two ProVerif models check the key-proving admission exchange and `DeviceProof` against an attacker
who owns the network and may steal any device's key (#3990, part of #3987).
`admission-v1.pv` is the exchange as it shipped until protocol 17 dropped version 1 (personas Task
10.1), read from the source, and is the positive control.
`admission-v2.pv` is the exchange as the personas spec changes it: Challenge and proof v2 (task
5.1), a joiner admitted as a persona (5.2), the host's persona in the Welcome (5.3), `DeviceProof`
v2 (7.1), and the membership and pass a signed Welcome covers (5.5, spec § A9). Gradle never builds them.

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
- **A host goes on only for a Hello naming no room or its own room**, and signs its own room
  (`admission-v2.pv`'s `Host`). Since #4086 a keyless host still challenges a Hello that names a
  room, but signs no target, so the joiner's F4 check refuses it. With `JOINER_CHECKS_TARGET` on
  this is equivalent to the model's host for B5. Since protocol 17 a host challenges a Hello in
  version 2 alone, so no v1 challenge is left for the model to leave out.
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
| What rides beside the Welcome | | B6 | the membership id and the pass a Welcomed joiner keeps are the ones its host gave that exchange, so a rewritten membership, or a pass stripped or swapped, is refused (spec § A9) |
| Revocation | | BR | a thief holding a revoked key is not admitted as its persona, even on a handshake begun before |
| Device proof | D1 | D2 | a server accepts a proof once, only as the device made it out: subject, (v2) persona, audience, path, nonce |
| Rigs fire | S1–S3 | S1–S5 | each event a lemma speaks of is reached at all; `false` is the wanted verdict. v2's S4 is BR's control: the straddling host does admit, only not the revoked key. S5 is B6's, and a correspondence rather than plain reachability: `JoinerKeeps ==> Compromised(hk)`. False means some run keeps a membership and a pass with the host's key intact, so B6 is not true only because the honest Welcome never arrives. A mutant whose joiner checks the pass's digest against the pass itself, so no honest Welcome is ever kept, reads B6 true and S5 true; reachability alone stayed false there, since a stolen host key still reaches `JoinerKeeps` |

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
| `WELCOME_SIGNS_MEMBERSHIP`, `WELCOME_SIGNS_GRANT` | true | `HostWelcome` version 2 also signs the membership id and the pass's SHA-256 digest (spec § A9). They act only under `WELCOME_SIGNED`. The return kind and previous peer id are signed the same way and left out of the model |
| `JOINER_CHECKS_TARGET` | false | proposed fix: the joiner refuses a challenge for another room than its Hello named |
| `DP_SIGN_PERSONA`, `DP_SIGN_SUBJECT`, `DP_SIGN_AUDIENCE`, `DP_SIGN_RESOURCE` | true | the plan's "nonce signature" covers each field |

### Results (2026-12-03, ProVerif 2.05)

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
| v2 as specified | B6 false | an unsigned Welcome lets the path rewrite the membership or swap the pass |
| v2 `WELCOME_SIGNED=true` | B6 true | version 2 pins the membership and the pass to the exchange |
| v2 `WELCOME_SIGNED=true` with `WELCOME_SIGNS_MEMBERSHIP=false` or `WELCOME_SIGNS_GRANT=false` | B6 false | each is load-bearing: a welcome signed over the exchange alone (version 1) still lets the path rewrite the membership, or strip or swap the pass |
| v2 `WELCOME_SIGNED=true`, `JOINER_CHECKS_TARGET=true`, `HOST_PERSONA_IN_PROOF=true` | all true | every proposed fix together |

The findings F1–F6 are written up on #3990.

Known gaps:
- The joiner's own check of the host key against revocations it holds is not modelled.
- `DeviceProof` v2's revocation is not modelled; it has BR's shape.
- Passes (`Grant`) enter only as an opaque value riding beside the Welcome (B6). Their own
  signatures, the returning-device path, and timing (ttl, expiry, the admission timeout) are out
  of scope.
- An endorsement by a stolen trusted device is the graph rules' problem, and out of scope here.
- A downgrade of the Hello. The protocol version is not signed, so a path can rewrite it. Since
  protocol 17 a host admits 17 alone and refuses any other with `ProtocolMismatch`, and signs no
  version 1 `HostWelcome`; a joiner's `checkWelcome` accepts only version 2 all the same
  (`WelcomeV2Test`). So the rewrite costs the joiner its admission, not the binding. The model has
  one Welcome version per run and does not see this.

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
- **Listed Android app origins** (#4291) need no switch. A verifier may also accept an origin
  equal to one listed `android:apk-key-hash:` value. That is one more signing origin of the rpId,
  trusted like the signing page: whoever holds a listed app's certificate is
  `ATTACKER_ON_SIGN_ORIGIN`, and an associated app that is not listed stays `ATTACKER_ON_RP` and is
  still refused. The cost is trust: in Android's Credential Manager to write those origins honestly,
  and one more trusted origin per listed certificate.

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
- Native passkeys (phase 4) are covered only as far as listed Android app origins go (*What it
  models*). An Android app's assertion carries its `android:apk-key-hash:` origin and counts only
  where a verifier lists it. An Apple app's is believed to carry `https://<rpId>`, on one forum
  observation (#4028), and nothing here checks that.
- A signing page that signs whatever the page embedding it asks is the signing page's design, not
  the verifier's, and is out of scope.

## The grace window (TLA+)

`grace.tla` is a TLA+ state machine of one race: a thief's revocation and the owner's answer, each
receipted by a witness, judged by the six rules plus witness order (#3989, part of #3987). Witness
order is the ten-rule set's rule 8, which the spec moves to phase 4 (§ Phase 4); v1 refuses
witnesses, so nothing here touches a v1 verdict. Concurrent writes in general are left to the Kotlin
checker's P1. Gradle never builds the model, and no CI job runs it yet.

### Running it

Nothing is installed. Download TLC 1.7.4 to a scratch directory and check its hash:

```bash
curl -sSL -o $SCRATCH/tla2tools.jar \
  https://github.com/tlaplus/tlaplus/releases/download/v1.7.4/tla2tools.jar
shasum -a 256 $SCRATCH/tla2tools.jar
# 936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88
```

Then run every config, or name some:

```bash
TLA2TOOLS=$SCRATCH/tla2tools.jar OUT=$SCRATCH/grace JAVA=$HOME/.sdkman/candidates/java/25.0.2-tem/bin/java \
  docs/superpowers/formal/check-grace.sh [grace_f3_control.cfg ...]
```

`check-grace.sh` copies the model into `OUT`, runs TLC there under `timeout 1200`, and compares
each config's verdict with `grace.expected`: `holds` when TLC finds no error, `violated` when it
prints a trace. The trace is in `OUT/<config>.log`. The whole file takes about 4 minutes.

### What it models

- **Statements:** the inception (`O`, trusted, and the witnesses it lists), endorse, revoke with
  `keep`, and, for F3's control only, an amendment adding a witness. Every device is trusted. The
  six rules are encoded as `personas.als` encodes them; standing, kills and validity are recomputed
  in every state, since rule 8 reads receipts that arrive later.
- **Rule 8,** with these readings: a late statement does not stand; a statement in the
  revocation's own context is never late; the revocation must have had authority in its own
  context but need not survive rule 8 itself, so two witnesses ordering a race opposite ways void
  both (#3970's reading G); lateness is judged inside whatever set is being judged.
- **The race:** the owner endorsed `T` (and `O2`, in some configs) before the theft. The thief
  signs with `T`, mints `T2`, revokes owner keys with any `keep`, and amends. The owner answers by
  revoking a thief key it has seen, written honestly. The honest witness `W` receipts at the
  current time; the network decides when it is shown each statement. A witness the thief added,
  `Wx`, receipts anything at any time.
- **Abstractions,** each widening the thief: no dots, `prev` or holding, so a context is any set
  closed under contexts; the thief picks any context its signer has authority in; the thief picks
  what the owner has seen. The narrowings are in the header: every device trusted, a fixed owner
  history, two thief keys, one honest witness.
- **Constants:** `SecondOwner`, `IncWit` (the inception's witnesses), `AmendWitness` (`TRUE` is F3's
  rule before the ruling: an amendment's witness counts, unjudged), `G` (the grace window), and the
  bounds `MaxTime`, `MaxThief`, `MaxAnswers`.

### Properties

| Invariant | Says |
|---|---|
| `P10Window` | if the owner revoked `T` inside the window, no thief key is valid. *Inside the window*: every inception witness that receipted a standing revocation of the answering key, one the answer was concurrent with, also receipted the answer, at most `G` later |
| `P10Receipted` | if every inception witness receipted the owner's answer, at any time, no thief key is valid (N3 says not) |
| `NoRace` | non-vacuity: no state has the thief's revocation of the answering key standing, receipted first, and the owner's answer receipted later inside the window. `violated` is the wanted verdict |

### Results (2026-12-03, TLC 1.7.4, Java 25)

Every config has `G = 1` and `MaxTime = 2`. Times are on a 16-core Mac at loads between 30 and 86.

| Config | Invariant | Owner devices, thief statements, owner answers | Verdict | Distinct states | Time |
|---|---|---|---|---|---|
| `grace_p10_window` | `P10Window` | O, O2; 2; 1 | holds | 11.5 M | 65 s |
| `grace_p10_window_thief3` | `P10Window` | O; 3; 1 | holds | 22.5 M | 118 s |
| `grace_race_reachable` | `NoRace` | O, O2; 2; 1 | violated: the race is reached | 34 k | 2 s |
| `grace_f3_control` | `P10Window`, `AmendWitness` | O, O2; 2; 1 | violated: positive control, F3's graph (`T` revokes O keeping `T`, adds witness `Wx`, which receipts only that revocation) keeps `T` | 12 k | 1 s |
| `grace_n3_past_window` | `P10Receipted` | O, O2; 2; 1 | violated: positive control, N3 (the thief's revocation receipted at 0, the owner's answer at 2) keeps `T` | 103 k | 2 s |
| `grace_g1_two_answers` | `P10Window` | O; 3; 2 | violated: finding G1, below | 1.4 M | 24 s |

A `holds` means no counterexample within those bounds, not a proof.

### Finding G1: a later receipt voids the owner's second answer

With rule 8 in the honest write, P10 fails inside the window as soon as the owner answers each thief
key with its own revocation. TLC's shortest trace, at any grace window, all receipts at time 0:

1. `inc(O)`; `O→T`. T is stolen.
2. `T→T2`; `T2: rev(O, keep{T})`, context `{inc, O→T, T→T2}`.
3. The owner, not yet holding `T2`'s revocation, answers `O: rev(T2)` from `{inc, O→T, T→T2}`. W
   receipts it.
4. The owner now holds `T2`'s revocation of O. W has receipted a revocation of `T2` and not this
   statement, so rule 8 makes it late, and the honest write keeps it. The owner signs
   `O: rev(T)` from all five statements.
5. W receipts `T2`'s revocation, then the owner's `rev(T)`. Every receipt is at the same time, so
   nothing is late any more.

`T2`'s revocation now stands, so O has no authority in its second answer's context, and the answer
does not stand. The first-key revocation keeps `T`, nothing kills `O→T`, and the thief holds `T`.
Both owner answers were inside the window.

Rule 8 is not monotone (#3977), and the honest write reads it: authority bought from a missing
receipt is withdrawn when the receipt arrives. With one owner answer, P10 holds at the same bound
(`grace_p10_window_thief3.cfg`). This is a design question for phase 4, recorded on PR #4048; the
model does not try a fix.

### Known gaps

- Recovery methods, retirement and amendments other than F3's are not modelled; P5 with a
  witness is not checked.
- One honest witness. Two witnesses that order a race opposite ways are a reading, not a check.
- Trace validation, checking traces the engine emits against this model, is not built, so the
  model can drift from the engine. v1's engine has no witnesses to trace yet.
