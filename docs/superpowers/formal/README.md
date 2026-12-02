# Formal models of the persona rules

`personas.als` is a small Alloy 6 model of rules 1–10 in
`docs/superpowers/specs/2026-12-01-personas-design.md`, § Persona graph (#3988, part of #3987). It
searches the rules for counterexamples, so a rule change can be tried in minutes before the Kotlin
model checker (task 0.2, #3919) and the engine take it. Gradle never builds it, and it proves
nothing beyond the scopes below. The engine and 0.2's checker remain the gate.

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

## Results

See the PR that added this directory (#3994) and the comments on #3987. Each counterexample is the
solver's own; none was hand-built.
