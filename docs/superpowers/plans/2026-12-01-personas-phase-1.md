# Personas, phase 1: personas in rooms. Implementation Plan

> **For agentic workers:** execute task by task under `worktree-dispatch`, one fresh worker per task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** An app can mint a persona, join and host rooms as it, and have a room recognise it again on every target, with two personas on one device presenting nothing at kuilt's layer that links them.

**Architecture:** `:kuilt-identity` gains the persona: signed statements with signer lists, a `PersonaId` that is the hash of the inception's layout, and a `PersonaGraph` whose validity is a pure function of the statements it holds (rules 1–10 of the spec). Causality is `:kuilt-crdt`'s (Decided 27): every signing key is a `ReplicaId`, every statement carries a `Dot`, a `VersionVector` context and `prev`, the hash of its signer's previous statement, and two statements under one dot remove the key. Rules are settled first by a bounded model checker, which also runs against the shipped rule engine afterwards. Key stores gain per-persona keys under random local handles. `Grant` goes to v2 (key-or-persona subject and issuer). `:kuilt-session` carries Challenge v2 / Proof v2 and the presented graph part, puts `Member.persona` on the roster and makes "who am I acting as" a required argument. `:kuilt-websocket`'s hub proof goes to v2.

**Tech Stack:** Kotlin Multiplatform (JVM, Android, iOS, macOS, wasmJs). `:kuilt-crdt` (`ReplicaId`, `Dot`, `VersionVector`, `DotContext`, `Causal`, `DotFun`). cryptography-kotlin (SHA-256, ECDSA P-256, ECDH P-256, as `:kuilt-identity` already uses). `:kuilt-store` (`DurableStore`). `:kuilt-conformance` suites. `:kuilt-identity-test` (`FakeKeyScheme`, `fakeKeyStore`). `:kuilt-test` (`assertAll`).

**Spec:** `docs/superpowers/specs/2026-12-01-personas-design.md` at `47112945ce` or later (Draft PR #3914, issue #3907). It builds on `docs/superpowers/specs/2026-11-12-identity-key-bound-admission-design.md` (*the admission spec*). Decided 1–27 are binding. The spec lists P9 before P8; that is a typo, and this plan reads them in order: P8 retirement, P9 equivocation. Its rules are 1–10: rule 9 is equivocation and rule 10 is retirement. The spec's earlier rule sets, which the model checker's positive control must reject, are in this branch's history: the first draft at `02c7eba7a9`, the second draft with its whole-set retirement rule at `829219140c` (`git show 829219140c:docs/superpowers/specs/2026-12-01-personas-design.md`, § *Revocation, with no server ordering it*).

## Rulings for this plan (Iain, 2026-12-01, from the dispatch arguments)

1. **An epic, one GitHub sub-issue per task.** Each task below is one PR, one worker, one behaviour move. Its title line is the sub-issue title; its **Depends on** line is the sub-issue's blocking set.
2. **Task 0.2 gates every format-freezing task.** No golden vector lands before 0.2 has merged green. Its positive control is that the checker rejects the two rule sets the Fable review broke, with the review's counterexamples C1–C4 and R1–R2 (mapping below), and the first draft with its builder-check counterexample.
8. **Dots, contexts and hash chains (Decided 27, 2026-12-01).** The model checker models `dot`, `context` and `prev` and proves P9. Statement layouts carry them instead of hash parents. The storage tasks add a durable `seq` and last hash per key, written before a statement leaves the device.
3. **Key stores: one task per platform** (JVM file, iOS Keychain, macOS file, Android Keystore, wasmJs WebCrypto) plus the conformance-suite task.
4. **`ProtocolVersion` + 1 per wire PR**, not per release.
5. **Every public primitive updates the `kuilt-primitives` skill reference and the cookbook in the same PR** (AGENTS.md).
6. **Public-API changes run `updateKotlinAbi`** and the PR body says which change the dump records.
7. **Local gate:** `./gradlew jvmTest macosArm64Test rootGuards --no-watch-fs`, plus `checkKotlinAbi` for cinterop modules.

## The counterexamples the checker must reproduce (ruling 2)

Given by the coordinator from the Fable review, 2026-12-01, and quoted verbatim. Notation: O inception key, T trusted key, RM recovery method, W witness, X→Y endorse, rev(X by Y, keep{…}). They are stated over an unordered set; under Decided 27 each becomes a graph by giving every statement its signer's next dot, a context covering what the signer had seen, and `prev`.

> Against the SECOND-draft rules (unordered set, commit 829219140c):
> - C1: O→T; T stolen; rev(O by T, keep{T}); amend(+RMx) signed by T alone; rev(O by RMx); rev(T by O). Two consistent fixed points: (A) amendment counts, RMx strips O, T valid — thief keeps; (B) O's revocation counts, T falls, RMx never exists.
> - C2: inception lists W; O→T; T stolen; rev(O by T, keep{T}) receipted W#7; rev(T by O) receipted W#9. Rule 6 discounts the owner's revocation; valid = {T}: first mover keeps. (Without W the same set gives ∅.)
> - C3: O→A, O→B (trusted); A→X, B→X; rev(A by O), rev(B by O). X is a descendant of neither, so valid and trusted: revoked keys jointly mint a live key; also a key that fell returns when a second endorsement arrives.
> - C4: RM→N after total loss; rev(oldTablet by N) — N has no path to O, so is vacuously everyone's descendant and the keep-less revocation removes N itself. And: O→T, O→P0(ordinary), rev(P0 by T), rev(T by RM): P0's only revocation is voided, so P0 is valid again.
> - R1: retirement signed by a "valid trusted key" voids all keys → signer invalid → retirement uncounts (liar loop).
> - R2: (reading A) T retires, later rev(T by O/RM) uncounts the retirement and the persona returns; (reading B) any ever-trusted key retires a persona protected by an RM, and the owner cannot undo it.
> - Also H2: O→L; L→P concurrent with rev(O by L2, keep{L,L2}) — P removed because not kept.
> The FIRST-draft rule (revocation removes every key outside keep): A endorses B, C; rev(C by B, keep{A,B}) concurrent with A→D (unaware) — D dies though unrelated.

Each is pinned to the property it breaks. The rule set is the one at `829219140c` unless the row says otherwise.

| Label | Rule set | Property it breaks |
|---|---|---|
| C1 | second draft | P1 (two fixed points: no single answer) |
| C2 | second draft, rule 6 | P3 (first mover keeps) |
| C3 | second draft | P3 and P4 (revoked keys mint a live key; a fallen key returns) |
| C4 | second draft | P5 (first graph), P4 (second graph: P0 returns) |
| R1 | second draft, rule 7 | P1 (no fixpoint) |
| R2 | second draft, rule 7 | P8 (reading A: retirement uncounts; reading B: a key retires a persona with an RM) |
| H2 | second draft | none of P1–P9; a fixture showing the candidate keeps `P` (0.1) |
| FD | first draft, `02c7eba7a9` | none of P1–P9; a fixture showing the candidate keeps `D` (0.1) |

H2 and FD are over-removals, which no safety property states. They are positive cases for the candidate in 0.1, and negative fixtures for their own rule sets in 0.2, but no property-based control.

## Plan decisions

These are the builder's calls the spec leaves open. Reviewers may challenge them; workers do not change them.

- **`:kuilt-identity` takes an `api` dependency on `:kuilt-crdt`** (Task 1.1), since `Dot`, `VersionVector` and `ReplicaId` appear in public statement types. The edge is legal: per AGENTS.md's module table `:kuilt-crdt` depends only on kotlinx-serialization and `:kuilt-math`, never on a kuilt module above it, so no cycle forms and nothing points back into `:kuilt-core`. The same PR edits `:kuilt-identity`'s AGENTS.md row ("Depends on `:kuilt-store`…" gains `:kuilt-crdt`, `api`, and the reason), the dependency paragraph of `kuilt-identity/module.md`, and the `"kuilt-identity"` branch of `moduleDescription()` in `build-logic/src/main/kotlin/kuilt.publish.gradle.kts` only if that text names dependencies (today it does not). It then reruns `python3 .github/scripts/llms-txt.py`.
- **A key's replica is its `did:key` string:** `ReplicaId(key.value)`. In a layout, a dot is the signer's 33-byte compressed point and an 8-byte big-endian `seq`; a context is a list of such pairs, sorted by point bytes, with no zero entries; `prev` is 32 bytes, or empty at `seq` 1.
- **The persona graph is a `Causal<DotFun<PersonaStatement>>` with two guards.** `DotFun.join` keeps one value when two replicas hold different values under one dot, and drops any dot the other side's context covers but its store lacks. The first would silently discard equivocation evidence, and the second would let a lying peer delete statements. So `PersonaGraph.merge` (2.1) checks every incoming statement against the dot it claims and records an equivocating pair in a separate evidence set **before** joining. It also never joins a received context: the context it joins is recomputed from the dots of the statements actually held. This is the phase-1 reading of the spec's "is a `Causal<DotFun<Statement>>`"; the self-review reports it.
- **The durable chain head is a compare-and-set.** `ChainStore.advance(key, expected, next)` writes `(seq, hash)` only if the stored head is `expected`. A write composes at `head.seq + 1` with `prev = head.hash`, signs, advances, and only then returns the statement. A crash before the advance loses a statement that never left the device, so the same `seq` is reused safely. A lost race recomposes. Concurrent writers on one key serialise on the store's lock, never on a dispatcher.
- **One rule engine, written once.** Task 0.1 writes it in `commonTest`, generic over key and hash types. Task 2.1 moves the file to `commonMain` unchanged (`git mv`) as `internal`, and the model checker then runs against the shipped copy. No model-only copy survives; a model of production rots.
- **The flat package stays.** New types live in `us.tractat.kuilt.identity`, one file per type.
- **Persona keys live under random handles in a separate interface first.** `PersonaKeyStore` lands with its suite and an in-memory implementation (3.1). Each platform store implements it in its own task (3.3–3.7). Task 3.8 then folds it into `DeviceKeyStore`. This keeps the five platform tasks parallel and off the critical path, since every room test runs on in-memory or fake stores.
- **The handle → persona mapping, the graphs and this device's personas** live in `PersonaStore` over a `DurableStore` (3.2), never inside a platform key store.
- **The sealing key is carried, not used, in phase 1.** Every persona device key gets a P-256 ECDH key pair made beside it. Statements carry its 33-byte compressed point as `PersonaSealingKey`. `:kuilt-identity` takes no dependency on `:kuilt-seal`; phase 5 converts.
- **Signing goes through `StatementSigner`**, so a device key and, later, a recovery method or a WebAuthn credential sign the same way.
- **Expected refusals are results, not throws.** An operation a revoked or ordinary key may not perform returns `PersonaWrite.Refused(reason)`.
- **`Grant.decode` reads v1 and v2; `issue` writes v2 only.** A device that upgrades keeps the passes it stored.
- **`PersonaCache` mirrors `RevocationList`:** `PersonaCache.inMemory(bound)` and `PersonaCache.open(store, bound)`.
- **The acting-as choice is a sealed `ActAs`** (`Device`, `Persona`, and `Ephemeral` from 8.1). Its placement on every factory is Task 6.1's design wall.
- **Under `ActAs.Ephemeral` no device id is sent** and the provider is not called. A persisted app-wide id would link the throwaway persona to the device.
- **Persona statements are tagged `kuilt/persona*` v1** and use the existing `Layout` header and `u16` field framing. The signer list is a trailing framed list, not `Layout.split`'s fixed 64 bytes.
- **A multi-signer statement takes its proposer's dot** (spec § Statements); co-signers do not advance their chains. The proposer is the first entry of the signer list.

## Global Constraints

- Gate `G`: `JAVA_HOME=$HOME/.sdkman/candidates/java/25.0.2-tem ./gradlew jvmTest macosArm64Test rootGuards --no-watch-fs`. Add `checkKotlinAbi` when the task touches `:kuilt-nw`, `:kuilt-otel-logging` or `:kuilt-warp-runtime`. A `commonTest` change that only CI compiles for Android is caught by CI's full `build`, not by `G`.
- Session wire tasks (5.2–5.5, 6.1–6.3, 8.1, 8.2) add `:examples:test` and `:kuilt-cluster:jvmTest` to `G`, since both drive whole rooms.
- No golden vector before Task 0.2 has merged (ruling 2).
- A statement's hash is SHA-256 of its **layout only**, never its signatures (spec § Statements).
- Persona statements carry **no timestamps** (Decided 25). Passes keep `issuedAt` and `notAfter`.
- Every persona statement carries `dot`, `context` (a `VersionVector`) and `prev` (Decided 27). `seq` counts from 1; `prev` is empty at 1.
- A key's chain head (`seq`, last hash) is written durably **before** a statement leaves the device (spec § Equivocation by accident).
- `PersonaId` is `persona:z` + base58btc of the inception's hash. A commitment is `SHA-256(key ‖ the inception's 16 random bytes)`.
- A key-store label is a **random local handle**, never derived from a `PersonaId` (spec § Storage).
- An ephemeral persona is never written to any store (Decided 18).
- The persona choice is **required** wherever a room is made or joined, never defaulted (spec § Rooms).
- `ProtocolVersion.CURRENT`, `MIN_SUPPORTED` and `MAX_SUPPORTED` each move up by one in every wire PR, counted from `main` at merge (ruling 4). They are 9 today.
- Every PR changing public API runs `./gradlew updateKotlinAbi`, commits the dumps, and its body says which change they record (ruling 6).
- Every public primitive, in the same PR: a row in `.claude/skills/kuilt-primitives/reference/session/<section>.md` (after Task 9.0's split), a symptom→primitive entry in `docs/agent-cookbook/session.md` quoting a compiled snippet (`<!-- verbatim from … -->`), its row in `docs/agent-cookbook.md`, then `python3 .github/scripts/llms-txt.py` and `./gradlew verifyDocCitations verifySkillReferences verifySkillBodyBudget` (ruling 5).
- Session-only statements (`Challenge`, `AdmissionProof` and their v2s) stay `public` under `@IdentityInternalApi`.
- `explicitApi()`, no `!!`, no bare `runCatching` in suspend code, no production dispatcher in tests, test names without a `test` prefix, multi-assert tests use `assertAll()`.
- A seeded generator sorts any set or map it walks before drawing from it. Property suites run on JVM, `macosArm64` and wasmJs; coverage is the union.
- PR body: `Part of #3907`, then the sub-issue. Auto-close is off: close the sub-issue by hand on merge. Claim each sub-issue with a Draft PR before the bulk of the work.
- A task marked **Design wall** stops after the step that says so: the worker posts the proposed shape on the Draft PR and its sub-issue, and returns. Implementation resumes on Iain's ruling.

