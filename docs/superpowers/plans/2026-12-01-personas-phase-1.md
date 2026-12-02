# Personas, phase 1: personas in rooms. Implementation Plan

> **For agentic workers:** execute task by task under `worktree-dispatch`, one fresh worker per task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** An app can mint a persona, join and host rooms as it, and have a room recognise it again on every target, with two personas on one device presenting nothing at kuilt's layer that links them.

**Architecture:** `:kuilt-identity` gains the persona: signed statements with signer lists, a `PersonaId` that is the hash of the inception's layout, and a `PersonaGraph` whose validity is a pure function of the statements it holds (rules 1–9 of the spec). Rules are settled first by a bounded model checker, which also runs against the shipped rule engine afterwards. Key stores gain per-persona keys under random local handles. `Grant` goes to v2 (key-or-persona subject and issuer). `:kuilt-session` carries Challenge v2 / Proof v2 and the presented graph part, puts `Member.persona` on the roster and makes "who am I acting as" a required argument. `:kuilt-websocket`'s hub proof goes to v2.

**Tech Stack:** Kotlin Multiplatform (JVM, Android, iOS, macOS, wasmJs). cryptography-kotlin (SHA-256, ECDSA P-256, ECDH P-256, as `:kuilt-identity` already uses). `:kuilt-store` (`DurableStore`). `:kuilt-conformance` suites. `:kuilt-identity-test` (`FakeKeyScheme`, `fakeKeyStore`). `:kuilt-test` (`assertAll`).

