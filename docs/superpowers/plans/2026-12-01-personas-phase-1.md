# Personas, phase 1: personas in rooms. Implementation Plan

> **For agentic workers:** execute task by task under `worktree-dispatch`, one fresh worker per task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** An app can mint a persona, join and host rooms as it, and have a room recognise it again on every target, with two personas on one device presenting nothing at kuilt's layer that links them.

**Architecture:** `:kuilt-identity` gains the persona. Signed statements carry a proposer-first signer list. A `PersonaId` is the hash of the inception's layout. Validity is a pure function of a grow-only set of statements keyed by layout hash (rules 1–10 of the spec). Every signing key is a `:kuilt-crdt` `ReplicaId`. A device-signed statement carries a `Dot`, the hash of its signer's previous statement (`prev`), and a context of hash-pinned `(replica, seq, hash)` entries. A recovery-signed statement carries a context only. A fork under one dot is evidence that raises an alert; it never removes a key. A bounded model checker settles the rules first, then runs against the shipped engine. Key stores keep each persona key under a random handle, with that key's last signed statement beside it, in one write. `Grant` goes to v2. `:kuilt-session` carries Challenge v2 / Proof v2 with a minimal proof of validity, puts `Member.persona` on the roster, and makes the acting persona a required argument. `:kuilt-websocket`'s hub proof goes to v2.

**Tech Stack:** Kotlin Multiplatform (JVM, Android, iOS, macOS, wasmJs). `:kuilt-crdt` (`ReplicaId`, `Dot`). org.kotlincrypto `hash:sha2` (synchronous SHA-256 on every target; already in the catalog as `libs.kotlincrypto.hash.sha2`, used by `:kuilt-deal`). cryptography-kotlin (ECDSA and ECDH P-256, as `:kuilt-identity` already uses). `:kuilt-store` (`DurableStore`). `:kuilt-conformance` suites. `:kuilt-identity-test` (`FakeKeyScheme`, `fakeKeyStore`). `:kuilt-test` (`assertAll`).

