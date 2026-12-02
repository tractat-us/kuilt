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