**Spec:** `docs/superpowers/specs/2026-12-01-personas-design.md` (Draft PR #3914, issue #3907). It builds on `docs/superpowers/specs/2026-11-12-identity-key-bound-admission-design.md` (*the admission spec*). Decided 1–26 are binding. The spec's earlier rule sets, which the model checker's positive control must reject, are in this branch's history: the first draft at `02c7eba7a9`, the second draft with its whole-set retirement rule at `829219140c` (`git show 829219140c:docs/superpowers/specs/2026-12-01-personas-design.md`, § *Revocation, with no server ordering it*).

## Rulings for this plan (Iain, 2026-12-01, from the dispatch arguments)

1. **An epic, one GitHub sub-issue per task.** Each task below is one PR, one worker, one behaviour move. Its title line is the sub-issue title; its **Depends on** line is the sub-issue's blocking set.
2. **Task 0.2 gates every format-freezing task.** No golden vector lands before 0.2 has merged green. Its positive control is that the checker rejects the two rule sets the Fable review broke, with the review's counterexamples C1–C4 and R1–R2 (mapping below).
3. **Key stores: one task per platform** (JVM file, iOS Keychain, macOS file, Android Keystore, wasmJs WebCrypto) plus the conformance-suite task.
4. **`ProtocolVersion` + 1 per wire PR**, not per release.
5. **Every public primitive updates the `kuilt-primitives` skill reference and the cookbook in the same PR** (AGENTS.md).
6. **Public-API changes run `updateKotlinAbi`** and the PR body says which change the dump records.
7. **Local gate:** `./gradlew jvmTest macosArm64Test rootGuards --no-watch-fs`, plus `checkKotlinAbi` for cinterop modules.

## The counterexamples the checker must reproduce (ruling 2)

The spec's § Rejected summarises them. The labels are this plan's; each one names the property its graph breaks.

| Label | Rule set it breaks (`829219140c`) | What goes wrong | Property |
|---|---|---|---|
| C1 | second-draft revocation rule | amendments have no single answer | P1 |
| C2 | second-draft rule 6 (earliest receipt from *any* witness) | a witness lets the first mover keep the persona | P3 |
| C3 | second-draft rules 1–4 | revoked keys jointly mint a live trusted key | P3 |
| C4 | second-draft descendant rule | recovery-endorsed keys count as everybody's descendants, so the thief's revocation removes `N` | P5 |
| R1 | rule 7, retirement judged over the whole set | evaluation loops (retire by `K` ↔ revoke `K`): no fixpoint | P1 |
| R2 | rule 7, any trusted key may retire | a thief retires a persona that has a recovery method | P8 |

**Spec gap (reported, not filled):** the concrete graphs are not written down in the spec or on #3907. Task 0.2's worker builds each from the row above and the `829219140c` rule text. If the Fable review transcript exists, the dispatcher attaches it to 0.2's brief.

## Plan decisions

These are the builder's calls the spec leaves open. Reviewers may challenge them; workers do not change them.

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

## Global Constraints

- Gate `G`: `JAVA_HOME=$HOME/.sdkman/candidates/java/25.0.2-tem ./gradlew jvmTest macosArm64Test rootGuards --no-watch-fs`. Add `checkKotlinAbi` when the task touches `:kuilt-nw`, `:kuilt-otel-logging` or `:kuilt-warp-runtime`. A `commonTest` change that only CI compiles for Android is caught by CI's full `build`, not by `G`.
- Session wire tasks (5.2–5.5, 6.1–6.3, 8.1, 8.2) add `:examples:test` and `:kuilt-cluster:jvmTest` to `G`, since both drive whole rooms.
- No golden vector before Task 0.2 has merged (ruling 2).
- A statement's hash is SHA-256 of its **layout only**, never its signatures (spec § Statements).
- Persona statements carry **no timestamps** (Decided 25). Passes keep `issuedAt` and `notAfter`.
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

1. **A presented graph part that is hostile in size or shape:** near the 64 KiB field cap, statements naming parents that never arrive, a statement for another persona mixed in. The host must refuse in bounded time and memory, and hold rather than judge an incomplete statement. Tests: 2.1 (`heldUntilEveryAncestorArrives`, `foreignPersonaStatementIsRefused`), 5.2 (`oversizedGraphPartIsRejected`).
2. **A key valid in persona B presented with persona A's id.** It must be refused, not admitted as A. Test: 5.2 (`keyValidOnlyInAnotherPersonaIsRefused`).
3. **A signer list that lies:** the same signer twice, a signature by a key the layout's rule does not accept, a truncated WebAuthn entry. Duplicates count once; a bad signature drops the statement. Tests: 1.1 (`duplicateSignerCountsOnce`), 2.1 (`statementWithOneBadSignatureIsDropped`).
4. **A crash between making a persona key and recording its handle.** The orphan handle is never offered as a persona and is reclaimed on next open. Test: 3.2 (`orphanHandleIsReclaimedOnOpen`).
5. **Two devices of one persona hosting with skewed clocks.** A pass the laptop issued is honoured by the phone inside the admission spec's five-minute allowance (Decided 24), and not past it. Test: 4.3 (`personaPassFromSkewedSiblingHonouredWithinAllowance`).

---

## Dependency graph

```
9.0 ─────────────────────────────────────────────── (before the first public primitive: 1.1)
0.1 → 0.2 ┬→ 1.1 → 1.2 → 2.1 → 2.2 ┬→ 2.3
          │    └→ 1.3              ├→ 3.2 ─┐
          │                        │       ├→ 6.1 → 5.2 → 5.3 → 5.4 → 5.5 → 6.2 → 6.3
     1.1 → 3.1 ─────────────────┼───────┘                 ↑
          │    └→ 3.3 3.4 3.5 3.6 3.7 → 3.8                   │
          ├→ 4.1 → 4.2 → 4.3 ─────────────────────────────────┘
          │    └→ 3.9
          ├→ 5.1 → 5.2
          └→ 7.1 → 7.2 (after 6.1)
3.2 → 3.10        6.1 + 2.2 + 5.4 → 8.1        8.1 + 3.10 + 5.4 → 8.2        everything → 9.1
```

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

### Task 0.1: The persona rule engine, rules 1–9, over abstract statements

**Files:**
- Create: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaRules.kt`
- Test: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaRulesTest.kt`

**Depends on:** none.

**Interfaces:**
- Produces (moved to `commonMain` unchanged by 2.1):
  - `internal enum class Rank { Trusted, Ordinary }`
  - `internal data class Committed<K>(val key: K, val role: Role)`, `enum class Role { Recovery, Witness }`
  - `internal sealed interface RuleStatement<K, H> { val hash: H; val parents: Set<H>; val signers: Set<K> }` with arms `Inception(hash, first: K, committed: Set<Committed<K>>)` (no parents; `signers = {first}`), `Endorse(…, key: K, rank: Rank)`, `Revoke(…, key: K, keep: Set<K>)`, `Amend(…, added: Set<Committed<K>>, removed: Set<Committed<K>>)`, `Retire(…)`, `Receipt(hash, witness: K, of: H, seq: Long, time: Long)` (no parents).
  - `internal data class RuleConfig(val graceWindowMillis: Long)`
  - `internal data class Validity<K, H>(val keys: Map<K, Rank>, val retired: Boolean, val counted: Set<H>, val held: Set<H>)`
  - `internal object PersonaRules { fun <K : Comparable<K>, H : Comparable<H>> valid(statements: Collection<RuleStatement<K, H>>, config: RuleConfig): Validity<K, H> }`

A recovery method or witness is **revealed** when it signs a statement in the set. Every rule judges a statement against its **context** (its ancestors), never the whole set; a statement whose ancestors have not all arrived is `held`. Iterate in a total order of `H` wherever a set is walked.

- [ ] **Step 1: Write the failing tests.** One test per rule, each a hand-built graph over `Int` keys and hashes, with its expected `Validity`:
  - `inceptionKeyIsTheOnlyRootWithNoRecovery` — `keys == mapOf(1 to Trusted)`.
  - `ordinaryKeyEndorsementDoesNotCount` (rule 2, P2's shape).
  - `revokedKeyNeverComesBack` (rule 3): re-endorsing a removed key leaves it out.
  - `keepReRootsSurvivors` (rule 4): replacing the first device keeps the others and their endorsees.
  - `concurrentEndorsementSurvivesUnrelatedRevocation` — the first-draft defect: laptop endorses phone while tablet is revoked concurrently; phone stays valid.
  - `revokedEndorserTakesItsOnlyDescendantsWithIt` and `secondPathKeepsADescendantAlive` (rule 5).
  - `amendmentFallsWhenAContextKeyThatDidNotSignRevokesASigner` (rule 6).
  - `recoveryRevokedKeyLosesAuthorityOverRecoveryRootedKeys` (rule 7), and its first-draft twin `keyRemovedByRecoveryHasNoPowerOverLaterDevices`.
  - `lateRevocationOutsideGraceWindowCountsAgainstNobody` and `raceInsideGraceWindowStaysMutual` (rule 8); `witnessesAreNeverCompared`.
  - `countedRetirementLeavesNoKeyValid` and `laterRevocationOfRetirerCannotUncountIt` (rule 9).
  - `heldUntilEveryParentArrives`.
- [ ] **Step 2:** Run `./gradlew :kuilt-identity:jvmTest --tests "*PersonaRulesTest*"`. Expected: FAIL, `PersonaRules` unresolved.
- [ ] **Step 3:** Implement `PersonaRules.valid` exactly as the spec's rules 1–9 read. The recursion is on context, which is always smaller than the set; memoise per context hash.
- [ ] **Step 4:** Run the tests on JVM and `:kuilt-identity:macosArm64Test --tests "*PersonaRulesTest*"`. Expected: PASS.
- [ ] **Step 5:** Gate `G`. Commit: `identity: the persona rule engine, rules 1–9, test-only (#3907)`.

### Task 0.2: The bounded model checker, properties P1–P8, and its positive control

**Design wall:** if the candidate rules fail any property, stop after Step 4. Post the printed counterexample on the Draft PR and #3907 and return. The rules are the spec's to change, not the worker's.

**Files:**
- Create: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaModelChecker.kt` (enumerator + properties)
- Create: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/RejectedPersonaRules.kt` (`SecondDraftRules`, `WholeSetRetirementRules`, from `829219140c`)
- Create: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaCounterexamples.kt` (C1–C4, R1–R2 as fixed graphs)
- Test: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaModelCheckerTest.kt`
- Modify: `kuilt-identity/build.gradle.kts` (the deep-bound task)

**Depends on:** 0.1.

**Interfaces:**
- Consumes: `PersonaRules`, `RuleStatement`, `Validity` (0.1).
- Produces: `internal fun interface RuleSet { fun valid(statements: List<RuleStatement<Int, Int>>, config: RuleConfig): Validity<Int, Int> }`; `internal enum class Property { P1, P2, P3, P4, P5, P6, P7, P8 }`; `internal data class ModelBound(val keys: Int, val statements: Int)`; `internal class Violation(val property: Property, val graph: List<RuleStatement<Int, Int>>, val detail: String)` whose `toString` prints the graph one statement per line; `internal object PersonaModelChecker { fun check(rules: RuleSet, bound: ModelBound): List<Violation> }`; `internal val DEFAULT_BOUND: ModelBound`.

The properties are the spec's P1–P8, quantified as written. "What `T` can add" is every statement signed by `T` or by any key `T` endorsed, with any parents in the set so far. P1 is checked by evaluating every permutation of the input list. A rule set that does not terminate within an iteration cap is a P1 violation.

- [ ] **Step 1: Write the failing tests.**
  - `candidateRulesSatisfyEveryPropertyWithinTheBound`: `assertEquals(emptyList(), PersonaModelChecker.check(candidate, DEFAULT_BOUND))`, where a failure message is the violations' `toString`.
  - `boundCoversEveryCounterexample`: every graph in `PersonaCounterexamples` has at most `DEFAULT_BOUND.keys` keys and `DEFAULT_BOUND.statements` statements.
  - Positive control, one test per row of the counterexample table: `secondDraftRulesFailC1OnP1`, `…C2OnP3`, `…C3OnP3`, `…C4OnP5`, `wholeSetRetirementFailsR1OnP1`, `…R2OnP8`. Each asserts two things with `assertAll`: the fixed graph breaks the named property under the rejected rules and satisfies it under the candidate; and `check(rejected, DEFAULT_BOUND)` reports at least one violation of that property, so the enumerator finds it unaided.
- [ ] **Step 2:** Run `./gradlew :kuilt-identity:jvmTest --tests "*PersonaModelCheckerTest*"`. Expected: FAIL, unresolved symbols.
- [ ] **Step 3:** Implement the enumerator (canonical graphs only: statements in hash order, keys renamed in first-use order, so isomorphic graphs are visited once) and the eight properties. Pick `DEFAULT_BOUND` as the smallest bound that covers the counterexamples and runs under 60 s on JVM.
- [ ] **Step 4:** Run on JVM. Expected: PASS for all eight tests. **If `candidateRulesSatisfy…` fails, this is the design wall: stop here.**
- [ ] **Step 5:** Register `:kuilt-identity:personaModelCheckDeep`, a JVM `Test` task that exists only under `-Ppersona.modelcheck.deep=true` and runs the checker with a larger bound passed as a system property. Never a self-skipping `@Test` (`forbidRuntimeSelfSkippingProbe`). Run it once and record the bound and wall time in the PR body.
- [ ] **Step 6:** Run `:kuilt-identity:macosArm64Test --tests "*PersonaModelCheckerTest*"`; expected PASS. Gate `G`. Commit: `identity: model-check the persona rules, with the review's counterexamples as positive control (#3907)`.

---

## Slice 1: statements (format-freezing; after 0.2)

### Task 1.1: The statement envelope, `PersonaId` and the inception

**Files:**
- Create in `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/`: `PersonaId.kt`, `StatementHash.kt`, `StatementSignature.kt` (with `SignatureKind`, `StatementSigner`), `PersonaSealingKey.kt`, `Commitment.kt`, `DeviceRank.kt`, `PersonaStatement.kt` (sealed, the inception arm only here), `PersonaStatementCodec.kt` (internal: signer-list framing)
- Test: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaIdTest.kt`, `PersonaInceptionTest.kt`
- Modify: `kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/IdentitySamples.kt`, skill and cookbook (constraint), `kuilt-identity/api/*`

**Depends on:** 0.2, 9.0.

**Interfaces:**
- `public class StatementHash(bytes: ByteArray)` — `init { require(bytes.size == 32) }`; `public val bytes: ByteArray` (copy).
- `public class PersonaId private constructor(public val value: String)` — `companion { public fun parse(value: String): PersonaId?; internal fun of(inception: StatementHash): PersonaId }`. `PREFIX = "persona:z"`.
- `public enum class DeviceRank { Trusted, Ordinary }`
- `public class PersonaSealingKey(compressedPoint: ByteArray)` — 33 bytes, leading `0x02`/`0x03`.
- `public class Commitment(bytes: ByteArray)` — 32 bytes; `companion { public suspend fun of(key: DidKey, salt: ByteArray): Commitment }`.
- `public enum class SignatureKind { P256, WebAuthn }`; `public class StatementSignature(public val signer: DidKey, public val kind: SignatureKind, value: ByteArray)`.
- `public interface StatementSigner { public val key: DidKey; public suspend fun sign(layout: ByteArray): StatementSignature }`; `public fun DeviceKey.asStatementSigner(): StatementSigner` (kind `P256`).
- `public sealed interface PersonaStatement { val persona: PersonaId; val hash: StatementHash; val parents: List<StatementHash>; val signatures: List<StatementSignature>; val wire: ByteArray }` with `public class Inception` (`firstKey: DidKey`, `firstSealingKey: PersonaSealingKey`, `recoveryCommitments: List<Commitment>`, `witnessCommitments: List<Commitment>`, `salt: ByteArray` of 16). `companion { public fun decode(wire: ByteArray): PersonaStatement? }`.
- `internal suspend fun inception(first: StatementSigner, firstSealingKey: PersonaSealingKey, recovery: List<Commitment>, witnesses: List<Commitment>, salt: ByteArray): PersonaStatement.Inception`
- `public suspend fun PersonaStatement.verifiedSigners(scheme: KeyScheme): Set<DidKey>` — signers whose signature checks over the layout; a duplicate signer counts once.

- [ ] **Step 1: Write the failing tests.**
  - `personaIdIsPrefixPlusBase58OfLayoutHash`: a golden inception (fixed key `GENERATOR_KEY`, `PLACEHOLDER_SIGNATURE`, `countingBytes(0, 16)` salt, empty commitments) whose layout hex, hash hex and `PersonaId.value` are written out by hand.
  - `idIgnoresSignatures`: the same layout with two different signatures gives one `PersonaId` (malleability).
  - `inceptionRoundTripsAndRefusesEveryTamperedField` (field-by-field via `withField`).
  - `parseRefusesWrongPrefixAndBadBase58AndWrongLength`.
  - `duplicateSignerCountsOnce`; `signatureByAnotherKeyIsNotAVerifiedSigner`.
  - `commitmentIsSha256OfKeyThenSalt` (golden hex).
  - `inceptionCarriesNoTimestamp`: the layout's field list has exactly the spec's five fields.
- [ ] **Step 2:** Run `./gradlew :kuilt-identity:jvmTest --tests "*PersonaIdTest*" --tests "*PersonaInceptionTest*"`. Expected: FAIL.
- [ ] **Step 3:** Implement. Header and fields through `Layout.encode`; the signer list follows the layout as a `u16` count, then per entry a framed signer key, a kind byte (`0x01` P256, `0x02` WebAuthn) and a framed signature. `decode` refuses trailing bytes and an empty signer list.
- [ ] **Step 4:** Run the tests on JVM and `macosArm64`. Expected: PASS.
- [ ] **Step 5:** `updateKotlinAbi`; a `@sample` minting an inception; skill row and cookbook entry for `PersonaId`. Gate `G` plus the docs tasks. Commit: `identity: persona statements, PersonaId and the inception (#3907)`.

### Task 1.2: Endorsement, revocation, amendment and retirement statements

**Files:**
- Modify: `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/PersonaStatement.kt` (four arms)
- Test: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaStatementsTest.kt`

**Depends on:** 1.1.

**Interfaces:**
- `PersonaStatement.Endorsement(key: DidKey, sealingKey: PersonaSealingKey, rank: DeviceRank)`, `Revocation(key: DidKey, keep: List<DidKey>)`, `Amendment(added: List<Commitment>, removed: List<Commitment>)` (a role byte per commitment: recovery or witness), `Retirement` — each with `persona` and `parents` (at least one; sorted by hash bytes on encode).
- `internal suspend fun endorsement(…)`, `revocation(…)`, `amendment(…)`, `retirement(…)` builders taking `signers: List<StatementSigner>`.

- [ ] **Step 1: Write the failing tests.** A golden vector per statement (tags `kuilt/persona-endorse`, `-revoke`, `-amend`, `-retire`, all v1; field order as the spec's table). Plus `emptyParentsAreRefused`, `parentsEncodeInHashOrder`, `unknownRankByteIsRefused`, `revocationKeepRoundTrips`, `retirementHasOnlyPersonaAndParents`.
- [ ] **Step 2:** Run `--tests "*PersonaStatementsTest*"`. Expected: FAIL.
- [ ] **Step 3:** Implement the four arms on the 1.1 envelope.
- [ ] **Step 4:** Run on JVM and `macosArm64`. Expected: PASS.
- [ ] **Step 5:** `updateKotlinAbi`. Gate `G`. Commit: `identity: endorsement, revocation, amendment and retirement statements (#3907)`.

### Task 1.3: The WebAuthn signature kind

**Design wall:** the spec fixes the signed bytes (`authenticatorData ‖ SHA-256(clientDataJSON)`, challenge = the layout's hash). It is silent on whether kuilt checks `clientDataJSON.type`, `origin`, the `rpIdHash` and the user-presence flag, and on which values. Steps 1–2 write a one-screen proposal (offline verification needs no origin; a room cannot know an app's origin) on the Draft PR and stop.

**Files:**
- Create: `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/WebAuthnSignature.kt`
- Modify: `PersonaStatementCodec.kt` (kind `0x02` decoding), `StatementSignature.kt`
- Test: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/WebAuthnSignatureTest.kt`

**Depends on:** 1.1.

**Interfaces:**
- `public class WebAuthnSignature(authenticatorData: ByteArray, clientDataJson: ByteArray, signature: ByteArray)` — `signature` is the ASN.1 DER ECDSA the authenticator returns; `internal suspend fun verify(signer: DidKey, layoutHash: StatementHash, scheme: KeyScheme): Boolean`.

- [ ] **Step 1:** Write the proposal: which `clientDataJSON` fields are checked, and how the challenge is compared (base64url of the layout's hash, no padding). Post and stop.
- [ ] **Step 2 (after the ruling): Write the failing tests.** `assertionOverLayoutHashVerifies` (fixture built in-test with a software P-256 key, DER-encoded), `challengeForAnotherLayoutFails`, `truncatedAuthenticatorDataIsRefused`, `derSignatureWithHighSIsHandledAsTheJdkDoes`, and the ruled field checks.
- [ ] **Step 3:** Run `--tests "*WebAuthnSignatureTest*"`. Expected: FAIL.
- [ ] **Step 4:** Implement; `verifiedSigners` dispatches on kind.
- [ ] **Step 5:** Run on JVM and `macosArm64`. Expected: PASS. `updateKotlinAbi`. Gate `G`. Commit: `identity: the WebAuthn statement signature (#3907)`.

---

## Slice 2: the persona graph

### Task 2.1: `PersonaGraph`: the shipped rule engine, merge, held statements, the presented part

**Files:**
- Move: `kuilt-identity/src/commonTest/.../PersonaRules.kt` → `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/PersonaRules.kt` (`git mv`, no edits)
- Create: `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/PersonaGraph.kt`
- Test: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaGraphTest.kt`, `PersonaGraphPropertyTest.kt`

**Depends on:** 1.2.

**Interfaces:**
- Consumes: `PersonaRules` (0.1), `PersonaStatement`, `verifiedSigners` (1.1, 1.2).
- Produces:
  - `public class PersonaGraph` — `public val persona: PersonaId`; `public val statements: List<PersonaStatement>` (hash order); `public val held: List<PersonaStatement>`; `public val validKeys: Map<DidKey, DeviceRank>`; `public val isRetired: Boolean`; `public fun isValid(key: DidKey): Boolean`; `public fun heads(): List<StatementHash>` (statements no other names as a parent); `public fun partFor(key: DidKey): List<PersonaStatement>`.
  - `public companion object { public suspend fun of(inception: PersonaStatement.Inception, scheme: KeyScheme): PersonaGraph? }`
  - `public suspend fun PersonaGraph.merge(incoming: Collection<PersonaStatement>, scheme: KeyScheme): PersonaMerge`
  - `public class PersonaMerge(public val graph: PersonaGraph, public val added: List<PersonaStatement>, public val refused: List<PersonaStatement>)` and `public fun PersonaMerge.endorsementsNotBy(own: Set<DidKey>): List<PersonaStatement.Endorsement>` (Decided 4's "a new device was added").

`partFor(key)` is the spec's presented part: the inception, `key`'s endorsement paths, every revocation, amendment and retirement in the graph, and their signers' endorsement paths, closed under parents.

- [ ] **Step 1: Write the failing tests.** In `PersonaGraphTest`: `heldUntilEveryAncestorArrives`, `foreignPersonaStatementIsRefused`, `statementWithOneBadSignatureIsDropped`, `mergeIsIdempotentAndOrderFree`, `newEndorsementByAnotherDeviceIsReported`, `destroyedPersonaHasNoValidKeysAndSaysSo` (`validKeys.isEmpty() && !isRetired`). In `PersonaGraphPropertyTest`, seeded, keys and statements sorted before every draw, graphs beyond the checker's bound: `validDependsOnlyOnTheSet` (P1), `removalSticksUnderMerge` (P4), `partForAValidKeyKeepsItValid` (`valid(partFor(k))` contains `k`, for every valid `k`), `partCarriesEveryRevocation`.
- [ ] **Step 2:** Repoint `PersonaModelChecker` at the moved engine; run `--tests "*PersonaModelCheckerTest*"` and confirm the positive control is still red where it should be and the candidate still green.
- [ ] **Step 3:** Run the new tests. Expected: FAIL.
- [ ] **Step 4:** Implement `PersonaGraph` over `PersonaRules` with `K = DidKey`, `H = StatementHash` (comparable by unsigned bytes). Commitments are revealed by matching `Commitment.of(signer, inception.salt)`. No receipts decode in phase 1, so rule 8 runs on an empty receipt set.
- [ ] **Step 5:** Run on JVM, `macosArm64` and `:kuilt-identity:wasmJsTest --tests "*PersonaGraph*"`. Expected: PASS on all three.
- [ ] **Step 6:** `updateKotlinAbi`; skill row and cookbook entry ("which of my devices still count?" → `PersonaGraph.validKeys`). Gate `G`. Commit: `identity: PersonaGraph over the model-checked rules (#3907)`.

### Task 2.2: Writing to a persona: incept, endorse, revoke, retire

**Files:**
- Create: `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/PersonaWrites.kt`
- Test: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaWritesTest.kt`

**Depends on:** 2.1.

**Interfaces:**
- `public fun interface RecoveryKeySource { public suspend fun keyFor(salt: ByteArray): DidKey }` (Decided 26: a recovery key is derived from the persona's salt, so the salt is drawn first).
- `public sealed interface PersonaWrite<out S : PersonaStatement> { public class Written<S>(public val statement: S); public class Refused(public val reason: String) }`
- `public suspend fun incept(first: StatementSigner, firstSealingKey: PersonaSealingKey, recovery: List<RecoveryKeySource>, witnesses: List<DidKey>, random: Random): PersonaGraph`
- `public suspend fun PersonaGraph.endorse(by: StatementSigner, key: DidKey, sealingKey: PersonaSealingKey, rank: DeviceRank): PersonaWrite<PersonaStatement.Endorsement>`
- `public suspend fun PersonaGraph.revoke(by: StatementSigner, key: DidKey, keep: List<DidKey>): PersonaWrite<PersonaStatement.Revocation>`
- `public suspend fun PersonaGraph.retire(by: StatementSigner): PersonaWrite<PersonaStatement.Retirement>`

Each write uses `heads()` as parents and refuses when the row's signer requirement is not met in the current graph. The caller merges the statement and moves its bytes (phase 1 has no device-to-device transport).

- [ ] **Step 1: Write the failing tests.** `inceptThenEndorseMakesTwoValidKeys`; `ordinaryKeyCannotEndorse` (`Refused`); `revokedKeyCannotWrite`; `revokeWithKeepReplacesTheFirstDevice`; `retireByKeyIsRefusedWhenARecoveryMethodIsCommitted` (P8's second clause); `retireByRecoverySignerCounts`; `twoDevicesViaFixtureConvergeWhateverTheMergeOrder` (two graphs exchanging bytes both ways); `writesCarryNoTimestamp`.
- [ ] **Step 2:** Run `--tests "*PersonaWritesTest*"`. Expected: FAIL.
- [ ] **Step 3:** Implement on the 1.2 builders.
- [ ] **Step 4:** Run on JVM and `macosArm64`. Expected: PASS.
- [ ] **Step 5:** `updateKotlinAbi`; `@sample` of incept → endorse → revoke; skill rows and cookbook entry. Gate `G`. Commit: `identity: incept, endorse, revoke and retire a persona (#3907)`.

### Task 2.3: Amendments signed by every valid key

**Design wall:** an amendment needs every key valid in its context to sign (Decided 21), and phase 1 has no transport between devices. The shape for collecting signatures across devices is not in the spec. Step 1 posts a proposal and stops. The starting proposal: `PersonaGraph.proposeAmendment(added, removed): PendingAmendment`, where `PendingAmendment` exposes its `layout` bytes and `required: Set<DidKey>`, offers `suspend fun sign(by: StatementSigner)` and `fun addSignature(signature: StatementSignature)`, and returns the statement from `complete(): PersonaWrite<PersonaStatement.Amendment>`.

**Files:**
- Create: `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/PendingAmendment.kt`
- Test: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PendingAmendmentTest.kt`

**Depends on:** 2.2.

- [ ] **Step 1:** Post the proposal on the Draft PR and #3907. Stop.
- [ ] **Step 2 (after the ruling): Write the failing tests.** `amendmentMissingOneValidSignerIsRefused`; `amendmentSignedByEveryValidKeyCounts`; `recoverySignerAloneSuffices`; `amendmentFallsWhenAContextKeyRevokesASigner` (rule 6 end to end); `pendingAmendmentGoesStaleWhenTheGraphGainsAKey`.
- [ ] **Step 3:** Run `--tests "*PendingAmendmentTest*"`. Expected: FAIL.
- [ ] **Step 4:** Implement the ruled shape.
- [ ] **Step 5:** Run on JVM and `macosArm64`. Expected: PASS. `updateKotlinAbi`, skill row, cookbook entry. Gate `G`. Commit: `identity: amendments signed by every valid key (#3907)`.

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
- Create: `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/PersonaStore.kt`, `PersonaStoreLayout.kt` (internal)
- Test: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaStoreTest.kt`

**Depends on:** 2.2, 3.1.

**Interfaces:**
- `public class StoredPersona(public val id: PersonaId, public val key: PersonaDeviceKey, public val generation: Int)`
- `public class PersonaStore private constructor(…)` — `companion { public suspend fun open(store: DurableStore, keys: PersonaKeyStore, scheme: KeyScheme): PersonaStore }`; `public suspend fun mint(random: Random): StoredPersona` (Decided 10: no prompt, empty recovery and witnesses); `public suspend fun personas(): List<StoredPersona>`; `public suspend fun graph(persona: PersonaId): PersonaGraph?`; `public suspend fun merge(persona: PersonaId, statements: Collection<PersonaStatement>): PersonaMerge`; `public suspend fun adopt(key: PersonaDeviceKey, graph: PersonaGraph): StoredPersona?` (a key another device endorsed; the next generation when this device had one before).

- [ ] **Step 1: Write the failing tests.** `mintedPersonaSurvivesReopen`; `twoMintsAreTwoPersonasWithDistinctHandles`; `orphanHandleIsReclaimedOnOpen` (key made, mapping never written); `handleIsNotDerivedFromThePersonaId`; `mergeIsKeptAndReadBack`; `adoptAfterRevocationIsTheNextGeneration`.
- [ ] **Step 2:** Run `--tests "*PersonaStoreTest*"`. Expected: FAIL.
- [ ] **Step 3:** Implement. Write order: key, then inception, then mapping; reclaim a handle no mapping names on `open`.
- [ ] **Step 4:** Run on JVM and `macosArm64`. Expected: PASS.
- [ ] **Step 5:** `updateKotlinAbi`; `@sample`; skill row and cookbook entry ("give every install an identity with no sign-up" → `PersonaStore.mint`). Gate `G`. Commit: `identity: PersonaStore, a device's personas and their graphs (#3907)`.

### Task 3.3: JVM file store keeps persona keys

**Files:** Modify `kuilt-identity/src/jvmMain/kotlin/us/tractat/kuilt/identity/FileDeviceKeyStore.kt`; Test `kuilt-identity/src/jvmTest/kotlin/us/tractat/kuilt/identity/FilePersonaKeyStoreConformanceTest.kt`.

**Depends on:** 3.1.

- [ ] **Step 1:** Subclass `PersonaKeyStoreConformanceSuite` over a temp directory. Add `personaKeyFileIsSelfTestedOnRead` (same self-test the device key file gets).
- [ ] **Step 2:** Run `:kuilt-identity:jvmTest --tests "*FilePersonaKeyStore*"`. Expected: FAIL.
- [ ] **Step 3:** `FileDeviceKeyStore` implements `PersonaKeyStore`: one JWK file per handle (signing and sealing halves), written atomically like the device key.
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
- `public suspend fun PersonaStore.forget(persona: PersonaId)` — drops the keys of every generation and the graph; a retired persona keeps its tombstone (the retirement and its signer's path).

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
- `public class PersonaCache` — `companion { public fun inMemory(bound: Int): PersonaCache; public suspend fun open(store: DurableStore, bound: Int, scheme: KeyScheme): PersonaCache }`; `suspend fun merge(statements, admittedOrIssued: Boolean)`; `fun graph(persona): PersonaGraph?`; `suspend fun recordPassIssuedTo(persona)`; `fun isRetired(persona): Boolean`.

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
- `public class EphemeralPersona private constructor(…)` — `companion { public suspend fun mint(random: Random): EphemeralPersona }`; `public val id: PersonaId`. It exposes no graph to write to and no `PersonaDeviceKey`, so endorsement, pairing and pass storage refuse it by type.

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

- **Spec coverage.** Every § Rooms bullet maps to 5.2–5.5, 6.1–6.3 and 7.2. Every § Storage bullet maps to 3.1–3.10 and 8.1. Rules 1–9 and P1–P8 are covered by 0.1, 0.2 and 2.1. Decided 4 is covered by 2.1's `endorsementsNotBy` and Decided 23 by 3.10 and 8.2. The Testing section's three room-conformance checks are in 5.2, 5.5 and 6.3. Not in phase 1, per the spec: receipts and witnesses beyond their commitments (phase 4), link statements (phase 3), the compaction statement (reserved, designed later).
- **Gaps found** (reported, and either marked as a design wall or given a plan decision):
  1. The C1–C4 / R1–R2 graphs are not written down anywhere the plan can cite (0.2 reconstructs them).
  2. WebAuthn's `clientDataJSON` checks (1.3).
  3. The amendment signature-collection API (2.3).
  4. Android's sealing key below API 31 (3.6).
  5. What `DepartedMembers` is keyed by under a persona host (5.5).
  6. Who mints a per-(persona, room) peer id when the fabric owns `selfId` (6.3).
  7. The `ActAs` API (6.1; left to the builder by the spec, but a public break across every host).