## Review Focus

1. **A presented graph part that is hostile in size or shape:** near the 64 KiB field cap, a context naming dots that never arrive, a context claim larger than the statements sent, a statement for another persona mixed in. The host must refuse in bounded time and memory, hold rather than judge an incomplete statement, and delete nothing on a peer's claim. Tests: 2.1 (`heldUntilEveryContextDotArrives`, `contextClaimWithoutStatementsDeletesNothing`, `foreignPersonaStatementIsRefused`), 5.2 (`oversizedGraphPartIsRejected`).
2. **A key valid in persona B presented with persona A's id.** It must be refused, not admitted as A. Test: 5.2 (`keyValidOnlyInAnotherPersonaIsRefused`).
3. **A signer list that lies:** the same signer twice, a signature by a key the layout's rule does not accept, a truncated WebAuthn entry. Duplicates count once; a bad signature drops the statement. Tests: 1.1 (`duplicateSignerCountsOnce`), 2.1 (`statementWithOneBadSignatureIsDropped`).
4. **An honest device equivocating by accident:** a crash between signing and recording the chain head, a device restored from a backup whose head is behind, two writers on one key at once. Each must reuse or skip forward safely and never put two statements under one dot (spec § Equivocation by accident). Tests: 2.2 (`crashBeforeAdvanceReusesTheSeqWithoutEvidence`, `headBehindTheGraphFastForwardsBeforeSigning`, `concurrentWritersOnOneKeyNeverShareASeq`), 3.2 (`chainHeadIsDurableBeforeTheStatementIsReturned`).
5. **Two devices of one persona hosting with skewed clocks.** A pass the laptop issued is honoured by the phone inside the admission spec's five-minute allowance (Decided 24), and not past it. Test: 4.3 (`personaPassFromSkewedSiblingHonouredWithinAllowance`).

---

## Dependency graph

Each task's **Depends on** line is authoritative; this is the same graph as a list. "Freeze" marks the format-freezing tasks that wait on 0.2.

| Task | Depends on |
|---|---|
| 9.0 | none |
| 0.1 | none |
| 0.2 | 0.1 |
| 1.1 (freeze; adds the `:kuilt-crdt` edge) | 0.2, 9.0 |
| 1.2 (freeze) | 1.1 |
| 1.3 (freeze; design wall) | 1.1 |
| 2.1 | 1.2 |
| 2.2 | 2.1 |
| 2.3 (design wall) | 2.2 |
| 3.1 | 1.1 |
| 3.2 | 2.2, 3.1 |
| 3.3, 3.4, 3.5, 3.6 (design wall), 3.7 | 3.1 |
| 3.8 | 3.3–3.7 |
| 3.9 | 4.1 |
| 3.10 | 3.2 |
| 4.1 (freeze) | 0.2, 1.1 |
| 4.2 | 4.1 |
| 4.3 | 2.1, 4.2 |
| 5.1 (freeze) | 0.2, 1.1 |
| 6.1 (design wall) | 3.2 |
| 5.2 | 2.1, 5.1, 6.1 |
| 5.3 | 5.2 |
| 5.4 | 5.3, 4.3 |
| 5.5 (design wall) | 5.4 |
| 6.2 | 5.5 |
| 6.3 (design wall) | 6.2 |
| 7.1 (freeze) | 0.2, 2.1 |
| 7.2 | 7.1, 6.1 |
| 8.1 | 6.1, 2.2, 5.4 |
| 8.2 | 8.1, 3.10, 5.4 |
| 9.1 | 8.2, 6.3, 7.2 |

---

## Slice 9 prep

### Task 9.0: Split the skill's session reference into sections

The session reference file is 4,064 of its 4,096 bytes, so the first persona route would fail `verifySkillBodyBudget`. Split it now, with no new content, so every later task has room.

**Files:**
- Delete: `.claude/skills/kuilt-primitives/reference/session.md`
- Create: `.claude/skills/kuilt-primitives/reference/session/<section>.md` (two or three files; split along the existing headings, and add `identity.md` holding the identity rows)
- Modify: `.claude/skills/kuilt-primitives/SKILL.md` (family table names the directory)

**Depends on:** none.

- [ ] **Step 1:** Run `./gradlew verifySkillReferences verifySkillBodyBudget` and confirm green before the move.
- [ ] **Step 2:** Move the rows verbatim into the section files; point the router at `reference/session/`.
- [ ] **Step 3:** Run the same two tasks plus `verifyDocCitations`; expected green, and `build/verification/verify-skill-body-budget.ok` lists each new file under 4,096 bytes.
- [ ] **Step 4:** Commit: `docs: split the kuilt-primitives session reference into sections (#3907)`.

---

## Slice 0: the model checker (gates every format-freezing task)

### Task 0.1: The persona rule engine, rules 1–10, over abstract statements with dots

**Files:**
- Create: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaRules.kt`
- Test: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaRulesTest.kt`

**Depends on:** none.

**Interfaces:**
- Produces (moved to `commonMain` unchanged by 2.1). The engine is generic over `K` (a key, which is also its replica) and `H` (a statement hash), and needs no `:kuilt-crdt` type, so the model runs on `Int`s:
  - `internal enum class Rank { Trusted, Ordinary }`
  - `internal data class Committed<K>(val key: K, val role: Role)`, `enum class Role { Recovery, Witness }`
  - `internal data class RuleDot<K>(val replica: K, val seq: Long)`
  - `internal sealed interface RuleStatement<K, H> { val hash: H; val dot: RuleDot<K>; val context: Map<K, Long>; val prev: H?; val signers: Set<K> }`. Its arms are `Inception(hash, first: K, committed: Set<Committed<K>>)`, with dot `(first, 1)`, an empty context, a null `prev` and `signers = {first}`; `Endorse(…, key: K, rank: Rank)`; `Revoke(…, key: K, keep: Set<K>)`; `Amend(…, added: Set<Committed<K>>, removed: Set<Committed<K>>)`; and `Retire(…)`. A `Receipt(hash, witness: K, of: H, seq: Long, time: Long)` sits outside the dot order.
  - `internal data class RuleConfig(val graceWindowMillis: Long)`
  - `internal data class Evidence<K, H>(val key: K, val first: H, val second: H)`: two statements under one dot, or a statement and the one its `prev` should have named.
  - `internal data class Validity<K, H>(val keys: Map<K, Rank>, val retired: Boolean, val counted: Set<H>, val held: Set<H>, val evidence: Set<Evidence<K, H>>)`
  - `internal object PersonaRules { fun <K : Comparable<K>, H : Comparable<H>> valid(statements: Collection<RuleStatement<K, H>>, config: RuleConfig): Validity<K, H> }`

A statement's **context** is, for each replica `r` at `n` in its `context`, `r`'s statements 1 to `n` (spec § Persona graph). A statement whose context is not all present is `held`. A recovery method or witness is **revealed** when it signs. Every rule judges a statement against its context, never the whole set. Iterate in a total order of `K` and `H` wherever a set is walked.