**Spec:** `docs/superpowers/specs/2026-12-01-personas-design.md` at `0fa2630c81` or later (Draft PR #3914, issue #3907). It builds on `docs/superpowers/specs/2026-11-12-identity-key-bound-admission-design.md` (*the admission spec*). Decided 1–29 are binding. Rules are 1–10 and properties P1–P11. The earlier rule sets the checker's positive control must reject are in this branch's history: the first draft at `02c7eba7a9`, the second draft with its whole-set retirement rule at `829219140c`, and the third draft (bare `VersionVector` contexts, `keep` re-roots, equivocation removes) at `47112945ce`.

## Rulings for this plan (Iain, 2026-12-01, from the dispatch arguments)

1. **An epic, one GitHub sub-issue per task.** Each task below is one PR, one worker, one behaviour move. Its title line is the sub-issue title, and its **Depends on** line is the sub-issue's blocking set.
2. **The model checker gates every format-freezing task.** No golden vector lands before Task 0.2 has merged green. Its positive control is that it rejects the earlier rule sets with the reviews' counterexamples (below).
3. **Key stores: one task per platform** (JVM file, iOS Keychain, macOS file, Android Keystore, wasmJs WebCrypto) plus the conformance-suite task.
4. **`ProtocolVersion` + 1 per wire PR**, not per release.
5. **Every public primitive updates the `kuilt-primitives` skill reference and the cookbook in the same PR** (AGENTS.md).
6. **Public-API changes run `updateKotlinAbi`**, and the PR body says which change the dump records.
7. **Local gate:** `./gradlew jvmTest macosArm64Test rootGuards --no-watch-fs`, plus `checkKotlinAbi` for cinterop modules.
8. **Dots, contexts and hash chains (Decided 27).** The checker models `dot`, `context` and `prev`. Layouts carry them. A key's chain head is stored durably before a statement leaves the device.
9. **Equivocation alerts, never removes (Decided 28). A recovery method added after creation protects only against devices stolen after it (Decided 29).**
10. **Full documentation write-up (Iain).** Slice 9 adds:
    - a guide section and a narrative vision doc with diagrams, both for the `technical-writer` agent;
    - `module.md` and `@sample` coverage;
    - a cookbook and skill consolidation;
    - the README or overview mention;
    - `llms.txt`.

    These come on top of the per-PR rows that ruling 5 requires.

## The counterexamples the checker must reproduce (ruling 2)

From the Fable reviews, via the coordinator, 2026-12-01, quoted verbatim. Notation: O inception key, T trusted key, RM recovery method, W witness, X→Y endorse, rev(X by Y, keep{…}). They are stated over an unordered set. To turn one into a graph for the checker, give each statement its signer's dot, its signer's `prev`, and a context naming exactly what that signer had seen. A recovery-signed statement gets a context only.

> Against the SECOND-draft rules (unordered set, commit 829219140c):
> - C1: O→T; T stolen; rev(O by T, keep{T}); amend(+RMx) signed by T alone; rev(O by RMx); rev(T by O). Two consistent fixed points: (A) amendment counts, RMx strips O, T valid — thief keeps; (B) O's revocation counts, T falls, RMx never exists.
> - C2: inception lists W; O→T; T stolen; rev(O by T, keep{T}) receipted W#7; rev(T by O) receipted W#9. Rule 6 discounts the owner's revocation; valid = {T}: first mover keeps. (Without W the same set gives ∅.)
> - C3: O→A, O→B (trusted); A→X, B→X; rev(A by O), rev(B by O). X is a descendant of neither, so valid and trusted: revoked keys jointly mint a live key; also a key that fell returns when a second endorsement arrives.
> - C4: RM→N after total loss; rev(oldTablet by N) — N has no path to O, so is vacuously everyone's descendant and the keep-less revocation removes N itself. And: O→T, O→P0(ordinary), rev(P0 by T), rev(T by RM): P0's only revocation is voided, so P0 is valid again.
> - R1: retirement signed by a "valid trusted key" voids all keys → signer invalid → retirement uncounts (liar loop).
> - R2: (reading A) T retires, later rev(T by O/RM) uncounts the retirement and the persona returns; (reading B) any ever-trusted key retires a persona protected by an RM, and the owner cannot undo it.
> - Also H2: O→L; L→P concurrent with rev(O by L2, keep{L,L2}) — P removed because not kept.
> The FIRST-draft rule (revocation removes every key outside keep): A endorses B, C; rev(C by B, keep{A,B}) concurrent with A→D (unaware) — D dies though unrelated.

| Label | Rule set | Property it breaks |
|---|---|---|
| C1 | second draft | P1 (two fixed points) |
| C2 | second draft, rule 6 | P3 (first mover keeps) |
| C3 | second draft | P3 and P4 |
| C4 | second draft | P5 (first graph), P4 (second graph) |
| R1 | second draft, rule 7 | P1 (no fixpoint) |
| R2 | second draft, rule 7 | P8, under both readings |
| B1–B5 (K1–K6) | third draft, `47112945ce` | quoted below this table. |
| H2, FD | second draft, first draft | No safety property states either over-removal. They are fixtures in 0.1, and P11 (liveness against the reference) must also catch both. |

**Third review's counterexamples (against `47112945ce`), verbatim.** Notation: `O` inception key, `T` trusted key, `RM` recovery method, `X→Y` endorse, `rev(X by Y, keep{…})`, `K:n` = key K's statement at seq n.
- **B1, slot-only contexts.** Retroactive poisoning: once a key forks dot `n`, every older context covering `(K,n)` "contains" both forks, re-judging honest statements against evidence their signer never saw. Cycles: a thief with two keys signs `T:5 ctx{X:1}` and `X:1 ctx{T:5}`; a memoised recursion on context loops. Forward references: `T` claims `ctx{L:9}` while honest `L` is at 5. (Breaks P1; fixed by hash-pinned entries.)
- **B2 / K2, "both forks stop counting".** `O:1` inception; `O:2` O→L; `O:3` O→Q; `L:1` rev(Q by L). Later the thief holds L and Q and signs `L:1'`; L removed, `L:1` stops counting, Q valid again (P4). Also `O:1`; `O:2` O→T; `T:1` retire; `T:1'` — the retirement uncounts (P8). (Fixed by Decided 28.)
- **B3 / K1, `keep` re-roots.** `O:1`; `O:2` O→T (trusted); `T:1` T→X (trusted) ctx{O:2}; `T:2` rev(O by T, keep{X}) ctx{O:2,T:1}; `O:3` rev(T by O) ctx{O:2}. Both revocations count; removed = {O,T}; X a root ⇒ valid = {X}: last mover keeps (P3). (Fixed by rule 4: keep spares edges, never roots; expected result ∅.)
- **B4, owner cannot answer.** The owner's device merges `rev(O by T, keep{T})`, is removed in its own context, and an honest write path that judges authority against the merged context refuses to revoke T; the thief keeps with no forgery. (Fixed by the authority-context write path; P10.)
- **B5 / K3, endorsees of an RM-revoked key.** `O:1` (RM committed); `O:2` O→T; `T:1` T→X; `RM:1` rev(T by RM); `RM:2` RM→N; `T:2` T→N ctx{O:2,T:1}; `X:1` rev(N by X) ctx{O:2,T:2}. N removed (P5). (Fixed by rule 7.)
- **B5 / K6, a device removes the recovery commitment.** `T:1` rev(O by T, keep{T}); `T:2` amend(remove RM) signed by T alone; `RM:1` rev(T by RM); `RM:2` RM→N. RM no longer committed, N invalid (P5). (Fixed by rule 6.)
- **B5 / K5, late RM against retirement.** `O:1`; `O:2` O→T; `O:3` amend(+RM) signed by O and T; T stolen; `T:1` retire ctx{O:2}. Counts and is final (P8 second clause, P6). (Accepted by Decided 29: P6/P8 narrowed to an inception RM; the checker must show K5 is *allowed* under the narrowed properties and *rejected* under the full ones.)
- **B6, honest evidence.** Two processes on one key; backup restore rewinding head and graph while the key survives; crash after `advance` before persisting; a counterless passkey used from two devices. (Under Decided 28 these are alerts; the head-with-key design and counterless recovery statements remove the common causes.)

## Plan decisions

The spec leaves these to the builder. Reviewers may challenge them; workers do not change them.

- **One rule engine, written once.** 0.1 writes it in `commonTest`, generic over key and hash types. 2.1 moves the file to `commonMain` unchanged as `internal`, and the checker then runs against the shipped copy. The engine also owns `authorityContext`, the honest write path's "largest context in which I still have authority". The checker's honest generator and the real write path (2.3) both call it, so they cannot drift apart.
- **The P11 reference is independent by construction.** Task 0.0 writes it from the spec's prose alone, in parallel with 0.1, by a worker briefed not to open `PersonaRules.kt`.
- **`:kuilt-identity` takes an `api` dependency on `:kuilt-crdt`** (1.1), for `ReplicaId` and `Dot` in public statement types (Decided 27). The edge is legal: per AGENTS.md's module table, `:kuilt-crdt` depends only on kotlinx-serialization and `:kuilt-math`, so no cycle forms and nothing points back into `:kuilt-core`. The graph is **not** a `Causal<DotFun<…>>` (Decided 27, as revised), so the edge buys only those two types and phase 2's vocabulary. The same PR edits these three, then reruns `python3 .github/scripts/llms-txt.py`:
  - `:kuilt-identity`'s AGENTS.md row: add `:kuilt-crdt`, as `api`, with the reason.
  - `kuilt-identity/module.md`'s dependency paragraph.
  - The `"kuilt-identity"` branch of `moduleDescription()`, only if it names dependencies. Today it does not.
- **Hashing is synchronous.** `internal object Sha256 { fun digest(bytes: ByteArray): ByteArray }` wraps kotlincrypto's `SHA256`, so `StatementHash.of`, `Commitment.of` and `PersonaId.of` are plain functions on every target, wasmJs included (spec § Statements).
- **A key's replica is its `did:key` string:** `ReplicaId(key.value)`.
- **Layout encoding:**
  - A dot is the signer's 33-byte point and an 8-byte big-endian `seq`.
  - A context entry is a 33-byte point, an 8-byte `seq` and a 32-byte hash. Entries are sorted by point bytes, with no duplicates.
  - `prev` is 32 bytes, or empty at `seq` 1.
  - A recovery-signed statement carries a one-byte causal tag (`0x02`) and a context. A device-signed one carries `0x01`, the dot, `prev` and the context.
- **No statement type exposes a single `dot` or `persona` at its root.** The phase-3 link statement has two of each, so freezing them on `PersonaStatement` now would break it. The root type exposes `hash`, `layout`, `signatures` and `wire`. A sub-interface `PersonaScopedStatement` adds `persona: PersonaId` and `causal: CausalFields`, with `CausalFields` sealed: `Device(dot, prev, context)` and `Recovery(context)`.
- **The witness grace window is per persona, through the inception's reserved field.** It is not verifier-side config. The engine reads `Inception.graceWindowMillis: Long?`, which is always `null` in v1 (the field must be empty), and rule 8 with no grace window has no witnesses to apply to in phase 1.
- **Signer lists (spec § Statements):**
  - The proposer comes first.
  - A statement whose proposer signature is missing or invalid is dropped whole, and is never evidence.
  - An invalid co-signature is discarded on its own.
  - The stored form keeps one signature per signer: the smallest bytes.
  - `merge` unions the signer lists of statements with one layout hash.
- **The graph is a grow-only map keyed by layout hash.** Evidence (forks) sits beside it. The held set has a fixed per-persona bound, `PersonaGraph.MAX_HELD = 256`. Past it, the newest-arrived held statement is dropped. A held statement is never recursed into.
- **The chain head lives in the key store, with the key, in one write.** `PersonaDeviceKey.signNext(compose)` does five things under the key's lock:
  1. Reads its stored last statement.
  2. Calls `compose(seq, prev)` for the layout.
  3. Signs it.
  4. Writes the key record with the new last statement as **one** write.
  5. Returns the result.

  A restore rewinds key and head together. Each store takes a cross-process lock where its platform has one: a JVM `FileChannel.lock`, macOS `flock`, wasmJs `navigator.locks`. Where it has none (iOS Keychain, Android), it says so in KDoc. A fork that escapes the lock is an alert under Decided 28, not a loss.
- **Orphan handles are marked pending, never deleted on absence** (spec § Storage). On `open`, a handle whose stored last statement names a persona this store knows is re-bound. Any other unmapped handle is `pending`. Pending handles are reclaimed only by an explicit `PersonaStore.reclaimPending(handle)` the app calls after its own check.
- **Expected refusals are results, not throws:** `PersonaWrite.Refused(reason)`.
- **`Grant.decode` reads v1 and v2; `issue` writes v2 only**, so a device that upgrades keeps the passes it stored.
- **`Challenge` and `AdmissionProof` v2 land beside v1 in `:kuilt-identity` (5.1).** v1 is removed only in 5.2, together with session's switch, so no PR leaves whole-project `jvmTest` red.
- **`PersonaCache` mirrors `RevocationList`:** `PersonaCache.inMemory(bound)` and `PersonaCache.open(store, bound)`.
- **The acting-as choice is a sealed `ActAs`** (`Device`, `Persona`, and `Ephemeral` from 8.1). Its exact placement is 6.1's design wall.
- **Under `ActAs.Ephemeral` no device id is sent, and the provider is not called.**
- **Persona statements are tagged `kuilt/persona*`, v1.** They use the existing `Layout` header and `u16` framing. The signer list is a trailing framed list.

## Global Constraints

- Gate `G`: `JAVA_HOME=$HOME/.sdkman/candidates/java/25.0.2-tem ./gradlew jvmTest macosArm64Test rootGuards --no-watch-fs`. Add `checkKotlinAbi` when a task touches `:kuilt-nw`, `:kuilt-otel-logging` or `:kuilt-warp-runtime`.
- Session wire tasks (5.2–5.5, 6.1–6.3, 7.2, 8.1, 8.2) also add `:examples:test :kuilt-cluster:jvmTest` to `G`.
- No golden vector before Task 0.2 has merged.
- A statement's hash is SHA-256 of its **layout only**, computed **synchronously** on every target.
- Persona statements carry **no timestamps** (Decided 25). Passes keep `issuedAt` and `notAfter`.
- `PersonaId` is `persona:z` followed by base58btc of the inception's hash.
- A commitment is `SHA-256(key ‖ the inception's 16 random bytes)`.
- The inception's reserved field must be empty in v1.
- A key-store label is a **random local handle**, never derived from a `PersonaId`. A handle the map stops naming is never deleted on absence.
- A key's last signed statement is stored **with the key, in one write, before** the statement leaves the device.
- An ephemeral persona is never written to any store (Decided 18).
- The persona choice is **required** wherever a room is made or joined, never defaulted.
- **Wire PRs form one chain**, so no two `ProtocolVersion` bumps can merge as the same number: 5.2 → 5.3 → 5.5 → 7.2 → 6.3 (if its fabric change touches a frame). Each one moves `ProtocolVersion.CURRENT`, `MIN_SUPPORTED` and `MAX_SUPPORTED` up by one over its predecessor. They are 9 today.
- Every PR that changes public API runs `./gradlew updateKotlinAbi`, commits the dumps, and says in its body which change they record.
- Every public primitive, in the same PR, gets:
  - KDoc with an `@sample` from `src/commonSamples`;
  - a row in `.claude/skills/kuilt-primitives/reference/session/<section>.md` (after 9.0);
  - a symptom→primitive entry in `docs/agent-cookbook/session.md` that quotes a compiled snippet (`<!-- verbatim from … -->`);
  - its row in `docs/agent-cookbook.md`.

  Then run `python3 .github/scripts/llms-txt.py` and `./gradlew verifyDocCitations verifySampleLinks verifySkillReferences verifySkillBodyBudget`.
- Session-only statements (`Challenge`, `AdmissionProof` and their v2 forms) stay `public` under `@IdentityInternalApi`.
- These guards apply throughout:
  - `explicitApi()`;
  - no `!!`;
  - no bare `runCatching` in suspend code;
  - no production dispatcher in tests;
  - test names without a `test` prefix;
  - multi-assert tests use `assertAll()`;
  - locks are real primitives, never `limitedParallelism(1)`.
- A seeded generator sorts any set or map it walks before drawing from it. Property suites run on JVM, `macosArm64` and wasmJs.
- PR body: `Part of #3907` plus the sub-issue. Auto-close is off, so close the sub-issue by hand on merge. Claim with a Draft PR first.
- A task marked **Design wall** stops at the step that says so. The worker posts the proposal written into the task (amended as needed) on the Draft PR and the sub-issue, and returns. Implementation resumes on Iain's ruling.

## Review Focus

1. **A hostile presented proof:**
   - its size, near the 64 KiB field cap;
   - a context naming a hash nobody holds;
   - a flood of held statements;
   - junk revocations from a removed key;
   - a statement for another persona.

   The host must refuse in bounded time and memory, never recurse into a held statement, and delete nothing. Tests: 2.1 (`heldSetIsBoundedAndNeverRecursedInto`, `contextNamingAnUnheldHashStaysHeld`, `foreignPersonaStatementIsRefused`), 2.2 (`junkRevocationsDoNotEnterAMinimalProof`), 5.2 (`oversizedProofIsRejected`).
2. **A key valid in persona B presented with persona A's id.** It must be refused. Test: 5.2 (`keyValidOnlyInAnotherPersonaIsRefused`).
3. **A signer list that lies:**
   - the proposer's signature is invalid;
   - a co-signature is invalid;
   - a signer appears twice;
   - two copies arrive with different signatures.

   Tests: 1.1 (`invalidProposerSignatureDropsTheWholeStatement`, `invalidCoSignatureIsDiscardedAlone`), 2.1 (`mergeUnionsSignerListsAndKeepsTheSmallestSignature`).
4. **An honest accident that forks:**
   - two tabs or two processes on one key;
   - a restore from backup;
   - a crash between signing and storing.

   Each must either not fork, or fork and be reported, and never lose a key. Tests: 3.1 (`headAndKeyRestoreTogether`, `failedHeadWriteReturnsNoStatement`), 3.3 and 3.7 (the cross-process lock), 2.3 (`twoProcessesOnOneKeyForkAndTheForkIsReported`).
5. **Two devices of one persona hosting with skewed clocks.** A sibling's pass is honoured inside the five-minute allowance (admission spec Decided 24) and refused past it. Test: 4.3 (`personaPassFromSkewedSiblingHonouredWithinAllowance`).

---

## Dependency table

Each task's **Depends on** line is authoritative. *Freeze* marks a format-freezing task (after 0.2), *wall* a design wall, *PV* a `ProtocolVersion` bump in the chain.

| Task | Depends on | | Task | Depends on |
|---|---|---|---|---|
| 9.0 | — | | 3.9 | 3.2, 3.8, 4.1, 6.1 |
| 0.0 | — | | 3.10 | 3.2 |
| 0.1 | — | | 4.1 freeze | 0.2, 1.1 |
| 0.2 (gate; expect wall) | 0.0, 0.1 | | 4.2 | 4.1 |
| 1.0 | — | | 4.3 | 2.1, 4.2 |
| 1.1 freeze | 0.2, 1.0, 9.0 | | 5.0 wall | 2.2 |
| 1.2 freeze | 1.1 | | 5.1 freeze | 0.2, 1.1 |
| 1.3 freeze, wall | 1.1 | | 6.1 wall | 3.2 |
| 2.1 | 1.2 | | 5.2 PV | 5.0, 5.1, 6.1 |
| 2.2 | 2.1 | | 5.3 PV | 5.2 |
| 2.3 | 2.1, 3.1 | | 5.4 | 5.3, 4.3 |
| 2.4 wall | 2.3 | | 5.5 wall, PV | 5.4 |
| 3.1 | 1.1 | | 6.2 | 6.1, 5.2 |
| 3.2 | 2.3, 3.1 | | 6.3 wall | 6.2, 7.2 if PV |
| 3.3, 3.4, 3.5, 3.7 | 3.1 | | 7.1 freeze | 0.2, 2.2 |
| 3.6 wall | 3.1 | | 7.2 PV | 7.1, 6.1, 5.5 |
| 3.8 | 3.3–3.7 | | 8.1 | 6.1, 2.3, 5.4 |
| | | | 8.2 | 8.1, 3.10, 5.4 |
| | | | 9.1, 9.2, 9.3, 9.4 | see each |

---

## Slice 9 prep

### Task 9.0: Split the skill's session reference into sections

`reference/session.md` holds 4,064 of its 4,096 bytes, so the first persona route would fail `verifySkillBodyBudget`.

**Files:**
- Delete: `.claude/skills/kuilt-primitives/reference/session.md`.
- Create: `.claude/skills/kuilt-primitives/reference/session/<section>.md`, split along the existing headings, plus an `identity.md` holding the identity rows.
- Modify: `.claude/skills/kuilt-primitives/SKILL.md`.

**Depends on:** none.

- [ ] **Step 1:** `./gradlew verifySkillReferences verifySkillBodyBudget`: green before the move.
- [ ] **Step 2:** Move the rows verbatim and point the router at `reference/session/`.
- [ ] **Step 3:** Rerun both, plus `verifyDocCitations`. Expected: green, with every file under 4,096 bytes in `build/verification/verify-skill-body-budget.ok`.
- [ ] **Step 4:** Commit: `docs: split the kuilt-primitives session reference into sections (#3907)`.

---

## Slice 0: the model checker (gates every format-freezing task)

### Task 0.0: An independent honest-run reference for P11

**Brief:** work from the spec's prose only (§ Persona graph rules 1–10 and § *How an honest device writes*). **Do not open `PersonaRules.kt` or any branch of 0.1.** The reference exists so that a rule set that answers "nobody" cannot pass, so it must not share a line of code with the engine.

**Files:**
- Create: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/HonestReference.kt`.
- Test: `HonestReferenceTest.kt`.

**Depends on:** none.

**Interfaces:**
- `internal object HonestReference { fun valid(run: HonestRun): Map<Int, ReferenceRank> }`.
- A `HonestRun` is an ordered list of honest actions: `Incept(key)`, `Endorse(by, key, trusted)`, `Revoke(by, key, keep)`, `Retire(by)`, `RecoverEndorse(rm, key)` and `RecoverRevoke(rm, key)`.
- Each action is applied in order with full knowledge. That is the meaning on honest runs, with no causality needed.

- [ ] **Step 1: Write the tests** from the spec's prose:
  - `firstDeviceAlone`
  - `endorseThenRevokeTheEndorser`, where `keep` spares the endorsed key's edge
  - `revokingAnOrdinaryKeyLeavesTheRest`
  - `recoveryRestoresAfterTotalLoss`
  - `retirementEmptiesEverything`
  - FD and H2 as honest runs, where D and P stay valid
- [ ] **Step 2:** Run `--tests "*HonestReferenceTest*"`. Expected: FAIL.
- [ ] **Step 3:** Implement the reference as a direct simulation: a set of valid keys and an edge set, updated per action.
- [ ] **Step 4:** Run on JVM and `macosArm64`. Expected: PASS. Gate `G`. Commit: `identity: an independent honest-run reference for the persona rules (#3907)`.

### Task 0.1: The persona rule engine, rules 1–10, and the authority context

**Files:**
- Create: `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaRules.kt`.
- Test: `PersonaRulesTest.kt`.

**Depends on:** none.

**Interfaces** (moved to `commonMain` unchanged by 2.1):
- `internal enum class Rank { Trusted, Ordinary }`.
- `internal data class Committed<K>(val key: K, val role: Role)`, with `enum class Role { Recovery, Witness }`.
- `internal data class RuleDot<K>(val replica: K, val seq: Long)`.
- `internal data class Entry<K, H>(val replica: K, val seq: Long, val hash: H)`.
- `internal sealed interface RuleCausal<K, H> { val context: List<Entry<K, H>> }`, with two arms:
  - `Device(dot, prev: H?, context)`
  - `Recovery(context)`
- `internal sealed interface RuleStatement<K, H> { val hash: H; val causal: RuleCausal<K, H>; val proposer: K; val coSigners: Set<K> }`, with these arms:
  - `Inception(hash, first: K, committed: Set<Committed<K>>, graceWindowMillis: Long?)`
  - `Endorse(…, key, rank)`
  - `Revoke(…, key, keep: Set<K>)`
  - `Amend(…, added, removed: Set<Committed<K>>)`
  - `Retire(…)`
  - `Abandon(…, abandoned: H)`
  - `Receipt(hash, witness: K, of: H, seq: Long, time: Long)`, which sits outside the causal order
- `internal data class Fork<K, H>(val key: K, val first: H, val second: H)`: one persona, one dot, two layouts, or a broken `prev`.
- `internal data class Validity<K, H>(val keys: Map<K, Rank>, val retired: Boolean, val counted: Set<H>, val held: Set<H>, val forks: Set<Fork<K, H>>)`.
- `internal object PersonaRules`, with two functions:
  - `fun <K : Comparable<K>, H : Comparable<H>> valid(statements: Collection<RuleStatement<K, H>>): Validity<K, H>`
  - `fun <K, H> authorityContext(statements: Collection<RuleStatement<K, H>>, key: K): List<Entry<K, H>>`: everything held, minus statements whose own context shows `key` revoked, back to `key`'s own last statement.

**How it judges.** A context entry `(r, n, h)` names `r`'s statements 1 to `n`, where `n` must hash to `h`. A statement is held until all of that has arrived, and a held statement is never recursed into. Every rule judges against the context. Sets are walked in a total order.

- [ ] **Step 1: Write the failing tests**, one or more per rule, on hand-built `Int` graphs:
  - **Rule 1:** `inceptionKeyIsTheOnlyRootWithNoRecovery`.
  - **Rule 2:** `ordinaryKeyEndorsementDoesNotCount`.
  - **Rule 3:** `revokedKeyNeverComesBack` (C3, second half).
  - **Rule 4:**
    - `keepSparesTheFirstDevicesOtherEdges`
    - `keepNeverMakesARoot`: a revoked thief's `keep{X}` on a key it endorsed leaves X invalid
    - `edgeSurvivesOnlyIfEveryRevocationKeepsIt`
  - **Rule 5:**
    - `concurrentEndorsementSurvivesUnrelatedRevocation` (FD)
    - `endorsementConcurrentWithItsEndorsersEndorserRevocationSurvives` (H2)
    - `twoRevokedEndorsersMintNothing` (C3, first half)
  - **Rule 6:**
    - `amendmentFallsWhenAContextKeyThatDidNotSignRevokesASigner`
    - `onlyARecoveryMethodRemovesARecoveryCommitment`
    - `deviceRevocationNamingARecoveryMethodDoesNotCount`
  - **Rule 7:**
    - `recoveryRootedKeyIsRevocableOnlyByRecoveryOrRecoveryRooted`
    - `recoveryEndorsedKeyIsNotEveryonesDescendant` (C4)
  - **Rule 8:**
    - `lateRevocationOutsideGraceWindowCountsAgainstNobody`
    - `raceInsideGraceWindowStaysMutual`
    - `witnessesAreNeverCompared`

    These use a test-only inception with `graceWindowMillis` set, since v1 always carries `null`.
  - **Rule 9:**
    - `forkIsReportedAndRemovesNothing`
    - `brokenPrevIsAFork`
    - `eachForkIsJudgedAgainstItsOwnContext`
    - `laterForkNeverEntersAnOlderContext` (the hash pin)
    - `recoverySignedStatementsHaveNoDotAndNeverFork`
  - **Rule 10:** `countedRetirementLeavesNoKeyValid`, `laterRevocationOfRetirerCannotUncountIt`.
  - **Abandon:** `abandonSpendsTheProposersDot`.
  - **Holding:** `heldUntilEveryContextEntryArrives`, `contextNamingAnUnheldHashStaysHeld`.
  - **Authority context:** `authorityContextExcludesWhatRevokedMe`, `revokedOwnerCanStillRevokeTheThief` (the spec's honest-write example).
- [ ] **Step 2:** Run `./gradlew :kuilt-identity:jvmTest --tests "*PersonaRulesTest*"`. Expected: FAIL.
- [ ] **Step 3:** Implement exactly as rules 1–10 read. The recursion is on context, a strict prefix; memoise per context.
- [ ] **Step 4:** Run on JVM and `macosArm64`. Expected: PASS.
- [ ] **Step 5:** Gate `G`. Commit: `identity: the persona rule engine, rules 1–10, test-only (#3907)`.

### Task 0.2: The bounded model checker, properties P1–P11, and its controls

**Design wall, expected.** Stop after Step 5 if any of these happens:
- The candidate fails any property.
- A mutation control reddens nothing.
- A precondition count is zero.
- The pruned bound cannot reach C1 (7 statements, 3 keys) within the time budget.

Post the printed counterexample or the measurement on the Draft PR and #3907, then return. The rules are the spec's to change.

**Brief:** paste the quoted counterexamples above verbatim, the third review's B1–B6 included.

**Files:**
- Create in `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/`:
  - `PersonaModelChecker.kt`: the enumerator, the properties, and a KDoc that writes the pruning down.
  - `RejectedPersonaRules.kt`: `FirstDraftRules` (`02c7eba7a9`), `SecondDraftRules` with its rule 7 (`829219140c`), and `ThirdDraftRules` (`47112945ce`), each lifted into the dot model.
  - `PersonaCounterexamples.kt`.
  - `RuleMutants.kt`.
- Test:
  - `kuilt-identity/src/jvmTest/kotlin/us/tractat/kuilt/identity/PersonaModelCheckerTest.kt`: the full run.
  - `kuilt-identity/src/commonTest/kotlin/us/tractat/kuilt/identity/PersonaModelCheckerSmokeTest.kt`: a small bound, on every target.
- Modify: `kuilt-identity/build.gradle.kts`, for the deep task.

**Depends on:** 0.0, 0.1.

**Interfaces:**
- `internal fun interface RuleSet { fun valid(statements: List<RuleStatement<Int, Int>>): Validity<Int, Int> }`.
- `internal enum class Property { P1, …, P11 }`.
- `internal enum class Feature { KeepNonEmpty, Amendment, RecoveryMethod, Fork, ForwardContext, UnheldContext, Receipt, Abandon, Retirement }`.
- `internal data class ModelBound(val keys: Int, val statements: Int)`.
- `internal class Violation(val property: Property, val graph: List<RuleStatement<Int, Int>>, val detail: String)`, which prints the graph one statement per line.
- `internal class CheckReport(val violations: List<Violation>, val visits: Map<Feature, Long>, val preconditionsMet: Map<Property, Long>)`.
- `internal object PersonaModelChecker { fun check(rules: RuleSet, bound: ModelBound): CheckReport }`.
- `internal val DEFAULT_BOUND` and `internal val SMOKE_BOUND`.

**Enumeration.** Honest keys write only through `PersonaRules.authorityContext`, with consecutive `seq` and a correct `prev`. Adversary keys (`T` and anything `T` endorsed) may fork, skip a `seq`, break `prev`, or pin any context to statements that exist.

The pruning must be **written down** in the checker's KDoc and justified per cut, for example:
- symmetry by renaming keys in order of first use;
- adversary statements only extend owner prefixes;
- one representative per isomorphic context.

A receipt generator emits witness receipts in every relative order to revocations, so P7 is not vacuous.

**Properties.** As the spec words them:
- **P1** checks through the real merge path and arrival order, and by uniqueness of the result. It never permutes an input the engine sorts.
- **P9** is reworded: a fork never changes another key's verdict by being a fork, and every fork is reported.
- **P10:** the owner can answer.
- **P11:** honest runs equal `HonestReference`.

- [ ] **Step 1: Write the failing tests.**
  - `candidateRulesSatisfyEveryPropertyWithinTheBound`: no violations, with the violations' `toString` as the failure message.
  - `everyFeatureIsVisited`: `visits[f] > 0` for every `Feature`, with the counts printed.
  - `everyPropertysPreconditionIsMet`: `preconditionsMet[p] > 0` for every `Property`. For example, P5 needs an inception RM that revoked `T` and endorsed `N`.
  - `boundCoversEveryCounterexample`: C1 fits, at 7 statements and 3 keys.
  - **Positive control**, one test per property-backed row of the counterexample table: `secondDraftFailsC1OnP1`, `…C2OnP3`, `…C3OnP3`, `…C3OnP4`, `…C4OnP5`, `…C4SecondGraphOnP4`, `…R1OnP1`, `…R2ReadingAOnP8`, `…R2ReadingBOnP8`, and one per supplied B row against `ThirdDraftRules`. Each test asserts both of these:
    - the fixed graph breaks the named property under the rejected rules and satisfies it under the candidate;
    - `check(rejected, DEFAULT_BOUND)` reports at least one violation of that property.
  - `firstDraftAndSecondDraftFailP11OnFDAndH2`: the over-removals are caught by liveness.
  - **Mutation controls**, one per rule: `mutatingRule<N>RedsSomeProperty` for N = 1…10. Each runs the candidate with that rule disabled or weakened through `RuleMutants` and asserts at least one violation, naming the property it reddened.
- [ ] **Step 2:** Run `./gradlew :kuilt-identity:jvmTest --tests "*PersonaModelChecker*"`. Expected: FAIL.
- [ ] **Step 3:** Implement the enumerator, the pruning, the receipt generator, the eleven properties, the counters and the mutants.
- [ ] **Step 4:** Measure the reachable bound and the wall time. `DEFAULT_BOUND` must cover C1 and run in under 120 s in `jvmTest`. `SMOKE_BOUND` must run in under 10 s on wasmJs.
- [ ] **Step 5:** Run it. Expected: PASS. **Otherwise, this is the design wall: stop here.**
- [ ] **Step 6:** Register `:kuilt-identity:personaModelCheckDeep`. It exists only under `-Ppersona.modelcheck.deep=true` and is never a self-skipping `@Test`. Run it once and record the bound, the wall time and the visit counts in the PR body.
- [ ] **Step 7:** Run the smoke test on `macosArm64` and wasmJs. Gate `G`. Commit: `identity: model-check the persona rules, with review counterexamples and per-rule mutants (#3907)`.

---

## Slice 1: statements

### Task 1.0: Synchronous SHA-256 for `:kuilt-identity`

`KeyScheme` has no digest, and WebCrypto's digests are promises, so hashing a statement on wasmJs would leave virtual time.

**Files:**
- Modify: `kuilt-identity/build.gradle.kts`: add `implementation(libs.kotlincrypto.hash.sha2)`.
- Create: `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/Sha256.kt`.
- Test: `Sha256Test.kt`, `kuilt-identity/src/jvmTest/kotlin/us/tractat/kuilt/identity/Sha256CrossCheckTest.kt`.

**Depends on:** none (it freezes no format).

**Interfaces:** `internal object Sha256 { fun digest(bytes: ByteArray): ByteArray }`.

- [ ] **Step 1: Write the failing tests.**
  - `nistVectors`: `""`, `"abc"`, and the 448-bit and one-million-`a` messages.
  - `digestIsNotSuspend`: it is called from a non-suspend function in `commonTest`.
  - In `jvmTest`, `matchesCryptographyKotlinOnRandomInputs`: a seeded set of 200 random lengths.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement as a one-line wrapper.
- [ ] **Step 4:** Run on JVM, `macosArm64` and wasmJs. Expected: PASS. Gate `G`. Commit: `identity: synchronous SHA-256 on every target (#3907)`.

### Task 1.1: The statement envelope, `PersonaId`, the inception, and the `:kuilt-crdt` edge

**Files:**
- Modify:
  - `kuilt-identity/build.gradle.kts`: `api(project(":kuilt-crdt"))`
  - `AGENTS.md`: the `:kuilt-identity` row
  - `kuilt-identity/module.md`
  - `llms.txt`: regenerated
- Create in `…/identity/`:
  - `PersonaId.kt`
  - `StatementHash.kt`
  - `StatementSignature.kt` (with `SignatureKind` and `StatementSigner`)
  - `PersonaSealingKey.kt`
  - `Commitment.kt`
  - `DeviceRank.kt`
  - `CausalFields.kt` (`ContextEntry`)
  - `PersonaStatement.kt`: the root type, `PersonaScopedStatement`, and the inception arm
  - `PersonaStatementCodec.kt`
- Test: `PersonaIdTest.kt`, `PersonaInceptionTest.kt`, `SignerListTest.kt`.
- Modify: `IdentitySamples.kt`, the skill and the cookbook (see the constraints), `kuilt-identity/api/*`.

**Depends on:** 0.2, 1.0, 9.0.

**Interfaces:**
- `public class StatementHash(bytes: ByteArray)`: 32 bytes. `companion { internal fun of(layout: ByteArray): StatementHash }`, synchronous.
- `public class PersonaId private constructor(public val value: String)`. `companion { public fun parse(value: String): PersonaId?; internal fun of(inception: StatementHash): PersonaId }`.
- `public val DidKey.replica: ReplicaId`.
- `public enum class DeviceRank { Trusted, Ordinary }`.
- `public class PersonaSealingKey(compressedPoint: ByteArray)`.
- `public class Commitment(bytes: ByteArray)`. `companion { public fun of(key: DidKey, salt: ByteArray): Commitment }`.
- `public class ContextEntry(public val replica: ReplicaId, public val seq: Long, public val hash: StatementHash)`.
- `public sealed interface CausalFields { public val context: List<ContextEntry> }`, with two arms:
  - `public class Device(public val dot: Dot, public val prev: StatementHash?, …)`
  - `public class Recovery(…)`
- `public enum class SignatureKind { P256, WebAuthn }`.
- `public class StatementSignature(public val signer: DidKey, public val kind: SignatureKind, value: ByteArray)`.
- `public interface StatementSigner { public val key: DidKey; public suspend fun sign(layout: ByteArray): StatementSignature }`, and `public fun DeviceKey.asStatementSigner(): StatementSigner`.
- `public sealed interface PersonaStatement { val hash: StatementHash; val layout: ByteArray; val proposer: DidKey; val signatures: List<StatementSignature>; val wire: ByteArray }`. `companion { public fun decode(wire: ByteArray): PersonaStatement? }`.
- `public sealed interface PersonaScopedStatement : PersonaStatement { val persona: PersonaId; val causal: CausalFields }`.
- `public class Inception : PersonaScopedStatement`, holding `firstKey`, `firstSealingKey`, `recoveryCommitments`, `witnessCommitments` and `salt` (16 bytes). Its causal fields are `Device(dot = (firstKey.replica, 1), prev = null, context = [])`. The reserved field must be empty. The `persona` of an inception is its own id.
- `public suspend fun PersonaStatement.verifiedSigners(scheme: KeyScheme): Set<DidKey>`. It returns an empty set when the proposer's signature fails.

- [ ] **Step 1: Write the failing tests.**
  - `personaIdIsPrefixPlusBase58OfLayoutHash`: a golden vector with `GENERATOR_KEY`, `PLACEHOLDER_SIGNATURE`, the salt `countingBytes(0, 16)` and empty commitments. Write its layout hex, hash hex and id out by hand.
  - `idIgnoresSignatures`.
  - `inceptionRoundTripsAndRefusesEveryTamperedField`.
  - `reservedFieldMustBeEmpty`.
  - `contextEntriesEncodeSortedWithHashes`: golden hex.
  - `decodeRefusesUnsortedOrDuplicateContextEntries`.
  - `recoveryCausalCarriesContextOnly`.
  - `parseRefusesWrongPrefixAndBadBase58AndWrongLength`.
  - `commitmentIsSha256OfKeyThenSalt`: golden hex.
  - In `SignerListTest`:
    - `proposerIsFirst`
    - `invalidProposerSignatureDropsTheWholeStatement`
    - `invalidCoSignatureIsDiscardedAlone`
    - `duplicateSignerCountsOnce`
- [ ] **Step 2:** Run the three classes. Expected: FAIL.
- [ ] **Step 3:** Add the `:kuilt-crdt` edge, the AGENTS.md row, the `module.md` paragraph and `llms.txt`, then implement.
- [ ] **Step 4:** Run on JVM and `macosArm64`. Expected: PASS.
- [ ] **Step 5:** Run `updateKotlinAbi`, add an `@sample` that mints an inception, and add the skill row and cookbook entry for `PersonaId`. Run `G`, then `verifyModuleTable` and `llms-txt.py --check`. Commit: `identity: persona statements, PersonaId and the inception, on :kuilt-crdt dots (#3907)`.

### Task 1.2: Endorsement, revocation, amendment, retirement and abandoned statements

**Files:**
- Modify: `PersonaStatement.kt` (five arms).
- Test: `PersonaStatementsTest.kt`.

**Depends on:** 1.1.

**Interfaces:**
- The arms, all `PersonaScopedStatement` and in the spec table's field order:
  - `Endorsement(key, sealingKey, rank)`
  - `Revocation(key, keep: List<DidKey>)`
  - `Amendment(added, removed: List<Commitment>)`, with one role byte per commitment
  - `Retirement`
  - `Abandoned(abandoned: StatementHash)`
- Internal builders take `causal: CausalFields` and `signers: List<StatementSigner>`, with the proposer first.

- [ ] **Step 1: Write the failing tests.**
  - A golden vector per arm, with tags `kuilt/persona-endorse`, `-revoke`, `-amend`, `-retire` and `-abandon`, all v1. Include one recovery-signed revocation, which carries a context and no dot.
  - `prevIsEmptyExactlyAtSeqOne`.
  - `deviceContextMustNameTheProposersPreviousSeq`.
  - `abandonedMustBeProposedByTheAbandonedLayoutsProposer`: checked when both statements are present; the decode alone cannot check it.
  - `unknownRankByteIsRefused`.
  - `coSignerTakesNoDot`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run on JVM and `macosArm64`. Expected: PASS. Run `updateKotlinAbi` and `G`. Commit: `identity: endorsement, revocation, amendment, retirement and abandoned statements (#3907)`.

### Task 1.3: The WebAuthn signature kind

**Design wall.** The proposal to post, from the third review:
- Check `type == "webauthn.get"`.
- The challenge is the unpadded base64url of the layout's hash.
- Require the user-presence flag.
- Ignore `origin`: offline, no verifier knows an app's origin.
- Bind `rpIdHash` only if the commitment covers the rpId. Today it does not, so it is not bound.
- Accept ES256 only.

**Files:**
- Create: `WebAuthnSignature.kt`.
- Modify: `PersonaStatementCodec.kt`, `StatementSignature.kt`.
- Test: `WebAuthnSignatureTest.kt`.

**Depends on:** 1.1.

**Interfaces:** `public class WebAuthnSignature(authenticatorData: ByteArray, clientDataJson: ByteArray, signature: ByteArray)`, where the signature is DER; `internal fun verify(signer: DidKey, layoutHash: StatementHash, scheme: KeyScheme)`, which is suspend because ECDSA is.

- [ ] **Step 1:** Post the proposal. Stop.
- [ ] **Step 2 (after the ruling): Write the failing tests.**
  - `assertionOverLayoutHashVerifies`: a software P-256 fixture, DER-encoded.
  - `challengeForAnotherLayoutFails`.
  - `paddedChallengeIsRefused`.
  - `wrongTypeIsRefused`.
  - `missingUserPresenceIsRefused`.
  - `foreignOriginIsAccepted`.
  - `nonEs256IsRefused`.
  - `truncatedAuthenticatorDataIsRefused`.
- [ ] **Step 3:** Run. Expected: FAIL.
- [ ] **Step 4:** Implement it, and make `verifiedSigners` dispatch on kind.
- [ ] **Step 5:** Run on JVM and `macosArm64`. Expected: PASS. Run `updateKotlinAbi` and `G`. Commit: `identity: the WebAuthn statement signature (#3907)`.

---

## Slice 2: the persona graph

### Task 2.1: `PersonaGraph`: the shipped engine, merge, forks and the held bound

**Files:**
- Move: `PersonaRules.kt` from `commonTest` to `commonMain` (`git mv`, no edits).
- Create: `PersonaGraph.kt`, `PersonaFork.kt`.
- Test: `PersonaGraphTest.kt`, `PersonaGraphPropertyTest.kt`.

**Depends on:** 1.2.

**Interfaces:**
- `public class PersonaFork(public val key: DidKey, public val first: PersonaScopedStatement, public val second: PersonaScopedStatement)`.
- `public class PersonaGraph`, with these members:
  - `public val persona: PersonaId`
  - `public val statements: List<PersonaStatement>`, in hash order
  - `public val held: List<PersonaStatement>`
  - `public val forks: List<PersonaFork>`
  - `public val validKeys: Map<DidKey, DeviceRank>`
  - `public val isRetired: Boolean`
  - `public fun isValid(key: DidKey): Boolean`
  - `public fun lastOf(key: DidKey): PersonaScopedStatement?`
  - `public fun authorityContext(key: DidKey): List<ContextEntry>`
  - `public companion object { public const val MAX_HELD: Int = 256; public suspend fun of(inception: PersonaStatement.Inception, scheme: KeyScheme): PersonaGraph? }`
- `public suspend fun PersonaGraph.merge(incoming: Collection<PersonaStatement>, scheme: KeyScheme): PersonaMerge`.
- `public class PersonaMerge(public val graph: PersonaGraph, public val added: List<PersonaStatement>, public val refused: List<PersonaStatement>, public val newForks: List<PersonaFork>)`.
- `public fun PersonaMerge.endorsementsNotBy(own: Set<DidKey>): List<PersonaStatement.Endorsement>`. Decided 4: new devices and new forks are both reported.

- [ ] **Step 1: Write the failing tests.**
  - In `PersonaGraphTest`:
    - `heldUntilEveryContextEntryArrives`
    - `contextNamingAnUnheldHashStaysHeld`
    - `heldSetIsBoundedAndNeverRecursedInto`: `MAX_HELD + 50` held statements leave exactly `MAX_HELD` held, and evaluation touches none of them.
    - `foreignPersonaStatementIsRefused`
    - `mergeUnionsSignerListsAndKeepsTheSmallestSignature`
    - `mergeIsIdempotentAndArrivalOrderFree`
    - `forkIsKeptReportedAndRemovesNothing`
    - `newEndorsementByAnotherDeviceIsReported`
    - `destroyedPersonaHasNoValidKeysAndSaysSo`
  - In `PersonaGraphPropertyTest` (seeded and sorted, beyond the checker's bound):
    - `validDependsOnlyOnTheSetThroughMerge` (P1)
    - `removalSticksUnderMerge` (P4)
    - `forksChangeNoOtherKeysVerdict` (P9)
    - `honestRunsMatchTheReference` (P11, against `HonestReference` from 0.0)
- [ ] **Step 2:** Repoint `PersonaModelChecker` at the moved engine and rerun `--tests "*PersonaModelChecker*"`. Expected: the controls are unchanged.
- [ ] **Step 3:** Run the new tests. Expected: FAIL.
- [ ] **Step 4:** Implement it over `PersonaRules`, with `K = DidKey` ordered by replica and `H = StatementHash` ordered by unsigned bytes. Statements are stored in a grow-only `Map<StatementHash, PersonaStatement>`. A commitment is revealed by `Commitment.of(signer, inception.salt)`. No receipts decode in phase 1.
- [ ] **Step 5:** Run on JVM, `macosArm64` and `:kuilt-identity:wasmJsTest --tests "*PersonaGraph*"`. Expected: PASS on all three.
- [ ] **Step 6:** Run `updateKotlinAbi`. Add the skill row and a cookbook entry: "which of my devices still count?" routes to `PersonaGraph.validKeys`. Run `G`. Commit: `identity: PersonaGraph over the model-checked rules (#3907)`.

### Task 2.2: The minimal proof and prioritised news

**Files:**
- Create: `PersonaProof.kt`.
- Test: `PersonaProofTest.kt`.

**Depends on:** 2.1.

**Interfaces:**
- `public class PersonaProof(public val statements: List<PersonaStatement>)`. Its `public val wireSize: Int`.
- `public fun PersonaGraph.proofFor(key: DidKey, hostHasSeen: Set<DidKey>, budgetBytes: Int): PersonaProof`. It holds:
  - the inception;
  - `key`'s endorsement paths, closed under contexts;
  - the revocations and retirement that touch a key in `hostHasSeen` or on `key`'s paths;
  - any forks by those keys;
  - then news, filling the budget in priority order: retirement first, then revocations of trusted keys, then the rest.

  It never includes "every revocation" (spec § Size).

- [ ] **Step 1: Write the failing tests.**
  - `proofForAValidKeyKeepsItValid`: for every valid `k`, the graph built from `proofFor(k, …)` alone has `k` valid.
  - `junkRevocationsDoNotEnterAMinimalProof`: a removed key that signed 1,000 revocations of junk keys it once endorsed adds nothing beyond the budget.
  - `retirementIsAlwaysFirstNews`.
  - `proofStaysWithinTheBudgetOrSaysItCannot`: if the proof alone exceeds the budget, the result reports it rather than truncating a path.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run on JVM and `macosArm64`. Expected: PASS. Run `updateKotlinAbi` and `G`. Commit: `identity: the minimal persona proof and prioritised news (#3907)`.

### Task 2.3: Writing to a persona: incept, endorse, revoke, retire

**Files:**
- Create: `PersonaWrites.kt`.
- Test: `PersonaWritesTest.kt`.

**Depends on:** 2.1, 3.1 (for `PersonaDeviceKey.signNext`).

**Interfaces:**
- `public fun interface RecoveryKeySource { public suspend fun keyFor(salt: ByteArray): DidKey }`.
- `public sealed interface PersonaWrite<out S> { public class Written<S>(public val statement: S); public class Refused(public val reason: String) }`.
- `public suspend fun incept(first: PersonaDeviceKey, recovery: List<RecoveryKeySource>, witnesses: List<DidKey>, random: Random): PersonaGraph`.
- `public suspend fun PersonaGraph.endorse(by: PersonaDeviceKey, key: DidKey, sealingKey: PersonaSealingKey, rank: DeviceRank): PersonaWrite<PersonaStatement.Endorsement>`, and the same shape for `revoke(by, key, keep)` and `retire(by)`.
- `public suspend fun PersonaGraph.endorseAsRecovery(by: StatementSigner, …)`, and the same for revoke and retire. These are recovery-signed: a context only, no dot, so no counter is needed.

**How a device-signed write works.** It calls `by.signNext { seq, prev -> layout with authorityContext(by.id) }` (see § Plan decisions), and refuses when the row's signer requirement is not met in the authority context.

- [ ] **Step 1: Write the failing tests.**
  - `inceptThenEndorseMakesTwoValidKeys`.
  - `ordinaryKeyCannotEndorse`.
  - `revokedKeyCannotWrite`.
  - `revokeWithKeepReplacesTheFirstDevice`.
  - `revokedOwnerSignsFromItsAuthorityContextAndRevokesTheThief` (P10 end to end).
  - `retireByKeyIsRefusedWhenAnInceptionRecoveryMethodExists`.
  - `recoverySignedRetireCounts`.
  - `twoDevicesViaFixtureConvergeWhateverTheMergeOrder`.
  - `writesCarryNoTimestamp`.
  - `twoProcessesOnOneKeyForkAndTheForkIsReported`. Two store instances share one backing **without** a cross-process lock, which is the case Decided 28 accepts. Both write, the merge reports a `PersonaFork`, and both keys stay valid.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it on the 1.2 builders.
- [ ] **Step 4:** Run on JVM and `macosArm64`. Expected: PASS. Run `updateKotlinAbi`, add the `@sample`, the skill rows and the cookbook entry, then `G`. Commit: `identity: incept, endorse, revoke and retire a persona (#3907)`.

### Task 2.4: Amendments signed by every valid key, and abandoning one

**Design wall.** The proposal to post, from the third review: `PersonaGraph.proposeAmendment(by, added, removed): PendingAmendment` spends the proposer's dot through `signNext` at proposal time. Its members:
- `layout`
- `required: Set<DidKey>`
- `suspend fun coSign(by: PersonaDeviceKey)`, which does not advance the co-signer's chain
- `fun addSignature(signature)`

The pending amendment is publishable at any point; signatures union on merge (§ Plan decisions). A proposer that gives up signs an `Abandoned` statement naming the layout hash, which spends its dot publicly, so the dot is never reused.

**Files:**
- Create: `PendingAmendment.kt`.
- Test: `PendingAmendmentTest.kt`.

**Depends on:** 2.3.

- [ ] **Step 1:** Post the proposal. Stop.
- [ ] **Step 2 (after the ruling): Write the failing tests.**
  - `amendmentMissingOneValidSignerDoesNotCount`.
  - `signaturesArrivingAtTwoDevicesUnionToACountedAmendment`.
  - `recoverySignerAloneSuffices`.
  - `removingARecoveryCommitmentNeedsARecoveryMethod`.
  - `amendmentFallsWhenAContextKeyRevokesASigner`.
  - `coSigningNeverAdvancesTheCoSignersChain`.
  - `abandonedSpendsTheDotAndTheNextWriteTakesTheNextSeq`.
- [ ] **Step 3:** Run. Expected: FAIL.
- [ ] **Step 4:** Implement it.
- [ ] **Step 5:** Run on JVM and `macosArm64`. Expected: PASS. Run `updateKotlinAbi`, add the skill row and cookbook entry, then `G`. Commit: `identity: amendments signed by every valid key, and abandoning one (#3907)`.

---

## Slice 3: storage

### Task 3.1: `PersonaKeyStore` with the chain head beside each key, its suite, and the in-memory store

**Files:**
- Create: `…/identity/PersonaKeyStore.kt`, `InMemoryPersonaKeyStore.kt`.
- Create: `kuilt-conformance/src/commonMain/kotlin/us/tractat/kuilt/conformance/PersonaKeyStoreConformanceSuite.kt`.
- Test: `InMemoryPersonaKeyStoreConformanceTest.kt`.
- Modify: `kuilt-identity-test/…/FakeKeyScheme.kt`, to add a fake persona key store.

**Depends on:** 1.1.

**Interfaces:**
- `public class PersonaKeyHandle(public val value: String)`: 32 lowercase hex characters from 16 random bytes.
- `public class SignedNext(public val layout: ByteArray, public val signature: StatementSignature)`.
- `public interface PersonaDeviceKey : DeviceKey`, with these members:
  - `public val handle: PersonaKeyHandle`
  - `public val sealingKey: PersonaSealingKey`
  - `public suspend fun lastSigned(): ByteArray?`: the wire form of the last statement this key proposed.
  - `public suspend fun signNext(compose: suspend (seq: Long, prev: StatementHash?) -> ByteArray, wire: (ByteArray, StatementSignature) -> ByteArray): SignedNext`. Under the key's lock, it composes, signs, and stores the new `wire` as `lastSigned` in the **same write** as the key record, then returns.
- `public interface PersonaKeyStore`, with these members:
  - `newPersonaKey(): PersonaDeviceKey`
  - `personaKey(handle): PersonaDeviceKey?`
  - `personaKeyHandles(): List<PersonaKeyHandle>`
  - `forgetPersonaKey(handle)`
- `public abstract class PersonaKeyStoreConformanceSuite`. Its fixture offers `newStore()`, `reopen()`, `snapshot()` and `restore(snapshot)` (a backup), and `failNextWrite()`.

- [ ] **Step 1: Write the suite's properties.**
  - `newKeyHasAFreshRandomHandle`.
  - `keyReadsBackAfterReopenAndSignsForTheSameName`.
  - `sealingKeyIsDistinctFromTheSigningKey`.
  - `forgettingOneHandleLeavesTheOthers`.
  - `signNextTakesConsecutiveSeqAndChainsPrev`.
  - `headAndKeyRestoreTogether`: snapshot, sign twice, restore; `lastSigned` equals the snapshot's head, and the next `signNext` composes at the snapshot's `seq + 1`.
  - `failedHeadWriteReturnsNoStatement`: `failNextWrite()` makes `signNext` throw, and `lastSigned` is unchanged.
  - `concurrentSignNextInOneProcessNeverSharesASeq`.
  - `deviceKeyIsUntouchedByPersonaKeys`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement the interface, `InMemoryPersonaKeyStore` (an atomicfu `reentrantLock` per key, with the suspend sign kept outside the locked section through a per-key in-flight gate), and the fake.
- [ ] **Step 4:** Run on JVM and `macosArm64`. Expected: PASS. Run `updateKotlinAbi` for `:kuilt-identity` and `:kuilt-conformance`, add the skill row, then `G`. Commit: `identity: per-persona keys with their chain head, and their suite (#3907)`.

### Task 3.2: `PersonaStore`: this device's personas, handles and graphs

**Files:**
- Create: `PersonaStore.kt`, `PersonaStoreLayout.kt`.
- Test: `PersonaStoreTest.kt`.

**Depends on:** 2.3, 3.1.

**Interfaces:**
- `public class StoredPersona(public val id: PersonaId, public val key: PersonaDeviceKey, public val generation: Int)`.
- `public class PersonaStore`, with these members:
  - `companion { public suspend fun open(store: DurableStore, keys: PersonaKeyStore, scheme: KeyScheme): PersonaStore }`
  - `mint(random): StoredPersona`
  - `personas(): List<StoredPersona>`
  - `graph(persona): PersonaGraph?`
  - `merge(persona, statements): PersonaMerge`
  - `adopt(key, graph): StoredPersona?`
  - `pending(): List<PersonaKeyHandle>`
  - `reclaimPending(handle)`

- [ ] **Step 1: Write the failing tests.**
  - `mintedPersonaSurvivesReopen`.
  - `twoMintsAreTwoPersonasWithDistinctHandles`.
  - `handleIsNotDerivedFromThePersonaId`.
  - `mergeIsKeptAndReadBack`.
  - `adoptAfterRevocationIsTheNextGeneration`.
  - `unmappedHandleWithAHeadIsReBoundFromIt`: the iOS-reinstall case. The Keychain kept the key and its head, and the files are gone.
  - `unmappedHandleWithoutAHeadIsPendingNotDeleted`.
  - `degradedListingNeverDeletesAKey`: a `DurableStore` fake whose listing omits an entry.
  - `reclaimPendingIsTheOnlyDelete`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement. Write the key, then the inception through `signNext`, then the mapping.
- [ ] **Step 4:** Run on JVM and `macosArm64`. Expected: PASS. Run `updateKotlinAbi`, add the `@sample` and a cookbook entry ("an identity with no sign-up" routes to `PersonaStore.mint`), then `G`. Commit: `identity: PersonaStore, a device's personas and their graphs (#3907)`.

### Task 3.3: The JVM file store keeps persona keys and heads

**Files:**
- Modify: `kuilt-identity/src/jvmMain/…/FileDeviceKeyStore.kt`.
- Test: `kuilt-identity/src/jvmTest/…/FilePersonaKeyStoreConformanceTest.kt`.

**Depends on:** 3.1.

- [ ] **Step 1:** Subclass the suite over a temp directory. Add these tests:
  - `personaKeyFileIsSelfTestedOnRead`.
  - `twoStoresOnOneDirectorySerialiseSignNext`: a `FileChannel.lock` on the per-handle file; a real-thread test marked `// ALLOW-realDispatcher: <reason>`.
- [ ] **Step 2:** Run `:kuilt-identity:jvmTest --tests "*FilePersonaKeyStore*"`. Expected: FAIL.
- [ ] **Step 3:** Implement one JWK file per handle, holding the signing half, the sealing half and `lastSigned`, written atomically (temp file and rename) as one write. The KDoc says a copied key file is a second replica, so its statements fork and raise an alert (Decided 28).
- [ ] **Step 4:** Run it. Expected: PASS. Run `updateKotlinAbi` and `G`. Commit: `identity: the JVM file store keeps persona keys and their heads (#3907)`.

### Task 3.4: The iOS Keychain store keeps persona keys and heads

**Files:**
- Modify: `iosMain/…/KeychainDeviceKeyStore.kt`.
- Test: `iosTest/…/KeychainPersonaKeyStoreConformanceTest.kt` (over `FakeKeychain`), plus a real-Keychain twin.

**Depends on:** 3.1.

- [ ] **Step 1:** Subclass the suite over both.
- [ ] **Step 2:** Run `:kuilt-identity:iosSimulatorArm64Test --tests "*KeychainPersonaKeyStore*"`. Expected: FAIL.
- [ ] **Step 3:** Implement this-device-only items with account = handle. The key and `lastSigned` go in **one** item, updated by one `SecItemUpdate`. Say in KDoc that no cross-process lock exists, so an app extension sharing the access group can fork.
- [ ] **Step 4:** Run it (PASS), then `-Pidentity.keychain.tests=true -Pidentity.keychain.device=<UDID> :kuilt-identity:iosSimulatorArm64RealKeychainTest`, and paste the counts. Run `updateKotlinAbi` and `G`. Commit: `identity: the iOS Keychain store keeps persona keys and their heads (#3907)`.

### Task 3.5: The macOS file store keeps persona keys and heads

**Files:**
- Modify: `macosMain/…/FileDeviceKeyStore.macos.kt`, `FileKeyMedium.kt`.
- Test: `macosTest/…/MacosFilePersonaKeyStoreConformanceTest.kt`.

**Depends on:** 3.1.

- [ ] **Step 1:** Subclass the suite. Add `twoStoresOnOneDirectorySerialiseSignNext` (`flock`).
- [ ] **Step 2:** Run `:kuilt-identity:macosArm64Test --tests "*MacosFilePersonaKeyStore*"`. Expected: FAIL.
- [ ] **Step 3:** Implement one file per handle through `FileKeyMedium`, with the head in the same atomic write.
- [ ] **Step 4:** Run it. Expected: PASS. Run `updateKotlinAbi` and `G`. Commit: `identity: the macOS file store keeps persona keys and their heads (#3907)`.

### Task 3.6: The Android Keystore store keeps persona keys and heads

**Design wall.** Keystore ECDH (`PURPOSE_AGREE_KEY`) needs API 31, and `minSdk` is 24. The proposal to post: below API 31 the sealing key is a software key under `noBackupFilesDir`, and from 31 it lives in the Keystore. The statement format is unchanged.

**Files:**
- Modify: `androidMain/…/AndroidKeystoreDeviceKeyStore.kt`, `KeystoreBackend.kt`.
- Test: `androidUnitTest/…/AndroidKeystorePersonaKeyStoreConformanceTest.kt` (over `FakeKeystore`), and an `androidInstrumentedTest` twin.

**Depends on:** 3.1.

- [ ] **Step 1:** Post the proposal. Stop.
- [ ] **Step 2 (after the ruling):** Subclass the suite on both.
- [ ] **Step 3:** Run `./gradlew :kuilt-identity:testDebugUnitTest --tests "*AndroidKeystorePersonaKeyStore*"`. Expected: FAIL.
- [ ] **Step 4:** Implement with alias = handle. The head goes in one file under `noBackupFilesDir`, beside the sealing key where it is software. The head and the sealing key are written in one atomic file write; the Keystore key itself is made first and never rewritten. Say in KDoc that there is no cross-process lock.
- [ ] **Step 5:** Run it (PASS), plus the instrumented suite on a device; paste the counts. Run `updateKotlinAbi` and `G`. Commit: `identity: the Android Keystore store keeps persona keys and their heads (#3907)`.

### Task 3.7: The wasmJs WebCrypto store keeps persona keys and heads

**Files:**
- Modify: `wasmJsMain/…/WebCryptoDeviceKeyStore.kt`.
- Test: `wasmJsTest/…/WebCryptoPersonaKeyStoreConformanceTest.kt`.

**Depends on:** 3.1.

- [ ] **Step 1:** Subclass the suite. Add `signNextTakesTheWebLock`: two store instances on one origin serialise through `navigator.locks.request` on the handle.
- [ ] **Step 2:** Run `:kuilt-identity:wasmJsTest --tests "*WebCryptoPersonaKeyStore*"`. Expected: FAIL.
- [ ] **Step 3:** Implement with non-extractable ECDSA and ECDH `CryptoKey`s and `lastSigned` in one IndexedDB record per handle, written in one transaction.
- [ ] **Step 4:** Run it (PASS), then `-Pidentity.webkit.tests=true :kuilt-identity:wasmJsBrowserWebkitTest`. Run `updateKotlinAbi` and `G`. Commit: `identity: the WebCrypto store keeps persona keys and their heads (#3907)`.

### Task 3.8: Fold `PersonaKeyStore` into `DeviceKeyStore`

**Files:**
- Modify: `DeviceKeyStore.kt` (`DeviceKeyStore : PersonaKeyStore`), `InMemoryDeviceKeyStore.kt`, and `DeviceKeyStoreConformanceSuite.kt`, which extends `PersonaKeyStoreConformanceSuite`.
- Modify every platform conformance test.

**Depends on:** 3.3, 3.4, 3.5, 3.6, 3.7.

- [ ] **Step 1:** Extend the suite. Expected: compile FAIL until the fold.
- [ ] **Step 2:** Fold the interface, and delete `InMemoryPersonaKeyStore` in favour of `InMemoryDeviceKeyStore`.
- [ ] **Step 3:** Run `G` plus `:kuilt-identity:iosSimulatorArm64Test :kuilt-identity:wasmJsTest :kuilt-identity:testDebugUnitTest`. Expected: PASS. Run `updateKotlinAbi` and update the skill row. Commit: `identity: every DeviceKeyStore keeps persona keys (#3907)`.

### Task 3.9: Passes per persona in the device store

**Files:**
- Modify:
  - `DeviceKeyStore.kt:127` (`keeping`)
  - `StoredGrants.kt`
  - `kuilt-session/…/SeamRoom.kt` (`passesFrom`, around `:3703`)
  - `kuilt-websocket/…/DeviceProofDialer.kt:100`
- Test: `StoredKeyAndGrantsTest.kt`, `DeviceKeyStoreConformanceSuite.kt`.

**Depends on:** 3.2, 3.8, 4.1, 6.1. It edits the same files as 3.8, hence the serial order.

- [ ] **Step 1: Write the failing tests.**
  - `twoPersonasPassesFromOneHostDoNotOverwrite`.
  - `passesFromOffersAPersonaPassOnlyToThatPersonasKeys`: selected by the acting `ActAs`.
  - `dialerOffersOnlyThisPersonasPasses`.
  - `retirementPrunesPassesNamingThePersona`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Key `keeping` by `(issuer, scope, subject)`, and teach both filters about `GrantSubject.Persona`.
- [ ] **Step 4:** Run `G` (PASS). Run `updateKotlinAbi`. Commit: `identity: passes per persona (#3907)`.

### Task 3.10: The local recovery index and forgetting one persona

**Files:**
- Modify: `PersonaStore.kt`.
- Test: `PersonaStoreForgetTest.kt`.

**Depends on:** 3.2.

**Interfaces:**
- `recordRecovery(persona, method: DidKey)`.
- `recoveryMethodsServingOnly(persona): List<DidKey>`.
- `forget(persona)`: drops every generation's key, with its head, and the graph. A retired persona keeps its tombstone.

- [ ] **Step 1: Write the failing tests.**
  - `methodServingTwoPersonasIsNotOnlyEither`.
  - `indexIsLocalAndNeverInAStatement`.
  - `forgetDropsEveryGenerationsKeyAndHead`.
  - `forgetKeepsARetiredPersonasTombstone`.
  - `forgetPublishesNothing`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it.
- [ ] **Step 4:** Run `G` (PASS). Run `updateKotlinAbi` and add the skill row. Commit: `identity: the recovery index and forgetting one persona (#3907)`.

---

## Slice 4: passes

### Task 4.1: Grant v2

**Files:**
- Modify: `Grant.kt`.
- Create: `GrantSubject.kt`, `GrantAuthority.kt`.
- Test: `GrantTest.kt`.
- Migrate every caller in `:kuilt-identity`, `:kuilt-session` and `:kuilt-websocket`.

**Depends on:** 0.2, 1.1.

**Interfaces:**
- `public sealed interface GrantSubject`, with two arms:
  - `Key(key: DidKey)`
  - `Persona(persona: PersonaId)`
- `public sealed interface GrantAuthority { val signer: DidKey }`, with two arms:
  - `Key(signer)`
  - `Persona(persona, signer)`
- `Grant.issuer: GrantAuthority`, `Grant.subject: GrantSubject`.
- `Grant.issue(issuer: StatementSigner, authority, subject, scope, issuedAt, notAfter)`.
- `kuilt/grant` v2 has its parent slot reserved, and it must be empty.

- [ ] **Step 1: Write the failing tests.**
  - Golden v2 vectors for all four subject/authority pairs.
  - `v1GrantStillDecodesAsKeyToKey`.
  - `issueWritesV2Only`.
  - `parentSlotMustBeEmpty`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement, and migrate the callers mechanically.
- [ ] **Step 4:** Run `G` (PASS). Run `updateKotlinAbi` on every touched module, and name the ABI break in the PR body. Commit: `identity: Grant v2, key-or-persona subject and issuer (#3907)`.

### Task 4.2: `RevocationList` by subject

**Files:**
- Modify: `RevocationList.kt`, `RevocationListLayout.kt`.
- Test: `RevocationListTest.kt`, `RevocationListPersistenceTest.kt`.

**Depends on:** 4.1.

- [ ] **Step 1: Write the failing tests.**
  - `revokingAPersonaCutsOffItsPasses`.
  - `keyAndPersonaCutoffsAreIndependent`.
  - `v1PersistedLayoutStillReads`.
  - `monotoneForPersonaSubjects`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Change to `revoke(subject: GrantSubject, notBefore)`, with persisted layout v2.
- [ ] **Step 4:** Run `G` (PASS). Run `updateKotlinAbi`. Commit: `identity: revocation by key or persona (#3907)`.

### Task 4.3: `GrantTrust` for persona subjects and issuers, with its callers

**Files:**
- Modify: `GrantTrust.kt`, `DeviceProofGate.kt`.
- Modify the callers:
  - `kuilt-session/…/SeamRoom.kt:1158`
  - `kuilt-session/…/admit/GrantChecks.kt`
  - `kuilt-websocket/src/jvmAndAndroidMain/…/KtorDeviceProof.kt`
- Test: `GrantTrustTest.kt`, plus the callers' existing tests unchanged.

**Depends on:** 2.1, 4.2.

**Interfaces:**
- `GrantTrust(host: GrantAuthority, revocations, scheme)`.
- `verify(grant, presenter: DidKey, presenterGraph: PersonaGraph?, hostGraph: PersonaGraph?, scope, now)`.
- A persona authority is trusted only when `hostGraph.isValid(grant.issuer.signer)` **now**.
- Callers hosting as a device pass `GrantAuthority.Key` and `null` graphs, so their behaviour is unchanged.

- [ ] **Step 1: Write the failing tests.**
  - `personaPassAdmitsASecondDeviceOfThatPersona`.
  - `passSignedByARevokedSiblingIsUntrusted`.
  - `personaPassFromSkewedSiblingHonouredWithinAllowance` and `…refusedPastAllowance`.
  - `keyPassesBehaveAsBefore`.
  - `checkOrderUnchanged`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it, and migrate the three callers.
- [ ] **Step 4:** Run `G` + `:examples:test` (PASS). Run `updateKotlinAbi` and add the skill row. Commit: `identity: GrantTrust for persona passes (#3907)`.

---

## Slice 5: the wire

### Task 5.0: Proof sizing and chunking

**Design wall.** The spec defers chunking to this slice. The deliverable is a measurement and a proposal.

**Files:**
- Test: `kuilt-identity/src/jvmTest/…/PersonaProofSizeTest.kt`, which measures and records.

**Depends on:** 2.2.

- [ ] **Step 1:** Measure `proofFor` sizes for:
  - a fresh persona;
  - 5 devices;
  - 50 revocations;
  - a removed key's 1,000 junk revocations.

  Compare against the admission frame's limit and the 64 KiB field cap.
- [ ] **Step 2:** Post a proposal for where the proof rides: in the Proof itself, or in a frame beside it, which the spec leaves to the builder. Include the budget passed to `proofFor`, and whether news is chunked over later frames or dropped. Stop.

### Task 5.1: Challenge v2 and admission proof v2, beside v1

**Files:**
- Modify: `Challenge.kt`, `AdmissionProof.kt`.
- Test: `ChallengeTest.kt`, `AdmissionProofTest.kt`.

**Depends on:** 0.2, 1.1.

There is no wire change here: v1 stays decodable, and session is untouched.

- [ ] **Step 1: Write the failing tests.**
  - Golden v2 vectors, with and without a persona.
  - `personaIdIsInsideTheSignedBytes`.
  - `v1StillDecodes`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it.
- [ ] **Step 4:** Run `G` (PASS). Run `updateKotlinAbi`. Commit: `identity: Challenge v2 and admission proof v2 (#3907)`.

### Task 5.2: A joiner admitted as a persona (PV)

**Files:**
- Modify in `kuilt-session/…/`: `admit/AdmitMessage.kt`, `admit/KeyAdmission.kt`, `admit/AdmissionPolicy.kt`, `Member.kt`, `SeamRoom.kt`, `RoomDevice.kt`, `admit/ProtocolVersion.kt`.
- Modify: `Challenge.kt`, `AdmissionProof.kt` (remove v1).
- Test: `PersonaAdmissionTest.kt`.

**Depends on:** 5.0, 5.1, 6.1.

- [ ] **Step 1: Write the failing tests.**
  - `joinerAsPersonaAppearsWithItsPersonaOnTheRoster`.
  - `policySeesThePersona`.
  - `keyValidOnlyInAnotherPersonaIsRefused`.
  - `proofNotShowingTheKeyValidIsRejected`.
  - `oversizedProofIsRejected`.
  - `joinerAsDeviceIsUnchanged`.
  - `v1ChallengeIsNoLongerDecoded`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it, following the 5.0 ruling. Bump `ProtocolVersion` by 1, and add the new `RejectCode`s.
- [ ] **Step 4:** Run `G` + `:examples:test :kuilt-cluster:jvmTest` (PASS). Run `updateKotlinAbi`, then add the skill row and a cookbook entry ("recognise a person, not a device" routes to `Member.persona`). Commit: `session: join a room as a persona (#3907)`.

### Task 5.3: A host proves its persona in the Welcome (PV)

**Files:**
- Modify: `AdmitMessage.kt`, `SeamRoom.kt`, `ProtocolVersion.kt`.
- Test: `PersonaHostTest.kt`.

**Depends on:** 5.2.

- [ ] **Step 1: Write the failing tests.**
  - `helloGetsNoGraphBack`.
  - `welcomeCarriesTheHostProofAfterTheJoinersProofVerifies`.
  - `joinerRefusesAWelcomeWhoseProofDoesNotShowTheChallengeKeyValid`.
  - `everyMemberSeesTheHostPersona`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it, and bump `ProtocolVersion` by 1.
- [ ] **Step 4:** Run `G` + `:examples:test :kuilt-cluster:jvmTest` (PASS). Run `updateKotlinAbi`. Commit: `session: a host proves its persona in the Welcome (#3907)`.

### Task 5.4: The host's persona cache, tombstones and fork evidence

**Files:**
- Create: `kuilt-identity/…/PersonaCache.kt`.
- Modify: `kuilt-session/…/admit/AdmissionPolicy.kt` (`HostAdmission` gains `personas: PersonaCache`), `SeamRoom.kt`.
- Test: `PersonaCacheTest.kt`, `PersonaCacheRoomTest.kt`, and `RoomConformanceSuite.kt`.

**Depends on:** 5.3, 4.3.

**Interfaces:**
- `PersonaCache.inMemory(bound)` and `PersonaCache.open(store, bound, scheme)`.
- `merge(statements, admittedOrIssued: Boolean)`.
- `graph(persona)`.
- `recordPassIssuedTo(persona)`.
- `isRetired(persona)`.

Forks for a cached persona are kept as evidence. The bound and eviction are the builder's, within the spec's two never-rules.

- [ ] **Step 1: Write the failing tests.**
  - `throwawayInceptionsBuyNoSpace`.
  - `revocationFromARefusedJoinerIsStillMerged`.
  - `tombstoneIsNeverEvictedAndReplacesTheEntry`.
  - `issuedSetSurvivesReopen`.
  - `retiredPersonaIsRefusedAtAdmission`.
  - `revokedPersonaKeyIsRefusedOnceTheHostHeardTheRevocation`, which was moved here from 5.2 because it needs the cache.
  - Room conformance: `revokedPersonaDeviceKeyIsRefusedOnceAnyDeviceCarriedTheRevocation`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it.
- [ ] **Step 4:** Run `G` + `:examples:test :kuilt-cluster:jvmTest` (PASS). Run `updateKotlinAbi` and add the skill row. Commit: `session: the host's persona cache and retirement tombstones (#3907)`.

### Task 5.5: A persona hosts: persona-keyed tables and persona passes (PV if a frame changes)

**Design wall.** The proposal to post, from the third review: a held seat in `DepartedMembers` (`DepartedMembers.kt:54`) is keyed by the **persona** when the departed member had one, so any valid device of the persona takes it back. `GrantTrust` (`SeamRoom.kt:1158`) is keyed by the host's persona, and `RevocationList` by the member's.

**Files:**
- Modify: `SeamRoom.kt`, `admit/DepartedMembers.kt`, `admit/GrantIssuer.kt`, `admit/GrantChecks.kt`, `RoomDevice.kt`.
- Test: `PersonaHostTablesTest.kt`, `RoomConformanceSuite.kt`.

**Depends on:** 5.4.

- [ ] **Step 1:** Post the proposal. Stop.
- [ ] **Step 2 (after the ruling): Write the failing tests.**
  - `passIssuedByLaptopAdmitsThroughPhone`.
  - `revokingTheHostingDeviceVoidsItsPasses`.
  - `deviceHostKeepsPerDevicePasses`.
  - `heldSeatReturnsToAnotherDeviceOfThePersona`, as ruled.
  - Room conformance: `personaPassAdmitsASecondDeviceOfThatPersona`.
- [ ] **Step 3:** Run. Expected: FAIL.
- [ ] **Step 4:** Implement it. Bump `ProtocolVersion` by 1 if any frame changed, and the PR says which.
- [ ] **Step 5:** Run `G` + `:examples:test :kuilt-cluster:jvmTest` (PASS). Run `updateKotlinAbi` and add the cookbook entry. Commit: `session: a persona hosts and honours its own passes (#3907)`.

---

## Slice 6: choosing a persona, and ids per persona

### Task 6.1: `ActAs`, a required choice on every join and host

**Design wall.** The proposal to post: `public sealed interface ActAs`, with two arms:
- `data object Device`
- `class Persona(val persona: StoredPersona)`

It is a required last parameter on:
- `RoomFactory.join`;
- `HostRoomFactory.host`;
- the adopt entry points;
- every `RoomHost`: `LoomRoomHost`, `NwRoomHost`, `MultipeerRoomHost` and `KtorRoomHost`.

There is **no** overload taking a bare `PersonaId`: a room needs the key, and an id-only overload would invite a lookup default. `RoomDevice.of(store, actAs)` picks the signing key.

**Files:**
- Create: `kuilt-session/…/ActAs.kt`.
- Modify: `Room.kt`, `SeamRoom.kt`, `RoomHost.kt`, `RoomDevice.kt`, `kuilt-nw/…/NwRoomHost.kt`, `kuilt-multipeer/…/MultipeerRoomHost.kt`, `kuilt-websocket/…/KtorRoomHost.kt`, plus every caller in tests, samples and `:examples`.

**Depends on:** 3.2.

- [ ] **Step 1:** Post the proposal. Stop.
- [ ] **Step 2 (after the ruling): Write the failing test.** `actAsDeviceIsTodaysBehaviour`: a join and host round trip sends frames byte-identical to `main`'s, captured as a fixture before the change.
- [ ] **Step 3:** Implement it, and migrate every caller to `ActAs.Device`.
- [ ] **Step 4:** Run `G` + `checkKotlinAbi` + `:examples:test :kuilt-cluster:jvmTest` (PASS). Run `updateKotlinAbi`, and confirm in the dump diff that no entry point defaults `actAs`. Add the skill row and cookbook entry. Commit: `session: choosing who to act as is required on every join and host (#3907)`.

### Task 6.2: `deviceId` per persona

**Files:**
- Modify: `SeamRoom.kt` (`SeamRoomFactory.deviceId: (ActAs) -> String`), the `Member.kt` KDoc.
- Test: `PersonaDeviceIdTest.kt`.

**Depends on:** 6.1, 5.2.

- [ ] **Step 1: Write the failing tests.** `providerIsAskedForThisPersonasId`, `deviceActAsStillGetsTheDeviceId`. The KDoc says a shared id links personas.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it.
- [ ] **Step 4:** Run `G` + `:examples:test` (PASS). Run `updateKotlinAbi`. Commit: `session: the device id is asked per persona (#3907)`.

### Task 6.3: Peer ids per (persona, room), and the unlinkability check

**Design wall.** The proposal to post, from the third review: the room derives a per-session `selfId` from `(persona device key, room)` and passes it through `Loom.weave`. A per-session `selfId` on `Rendezvous` is the candidate. Size the fabric change first: list every `Loom` whose `selfId` is fixed at construction (`KtorClientLoom.selfPeerId`, `NwLoom.selfId`, …) and what each needs. The alternative is one loom per persona, with KDoc only.

**Files:** per the ruling.
- Test: `RoomConformanceSuite.kt` (`twoPersonasOnOneDeviceSendNothingInCommon`).

**Depends on:** 6.2. It also waits on 7.2 in the `ProtocolVersion` chain, if a frame changes.

- [ ] **Step 1:** Post the sizing and the proposal. Stop.
- [ ] **Step 2 (after the ruling): Write the failing test**, `twoPersonasOnOneDeviceSendNothingInCommon`. One device joins room 1 as A and room 2 as B, and an unrelated device C joins both. Capture every byte A, B and C send through admission and one app frame. Assert that no 8-byte run, at any offset, appears in both A's and B's captures unless it also appears in C's. C's capture excludes protocol constants without a hand-written list.
- [ ] **Step 3: Positive controls.**
  - `sharedDeviceIdIsCaught`: the provider returns one id for both personas, and the check reds.
  - `sharedPeerIdIsCaught`: one `selfId` for both, and the check reds.
- [ ] **Step 4:** Run. Expected: the main test FAILS before the change, and both controls red.
- [ ] **Step 5:** Implement the ruled option, then run. Expected: the main test passes and both controls still red. Run `G` + `checkKotlinAbi` if `:kuilt-nw` moved + `:examples:test`. Run `updateKotlinAbi` and add the cookbook entry. Commit: `session: peer ids per persona and room (#3907)`.

---

## Slice 7: hub links

### Task 7.1: `DeviceProof` v2

**Files:**
- Modify: `DeviceProof.kt`, `DeviceProofGate.kt`.
- Test: `DeviceProofTest.kt`, `DeviceProofGateTest.kt`.

**Depends on:** 0.2, 2.2.

- [ ] **Step 1: Write the failing tests.**
  - Golden v2 vectors, with and without a persona.
  - `gateProvesAPersonaWhenTheProofShowsTheKeyValid`.
  - `gateRefusesARevokedPersonaKey`.
  - `deviceProofWithoutPersonaUnchanged`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it. `DeviceProofVerdict.Proven` gains `persona: PersonaId?`.
- [ ] **Step 4:** Run `G` (PASS). Run `updateKotlinAbi`. Commit: `identity: DeviceProof v2 carries the persona (#3907)`.

### Task 7.2: Hub principal, dialer and keyed peer ids per persona (PV)

**Files:**
- Modify: `KtorDeviceProof.kt:70`, `DeviceProofDialer.kt`, `KeyedPeerId.kt`, `KtorMeshClientLoom.kt`, `ProtocolVersion.kt`.
- Test: `KtorDeviceProofTest.kt`, `KeyedHostedOverlayTest.kt`, `DeviceProofDialerTest.kt`.

**Depends on:** 7.1, 6.1, and 5.5 for the `ProtocolVersion` chain.

- [ ] **Step 1: Write the failing tests.**
  - `hubPrincipalIsThePersona`.
  - `dialerProvesThePersonaDeviceKey`.
  - `keyedPeerIdIsBuiltFromThePersonaDeviceKey`.
  - `eachPersonaGetsItsOwnLink`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it, and bump `ProtocolVersion` by 1 over 5.5's number.
- [ ] **Step 4:** Run `G` + `:examples:test` (PASS). Run `updateKotlinAbi`, then add the skill row and cookbook entry. Commit: `websocket: hub links prove a persona (#3907)`.

---

## Slice 8: ephemeral personas and retirement

### Task 8.1: Ephemeral personas

**Files:**
- Create: `EphemeralPersona.kt`.
- Modify: `ActAs.kt` (`ActAs.Ephemeral`), `SeamRoom.kt`.
- Test: `EphemeralPersonaTest.kt`, `EphemeralRoomTest.kt`.

**Depends on:** 6.1, 2.3, 5.4.

**Interfaces:**
- `public class EphemeralPersona`, with `companion { suspend fun mint(random: Random): EphemeralPersona }` and `val id: PersonaId`.
- Its key is an in-memory `PersonaDeviceKey` nobody can reach. It has no graph to write to, so endorsement, pairing and passes refuse it by type.

- [ ] **Step 1: Write the failing tests.**
  - `ephemeralWritesNothingToAnyStore`: a counting `DurableStore` and key store, host included, running `PersonaCache.inMemory` and `RevocationList.inMemory`.
  - `twoMintsAreStrangers`.
  - `noDeviceIdIsSentAsEphemeral`.
  - `oneOffRoomAdmitsAnEphemeralJoinerUnderOpenAdmission`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it.
- [ ] **Step 4:** Run `G` + `:examples:test` (PASS). Run `updateKotlinAbi`, then add the skill row and a cookbook entry ("a throwaway room, nothing saved" routes to `EphemeralPersona`). Commit: `identity: ephemeral personas (#3907)`.

### Task 8.2: Retirement end to end

**Files:**
- Modify: `PersonaStore.kt`, `DeviceKeyStore.kt`, `SeamRoom.kt`.
- Test: `PersonaRetirementTest.kt`, `PersonaRetirementRoomTest.kt`.

**Depends on:** 8.1, 3.10, 5.4.

**Interfaces:** `PersonaStore.retire(persona, by: StatementSigner): RetirementOutcome`, where `RetirementOutcome` has three fields:
- `tombstone`
- `hostsToTell: List<GrantAuthority>`
- `recoveryMethodsToOffer: List<DidKey>`

- [ ] **Step 1: Write the failing tests.**
  - `retirementKeepsATombstoneOnTheOwnersDevices`.
  - `retirementPrunesPassesNamingThePersona`.
  - `hostsToTellAreEveryIssuerOfAHeldPass`.
  - `recoveryMethodsToOfferServeOnlyThisPersona`.
  - `retiredPersonaIsRefusedByAHostThatHeardIt`.
  - `retiredPersonaIsStillAdmittedByAHostThatNeverHeard`, which pins the limit the spec states.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it.
- [ ] **Step 4:** Run `G` + `:examples:test` (PASS). Run `updateKotlinAbi` and add the cookbook entry. Commit: `identity: retiring a persona, with its tombstone and clean-up answer (#3907)`.

---

## Slice 9: the documentation write-up (ruling 10)

### Task 9.1: The guide's personas section, and the README and overview (for the `technical-writer` agent)

**Files:**
- Create: `Writerside/topics/identity-personas.md`, `identity-personas-devices.md`, `identity-personas-revocation.md`, `identity-personas-throwaway.md`.
- Modify:
  - `Writerside/kuilt.tree`;
  - `Writerside/topics/identity.md` (its first screen names personas in plain words);
  - `Writerside/topics/overview.md` and `README.md`, only if personas change what kuilt is for, which the worker judges and states in the PR;
  - `llms.txt`.

**Depends on:** 8.2, 6.3, 7.2.

- [ ] **Step 1:** Write the section top-down, following AGENTS.md's "Write top-down" and `docs/voice.md`.
  - **The first screen is plain language** and carries two stories:
    - fireworks-compose's "many names across my devices": one person, three names, phone and laptop, nobody can tell they are one person;
    - bee's "me, my agent, a throwaway whiteboard".
  - **Depth comes after.** These sub-pages cover:
    - devices and ranks (trusted and ordinary);
    - pairing and recovery, as coming phases;
    - revocation, with what it does and does not protect, taken from the spec's section of that name;
    - ephemeral and scoped personas.
  - Section names stay plain.
  - Every code block cites a compiled test or sample with `<!-- verbatim from … -->`.
- [ ] **Step 2:** Run these, and expect all clean:
  - `vale --no-global README.md Writerside/topics`, with the grade targets from `docs/readability.md`;
  - `./gradlew verifyDocCitations verifySampleLinks`;
  - `python3 .github/scripts/llms-txt.py --check`.
- [ ] **Step 3:** Re-read top to bottom: accessible first, then technical. Commit: `docs: the personas guide (#3907)`.

### Task 9.2: The personas vision doc, with diagrams (for the `technical-writer` agent)

**Files:**
- Create: `docs/personas.md`.
- Create in `docs/images/personas/`: `layers.svg`, `graph-dots-chains.svg`, `revocation-race.svg`.

**Depends on:** 2.4, 5.5. It needs the shapes as built, not as planned.

- [ ] **Step 1:** Write the doc in the "descent" shape from AGENTS.md, with [`docs/warp-vision.md`](../../warp-vision.md) as the exemplar:
  1. One idea in plain words: you, many faces, every device.
  2. Recognition: the device keys, `:kuilt-crdt`'s dots and `GrantTrust` already exist.
  3. The reduction: personas are endorsements and revocations over keys a device already makes.
  4. The honest seam: a stolen trusted device without a recovery method can destroy but never keep. Equivocation raises an alert.
  5. The fantasy last: agents, recovery and the private store.

  Name the role, then reveal the primitive.
- [ ] **Step 2:** Draw the three dark-themed SVGs:
  - the persona, device and key layers;
  - the persona graph with dots and per-key hash chains;
  - a revocation race, with and without a witness.

  Embed one per beat of the descent.
- [ ] **Step 3:** Run `./gradlew verifyDocCitations`, and check that every SVG renders on GitHub (it is committed text). Commit: `docs: personas vision doc and diagrams (#3907)`.

### Task 9.3: `module.md` and `@sample` coverage for every new public type

**Files:**
- Modify: `kuilt-identity/module.md`, `kuilt-session/module.md`, `kuilt-identity/src/commonSamples/…/IdentitySamples.kt`, `kuilt-session/src/commonSamples/…`.

**Depends on:** 8.2, 6.3, 7.2.

- [ ] **Step 1:** List every public type that phase 1 added, from the ABI dump diff against the epic's base, `git diff <base> -- '*/api/*'`. For each, confirm its KDoc and that it has a fully qualified `@sample` starting its own line.
- [ ] **Step 2:** Add any missing samples. Add a "Personas" section to each `module.md`, inlining sample bodies under `<!-- verbatim from … -->` (a `module.md` cannot use `@sample`).
- [ ] **Step 3:** Run `./gradlew verifySampleLinks verifyDocCitations verifySamplesAreRun :kuilt-identity:jvmTest :kuilt-session:jvmTest`. Expected: green. Commit: `docs: personas module docs and samples (#3907)`.

### Task 9.4: Cookbook and skill consolidation

**Files:**
- Modify: `docs/agent-cookbook/session.md`, `docs/agent-cookbook.md`, `.claude/skills/kuilt-primitives/reference/session/*.md`, `.claude/skills/kuilt-primitives/SKILL.md`, `llms.txt`.

**Depends on:** 9.3.

- [ ] **Step 1:** Read every persona row the per-PR work added. Check two things:
  - each routes to a symbol a consumer can reference (public, not `@IdentityInternalApi`);
  - no two rows route the same symptom.
- [ ] **Step 2:** Decide whether the router's description earns one persona trigger, such as "one person across devices, many unlinkable names". If it does, displace another trigger within the 1,536-character cap. Keep every reference file under 4 KiB, splitting `reference/session/identity.md` further if needed, and the router body under 8 KiB.
- [ ] **Step 3:** Run these and expect green:
  - `./gradlew verifySkillDescriptionBudget verifySkillBodyBudget verifySkillReferences verifyDocCitations`;
  - `python3 .github/scripts/llms-txt.py --check`;
  - the YAML parse from CLAUDE.md, run on `SKILL.md`.
- [ ] **Step 4:** Commit: `docs: consolidate the persona routes in the cookbook and skill (#3907)`.

---

## Self-review notes

### Spec coverage

| Spec item | Tasks |
|---|---|
| § Statements: signer lists, recovery causal fields, reserved field, Abandoned | 1.1, 1.2, 2.4 |
| Synchronous hashing | 1.0 |
| Rules 1–10, P1–P11 | 0.0–0.2, 2.1 |
| § Size | 2.2, 5.0 |
| § Rooms | 5.x, 6.x, 7.2 |
| § Storage: head with key, pending handles | 3.1–3.10 |
| Decided 4 | 2.1 |
| Decided 23 | 3.10, 8.2 |
| Decided 28 | rule 9 tests in 0.1; 2.3 `twoProcessesOnOneKeyForkAndTheForkIsReported` |
| Decided 29 | P6 in 0.2 |
| § Testing's three room-conformance checks | 5.4, 5.5, 6.3 |

Not in phase 1, per the spec: receipts beyond their commitments (phase 4), link statements (phase 3), compaction (reserved).

### Third-review plan findings

- **Removed or replaced:**
  - `honestKeysNeverProduceEvidence` (it tested the generator against itself);
  - `headBehindTheGraphFastForwardsBeforeSigning`, replaced by `headAndKeyRestoreTogether`;
  - `concurrentWritersOnOneKeyNeverShareASeq`, now an in-process suite property plus a reported cross-process fork.
- **The checker** now writes its pruning down, counts visits per feature and preconditions per property, has a receipt generator and a mutant per rule, and runs exhaustively in `jvmTest` with a smoke run in `commonTest`.
- **New tasks:** synchronous SHA-256 (1.0), the held bound (2.1), the minimal proof (2.2, 5.0), the head with the key per platform (3.1, 3.3–3.7), and the independent reference (0.0).
- **Dependencies fixed:**
  - 5.1 no longer removes v1;
  - 4.3 lists its callers;
  - 3.9 depends on 3.2, 3.8 and 6.1;
  - 6.2 no longer waits on 5.5;
  - the `ProtocolVersion` chain is serialised (5.2 → 5.3 → 5.5 → 7.2 → 6.3);
  - 2.1 is split from the proof (2.2).
- `revokedPersonaKeyIsRefused` moved to 5.4.
- 6.3 has positive controls and an 8-byte window at any offset.
- 3.2 follows the spec's pending-handle rule.
- The design-wall answers are written in as proposals.
- The freeze issues are settled: no root `dot` or `persona` on `PersonaStatement`, and the grace window comes from the inception.

### Gaps found

1. ~~The B1–B5 counterexamples are not supplied.~~ Supplied in 0.2's table.
2. **§ Rooms contradicts § Size.** § Rooms still says a joiner presents "every revocation … it knows". § Size says a minimal proof, never every revocation. The plan follows § Size (2.2, 5.0).
3. **Stale wording in the spec.** § Testing and § *Left to the builder* still say "the two earlier rule sets" and "the two reviews"; there are now three. § Rejected's second-draft entry still says "rules 1–9".
4. **What "a check" means before reclaiming an orphan handle.** The spec does not say. The plan re-binds a handle from its stored head and otherwise leaves reclaiming to an explicit app call (3.2).
5. **No cross-process lock on iOS Keychain or Android.** A fork there is an alert under Decided 28; the KDoc states it.
6. **WebAuthn field checks** (1.3).
7. **Amendment signature collection** (2.4).
8. **Android's sealing key below API 31** (3.6).
9. **`DepartedMembers` keying** (5.5).
10. **Per-persona peer ids** (6.3).
11. **The `ActAs` API** (6.1).
12. **Where the proof rides, and chunking** (5.0).

Gaps 6–12 are design walls, each with a proposal written in.