- [ ] **Step 1: Write the failing tests.** One test per rule, each a hand-built graph over `Int` keys and hashes with its expected `Validity`:
  - `inceptionKeyIsTheOnlyRootWithNoRecovery`: `keys == mapOf(1 to Trusted)`.
  - `ordinaryKeyEndorsementDoesNotCount` (rule 2, P2's shape).
  - `revokedKeyNeverComesBack` (rule 3): re-endorsing a removed key leaves it out (C3's second half).
  - `keepReRootsSurvivors` (rule 4): replacing the first device keeps the others and their endorsees.
  - `concurrentEndorsementSurvivesUnrelatedRevocation`: the first draft's counterexample (FD). A endorses B and C; rev(C by B, keep{A,B}) is concurrent with A→D; D stays valid.
  - `endorsementConcurrentWithRevocationOfItsEndorsersEndorserSurvives`: H2. O→L; L→P concurrent with rev(O by L2, keep{L,L2}); P stays valid.
  - `revokedEndorserTakesItsOnlyDescendantsWithIt` and `secondPathKeepsADescendantAlive` (rule 5). `twoRevokedEndorsersMintNothing` covers C3's first half.
  - `amendmentFallsWhenAContextKeyThatDidNotSignRevokesASigner` (rule 6).
  - `recoveryRevokedKeyLosesAuthorityOverRecoveryRootedKeys` (rule 7). `recoveryEndorsedKeyIsNotEveryonesDescendant` covers C4's first graph.
  - `lateRevocationOutsideGraceWindowCountsAgainstNobody` and `raceInsideGraceWindowStaysMutual` (rule 8); `witnessesAreNeverCompared`.
  - `twoStatementsUnderOneDotRemoveTheKeyAndBothStopCounting` and `brokenPrevIsEvidence` (rule 9). `evidenceRemovesAKeyEvenWhenItsOtherStatementsAreGood`. `statementWhoseContextCoversAnEquivocatedDotIsJudgedWithoutEither`.
  - `countedRetirementLeavesNoKeyValid` and `laterRevocationOfRetirerCannotUncountIt` (rule 10).
  - `heldUntilEveryContextDotArrives`; `seqGapIsHeldNotJudged` (a statement at `seq` 3 whose 2 is absent).
- [ ] **Step 2:** Run `./gradlew :kuilt-identity:jvmTest --tests "*PersonaRulesTest*"`. Expected: FAIL, `PersonaRules` unresolved.
- [ ] **Step 3:** Implement `PersonaRules.valid` exactly as the spec's rules 1–10 read. Find evidence first (rule 9 depends on nothing else). The recursion is on context, which is always smaller than the set; memoise per context.
- [ ] **Step 4:** Run the tests on JVM and with `:kuilt-identity:macosArm64Test --tests "*PersonaRulesTest*"`. Expected: PASS.
- [ ] **Step 5:** Gate `G`. Commit: `identity: the persona rule engine, rules 1–10, test-only (#3907)`.

### Task 0.2: The bounded model checker, properties P1–P9, and its positive control

**Design wall:** if the candidate rules fail any property, stop after Step 4. Post the printed counterexample on the Draft PR and #3907, then return. The rules are the spec's to change, not the worker's.

**Brief (verbatim, from the Fable review via the coordinator):** paste the quoted block from § *The counterexamples the checker must reproduce* above, all of it, into this task's sub-issue and the worker's brief.

**Files:**
- Create: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaModelChecker.kt` (enumerator and properties)
- Create: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/RejectedPersonaRules.kt` (`FirstDraftRules` from `02c7eba7a9`, and `SecondDraftRules` with its rule 7 from `829219140c`, each lifted into the dot model: a rejected rule set reads `context` as the set of statements its signer had seen and otherwise ignores dots, as it did)
- Create: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaCounterexamples.kt` (C1–C4, R1, R2 readings A and B, H2 and FD as fixed graphs with dots, contexts and `prev`)
- Test: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaModelCheckerTest.kt`
- Modify: `kuilt-identity/build.gradle.kts` (the deep-bound task)

**Depends on:** 0.1.

**Interfaces:**
- Consumes: `PersonaRules`, `RuleStatement`, `RuleDot`, `Validity`, `Evidence` (0.1).
- Produces:
  - `internal fun interface RuleSet { fun valid(statements: List<RuleStatement<Int, Int>>, config: RuleConfig): Validity<Int, Int> }`
  - `internal enum class Property { P1, P2, P3, P4, P5, P6, P7, P8, P9 }`
  - `internal data class ModelBound(val keys: Int, val statements: Int)`
  - `internal class Violation(val property: Property, val graph: List<RuleStatement<Int, Int>>, val detail: String)`, whose `toString` prints the graph one statement per line, with dot, context and `prev`.
  - `internal object PersonaModelChecker { fun check(rules: RuleSet, bound: ModelBound): List<Violation> }`; `internal val DEFAULT_BOUND: ModelBound`.

The properties are the spec's P1–P9, quantified as written (P8 retirement, P9 equivocation). The enumerator models two kinds of signer. **Honest** keys, the owner's, take consecutive `seq`, a correct `prev` and a context that covers exactly what they hold. **Adversary** keys, `T` and every key `T` endorsed, may reuse a `seq`, skip one, break `prev`, or claim any context over statements that exist. "What `T` can add" is every adversary statement over the set so far. P1 is checked by evaluating every permutation of the input list. A rule set that does not terminate within an iteration cap is a P1 violation, and so is one whose result depends on evaluation order (C1's two fixed points).

- [ ] **Step 1: Write the failing tests.**
  - `candidateRulesSatisfyEveryPropertyWithinTheBound`: `assertEquals(emptyList(), PersonaModelChecker.check(candidate, DEFAULT_BOUND))`, with the violations' `toString` as the failure message.
  - `honestKeysNeverProduceEvidence`: across every graph the enumerator builds from honest keys only, `evidence` is empty. This is the model's half of § *Equivocation by accident*.
  - `boundCoversEveryCounterexample`: every graph in `PersonaCounterexamples` has at most `DEFAULT_BOUND.keys` keys and `DEFAULT_BOUND.statements` statements.
  - The positive control is one test per property-backed row of the counterexample table: `secondDraftFailsC1OnP1`, `…C2OnP3`, `…C3OnP3`, `…C3OnP4`, `…C4OnP5`, `…C4SecondGraphOnP4`, `secondDraftFailsR1OnP1`, `…R2ReadingAOnP8`, `…R2ReadingBOnP8`. Each asserts two things with `assertAll`. The fixed graph breaks the named property under the rejected rules and satisfies it under the candidate. And `check(rejected, DEFAULT_BOUND)` reports at least one violation of that property, so the enumerator finds it unaided.
  - The fixture-only rows: `firstDraftKillsDButCandidateKeepsIt` (FD) and `secondDraftRemovesPButCandidateKeepsIt` (H2).
  - P9's own control is `ruleNineRemovedIsCaughtOnP9`. It runs the candidate with rule 9 switched off by a test-only `RuleSet` wrapper, which must red on P9. Without it, a P9 that passes vacuously would look the same as one that holds.
- [ ] **Step 2:** Run `./gradlew :kuilt-identity:jvmTest --tests "*PersonaModelCheckerTest*"`. Expected: FAIL, unresolved symbols.
- [ ] **Step 3:** Implement the enumerator and the nine properties. Visit canonical graphs only: statements in `(replica, seq, hash)` order, with keys renamed in order of first use, so isomorphic graphs are visited once. Pick `DEFAULT_BOUND` as the smallest bound that covers the counterexamples and runs under 60 s on JVM.
- [ ] **Step 4:** Run on JVM. Expected: PASS for every test. **If `candidateRulesSatisfy…` or `honestKeysNeverProduceEvidence` fails, this is the design wall: stop here.**
- [ ] **Step 5:** Register `:kuilt-identity:personaModelCheckDeep`, a JVM `Test` task that exists only under `-Ppersona.modelcheck.deep=true` and runs the checker with a larger bound passed as a system property. It must never be a self-skipping `@Test` (`forbidRuntimeSelfSkippingProbe`). Run it once and record the bound and the wall time in the PR body.
- [ ] **Step 6:** Run `:kuilt-identity:macosArm64Test --tests "*PersonaModelCheckerTest*"`. Expected: PASS. Gate `G`. Commit: `identity: model-check the persona rules, with the review's counterexamples as positive control (#3907)`.

---

## Slice 1: statements (format-freezing; after 0.2)

### Task 1.1: The statement envelope, `PersonaId`, the inception, and the `:kuilt-crdt` edge

**Files:**
- Modify: `kuilt-identity/build.gradle.kts` (`api(project(":kuilt-crdt"))`), `AGENTS.md` (the `:kuilt-identity` row), `kuilt-identity/module.md` (its dependency paragraph), `llms.txt` (regenerated)
- Create in `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/`: `PersonaId.kt`, `StatementHash.kt`, `StatementSignature.kt` (with `SignatureKind` and `StatementSigner`), `PersonaSealingKey.kt`, `Commitment.kt`, `DeviceRank.kt`, `PersonaStatement.kt` (sealed, with only the inception arm here), `PersonaStatementCodec.kt` (internal: dot, context and signer-list framing)
- Test: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaIdTest.kt`, `PersonaInceptionTest.kt`
- Modify: `kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/IdentitySamples.kt`, the skill and cookbook (see the constraints), `kuilt-identity/api/*`

**Depends on:** 0.2, 9.0.

**Interfaces:**
- `public class StatementHash(bytes: ByteArray)`: `init { require(bytes.size == 32) }`; `public val bytes: ByteArray` (a copy).
- `public class PersonaId private constructor(public val value: String)`: `companion { public fun parse(value: String): PersonaId?; internal fun of(inception: StatementHash): PersonaId }`, with `PREFIX = "persona:z"`.
- `public val DidKey.replica: ReplicaId` returns `ReplicaId(value)` (a plan decision).
- `public enum class DeviceRank { Trusted, Ordinary }`
- `public class PersonaSealingKey(compressedPoint: ByteArray)`: 33 bytes, leading `0x02`/`0x03`.
- `public class Commitment(bytes: ByteArray)`: 32 bytes; `companion { public suspend fun of(key: DidKey, salt: ByteArray): Commitment }`.
- `public enum class SignatureKind { P256, WebAuthn }`; `public class StatementSignature(public val signer: DidKey, public val kind: SignatureKind, value: ByteArray)`.
- `public interface StatementSigner { public val key: DidKey; public suspend fun sign(layout: ByteArray): StatementSignature }`; `public fun DeviceKey.asStatementSigner(): StatementSigner` (kind `P256`).
- `public sealed interface PersonaStatement { val persona: PersonaId; val hash: StatementHash; val dot: Dot; val context: VersionVector; val prev: StatementHash?; val proposer: DidKey; val signatures: List<StatementSignature>; val wire: ByteArray }`, where `proposer.replica == dot.replica`. Its arm here is `public class Inception`, holding `firstKey: DidKey`, `firstSealingKey: PersonaSealingKey`, `recoveryCommitments: List<Commitment>`, `witnessCommitments: List<Commitment>` and a 16-byte `salt: ByteArray`. Its dot is `(firstKey.replica, 1)`, with an empty context and a null `prev`. `companion { public fun decode(wire: ByteArray): PersonaStatement? }`.
- `internal suspend fun inception(first: StatementSigner, firstSealingKey: PersonaSealingKey, recovery: List<Commitment>, witnesses: List<Commitment>, salt: ByteArray): PersonaStatement.Inception`
- `public suspend fun PersonaStatement.verifiedSigners(scheme: KeyScheme): Set<DidKey>`: the signers whose signature checks over the layout. A duplicate signer counts once.

- [ ] **Step 1: Write the failing tests.**
  - `personaIdIsPrefixPlusBase58OfLayoutHash`: a golden inception with `GENERATOR_KEY`, `PLACEHOLDER_SIGNATURE`, a salt of `countingBytes(0, 16)` and empty commitments. Write its layout hex, hash hex and `PersonaId.value` out by hand.
  - `idIgnoresSignatures`: one layout with two different signatures gives one `PersonaId` (malleability).
  - `inceptionRoundTripsAndRefusesEveryTamperedField`, field by field via `withField`.
  - `inceptionDotIsFirstKeyAtOneWithEmptyContextAndPrev`; `decodeRefusesAnInceptionAtAnyOtherSeq`.
  - `contextEncodesSortedWithoutZeroEntries` (golden hex for a two-entry vector); `decodeRefusesAnUnsortedOrZeroContext`.
  - `parseRefusesWrongPrefixAndBadBase58AndWrongLength`.
  - `duplicateSignerCountsOnce`; `signatureByAnotherKeyIsNotAVerifiedSigner`.
  - `commitmentIsSha256OfKeyThenSalt` (golden hex).
  - `inceptionCarriesNoTimestamp`: the layout has exactly the spec's fields: the dot, then the five inception fields.
- [ ] **Step 2:** Run `./gradlew :kuilt-identity:jvmTest --tests "*PersonaIdTest*" --tests "*PersonaInceptionTest*"`. Expected: FAIL.
- [ ] **Step 3:** Add the `:kuilt-crdt` edge and its row, `module.md` and `llms.txt` edits, then implement. The header and fields go through `Layout.encode`; the signer list follows the layout as a `u16` count, then per entry a framed signer key, a kind byte (`0x01` P256, `0x02` WebAuthn) and a framed signature. `decode` refuses trailing bytes, an empty signer list, and a first signer whose replica is not the dot's.
- [ ] **Step 4:** Run the tests on JVM and `macosArm64`. Expected: PASS.
- [ ] **Step 5:** `updateKotlinAbi`; add a `@sample` that mints an inception; add the skill row and cookbook entry for `PersonaId`. Run Gate `G` plus `verifyModuleTable` and `llms-txt.py --check`. Commit: `identity: persona statements, PersonaId and the inception, on :kuilt-crdt dots (#3907)`.

### Task 1.2: Endorsement, revocation, amendment and retirement statements

**Files:**
- Modify: `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/PersonaStatement.kt` (four arms)
- Test: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaStatementsTest.kt`

**Depends on:** 1.1.

**Interfaces:**
- `PersonaStatement.Endorsement(key: DidKey, sealingKey: PersonaSealingKey, rank: DeviceRank)`, `Revocation(key: DidKey, keep: List<DidKey>)`, `Amendment(added: List<Commitment>, removed: List<Commitment>)` (one role byte per commitment: recovery or witness), and `Retirement`. Each carries `persona`, `dot`, `context` and `prev`, in the spec table's order.
- `internal suspend fun endorsement(…)`, `revocation(…)`, `amendment(…)`, `retirement(…)` builders. Each takes `dot: Dot`, `context: VersionVector`, `prev: StatementHash?` and `signers: List<StatementSigner>`, the proposer first. Co-signers sign the same layout and take no dot.

- [ ] **Step 1: Write the failing tests.**
  - A golden vector per statement: tags `kuilt/persona-endorse`, `-revoke`, `-amend` and `-retire`, all v1, with fields in the spec table's order.
  - `prevIsEmptyExactlyAtSeqOne`: `seq` 1 with a `prev`, or `seq` > 1 without one, is refused.
  - `contextMustCoverTheSignersPreviousSeq`: a context with the proposer's own entry below `seq − 1` is refused.
  - `unknownRankByteIsRefused`, `revocationKeepRoundTrips`.
  - `retirementHasOnlyPersonaDotContextAndPrev`.
  - `coSignerDoesNotAppearInTheDot`.
- [ ] **Step 2:** Run `--tests "*PersonaStatementsTest*"`. Expected: FAIL.
- [ ] **Step 3:** Implement the four arms on the 1.1 envelope.
- [ ] **Step 4:** Run on JVM and `macosArm64`. Expected: PASS.
- [ ] **Step 5:** `updateKotlinAbi`. Gate `G`. Commit: `identity: endorsement, revocation, amendment and retirement statements (#3907)`.

### Task 1.3: The WebAuthn signature kind

**Design wall:** the spec fixes the signed bytes: `authenticatorData ‖ SHA-256(clientDataJSON)`, with the layout's hash as the challenge. It does not say whether kuilt checks `clientDataJSON.type`, the `origin`, the `rpIdHash` or the user-presence flag, nor which values to accept. Steps 1–2 write a one-screen proposal on the Draft PR and stop. Note for the proposal: offline verification needs no origin, and a room cannot know an app's origin.

**Files:**
- Create: `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/WebAuthnSignature.kt`
- Modify: `PersonaStatementCodec.kt` (kind `0x02` decoding), `StatementSignature.kt`
- Test: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/WebAuthnSignatureTest.kt`

**Depends on:** 1.1.

**Interfaces:**
- `public class WebAuthnSignature(authenticatorData: ByteArray, clientDataJson: ByteArray, signature: ByteArray)`, where `signature` is the ASN.1 DER ECDSA signature the authenticator returns; `internal suspend fun verify(signer: DidKey, layoutHash: StatementHash, scheme: KeyScheme): Boolean`.

- [ ] **Step 1:** Write the proposal: which `clientDataJSON` fields are checked, and how the challenge is compared (base64url of the layout's hash, no padding). Post it and stop.
- [ ] **Step 2 (after the ruling): Write the failing tests.**
  - `assertionOverLayoutHashVerifies`: a fixture built in the test with a software P-256 key, DER-encoded.
  - `challengeForAnotherLayoutFails`.
  - `truncatedAuthenticatorDataIsRefused`.
  - `derSignatureWithHighSIsHandledAsTheJdkDoes`.
  - The field checks the ruling decides.
- [ ] **Step 3:** Run `--tests "*WebAuthnSignatureTest*"`. Expected: FAIL.
- [ ] **Step 4:** Implement it; `verifiedSigners` dispatches on kind.
- [ ] **Step 5:** Run on JVM and `macosArm64`. Expected: PASS. `updateKotlinAbi`. Gate `G`. Commit: `identity: the WebAuthn statement signature (#3907)`.

---

## Slice 2: the persona graph

### Task 2.1: `PersonaGraph`: the shipped rule engine, a guarded causal merge, evidence, the presented part

**Files:**
- Move: `kuilt-identity/src/commonTest/.../PersonaRules.kt` to `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/PersonaRules.kt` (`git mv`, no edits)
- Create: `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/PersonaGraph.kt`, `Equivocation.kt`
- Test: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaGraphTest.kt`, `PersonaGraphPropertyTest.kt`

**Depends on:** 1.2.

**Interfaces:**
- Consumes: `PersonaRules` (0.1); `PersonaStatement` and `verifiedSigners` (1.1, 1.2); `Causal`, `DotFun`, `DotContext`, `VersionVector` (`:kuilt-crdt`).
- Produces:
  - `public class Equivocation(public val key: DidKey, public val first: PersonaStatement, public val second: PersonaStatement)`: two statements under one dot, or a statement and its signer's statement at `seq − 1` that its `prev` does not name. Anyone holding one can present both statements.
  - `public class PersonaGraph`, with these members:
    - `public val persona: PersonaId`.
    - `public val statements: List<PersonaStatement>`, in dot order.
    - `public val held: List<PersonaStatement>`.
    - `public val evidence: List<Equivocation>`.
    - `public val validKeys: Map<DidKey, DeviceRank>`.
    - `public val isRetired: Boolean`.
    - `public fun isValid(key: DidKey): Boolean`.
    - `public val context: VersionVector`: what this graph holds, for a new statement's context.
    - `public fun lastOf(key: DidKey): PersonaStatement?`: the highest-`seq` statement this graph holds for `key`.
    - `public fun partFor(key: DidKey): List<PersonaStatement>`.
    - `internal val causal: Causal<DotFun<PersonaStatement>>`, the representation `Quilter` replicates in phase 2.
  - `public companion object { public suspend fun of(inception: PersonaStatement.Inception, scheme: KeyScheme): PersonaGraph? }`
  - `public suspend fun PersonaGraph.merge(incoming: Collection<PersonaStatement>, scheme: KeyScheme): PersonaMerge`
  - `public class PersonaMerge(public val graph: PersonaGraph, public val added: List<PersonaStatement>, public val refused: List<PersonaStatement>, public val newEvidence: List<Equivocation>)` and `public fun PersonaMerge.endorsementsNotBy(own: Set<DidKey>): List<PersonaStatement.Endorsement>` (Decided 4's "a new device was added").

`merge` applies both guards from § Plan decisions, so `DotFun.join` can neither keep one statement of an equivocating pair in silence nor delete a statement on a peer's word. `partFor(key)` is the spec's presented part: the inception, `key`'s endorsement paths, every revocation, amendment and retirement in the graph, their signers' endorsement paths, and every piece of evidence, closed under contexts.

- [ ] **Step 1: Write the failing tests.**
  - In `PersonaGraphTest`:
    - `heldUntilEveryContextDotArrives`
    - `foreignPersonaStatementIsRefused`
    - `statementWithOneBadSignatureIsDropped`
    - `mergeIsIdempotentAndOrderFree`
    - `newEndorsementByAnotherDeviceIsReported`
    - `destroyedPersonaHasNoValidKeysAndSaysSo` (`validKeys.isEmpty() && !isRetired`)
    - `equivocatingPairIsKeptAsEvidenceNotDroppedByTheJoin`: merging A's version then B's, and B's then A's, both end with the key removed and the evidence in `evidence`.
    - `brokenPrevIsEvidence`
    - `contextClaimWithoutStatementsDeletesNothing`: a peer sending one statement whose claimed coverage exceeds what it sent removes nothing already held.
    - `evidenceTravelsInPartFor`
  - In `PersonaGraphPropertyTest`: seeded, with keys and statements sorted before every draw, over graphs beyond the checker's bound:
    - `validDependsOnlyOnTheSet` (P1)
    - `removalSticksUnderMerge` (P4)
    - `equivocationRemovesInEverySuperset` (P9)
    - `partForAValidKeyKeepsItValid`: `valid(partFor(k))` contains `k`, for every valid `k`.
    - `partCarriesEveryRevocation`
- [ ] **Step 2:** Repoint `PersonaModelChecker` at the moved engine. Run `--tests "*PersonaModelCheckerTest*"`. Expected: the positive control is still red where it should be, and the candidate is still green.
- [ ] **Step 3:** Run the new tests. Expected: FAIL.
- [ ] **Step 4:** Implement `PersonaGraph` over `PersonaRules`, with `K = DidKey` (ordered by `replica`) and `H = StatementHash` (ordered by unsigned bytes). Hold statements in `Causal<DotFun<PersonaStatement>>` beside the evidence set. Commitments are revealed by matching `Commitment.of(signer, inception.salt)`. No receipts decode in phase 1, so rule 8 runs on an empty receipt set.
- [ ] **Step 5:** Run on JVM, `macosArm64` and `:kuilt-identity:wasmJsTest --tests "*PersonaGraph*"`. Expected: PASS on all three.
- [ ] **Step 6:** `updateKotlinAbi`. Add the skill row and a cookbook entry: "which of my devices still count?" routes to `PersonaGraph.validKeys`. Gate `G`. Commit: `identity: PersonaGraph over the model-checked rules, with equivocation evidence (#3907)`.

### Task 2.2: Writing to a persona: incept, endorse, revoke, retire, on a durable chain

**Files:**
- Create: `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/PersonaWrites.kt`, `ChainStore.kt` (the interface and `InMemoryChainStore`)
- Test: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaWritesTest.kt`, `ChainStoreTest.kt`

**Depends on:** 2.1.

**Interfaces:**
- `public class ChainHead(public val seq: Long, public val hash: StatementHash)`
- `public interface ChainStore { public suspend fun head(key: DidKey): ChainHead?; public suspend fun advance(key: DidKey, expected: ChainHead?, next: ChainHead): Boolean }`. `advance` is compare-and-set, durable when it returns `true`, and guarded by a real lock.
- `public class InMemoryChainStore : ChainStore`. It is not crash-safe and is for tests and ephemeral personas. The durable one is 3.2's.
- `public fun interface RecoveryKeySource { public suspend fun keyFor(salt: ByteArray): DidKey }` (Decided 26: a recovery key is derived from the persona's salt, so the salt is drawn first).
- `public sealed interface PersonaWrite<out S : PersonaStatement> { public class Written<S>(public val statement: S); public class Refused(public val reason: String) }`
- `public suspend fun incept(first: StatementSigner, firstSealingKey: PersonaSealingKey, recovery: List<RecoveryKeySource>, witnesses: List<DidKey>, chain: ChainStore, random: Random): PersonaGraph`
- `public suspend fun PersonaGraph.endorse(by: StatementSigner, chain: ChainStore, key: DidKey, sealingKey: PersonaSealingKey, rank: DeviceRank): PersonaWrite<PersonaStatement.Endorsement>`
- `public suspend fun PersonaGraph.revoke(by: StatementSigner, chain: ChainStore, key: DidKey, keep: List<DidKey>): PersonaWrite<PersonaStatement.Revocation>`
- `public suspend fun PersonaGraph.retire(by: StatementSigner, chain: ChainStore): PersonaWrite<PersonaStatement.Retirement>`
- `public fun PersonaGraph.recoveryChain(): ChainStore`: a recovery method has no counter of its own, so its next `seq` and `prev` come from the merged graph (§ Equivocation by accident). Writes to it are not durable, and its KDoc says it is safe only on a device holding the persona's whole graph. Whether that suffices before phase 2 is phase 4's question.

A write reads `chain.head(by.key)`. When `lastOf(by.key)` in the graph is ahead of that head, it first fast-forwards the head to the graph. It then composes at `seq + 1` with `prev` and with `context` set to the graph's context, signs, and calls `advance`. Only after `advance` succeeds does it return the statement. On a lost compare-and-set it recomposes. It refuses when the row's signer requirement is not met. The caller merges the statement and moves its bytes, since phase 1 has no transport between devices.

- [ ] **Step 1: Write the failing tests.**
  - `inceptThenEndorseMakesTwoValidKeys`
  - `ordinaryKeyCannotEndorse` (`Refused`)
  - `revokedKeyCannotWrite`
  - `revokeWithKeepReplacesTheFirstDevice`
  - `retireByKeyIsRefusedWhenARecoveryMethodIsCommitted` (P8's second clause)
  - `retireByRecoverySignerCounts`
  - `twoDevicesViaFixtureConvergeWhateverTheMergeOrder`: two graphs exchange bytes both ways.
  - `writesCarryNoTimestamp`
  - Chain tests:
    - `consecutiveWritesTakeConsecutiveSeqAndChainPrev`
    - `crashBeforeAdvanceReusesTheSeqWithoutEvidence`: a `ChainStore` fake that throws on `advance`; the statement is never returned; the retry's statement is the only one at that dot.
    - `concurrentWritersOnOneKeyNeverShareASeq`: two coroutines on a multi-threaded test harness, guarded by `// ALLOW-realDispatcher: <reason>` if it uses one.
    - `headBehindTheGraphFastForwardsBeforeSigning`: a restored backup must not equivocate.
    - `twoDevicesUsingOneRecoveryMethodConcurrentlyEquivocate`: this pins the stated limit, so the phase 4 design meets it as a red test, not a surprise.
- [ ] **Step 2:** Run `--tests "*PersonaWritesTest*" --tests "*ChainStoreTest*"`. Expected: FAIL.
- [ ] **Step 3:** Implement it on the 1.2 builders.
- [ ] **Step 4:** Run on JVM and `macosArm64`. Expected: PASS.
- [ ] **Step 5:** `updateKotlinAbi`. Add a `@sample` of incept → endorse → revoke, the skill rows and the cookbook entry. Gate `G`. Commit: `identity: incept, endorse, revoke and retire a persona on a durable chain (#3907)`.

### Task 2.3: Amendments signed by every valid key

**Design wall:** an amendment needs the signature of every key valid in its context (Decided 21), and phase 1 has no transport between devices. The spec fixes the dot rule: the proposer's dot, and co-signers do not advance. It does not give a shape for collecting signatures across devices. Step 1 posts a proposal and stops. The starting proposal is `PersonaGraph.proposeAmendment(by: StatementSigner, chain: ChainStore, added, removed): PendingAmendment`, which takes the proposer's dot and writes its chain head at proposal time. `PendingAmendment` exposes its `layout` bytes and `required: Set<DidKey>`, offers `suspend fun sign(by: StatementSigner)` and `fun addSignature(signature: StatementSignature)`, and returns the statement from `complete(): PersonaWrite<PersonaStatement.Amendment>`. An open question for the ruling: an abandoned proposal has used the proposer's dot. A second amendment at a new dot is not evidence, but re-proposing at the same dot is, so the proposal must never be recomposed.

**Files:**
- Create: `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/PendingAmendment.kt`
- Test: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PendingAmendmentTest.kt`

**Depends on:** 2.2.

- [ ] **Step 1:** Post the proposal on the Draft PR and on #3907. Stop.
- [ ] **Step 2 (after the ruling): Write the failing tests.**
  - `amendmentMissingOneValidSignerIsRefused`
  - `amendmentSignedByEveryValidKeyCounts`
  - `recoverySignerAloneSuffices`
  - `amendmentFallsWhenAContextKeyRevokesASigner`: rule 6, end to end.
  - `pendingAmendmentGoesStaleWhenTheGraphGainsAKey`
  - `coSigningNeverAdvancesTheCoSignersChain`
  - `abandonedProposalNeverRecomposesAtItsDot`
- [ ] **Step 3:** Run `--tests "*PendingAmendmentTest*"`. Expected: FAIL.
- [ ] **Step 4:** Implement the shape the ruling decides.
- [ ] **Step 5:** Run on JVM and `macosArm64`. Expected: PASS. `updateKotlinAbi`, the skill row and the cookbook entry. Gate `G`. Commit: `identity: amendments signed by every valid key (#3907)`.

---

## Slice 3: storage

### Task 3.1: `PersonaKeyStore`, its conformance suite, and the in-memory store

**Files:**
- Create: `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/PersonaKeyStore.kt` (`PersonaKeyHandle`, `PersonaDeviceKey`, `PersonaKeyStore`), `InMemoryPersonaKeyStore.kt`
- Create: `kuilt-conformance/src/commonMain/kotlin/us/tractat/kuilt/conformance/PersonaKeyStoreConformanceSuite.kt`
- Test: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/InMemoryPersonaKeyStoreConformanceTest.kt`
- Modify: `kuilt-identity-test/src/commonMain/kotlin/us/tractat/kuilt/identity/test/FakeKeyScheme.kt` (a fake persona key store over `FakeKeyScheme`)

**Depends on:** 1.1 (for `PersonaSealingKey`).

**Interfaces:**
- `public class PersonaKeyHandle(public val value: String)` — 32 lowercase hex characters from 16 random bytes.
- `public interface PersonaDeviceKey : DeviceKey { public val handle: PersonaKeyHandle; public val sealingKey: PersonaSealingKey }`
- `public interface PersonaKeyStore { public suspend fun newPersonaKey(): PersonaDeviceKey; public suspend fun personaKey(handle: PersonaKeyHandle): PersonaDeviceKey?; public suspend fun personaKeyHandles(): List<PersonaKeyHandle>; public suspend fun forgetPersonaKey(handle: PersonaKeyHandle) }`
- `public abstract class PersonaKeyStoreConformanceSuite { protected abstract suspend fun newFixture(): PersonaKeyStoreFixture }`, the fixture giving a fresh store and a reopen of the same backing.

- [ ] **Step 1: Write the suite's properties.** `newKeyHasAFreshRandomHandle`; `keyReadsBackAfterReopenAndSignsForTheSameName`; `sealingKeyIsDistinctFromTheSigningKey`; `forgettingOneHandleLeavesTheOthers`; `twoKeysNeverShareAHandleOrAName`; `deviceKeyIsUntouchedByPersonaKeys` (when the store is also a `DeviceKeyStore`).
- [ ] **Step 2:** Run `--tests "*InMemoryPersonaKeyStoreConformanceTest*"`. Expected: FAIL.
- [ ] **Step 3:** Implement the interface and `InMemoryPersonaKeyStore` (software key from `DeviceKey.generate()`, ECDH pair from cryptography-kotlin).
- [ ] **Step 4:** Run on JVM and `macosArm64`. Expected: PASS.
- [ ] **Step 5:** `updateKotlinAbi` for `:kuilt-identity` and `:kuilt-conformance`; skill row. Gate `G`. Commit: `identity: per-persona keys under random handles, and their suite (#3907)`.

### Task 3.2: `PersonaStore`: this device's personas, their handles and graphs

**Files:**
- Create: `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/PersonaStore.kt`, `PersonaStoreLayout.kt` (internal), `DurableChainStore.kt`
- Test: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaStoreTest.kt`, `DurableChainStoreTest.kt`

**Depends on:** 2.2, 3.1.

**Interfaces:**
- `public class StoredPersona(public val id: PersonaId, public val key: PersonaDeviceKey, public val generation: Int)`
- `public class PersonaStore private constructor(…)` — `companion { public suspend fun open(store: DurableStore, keys: PersonaKeyStore, scheme: KeyScheme): PersonaStore }`; `public suspend fun mint(random: Random): StoredPersona` (Decided 10: no prompt, empty recovery and witnesses); `public suspend fun personas(): List<StoredPersona>`; `public suspend fun graph(persona: PersonaId): PersonaGraph?`; `public suspend fun merge(persona: PersonaId, statements: Collection<PersonaStatement>): PersonaMerge`; `public suspend fun adopt(key: PersonaDeviceKey, graph: PersonaGraph): StoredPersona?` (a key another device endorsed; the next generation when this device had one before); `public val chain: ChainStore`, the durable chain heads.
- `internal class DurableChainStore(store: DurableStore) : ChainStore`: one `StoreKey` per key, holding `seq` and the last hash. `advance` returns `true` only after `DurableStore.write` has returned (spec § Equivocation by accident: written before the statement leaves the device). The compare-and-set runs under an atomicfu `reentrantLock` with the write outside it, and a per-key in-flight flag keeps a second writer out until the first has written.

- [ ] **Step 1: Write the failing tests.** `mintedPersonaSurvivesReopen`; `twoMintsAreTwoPersonasWithDistinctHandles`; `orphanHandleIsReclaimedOnOpen` (key made, mapping never written); `handleIsNotDerivedFromThePersonaId`; `mergeIsKeptAndReadBack`; `adoptAfterRevocationIsTheNextGeneration`. In `DurableChainStoreTest`: `chainHeadIsDurableBeforeTheStatementIsReturned` (a `DurableStore` fake that records write order against the write's return; the statement is observed only after the head's write returned); `headSurvivesReopen`; `staleExpectedIsRefused`; `writeFailureLeavesTheOldHeadAndNoStatement`. Also run 2.2's chain tests against `DurableChainStore`.
- [ ] **Step 2:** Run `--tests "*PersonaStoreTest*" --tests "*DurableChainStoreTest*"`. Expected: FAIL.
- [ ] **Step 3:** Implement. Write order: key, then inception (whose chain head is written before `mint` returns), then mapping; reclaim a handle no mapping names on `open`.
- [ ] **Step 4:** Run on JVM and `macosArm64`. Expected: PASS.
- [ ] **Step 5:** `updateKotlinAbi`; `@sample`; skill row and cookbook entry ("give every install an identity with no sign-up" → `PersonaStore.mint`). Gate `G`. Commit: `identity: PersonaStore, a device's personas and their graphs (#3907)`.

### Task 3.3: JVM file store keeps persona keys

**Files:** Modify `kuilt-identity/src/jvmMain/kotlin/us/tractat/kuilt/identity/FileDeviceKeyStore.kt`; Test `kuilt-identity/src/jvmTest/kotlin/us/tractat/kuilt/identity/FilePersonaKeyStoreConformanceTest.kt`.

**Depends on:** 3.1.

- [ ] **Step 1:** Subclass `PersonaKeyStoreConformanceSuite` over a temp directory. Add `personaKeyFileIsSelfTestedOnRead` (same self-test the device key file gets).
- [ ] **Step 2:** Run `:kuilt-identity:jvmTest --tests "*FilePersonaKeyStore*"`. Expected: FAIL.
- [ ] **Step 3:** `FileDeviceKeyStore` implements `PersonaKeyStore`: one JWK file per handle (signing and sealing halves), written atomically like the device key. Its KDoc says a copied key file is a second replica: a copy that signs equivocates and is removed, which is the right answer for a key that left its device (spec § Equivocation by accident).
- [ ] **Step 4:** Run. Expected: PASS. `updateKotlinAbi`. Gate `G`. Commit: `identity: the JVM file store keeps persona keys (#3907)`.

### Task 3.4: iOS Keychain store keeps persona keys

**Files:** Modify `kuilt-identity/src/iosMain/kotlin/us/tractat/kuilt/identity/KeychainDeviceKeyStore.kt`; Test `kuilt-identity/src/iosTest/kotlin/us/tractat/kuilt/identity/KeychainPersonaKeyStoreConformanceTest.kt` (over `FakeKeychain`) and the real-Keychain twin beside `RealKeychainDeviceKeyStoreConformanceTest.kt`.

**Depends on:** 3.1.

- [ ] **Step 1:** Subclass the suite over `FakeKeychain`; add the real-Keychain subclass.
- [ ] **Step 2:** Run `./gradlew :kuilt-identity:iosSimulatorArm64Test --tests "*KeychainPersonaKeyStore*"`. Expected: FAIL.
- [ ] **Step 3:** Implement: this-device-only items, account = handle, one item per half.
- [ ] **Step 4:** Run it again (PASS), then the real-Keychain run: `-Pidentity.keychain.tests=true -Pidentity.keychain.device=<booted UDID> :kuilt-identity:iosSimulatorArm64RealKeychainTest`. Expected: PASS; paste the result counts in the PR. `updateKotlinAbi`. Gate `G`. Commit: `identity: the iOS Keychain store keeps persona keys (#3907)`.

### Task 3.5: macOS file store keeps persona keys

**Files:** Modify `kuilt-identity/src/macosMain/kotlin/us/tractat/kuilt/identity/FileDeviceKeyStore.macos.kt`, `FileKeyMedium.kt`; Test `kuilt-identity/src/macosTest/kotlin/us/tractat/kuilt/identity/MacosFilePersonaKeyStoreConformanceTest.kt`.

**Depends on:** 3.1.

- [ ] **Step 1:** Subclass the suite over a temp directory under the test's Application Support stand-in.
- [ ] **Step 2:** Run `:kuilt-identity:macosArm64Test --tests "*MacosFilePersonaKeyStore*"`. Expected: FAIL.
- [ ] **Step 3:** Implement one JWK file per handle through `FileKeyMedium`.
- [ ] **Step 4:** Run. Expected: PASS. `updateKotlinAbi`. Gate `G`. Commit: `identity: the macOS file store keeps persona keys (#3907)`.

### Task 3.6: Android Keystore store keeps persona keys

**Design wall:** Android Keystore makes ECDH keys (`PURPOSE_AGREE_KEY`) only from API 31, and `minSdk` is 24. Step 1 posts the options and stops. The options: the sealing key in software under `noBackupFilesDir` below 31; or no sealing key below 31, with the endorsement carrying it later. The second option changes the statement format.

**Files:** Modify `kuilt-identity/src/androidMain/kotlin/us/tractat/kuilt/identity/AndroidKeystoreDeviceKeyStore.kt`, `KeystoreBackend.kt`; Test `kuilt-identity/src/androidUnitTest/kotlin/us/tractat/kuilt/identity/AndroidKeystorePersonaKeyStoreConformanceTest.kt` (over `FakeKeystore`), `kuilt-identity/src/androidInstrumentedTest/kotlin/us/tractat/kuilt/identity/AndroidKeystorePersonaKeyStoreDeviceConformanceTest.kt`.

**Depends on:** 3.1.

- [ ] **Step 1:** Post the sealing-key options. Stop.
- [ ] **Step 2 (after the ruling):** Subclass the suite over `FakeKeystore` and on device.
- [ ] **Step 3:** Run `./gradlew :kuilt-identity:testDebugUnitTest --tests "*AndroidKeystorePersonaKeyStore*"`. Expected: FAIL.
- [ ] **Step 4:** Implement: alias = handle, signing key in the Keystore, sealing key as ruled.
- [ ] **Step 5:** Run (PASS), plus the instrumented suite on a device or emulator; paste counts. `updateKotlinAbi`. Gate `G`. Commit: `identity: the Android Keystore store keeps persona keys (#3907)`.

### Task 3.7: wasmJs WebCrypto store keeps persona keys

**Files:** Modify `kuilt-identity/src/wasmJsMain/kotlin/us/tractat/kuilt/identity/WebCryptoDeviceKeyStore.kt`; Test `kuilt-identity/src/wasmJsTest/kotlin/us/tractat/kuilt/identity/WebCryptoPersonaKeyStoreConformanceTest.kt`.

**Depends on:** 3.1.

- [ ] **Step 1:** Subclass the suite.
- [ ] **Step 2:** Run `./gradlew :kuilt-identity:wasmJsTest --tests "*WebCryptoPersonaKeyStore*"`. Expected: FAIL.
- [ ] **Step 3:** Implement: non-extractable ECDSA and ECDH `CryptoKey`s in IndexedDB keyed by handle.
- [ ] **Step 4:** Run (PASS), then `-Pidentity.webkit.tests=true :kuilt-identity:wasmJsBrowserWebkitTest` (WebKit refuses compressed imports). `updateKotlinAbi`. Gate `G`. Commit: `identity: the WebCrypto store keeps persona keys (#3907)`.

### Task 3.8: Fold `PersonaKeyStore` into `DeviceKeyStore`

**Files:** Modify `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/DeviceKeyStore.kt` (`DeviceKeyStore : PersonaKeyStore`), `InMemoryDeviceKeyStore.kt`, `kuilt-conformance/.../DeviceKeyStoreConformanceSuite.kt` (runs the persona properties too), every platform conformance test.

**Depends on:** 3.3, 3.4, 3.5, 3.6, 3.7.

- [ ] **Step 1:** Make `DeviceKeyStoreConformanceSuite` extend `PersonaKeyStoreConformanceSuite`; run every platform's suite. Expected: compile FAIL until the fold.
- [ ] **Step 2:** Fold the interface; delete `InMemoryPersonaKeyStore` in favour of `InMemoryDeviceKeyStore`; `DeviceKeyStore.platform(...)` stores now satisfy both.
- [ ] **Step 3:** Run `G` plus `:kuilt-identity:iosSimulatorArm64Test :kuilt-identity:wasmJsTest :kuilt-identity:testDebugUnitTest`. Expected: PASS. `updateKotlinAbi`, skill row update. Commit: `identity: every DeviceKeyStore keeps persona keys (#3907)`.

### Task 3.9: Passes per persona in the device store

**Files:** Modify `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/DeviceKeyStore.kt:127` (`keeping`), `StoredGrants.kt`, `kuilt-session/src/commonMain/kotlin/us/tractat/kuilt/session/SeamRoom.kt` (`passesFrom`, ~`:3703`), `kuilt-websocket/src/commonMain/kotlin/us/tractat/kuilt/websocket/DeviceProofDialer.kt:100`; Test `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/StoredKeyAndGrantsTest.kt`, `kuilt-conformance/.../DeviceKeyStoreConformanceSuite.kt`.

**Depends on:** 4.1.

- [ ] **Step 1: Write the failing tests.** `twoPersonasPassesFromOneHostDoNotOverwrite` (keyed by issuer, scope and subject); `passesFromFiltersByPersonaSubject` (a pass naming persona `P` is offered by any key of `P`, never by another persona's key); `dialerOffersOnlyThisPersonasPasses`.
- [ ] **Step 2:** Run `--tests "*StoredKeyAndGrantsTest*"`. Expected: FAIL.
- [ ] **Step 3:** Key `keeping` by `(issuer, scope, subject)`; teach both `subject == signer` filters about `GrantSubject.Persona`.
- [ ] **Step 4:** Run on JVM and `macosArm64` (PASS). `updateKotlinAbi`. Gate `G`. Commit: `identity: passes per persona (#3907)`.

### Task 3.10: The local recovery index and per-persona forgetting

**Files:** Modify `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/PersonaStore.kt`; Test `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaStoreForgetTest.kt`.

**Depends on:** 3.2.

**Interfaces:**
- `public suspend fun PersonaStore.recordRecovery(persona: PersonaId, method: DidKey)`; `public suspend fun PersonaStore.recoveryMethodsServingOnly(persona: PersonaId): List<DidKey>` (Decided 23's answer).
- `public suspend fun PersonaStore.forget(persona: PersonaId)` — drops the keys of every generation, their chain heads, and the graph; a retired persona keeps its tombstone (the retirement and its signer's path). A chain head is dropped only with its key, never alone, since a key without its head would reuse a dot.

- [ ] **Step 1: Write the failing tests.** `methodServingTwoPersonasIsNotOnlyEither`; `indexIsLocalAndNeverInAStatement`; `forgetDropsEveryGenerationsKey`; `forgetKeepsARetiredPersonasTombstone`; `forgetPublishesNothing` (no statement produced).
- [ ] **Step 2:** Run `--tests "*PersonaStoreForgetTest*"`. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run on JVM and `macosArm64` (PASS). `updateKotlinAbi`, skill row. Gate `G`. Commit: `identity: the recovery index and forgetting one persona (#3907)`.

---

## Slice 4: passes (format-freezing; after 0.2)

### Task 4.1: Grant v2

**Files:** Modify `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/Grant.kt`; Create `GrantSubject.kt`, `GrantAuthority.kt`; Test `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/GrantTest.kt`; update every caller of `Grant.issuer`/`subject` in `:kuilt-identity`, `:kuilt-session`, `:kuilt-websocket`.

**Depends on:** 0.2, 1.1.

**Interfaces:**
- `public sealed interface GrantSubject { public data class Key(val key: DidKey); public data class Persona(val persona: PersonaId) }`
- `public sealed interface GrantAuthority { public val signer: DidKey; public data class Key(override val signer: DidKey); public data class Persona(val persona: PersonaId, override val signer: DidKey) }`
- `Grant.issuer: GrantAuthority`, `Grant.subject: GrantSubject`. `Grant.issue(issuer: StatementSigner, authority: GrantAuthority, subject: GrantSubject, scope, issuedAt, notAfter)`. `kuilt/grant` v2: a tag byte per subject and authority; the parent-grant-id slot reserved and empty (decode refuses non-empty).

- [ ] **Step 1: Write the failing tests.** Golden v2 vectors for key→key, persona→key, key→persona, persona→persona. `v1GrantStillDecodesAsKeyToKey`; `issueWritesV2Only`; `parentSlotMustBeEmpty`; `personaAuthorityIsSignedByItsSigner`.
- [ ] **Step 2:** Run `--tests "*GrantTest*"`. Expected: FAIL.
- [ ] **Step 3:** Implement; migrate callers mechanically (`issuer.signer`, `GrantSubject.Key`).
- [ ] **Step 4:** Run `G`. Expected: PASS. `updateKotlinAbi` for every touched module; the PR body names the ABI break. Commit: `identity: Grant v2, key-or-persona subject and issuer (#3907)`.

### Task 4.2: `RevocationList` by subject

**Files:** Modify `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/RevocationList.kt`, `RevocationListLayout.kt`; Test `RevocationListTest.kt`, `RevocationListPersistenceTest.kt`.

**Depends on:** 4.1.

- [ ] **Step 1: Write the failing tests.** `revokingAPersonaCutsOffEveryKeysPassesNamingIt`; `keyAndPersonaCutoffsAreIndependent`; `v1PersistedLayoutStillReads`; `monotoneForPersonaSubjects`.
- [ ] **Step 2:** Run `--tests "*RevocationList*"`. Expected: FAIL.
- [ ] **Step 3:** `revoke(subject: GrantSubject, notBefore)`, `notBefore(subject: GrantSubject)`; persisted layout v2 (subject tag byte).
- [ ] **Step 4:** Run on JVM and `macosArm64` (PASS). `updateKotlinAbi`. Gate `G`. Commit: `identity: revocation by key or persona (#3907)`.

### Task 4.3: `GrantTrust` for persona subjects and persona issuers

**Files:** Modify `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/GrantTrust.kt`; Test `GrantTrustTest.kt`.

**Depends on:** 2.1, 4.2.

**Interfaces:**
- `GrantTrust(host: GrantAuthority, revocations: RevocationList, scheme: KeyScheme)` with `verify(grant, presenter: DidKey, presenterGraph: PersonaGraph?, hostGraph: PersonaGraph?, scope, now): GrantVerdict`. A persona authority is trusted when `grant.issuer.persona` is the host's persona **and** `hostGraph.isValid(grant.issuer.signer)` now. A persona subject matches when `presenterGraph.isValid(presenter)`.

- [ ] **Step 1: Write the failing tests.** `personaPassAdmitsASecondDeviceOfThatPersona`; `passSignedByARevokedSiblingIsUntrusted` (the "valid now" rule; a backdated pass from a stolen phone); `personaPassFromSkewedSiblingHonouredWithinAllowance` and `…refusedPastAllowance`; `keyPassesBehaveAsBefore` (every existing case, unchanged); `checkOrderUnchanged`.
- [ ] **Step 2:** Run `--tests "*GrantTrustTest*"`. Expected: FAIL.
- [ ] **Step 3:** Implement. The fixed verdict order stays; `UntrustedIssuer` also covers a signer invalid now.
- [ ] **Step 4:** Run on JVM and `macosArm64` (PASS). `updateKotlinAbi`, skill row. Gate `G`. Commit: `identity: GrantTrust for persona passes (#3907)`.

---

## Slice 5: the wire (format-freezing; after 0.2)

### Task 5.1: Challenge v2 and admission proof v2

**Files:** Modify `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/Challenge.kt`, `AdmissionProof.kt`; Test `ChallengeTest.kt`, `AdmissionProofTest.kt`.

**Depends on:** 0.2, 1.1.

**Interfaces:**
- `Challenge` v2 carries the host's `PersonaId?` (empty field when the host acts as its device) beside its key, which is the persona device key when it has a persona. `AdmissionProof` v2 carries the joiner's `PersonaId?` inside the signed layout. Both stay `@IdentityInternalApi`.

- [ ] **Step 1: Write the failing tests.** Golden v2 vectors with and without a persona; `v1IsNoLongerDecoded` (Decided 10: every peer upgrades together); `personaIdIsInsideTheSignedBytes` (flip a bit in the persona field and the signature fails).
- [ ] **Step 2:** Run `--tests "*ChallengeTest*" --tests "*AdmissionProofTest*"`. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run on JVM and `macosArm64` (PASS). `updateKotlinAbi`. Gate `G`. Commit: `identity: Challenge v2 and admission proof v2 carry the persona (#3907)`.

### Task 5.2: A joiner admitted as a persona

**Files:** Modify `kuilt-session/src/commonMain/kotlin/us/tractat/kuilt/session/admit/AdmitMessage.kt` (Proof carries the graph part), `admit/KeyAdmission.kt`, `admit/AdmissionPolicy.kt` (`AdmissionRequest.persona`), `Member.kt` (`Member.persona`), `SeamRoom.kt`, `RoomDevice.kt`, `admit/ProtocolVersion.kt`; Test `kuilt-session/src/commonTest/kotlin/us/tractat/kuilt/session/PersonaAdmissionTest.kt`, `kuilt-conformance/.../RoomConformanceSuite.kt`.

**Depends on:** 2.1, 5.1, 6.1.

**Interfaces:**
- `Member.persona: PersonaId?`, `AdmissionRequest.persona: PersonaId?`. `Member.key` is the persona device key.
- A new `RejectCode` for a graph part that does not show the key valid, and for one over the cap.

- [ ] **Step 1: Write the failing tests.** `joinerAsPersonaAppearsWithItsPersonaOnTheRoster`; `policySeesThePersona`; `keyValidOnlyInAnotherPersonaIsRefused`; `revokedPersonaKeyIsRefused`; `oversizedGraphPartIsRejected`; `joinerAsDeviceIsUnchanged` (`persona == null`). Room conformance: `revokedPersonaDeviceKeyIsRefusedOnceAnyDeviceCarriedTheRevocation`.
- [ ] **Step 2:** Run `:kuilt-session:jvmTest --tests "*PersonaAdmissionTest*"`. Expected: FAIL.
- [ ] **Step 3:** Implement. The joiner sends `graph.partFor(key)` with its proof (or in a frame beside it if the proof's size limit forces that; the spec leaves this to the builder, so say which in the PR). `ProtocolVersion` + 1.
- [ ] **Step 4:** Run `G` + `:examples:test :kuilt-cluster:jvmTest` (PASS). `updateKotlinAbi`; skill row and cookbook entry ("recognise a person, not a device" → `Member.persona`). Commit: `session: join a room as a persona (#3907)`.

### Task 5.3: A host proves its persona in the Welcome

**Files:** Modify `kuilt-session/src/commonMain/kotlin/us/tractat/kuilt/session/admit/AdmitMessage.kt` (Welcome carries the host's graph part), `SeamRoom.kt`, `admit/ProtocolVersion.kt`; Test `kuilt-session/src/commonTest/kotlin/us/tractat/kuilt/session/PersonaHostTest.kt`.

**Depends on:** 5.2.

- [ ] **Step 1: Write the failing tests.** `helloGetsNoGraphBack` (the Challenge carries only the host's persona id and key; no amplification for an unauthenticated Hello); `welcomeCarriesTheHostGraphAfterTheProofVerifies`; `joinerRefusesAWelcomeWhoseGraphDoesNotShowTheChallengeKeyValid`; `everyMemberSeesTheHostPersona`.
- [ ] **Step 2:** Run `--tests "*PersonaHostTest*"`. Expected: FAIL.
- [ ] **Step 3:** Implement. `ProtocolVersion` + 1.
- [ ] **Step 4:** Run `G` + `:examples:test :kuilt-cluster:jvmTest` (PASS). `updateKotlinAbi`. Commit: `session: a host proves its persona in the Welcome (#3907)`.

### Task 5.4: The host's persona cache and retirement tombstones

**Files:** Create `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/PersonaCache.kt`; Modify `kuilt-session/src/commonMain/kotlin/us/tractat/kuilt/session/admit/AdmissionPolicy.kt` (`HostAdmission` gains `personas: PersonaCache`), `SeamRoom.kt`; Test `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaCacheTest.kt`, `kuilt-session/src/commonTest/kotlin/us/tractat/kuilt/session/PersonaCacheRoomTest.kt`.

**Depends on:** 5.3, 4.3.

**Interfaces:**
- `public class PersonaCache` — `companion { public fun inMemory(bound: Int): PersonaCache; public suspend fun open(store: DurableStore, bound: Int, scheme: KeyScheme): PersonaCache }`; `suspend fun merge(statements, admittedOrIssued: Boolean)`; `fun graph(persona): PersonaGraph?`; `suspend fun recordPassIssuedTo(persona)`; `fun isRetired(persona): Boolean`. Equivocation evidence for a cached persona is merged and kept like a revocation, and presented back in `partFor`.

The bound and eviction are the builder's, within two rules: never evict a tombstone, and never forget a revocation for a persona the host issued passes to.

- [ ] **Step 1: Write the failing tests.** `throwawayInceptionsBuyNoSpace` (only admitted or pass-holding personas are cached); `revocationFromARefusedJoinerIsStillMerged`; `tombstoneIsNeverEvictedAndReplacesTheEntry`; `issuedSetSurvivesReopen`; `retiredPersonaIsRefusedAtAdmission`.
- [ ] **Step 2:** Run the two test classes. Expected: FAIL.
- [ ] **Step 3:** Implement; wire into `SeamRoom` admission.
- [ ] **Step 4:** Run `G` + `:examples:test :kuilt-cluster:jvmTest` (PASS). `updateKotlinAbi`, skill row. Commit: `session: the host's persona cache and retirement tombstones (#3907)`.

### Task 5.5: A persona hosts: persona-keyed host tables and persona passes

**Design wall (one table):** the spec says the host tables "each become keyed by persona when hosting as one". For `GrantTrust` (`SeamRoom.kt:1158`) and `RevocationList` that is the host's persona and the member's persona respectively. For `DepartedMembers` (`DepartedMembers.kt:54`) it is unclear whether a held seat is restored to the departed **key** or to any device of the departed **persona**. Step 1 posts that question and stops; the other tables proceed in the same PR after the ruling.

**Files:** Modify `kuilt-session/src/commonMain/kotlin/us/tractat/kuilt/session/SeamRoom.kt`, `admit/DepartedMembers.kt`, `admit/GrantIssuer.kt`, `admit/GrantChecks.kt`, `RoomDevice.kt`; Test `kuilt-session/src/commonTest/kotlin/us/tractat/kuilt/session/PersonaHostTablesTest.kt`, `RoomConformanceSuite.kt`.

**Depends on:** 5.4.

- [ ] **Step 1:** Post the `DepartedMembers` question. Stop.
- [ ] **Step 2 (after the ruling): Write the failing tests.** `passIssuedByLaptopAdmitsThroughPhone` (Decided 22; a persona with one hosting device per phase 1, with the second device's graph from a fixture); `revokingTheHostingDeviceVoidsItsPasses`; `deviceHostKeepsPerDevicePasses`; the ruled `DepartedMembers` case. Room conformance: `personaPassAdmitsASecondDeviceOfThatPersona`.
- [ ] **Step 3:** Run `--tests "*PersonaHostTablesTest*"`. Expected: FAIL.
- [ ] **Step 4:** Implement. `ProtocolVersion` + 1 if any frame changes; the PR says whether one did.
- [ ] **Step 5:** Run `G` + `:examples:test :kuilt-cluster:jvmTest` (PASS). `updateKotlinAbi`, cookbook entry. Commit: `session: a persona hosts and honours its own passes (#3907)`.

---

## Slice 6: choosing a persona, and ids per persona

### Task 6.1: `ActAs`, a required choice on every join and host

**Design wall:** the exact API is the builder's call (spec § Left to the builder), and it is a public break across every room factory and host. Step 1 posts the proposal and stops. The starting proposal: `public sealed interface ActAs { public data object Device; public class Persona(public val persona: StoredPersona) }` as a required last parameter of `RoomFactory.join`, `HostRoomFactory.host`, the adopt entry points, and every `RoomHost` (`LoomRoomHost`, `NwRoomHost`, `MultipeerRoomHost`, `KtorRoomHost`). `RoomDevice.of(store, actAs)` picks the signing key.

**Files:** Create `kuilt-session/src/commonMain/kotlin/us/tractat/kuilt/session/ActAs.kt`; Modify `Room.kt`, `SeamRoom.kt`, `RoomHost.kt`, `RoomDevice.kt`, `kuilt-nw/.../NwRoomHost.kt`, `kuilt-multipeer/.../MultipeerRoomHost.kt`, `kuilt-websocket/.../KtorRoomHost.kt` and every caller in tests, samples and `:examples`.

**Depends on:** 3.2.

- [ ] **Step 1:** Post the proposal on the Draft PR and #3907. Stop.
- [ ] **Step 2 (after the ruling): Write the failing test.** `actAsDeviceIsTodaysBehaviour`: an existing join/host round trip under `ActAs.Device` sends byte-identical frames to `main`'s (captured as a fixture before the change).
- [ ] **Step 3:** Implement and migrate every caller with `ActAs.Device`.
- [ ] **Step 4:** Run `G` + `checkKotlinAbi` (touches `:kuilt-nw`) + `:examples:test :kuilt-cluster:jvmTest` (PASS). `updateKotlinAbi` everywhere it moved, and confirm in the dump diff that `actAs` has no default on any entry point; skill and cookbook. Commit: `session: choosing who to act as is required on every join and host (#3907)`.

### Task 6.2: `deviceId` per persona

**Files:** Modify `kuilt-session/src/commonMain/kotlin/us/tractat/kuilt/session/SeamRoom.kt` (`SeamRoomFactory.deviceId: (ActAs) -> String`, `joiningDevice()`), `Member.kt` KDoc; Test `kuilt-session/src/commonTest/kotlin/us/tractat/kuilt/session/PersonaDeviceIdTest.kt`.

**Depends on:** 5.5.

- [ ] **Step 1: Write the failing tests.** `providerIsAskedForThisPersonasId` (records the `ActAs` it was called with); `deviceActAsStillGetsTheDeviceId`; the KDoc states that one id under two personas links them.
- [ ] **Step 2:** Run `--tests "*PersonaDeviceIdTest*"`. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `G` + `:examples:test` (PASS). `updateKotlinAbi`. Commit: `session: the device id is asked per persona (#3907)`.

### Task 6.3: Peer ids per (persona, room), and the unlinkability check

**Design wall:** a room's peer id is the fabric's `selfId`, chosen when the app builds the loom (`KtorClientLoom.selfPeerId`, `NwLoom.selfId`, both defaulting to `freshPeerId()`), not by the room. Decided 24 asks for one per (persona, room), kept across reconnects. Step 1 posts the options and stops: the app builds one loom per persona, with KDoc and a conformance check only; or `Loom.weave` accepts a per-session `selfId` that the room derives.

**Files:** per the ruling; Test `kuilt-conformance/.../RoomConformanceSuite.kt` (`twoPersonasOnOneDeviceSendNothingInCommon`).

**Depends on:** 6.2.

- [ ] **Step 1:** Post the options. Stop.
- [ ] **Step 2 (after the ruling): Write the failing test.** `twoPersonasOnOneDeviceSendNothingInCommon`: one device joins two rooms as persona A and persona B. Capture every byte each sends, through the admission exchange and a first app frame. Then assert that no aligned run of 16 or more bytes appears in both captures, with frame tags, protocol constants and the room's own bytes excluded by construction. The check compares bytes, never a list of fields.
- [ ] **Step 3:** Run it. Expected: FAIL.
- [ ] **Step 4:** Implement the ruled option.
- [ ] **Step 5:** Run `G` + `checkKotlinAbi` if `:kuilt-nw` moved + `:examples:test` (PASS). `updateKotlinAbi`, cookbook. Commit: `session: peer ids per persona and room (#3907)`.

---

## Slice 7: hub links (format-freezing; after 0.2)

### Task 7.1: `DeviceProof` v2

**Files:** Modify `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/DeviceProof.kt`, `DeviceProofGate.kt`; Test `DeviceProofTest.kt`, `DeviceProofGateTest.kt`.

**Depends on:** 0.2, 2.1.

- [ ] **Step 1: Write the failing tests.** Golden v2 with and without a persona; `gateProvesAPersonaWhenTheGraphShowsTheKeyValid`; `gateRefusesAPersonaWhoseKeyIsRevoked`; `deviceProofWithoutPersonaUnchanged`.
- [ ] **Step 2:** Run `--tests "*DeviceProof*"`. Expected: FAIL.
- [ ] **Step 3:** Implement; `DeviceProofVerdict.Proven` gains `persona: PersonaId?`.
- [ ] **Step 4:** Run on JVM and `macosArm64` (PASS). `updateKotlinAbi`. Gate `G`. Commit: `identity: DeviceProof v2 carries the persona (#3907)`.

### Task 7.2: Hub principal, dialer and keyed peer ids per persona

**Files:** Modify `kuilt-websocket/src/jvmAndAndroidMain/kotlin/us/tractat/kuilt/websocket/KtorDeviceProof.kt:70`, `kuilt-websocket/src/commonMain/kotlin/us/tractat/kuilt/websocket/DeviceProofDialer.kt`, `KeyedPeerId.kt`, `KtorMeshClientLoom.kt`, `kuilt-session/.../admit/ProtocolVersion.kt`; Test `kuilt-websocket/src/jvmTest/kotlin/us/tractat/kuilt/websocket/KtorDeviceProofTest.kt`, `KeyedHostedOverlayTest.kt`, `kuilt-websocket/src/commonTest/kotlin/us/tractat/kuilt/websocket/DeviceProofDialerTest.kt`.

**Depends on:** 7.1, 6.1.

- [ ] **Step 1: Write the failing tests.** `hubPrincipalIsThePersona`; `dialerProvesThePersonaDeviceKey`; `keyedPeerIdIsBuiltFromThePersonaDeviceKey`; `eachPersonaGetsItsOwnLink`.
- [ ] **Step 2:** Run `:kuilt-websocket:jvmTest --tests "*DeviceProof*" --tests "*KeyedHostedOverlay*"`. Expected: FAIL.
- [ ] **Step 3:** Implement. `ProtocolVersion` + 1 (ruling 4); the PR says the bump covers the hub proof v2.
- [ ] **Step 4:** Run `G` + `:examples:test` (PASS). `updateKotlinAbi`, skill row and cookbook. Commit: `websocket: hub links prove a persona (#3907)`.

---

## Slice 8: ephemeral personas and retirement

### Task 8.1: Ephemeral personas

**Files:** Create `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/EphemeralPersona.kt`; Modify `kuilt-session/.../ActAs.kt` (`ActAs.Ephemeral`), `SeamRoom.kt`; Test `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/EphemeralPersonaTest.kt`, `kuilt-session/src/commonTest/kotlin/us/tractat/kuilt/session/EphemeralRoomTest.kt`.

**Depends on:** 6.1, 2.2, 5.4.

**Interfaces:**
- `public class EphemeralPersona private constructor(…)` — `companion { public suspend fun mint(random: Random): EphemeralPersona }`; `public val id: PersonaId`. It exposes no graph to write to and no `PersonaDeviceKey`, so endorsement, pairing and pass storage refuse it by type. Its inception's chain head lives in an `InMemoryChainStore`.

- [ ] **Step 1: Write the failing tests.** `ephemeralWritesNothingToAnyStore` (a counting `DurableStore` and key store both see zero writes, host included, with `PersonaCache.inMemory` and `RevocationList.inMemory`); `twoMintsAreStrangers`; `noDeviceIdIsSentAsEphemeral`; `oneOffRoomAdmitsAnEphemeralJoinerUnderOpenAdmission`.
- [ ] **Step 2:** Run both classes. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `G` + `:examples:test` (PASS). `updateKotlinAbi`; skill row and cookbook entry ("a throwaway room, nothing saved" → `EphemeralPersona`). Commit: `identity: ephemeral personas (#3907)`.

### Task 8.2: Retirement end to end

**Files:** Modify `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/PersonaStore.kt`, `DeviceKeyStore.kt` (prune passes naming a retired persona), `kuilt-session/.../SeamRoom.kt`; Test `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaRetirementTest.kt`, `kuilt-session/src/commonTest/kotlin/us/tractat/kuilt/session/PersonaRetirementRoomTest.kt`.

**Depends on:** 8.1, 3.10, 5.4.

**Interfaces:**
- `public suspend fun PersonaStore.retire(persona: PersonaId, by: StatementSigner): RetirementOutcome` with `public class RetirementOutcome(public val tombstone: List<PersonaStatement>, public val hostsToTell: List<GrantAuthority>, public val recoveryMethodsToOffer: List<DidKey>)`.

- [ ] **Step 1: Write the failing tests.** `retirementKeepsATombstoneOnTheOwnersDevices`; `retirementPrunesPassesNamingThePersona`; `hostsToTellAreEveryIssuerOfAHeldPass`; `recoveryMethodsToOfferServeOnlyThisPersona`; `retiredPersonaIsRefusedByAHostThatHeardIt` (the tombstone is presented on admission); `retiredPersonaIsStillAdmittedByAHostThatNeverHeard` (pins the stated limit).
- [ ] **Step 2:** Run both classes. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `G` + `:examples:test` (PASS). `updateKotlinAbi`, cookbook entry. Commit: `identity: retiring a persona, with its tombstone and clean-up answer (#3907)`.

---

## Slice 9: the guide

### Task 9.1: The guide's personas pages

**Files:** Create `Writerside/topics/identity-personas.md`; Modify `Writerside/topics/identity.md` (opening paragraph mentions personas in plain words), `Writerside/kuilt.tree`, `llms.txt` (regenerated).

**Depends on:** 8.2, 6.3, 7.2.

- [ ] **Step 1:** Write the page top-down (docs-conventions; AGENTS.md "Write top-down"): what a persona is for a person, the three-names story, then switching, then revocation and its limits, then API. Each code block cites a compiled test or sample with `<!-- verbatim from … -->`.
- [ ] **Step 2:** Run `vale --no-global Writerside/topics/identity-personas.md Writerside/topics/identity.md`, `./gradlew verifyDocCitations`, `python3 .github/scripts/llms-txt.py --check`. Expected: all clean.
- [ ] **Step 3:** Commit: `docs: the personas guide (#3907)`.

---

## Self-review notes

- **Spec coverage.** Every § Rooms bullet maps to 5.2–5.5, 6.1–6.3 and 7.2. Every § Storage bullet maps to 3.1–3.10 and 8.1. Rules 1–10 and P1–P9 are covered by 0.1, 0.2 and 2.1; § Equivocation by accident by 2.2, 3.2 and 3.3. Decided 4 is covered by 2.1's `endorsementsNotBy` and Decided 23 by 3.10 and 8.2. The Testing section's three room-conformance checks are in 5.2, 5.5 and 6.3. Not in phase 1, per the spec: receipts and witnesses beyond their commitments (phase 4), link statements (phase 3), the compaction statement (reserved, designed later).
- **Gaps found** (reported, and either marked as a design wall or given a plan decision):
  1. The C1–C4 / R1–R2 graphs are not written down anywhere the plan can cite (0.2 reconstructs them).
  2. WebAuthn's `clientDataJSON` checks (1.3).
  3. The amendment signature-collection API (2.3).
  4. Android's sealing key below API 31 (3.6).
  5. What `DepartedMembers` is keyed by under a persona host (5.5).
  6. Who mints a per-(persona, room) peer id when the fabric owns `selfId` (6.3).
  7. The `ActAs` API (6.1; left to the builder by the spec, but a public break across every host).
  8. **`DotFun.join` and equivocation (Decided 27).** "The persona graph is a `Causal<DotFun<Statement>>`" cannot be taken literally. `DotFun.join` (`kuilt-crdt/.../DotFun.kt:26`) keeps one value where two replicas hold different values under one dot, which silently discards equivocation evidence. It also drops a dot covered by the other side's context but missing from its store, which lets a lying peer delete statements. The plan's reading: evidence is checked and kept beside the `Causal` before every join, and only a context recomputed from held statements is ever joined (§ Plan decisions, 2.1). Phase 2's `Quilter` replication needs the same guard, or a different store type.
  9. **An abandoned multi-signer proposal uses its proposer's dot** (2.3). The spec does not say whether it is ever re-proposed.
  10. The spec lists P9 before P8; the plan reads that as a typo.
