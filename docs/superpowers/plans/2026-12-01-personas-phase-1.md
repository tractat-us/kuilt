# Personas, phase 1: personas in rooms. Implementation Plan

> **For agentic workers:** execute task by task under `worktree-dispatch`, one fresh worker per task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** An app can mint a persona, join and host rooms as it, and have a room recognise it again on every target, with two personas on one device presenting nothing at kuilt's layer that links them.

**Architecture:** `:kuilt-identity` gains the persona. Signed statements carry a proposer-first signer list. A `PersonaId` is the hash of the inception's layout. Validity is a pure function of a grow-only set of statements keyed by layout hash (the spec's six rules, #3971 S1). Every signing key is a `:kuilt-crdt` `ReplicaId`. A device-signed statement carries a `Dot`, the hash of its signer's previous statement (`prev`), and a context of hash-pinned `(replica, seq, hash)` entries. A recovery-signed statement carries its signer and a context, and no dot. A fork under one dot is evidence that raises an alert; it never removes a key. A bounded model checker settles the rules first, then runs against the shipped engine. Key stores keep each persona key under a random handle, with that key's last signed statement beside it, in one write. `Grant` goes to v2. `:kuilt-session` carries Challenge v2 / Proof v2 with a minimal proof of validity, puts `Member.persona` on the roster, and makes the acting persona a required argument. `:kuilt-websocket`'s hub proof goes to v2.

**Tech Stack:** Kotlin Multiplatform (JVM, Android, iOS, macOS, wasmJs). `:kuilt-crdt` (`ReplicaId`, `Dot`). org.kotlincrypto `hash:sha2` (synchronous SHA-256 on every target; already in the catalog as `libs.kotlincrypto.hash.sha2`, used by `:kuilt-deal`). cryptography-kotlin (ECDSA and ECDH P-256, as `:kuilt-identity` already uses). `:kuilt-store` (`DurableStore`). `:kuilt-conformance` suites. `:kuilt-identity-test` (`FakeKeyScheme`, `fakeKeyStore`). `:kuilt-test` (`assertAll`).

**Spec:** `docs/superpowers/specs/2026-12-01-personas-design.md` at `1162536868` or later (Draft PR #3914, issue #3907). It builds on `docs/superpowers/specs/2026-11-12-identity-key-bound-admission-design.md` (*the admission spec*). Decided 1–31 are binding. The rules are the spec's six rules and the properties P1–P12 and P5's survival clause, P6 and P7 deferred to phase 4 (#3971 S1–S4). The earlier rule sets the checker's positive control must reject are in this branch's history: the first draft at `02c7eba7a9`, the second draft with its whole-set retirement rule at `829219140c`, the third draft (bare `VersionVector` contexts, `keep` re-roots, equivocation removes) at `47112945ce`, and the ten-rule candidate, kept in the tests as `TenRules`.

## Rulings for this plan (Iain, 2026-12-01, from the dispatch arguments)

1. **An epic, one GitHub sub-issue per task.** Each task below is one PR, one worker, one behaviour move. Its title line is the sub-issue title, and its **Depends on** line is the sub-issue's blocking set.
2. **The model checker gates every format-freezing task.** No golden vector lands before Task 0.2 has merged green. Its positive control is that it rejects the earlier rule sets with the reviews' counterexamples (below).
3. **Key stores: one task per platform** (JVM file, iOS Keychain, macOS file, Android Keystore, wasmJs WebCrypto) plus the conformance-suite task.
4. **`ProtocolVersion` + 1 per wire PR**, not per release.
5. **Every public primitive updates the `kuilt-primitives` skill reference and the cookbook in the same PR** (AGENTS.md).
6. **Public-API changes run `updateKotlinAbi`**, and the PR body says which change the dump records.
7. **Local gate, scoped to the touched modules (Iain, 2026-12-01):** that module's `jvmTest` and `macosArm64Test`, `rootGuards`, and `checkKotlinAbi` for it. No whole-project local run. PR CI runs the full `./gradlew build` on merge.
8. **Dots, contexts and hash chains (Decided 27).** The checker models `dot`, `context` and `prev`. Layouts carry them. A key's chain head is stored durably before a statement leaves the device.
9. **Equivocation alerts, never removes (Decided 28). A recovery method added after creation protects only against devices stolen after it (Decided 29).**
11. **Versions overlap (Decided 30).** Every wire PR still bumps `ProtocolVersion` by one, but `MIN_SUPPORTED` stays 9. The v1 `Challenge`, admission proof and `DeviceProof` stay readable for `ActAs.Device` for the whole epic. One final task (10.1) drops them.
12. **Browser passkeys in phase 1 (Decided 31).** A wasmJs task creates a passkey, converts its COSE P-256 key to a recovery `DidKey`, and signs statements with it as a `StatementSigner` (8.3). Native passkeys stay in phase 4. A board on a LAN IP cannot hold one.
13. **Consumer reviews (fireworks-compose, bee), folded into the spec at `1162536868`:**
    - `localDeviceId` is kuilt's;
    - `actAs` is a provider;
    - peer ids are derived per (persona, room);
    - every member sees `Member.persona`;
    - a whole-device `forget()` erases everything;
    - the hub URL budget;
    - ephemeral keys over insecure HTTP;
    - retirement works offline;
    - `RevocationList` keeps writing v1 until it must;
    - `GrantTrust` takes sealed inputs.
14. **#3971 and the walls (Iain, 2026-12-01 ~22:00 ET).**
    - #3971: A (0.2 runs both readings and keeps the one that passes; Reading 2 if both pass), B, C, D, F3 (witnesses from the inception only), F4 ("revoked" means no longer trusted), and amendment co-signers are the **trusted** keys only.
    - Walls 1.3, 2.4 and 5.5: the plan's proposals are accepted. 6.3 is a sizing step only. 3.6 changes: `minSdk` goes to 31 (3.0, #3980), with no software fallback.
15. **#3971 S1–S4 (Iain, 2026-12-02).**
    - **S1:** the six rules replace rules 1–10. P5 becomes "recovery can always establish a live owner key", and the honest write is a check on the union of what the device has seen and signed.
    - **S3:** the inception carries no witness commitments.
    - **Ruling A (2026-12-02):** the honest write needs authority before the join; a join cannot grant authority the device lacked.
    - **Ruling B, final (2026-12-02):** signer arity is a property of the kind. The single-signer kinds store the layout and the proposer's smallest verifying signature, extras are discarded, and a co-signature on an inception, endorse, revoke or retire never means anything (a permanent format promise).
    - **Ruling C (2026-12-02):** a revoked thief writing as if unaware can revoke the first key, or retire a persona with no recovery method, and leave no valid key. A v1 limit; witnesses are the defence.
    - **S2, S4:** the format keeps the signer list, `-amend` and `-abandon`; the v1 rules refuse amendments and abandons, and a v1 device drops them. Rule 6 and its riders (Q3, Q4's widening, Q6.1, Q6.2, ruling D) and task 2.4 move to phase 4 (spec § Phase 4). Ruling 14's amendment co-signers, F3 and Q1's grace window wait with them.
10. **Full documentation write-up (Iain).** Slice 9 adds:
    - a guide section and a narrative vision doc with diagrams, both for the `technical-writer` agent;
    - `module.md` and `@sample` coverage;
    - a cookbook and skill consolidation;
    - the README or overview mention;
    - `llms.txt`.

    These come on top of the per-PR rows that ruling 5 requires.

## The counterexamples the checker must reproduce (ruling 2)

From the Fable reviews, via the coordinator, 2026-12-01, quoted verbatim. Notation: O inception key, T trusted key, RM recovery method, W witness, X→Y endorse, rev(X by Y, keep{…}). They are stated over an unordered set. To turn one into a graph for the checker, give each statement its signer's dot, its signer's `prev`, and a context naming exactly what that signer had seen. A recovery-signed statement gets its signer (the recovery key's point) and a context.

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
- **B5 / K3, endorsees of an RM-revoked key.** `O:1` (RM committed); `O:2` O→T; `T:1` T→X; `RM:1` rev(T by RM); `RM:2` RM→N; `T:2` T→N ctx{O:2,T:1}; `X:1` rev(N by X) ctx{O:2,T:2}. N removed (P5). (Fixed by rule 7 in the ten-rule set; under the six rules by rule 3's joined context and recovery arm, each of which the Alloy model shows K3 needs.)
- **B5 / K6, a device removes the recovery commitment.** `T:1` rev(O by T, keep{T}); `T:2` amend(remove RM) signed by T alone; `RM:1` rev(T by RM); `RM:2` RM→N. RM no longer committed, N invalid (P5). (Fixed by rule 6.)
- **B5 / K5, late RM against retirement.** `O:1`; `O:2` O→T; `O:3` amend(+RM) signed by O and T; T stolen; `T:1` retire ctx{O:2}. Counts and is final (P8 second clause, P6). (Accepted by Decided 29: P6/P8 narrowed to an inception RM; the checker must show K5 is *allowed* under the narrowed properties and *rejected* under the full ones.)
- **B6, honest evidence.** Two processes on one key; backup restore rewinding head and graph while the key survives; crash after `advance` before persisting; a counterless passkey used from two devices. (Under Decided 28 these are alerts; the head-with-key design and counterless recovery statements remove the common causes.)

## Plan decisions

The spec leaves these to the builder. Reviewers may challenge them; workers do not change them.

- **One rule engine, written once.** `PersonaRules.kt` holds it in `commonTest`, generic over key and hash types: `PersonaRules` over `PersonaEngine`, the six rules (#4002). 2.1 moves the file to `commonMain` unchanged as `internal`, and the checker then runs against the shipped copy. The engine also owns `authorityContext`, the honest write on the union. The checker's honest generator and the real write path (2.3) both call it, so they cannot drift apart. The engine's one test hook, a `SixMutant?` that weakens a rule for the checker's controls, moves with it as `internal`; the mutants themselves stay in the tests.
- **The P11 reference is independent by construction.** Task 0.0 wrote it from the spec's prose alone, in parallel with 0.1, by a worker briefed not to open `PersonaRules.kt`. When the review of #4010 found its validity loop a near copy of the engine's, 0.2 rewrote it in another shape (a backward search from each key, where the engine grows carriers forward), and `SixMutant.KeepOnAnyKey`, a misreading of rule 5 the engine carries and the reference does not, reds P11 as the control.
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
  - A recovery-signed statement carries a one-byte causal tag (`0x02`), its signer's 33-byte point and the context, so the layout names its proposer. A device-signed one carries `0x01`, the dot, `prev` and the context.
- **No statement type exposes a single `dot` or `persona` at its root.** The phase-3 link statement has two of each, so freezing them on `PersonaStatement` now would break it. The root type exposes `hash`, `layout`, `signatures` and `wire`. A sub-interface `PersonaScopedStatement` adds `persona: PersonaId` and `causal: CausalFields`, with `CausalFields` sealed: `Device(dot, prev, context)` and `Recovery(context)`.
- **The witness grace window is per persona, through the inception's reserved field.** It is not verifier-side config. The engine reads `Inception.graceWindowMillis: Long?`, which is always `null` in v1 (the field must be empty), and rule 8 with no grace window has no witnesses to apply to in phase 1.
- **Signer lists (spec § Statements):**
  - The proposer comes first.
  - The proposer is judged by key, not by position: a statement stands if any listed signature by its proposer verifies, and is dropped whole, never evidence, if none does. The layout fixes the proposer (a dot's key, or a recovery-signed layout's signer), so a keyless copy listing a garbage proposer signature cannot drop a valid statement. This is a dispatcher decision on #3971, for Iain to confirm.
  - An invalid co-signature is discarded on its own.
  - Signer arity is a property of the kind (#3971 ruling B). The inception, endorse, revoke, retire and abandon have one signer, the proposer: the stored form is the layout plus the proposer's smallest verifying signature, any other entry is discarded (never a reason to refuse), and `merge` keeps the smaller verifying proposer signature of two copies with one layout hash. A co-signature on an inception, endorse, revoke or retire never means anything, in any version. Amendments, the only multi-signer kind, get their rule in phase 4.
  - A v1 device drops amendments and abandons: it neither stores nor relays them.
- **The graph is a grow-only map keyed by layout hash.** Evidence (forks) sits beside it. The held set has a fixed per-persona bound, `PersonaGraph.MAX_HELD = 256`. Past it, the newest-arrived held statement is dropped. A held statement is never recursed into.
- **The chain head lives in the key store, with the key, in one write.** `PersonaDeviceKey.signNext(compose)` does five things under the key's lock:
  1. Reads its stored last statement.
  2. Calls `compose(seq, prev)` for the layout.
  3. Signs it.
  4. Writes the key record with the new last statement as **one** write.
  5. Returns the result.

  A restore rewinds key and head together. Each store takes a cross-process lock where its platform has one: a JVM or Android `FileChannel.lock` (Android keeps the head in a file, as `DeviceKeyStore` already does), macOS `flock`, wasmJs `navigator.locks`. Only the iOS Keychain has none, and that store says so in KDoc. A fork that escapes the lock is an alert under Decided 28, not a loss.
- **Orphan handles are marked pending, never deleted on absence** (spec § Storage). On `open`, a handle whose stored last statement names a persona this store knows is re-bound. Any other unmapped handle is `pending`. Pending handles are reclaimed only by an explicit `PersonaStore.reclaimPending(handle)` the app calls after its own check.
- **Expected refusals are results, not throws:** `PersonaWrite.Refused(reason)`.
- **`Grant.decode` reads v1 and v2; `issue` writes v1 for a key-to-key pass and v2 only when a persona is the subject or issuer** (ruling on #4020, replacing "v2 only"), so a device that upgrades keeps the passes it stored, and a rolled-back host or a device not yet upgraded still reads every key-to-key pass. `StoredGrants` skips a stored pass it cannot decode rather than dropping the whole record.
- **v2 statements land beside v1 (5.1, 7.1), and v1 stays readable for `ActAs.Device` until 10.1 (Decided 30).** No PR in between removes a v1 path, so whole-project `jvmTest` never goes red on a removal.
- **`PersonaCache` mirrors `RevocationList`:** `PersonaCache.inMemory(bound)` and `PersonaCache.open(store, bound)`.
- **The acting-as choice is a sealed `ActAs`** (`Device`, `Persona`, and `Ephemeral` from 8.1). Every room factory takes it as `actAs: () -> ActAs`, read at each join, host and election, and a room keeps it for life (spec § Rooms).
- **The device id and peer id are derived from `ActAs`, never passed per persona.**
  - `Device` uses the factory's existing `deviceId` provider.
  - `Persona` uses `StoredPersona.localDeviceId`.
  - `Ephemeral` sends no id.
  - The peer id is derived per (persona, room), unless the caller passes one explicitly.
- **Persona statements are tagged `kuilt/persona*`, v1.** They use the existing `Layout` header and `u16` framing. The signer list is a trailing framed list.

## Global Constraints

- Gate `G` is scoped to the modules the task touches, never the whole project. A fresh worktree has no cached Apple results, so a whole-project `macosArm64Test` re-runs every module's Apple suite, and `:kuilt-heddle-core`'s alone takes about 15 minutes. PR CI runs the full `./gradlew build` on merge.
  - **While developing:** run `--tests "*<Class>*"` on `:<module>:jvmTest`.
  - **Before ready:** `JAVA_HOME=$HOME/.sdkman/candidates/java/25.0.2-tem ./gradlew :<module>:jvmTest :<module>:macosArm64Test :<module>:checkKotlinAbi rootGuards --no-watch-fs`, for each touched module.
  - Add `:<module>:wasmJsTest` when the task names wasmJs or the code is target-sensitive.
  - Use `updateKotlinAbi` when public API changes on purpose.
- Session wire tasks (5.2–5.5, 6.1–6.3, 7.2, 8.1, 8.2) also add the cluster E2E classes to `G`: `:examples:test --tests "*Cluster*"` and `:kuilt-cluster:jvmTest`.
- No golden vector before Task 0.2 has merged.
- A statement's hash is SHA-256 of its **layout only**, computed **synchronously** on every target.
- Persona statements carry **no timestamps** (Decided 25). Passes keep `issuedAt` and `notAfter`.
- `PersonaId` is `persona:z` followed by base58btc of the inception's hash.
- A commitment is `SHA-256(point(33) ‖ u16 BE rpId length ‖ rpId UTF-8 ‖ salt(16))`. The rpId is empty for P-256 and non-empty for WebAuthn, at most 255 bytes, carried by `CommittedKey(key, kind, rpId)` (Iain's amended ruling on #3924, 2026-12-01 ~22:30 ET).
- The inception's reserved field must be empty in v1.
- A key-store label is a **random local handle**, never derived from a `PersonaId`. A handle the map stops naming is never deleted on absence.
- A key's last signed statement is stored **with the key, in one write, before** the statement leaves the device.
- An ephemeral persona is never written to any store (Decided 18).
- The persona choice is **required** wherever a room is made or joined, never defaulted.
- **Wire PRs form one chain**, so no two `ProtocolVersion` bumps can merge as the same number: 6.4 (10, the lobby's `Priority` frame, #4058) → 5.2 (11) → 5.3 (12) → 5.5 (13, if a frame changes) → 7.2 → 6.3 (if a frame changes) → 10.1. Each one moves `CURRENT` and `MAX_SUPPORTED` up by one over its predecessor. **`MIN_SUPPORTED` stays 9 until 10.1** (Decided 30). After 6.4, `CURRENT` and `MAX_SUPPORTED` are 10 and `MIN_SUPPORTED` is 9.
- v1 `Challenge`, admission proof and `DeviceProof` stay readable for `ActAs.Device` until 10.1. Each wire PR keeps a replayed-v1 test green.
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
- **Stack the critical path (Iain, 2026-12-01).**
  - A task whose only blocker is an open PR starts on that PR's branch (`gh stack`). It does not wait for the merge.
  - The code review runs while CI runs, not after it.
  - When review changes a PR underneath, the stack above it is rebased.
  - Format-freezing tasks may be developed as Drafts before 0.2 is green, but merge only after it.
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
   - two copies arrive with different signatures;
   - a stranger co-signs a copy, which arrives first or replaces the original.

   Tests: 1.1 (`invalidProposerSignatureDropsTheWholeStatement`, `invalidCoSignatureIsDiscardedAlone`), 2.1 (`mergeKeepsOneProposerSignatureAndNoStrangers`, `aCoSignedCopyArrivingFirstDoesNotVoidTheStatement`, `tenThousandStrangerCoSignaturesLeaveTheStoredBytesUnchanged`).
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
| 9.0 | — | | 3.10 | 3.2, 3.9 |
| 0.0 | — | | 4.1 freeze | 0.2, 1.1 |
| 0.1 | — | | 4.2 | 4.1 |
| 0.2 (gate; expect wall) | 0.0, 0.1 | | 4.3 | 2.5, 4.2 |
| 1.0 | — | | 5.0 wall (ruled) | 2.2 |
| 1.1 freeze | 0.2, 1.0, 9.0 | | 5.1 freeze | 0.2, 1.1 |
| 1.2 freeze | 1.1 | | 6.1 | 3.2 |
| 1.3 freeze | 1.1 | | 5.2 PV | 5.0, 5.1, 6.1, #4047 |
| 1.4 freeze (#4104) | 1.2, 1.3 | | | |
| 2.1 | 1.2 | | 5.3 PV | 5.2 |
| 2.2 | 2.1 | | 5.4 | 5.3, 2.5, 4.3 |
| 2.3 | 2.1, 3.1 | | 5.5 PV | 5.4, 1.4 |
| 2.4 | 2.3 | | 6.2 | 6.1, 3.2, 5.2 |
| 2.5 | 2.1 | | 6.4 PV (10, first in the chain) | 6.1 |
| 3.1 | 1.1 | | 6.3 (sizing step) | 6.2, 6.4, 7.2 if PV |
| 3.2 | 2.3, 3.1 | | 6.5 | 6.2, 6.3 |
| 3.3, 3.4, 3.5, 3.7 | 3.1 | | 7.1 freeze | 0.2, 2.5, 5.0 |
| 3.0 (minSdk 31, #3980) | — |
| 3.6 | 3.1, 3.0 | | 7.2 PV | 7.1, 6.1, 5.5 |
| 3.8 | 3.3–3.7 | | 8.1 | 6.1, 6.2, 2.3, 5.4 |
| 3.9 | 3.2, 3.8, 4.1, 6.1 | | 8.2 | 8.1, 3.10, 5.4 |
| | | | 8.3 | 1.3, 2.3, 3.10, 8.2 |
| | | | 10.1 (Iain's go, PV) | 5.5, 6.3, 6.4, 7.2, 8.1–8.3 |
| | | | 9.1, 9.3 | 8.3, 6.5, 7.2 (not 10.1) |
| | | | 9.2, 9.4 | see each |
---

**Alongside, never gating.** #3987 runs four formal-methods tracks beside the epic: #3988 (Alloy, counterexample search over the rules), #3989 (TLA+, the grace-window race), #3990 (ProVerif, admission v2 and DeviceProof v2) and #3991 (ProVerif, passkey recovery, from FIDO2Verif). They are judged at the end and no task waits on them. Task 0.2's checker stays the gate.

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

**Landed, then realigned by #4002 to the six rules and Reading 2.** **Brief:** work from the spec's prose only (§ Persona graph, its six rules and § *How an honest device writes*). **Do not open `PersonaRules.kt` or any branch of 0.1.** The reference exists so that a rule set that answers "nobody" cannot pass, so it must not share a line of code with the engine.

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

**Landed as the ten-rule candidate, then replaced by #4002.** `PersonaRules` is now the six rules (spec § Persona graph); the ten-rule engine lives on in `RejectedPersonaRules.kt` as `TenRules`, and its rule-by-rule tests in `TenRulesTest.kt`. The six rules' tests are `PersonaRulesTest.kt`. The interfaces below changed in two places: `Fork.first` is nullable (a statement at `seq` 2 or later with no `prev` has nothing to name, and is reported, not held), and `authorityContext` takes the device's own pairings (`ownPath`). The step list is the record of what 0.1 did.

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

**Landed; #4002 moved its gate to the six rules.** `SixRulesModelCheckTest` gates the adopted rules on v1's space, `PersonaModelCheckerTest` keeps the rejected sets' controls (`TenRules` among them), and `SixRulesMutantTest` pins one `SixMutant` per property. The steps below are the record of the original task.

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
  - **Third-draft control** (`ThirdDraftRules`, `47112945ce`, including its merged-context write path), from the table above:
    - `thirdDraftFailsB1OnP1`, covering retroactive poisoning, the context cycle and the forward reference;
    - `…B2OnP4` and `…B2RetirementOnP8`;
    - `…B3OnP3`, where the candidate gives `∅`;
    - `…B4OnP10`;
    - `…K3OnP5` and `…K6OnP5`;
    - `k5IsAllowedUnderTheNarrowedP6AndP8AndRejectedUnderTheFullOnes` (Decided 29). This test keeps the full P6/P8 as test-only properties.
  - **Mutation controls**, one per rule: `mutatingRule<N>RedsSomeProperty` for N = 1…10. Each runs the candidate with that rule disabled or weakened through `RuleMutants` and asserts at least one violation, naming the property it reddened.
- [ ] **Step 2:** Run `./gradlew :kuilt-identity:jvmTest --tests "*PersonaModelChecker*"`. Expected: FAIL.
- [ ] **Step 3:** Implement the enumerator, the pruning, the receipt generator, the eleven properties, the counters and the mutants.
- [ ] **Step 4:** Measure the reachable bound and the wall time. `DEFAULT_BOUND` must cover C1. Its full ten-rule run is 1,180,098 states, about 100 s alone on a laptop and 190 s on a GitHub runner (#4022), 496 s on a runner inside a busy `jvmTest` (#4010), too slow for `jvmTest`'s 15 minutes beside the six-rule gate (#4010), so it and the rows that read it run nightly in `PersonaModelCheckerNightlyTest` (#4022). `SMOKE_BOUND` must run in under 10 s on wasmJs.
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
- `public class CommittedKey(public val key: DidKey, public val kind: SignatureKind, public val rpId: String)`. Its `init` requires the rpId empty for P-256, non-empty for WebAuthn and at most 255 UTF-8 bytes.
- `public class Commitment(bytes: ByteArray)`. `companion { public fun of(key: CommittedKey, salt: ByteArray): Commitment }`: `SHA-256(point(33) ‖ u16 BE rpId length ‖ rpId UTF-8 ‖ salt(16))`.
- `public class ContextEntry(public val replica: ReplicaId, public val seq: Long, public val hash: StatementHash)`.
- `public sealed interface CausalFields { public val context: List<ContextEntry> }`, with two arms:
  - `public class Device(public val dot: Dot, public val prev: StatementHash?, …)`
  - `public class Recovery(public val signer: DidKey, …)`: a recovery-signed statement names its signer in the layout (`0x02 · signer point(33) · context`), and the proposer is that signer. This is a dispatcher decision on #3971, for Iain to confirm.
- `public enum class SignatureKind { P256, WebAuthn }`.
- `public class StatementSignature(public val signer: DidKey, public val kind: SignatureKind, value: ByteArray)`.
- `public interface StatementSigner { public val key: DidKey; public suspend fun sign(layout: ByteArray): StatementSignature }`, and `public fun DeviceKey.asStatementSigner(): StatementSigner`.
- `public sealed interface PersonaStatement { val hash: StatementHash; val layout: ByteArray; val proposer: DidKey; val signatures: List<StatementSignature>; val wire: ByteArray }`. `companion { public fun decode(wire: ByteArray): PersonaStatement? }`.
- `public sealed interface PersonaScopedStatement : PersonaStatement { val persona: PersonaId; val causal: CausalFields }`.
- `public class Inception : PersonaScopedStatement`, holding `firstKey`, `firstSealingKey`, `recoveryCommitments` and `salt` (16 bytes). It has no witness-commitments field (#3971, ruling S3): witnesses would arrive in a later version through the reserved field. Its causal fields are `Device(dot = (firstKey.replica, 1), prev = null, context = [])`. The reserved field must be empty. The `persona` of an inception is its own id.
- `public suspend fun PersonaStatement.verifiedSigners(scheme: KeyScheme): Set<DidKey>`. It returns an empty set when no listed signature by the proposer verifies.

- [ ] **Step 1: Write the failing tests.**
  - `personaIdIsPrefixPlusBase58OfLayoutHash`: a golden vector with `GENERATOR_KEY`, `PLACEHOLDER_SIGNATURE`, the salt `countingBytes(0, 16)` and empty commitments. Write its layout hex, hash hex and id out by hand.
  - `idIgnoresSignatures`.
  - `inceptionRoundTripsAndRefusesEveryTamperedField`.
  - `reservedFieldMustBeEmpty`.
  - `aLayoutStillCarryingAWitnessCommitmentsFieldDoesNotDecode`.
  - `contextEntriesEncodeSortedWithHashes`: golden hex.
  - `decodeRefusesUnsortedOrDuplicateContextEntries`.
  - `recoveryCausalNamesItsSignerAndCarriesTheContext`: the layout is `0x02 · signer point(33) · context`, and decode requires the first listed signer to be that key.
  - `aGarbageCopyCannotDropAValidStatement`: `[P:garbage, P:good]` and `[P:garbage]` share a valid copy's hash, and the statement stands whenever any listed signature by its proposer verifies.
  - `parseRefusesWrongPrefixAndBadBase58AndWrongLength`.
  - `commitmentIsSha256OfKeyThenLengthPrefixedRpIdThenSalt`: golden hex, for P-256 (`0000` rpId) and for a WebAuthn rpId.
  - `committedKeyRpIdIsEmptyExactlyForP256AndBounded`.
  - `oneKeyAndSaltUnderTwoRpIdsGiveTwoCommitments`.
  - In `SignerListTest`:
    - `proposerIsFirst`
    - `invalidProposerSignatureDropsTheWholeStatement`: no listed signature by the proposer verifies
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
  - A golden vector per arm, with tags `kuilt/persona-endorse`, `-revoke`, `-amend`, `-retire` and `-abandon`, all v1. Include one recovery-signed revocation, which carries its signer and a context and no dot.
  - `prevIsEmptyExactlyAtSeqOne`.
  - `deviceContextMustNameTheProposersPreviousSeq`.
  - `abandonedMustBeProposedByTheAbandonedLayoutsProposer`: checked when both statements are present; the decode alone cannot check it. `Abandoned.abandons(target)` also needs `target.seq < abandon.seq` on the proposer's chain, checked here or in the engine (2.1).
  - `unknownRankByteIsRefused`.
  - `coSignerTakesNoDot`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run on JVM and `macosArm64`. Expected: PASS. Run `updateKotlinAbi` and `G`. Commit: `identity: endorsement, revocation, amendment, retirement and abandoned statements (#3907)`.

### Task 1.3: The WebAuthn signature kind

**Ruled (Iain, 2026-12-01, amended ~22:30 ET on #3924):** the rules below are binding. The worker does not stop at this wall.
- ES256 only.
- Check `type == "webauthn.get"`.
- The challenge is the unpadded base64url of the layout's hash.
- Require the user-presence (UP) flag. User verification (UV) is not required.
- Ignore `origin`: offline, no verifier knows an app's origin. **Superseded by ruling K1 (#4021):** `origin` must be exactly `https://<rpId>`, compared as a string.
- **`rpIdHash` must equal SHA-256 of the committed rpId**, and the verifier refuses otherwise. The commitment covers the rpId (1.1), so a login assertion cannot double as a recovery signature.

**Files:**
- Create: `WebAuthnSignature.kt`.
- Modify: `PersonaStatementCodec.kt`, `StatementSignature.kt`.
- Test: `WebAuthnSignatureTest.kt`.

**Depends on:** 1.1.

**Interfaces:** `public class WebAuthnSignature(rpId: String, authenticatorData: ByteArray, clientDataJson: ByteArray, signature: ByteArray)`, where the signature is DER. On the wire a WebAuthn value is four `u16`-framed parts, and the codec refuses any other shape. `internal fun verify(signer: DidKey, layoutHash: StatementHash, scheme: KeyScheme)` is suspend because ECDSA is. `StatementSignature.committedKey()` (internal) returns `CommittedKey(signer, kind, rpId)`, which 2.1 reveals commitments through.

- [ ] **Step 1: Write the failing tests.**
  - `assertionOverLayoutHashVerifies`: a software P-256 fixture, DER-encoded.
  - `challengeForAnotherLayoutFails`.
  - `paddedChallengeIsRefused`.
  - `wrongTypeIsRefused`.
  - `missingUserPresenceIsRefused`, and `missingUserVerificationIsAccepted`.
  - `foreignOriginIsAccepted`, now `foreignOriginIsRefused` (#4021).
  - `rpIdHashForAnotherRpIdIsRefused`: the committed rpId is `a.example`, the assertion is for `b.example`.
  - `nonEs256IsRefused`.
  - `truncatedAuthenticatorDataIsRefused`.
  - `webAuthnValueThatIsNotFourPartsIsRefused`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it, and make `verifiedSigners` dispatch on kind.
- [ ] **Step 4:** Run on JVM and `macosArm64`. Expected: PASS. Run `updateKotlinAbi` and `G`. Commit: `identity: the WebAuthn statement signature (#3907)`.

---

### Task 1.4: A statement key's first byte names its algorithm (#4104)

**Ruled (Iain, 2026-12-03, #4102):** spec Decided 34, § Crypto agility A1 and A2, as written there. It lands **before the persona wire freezes**, with no `ProtocolVersion` change. No byte of today's encoding changes.

**Do:**
- Every key in a persona layout is a *reference* or an *introduction*. A reference is fixed at 33 bytes: the dot's key, context entries, the revoked key and `keep`, and each signer-list signer. An introduction is its own `u16`-framed field: the inception's first key, the endorsed key, a recovery-signed statement's signer, and every sealing key.
- The first byte of either is an algorithm tag from the registry shared with `:kuilt-seal`:
  - `0x02`/`0x03`: P-256, compressed.
  - `0x04`: P-256, uncompressed. A `SealPublicKey`, never a signing key.
  - `0x01`: reserved as a digest reference.
  - `0x00`, `0x06`, `0x07`: malformed.
  - Anything else: unassigned.
- `PersonaStatement.decode` keeps its public signature. Behind it, an internal decode result carries a typed reason, `Malformed` or `UnsupportedAlgorithm`. An unknown key tag, an unknown signature-kind byte, or a `0x01` reference is `UnsupportedAlgorithm`.
- A2: `PersonaSealingKey`'s field is an introduction under the same rule, and it refuses another lead byte with the typed reason.
- KDoc the rule on `PersonaStatementCodec`.

**Not here:** `RejectCode.UnsupportedAlgorithm` is a wire change, so it goes in 5.5.

**Files:**
- Modify: `StatementCodec.kt`, `PersonaStatementCodec.kt`, `PersonaStatement.kt`, `PersonaStatementKinds.kt`, `PersonaSealingKey.kt`.
- Test: `PersonaStatementsTest.kt` (or a new `StatementKeyTagTest.kt` beside it).

**Depends on:** 1.2, 1.3.

- [ ] **Step 1: Write the failing tests.** These are golden vectors in `commonTest`, and they stay cheap, since identity's `jvmTest` is near its CI budget (#4097):
  - `eachUnassignedLeadByteInEachKeyFieldIsUnsupportedAlgorithm`.
  - `unknownSignatureKindIsUnsupportedAlgorithm`.
  - `digestReferenceIsUnsupportedAlgorithm` (`0x01`).
  - `neverATagLeadByteIsMalformed` (`0x00`, `0x06`, `0x07`).
  - `sealingKeyWithAnotherLeadByteIsUnsupportedAlgorithm`.
  - `todaysGoldenVectorsAreByteIdentical`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement the internal decode result and thread the reason through each reader.
- [ ] **Step 4:** Run on JVM, `macosArm64` and `wasmJs`. Expected: PASS. Run `G`. Commit: `identity: a statement key's first byte names its algorithm (#4104)`.

---

## Slice 2: the persona graph

### Task 2.1: `PersonaGraph`: the shipped engine, merge, forks and the held bound

**Files:**
- Move: `PersonaRules.kt` from `commonTest` to `commonMain` (`git mv`, no edits). It holds the six rules, `PersonaRules` over `PersonaEngine`.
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
    - `mergeKeepsOneProposerSignatureAndNoStrangers`: a garbage signature by the proposer never displaces a verifying one, so no keyless copy can kill a statement, the inception included; of two verifying proposer signatures the smaller is kept; no other signer's entry is stored.
    - `aCoSignedCopyArrivingFirstDoesNotVoidTheStatement`: a stranger's co-signed copy of an endorsement, merged before the plain one and alone, leaves the verdict the layouts give (P12).
    - `tenThousandStrangerCoSignaturesLeaveTheStoredBytesUnchanged`: ten thousand copies, each co-signed by a different stranger, leave the stored bytes equal to the plain statement's; the test asserts that its copies reached the merge (the count of discarded entries is ten thousand), so it cannot pass by never merging them.
    - `revealComesOnlyFromAnEntryThatVerified`
    - `passkeyCommitmentIsRevealedThroughItsCommittedKey`, and `p256CommitmentNeverRevealsAPasskey`
    - `abandonNeedsTheTargetEarlierOnTheProposersChain`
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
- [ ] **Step 4:** Implement it over `PersonaRules`, with `K = DidKey` ordered by replica and `H = StatementHash` ordered by unsigned bytes. v1 judges no amendment or abandon (#3971 S2, S4) and reads layouts only (ruling B): decode keeps every kind, and the graph hands the engine only what `v1Admissible` keeps. When phase 4 brings co-signers, a co-signer counts as a device key only through a P256 entry; a WebAuthn entry counts only as a recovery method, revealed from its verified `committedKey()`. The commitment binds the kind (the rpId is empty exactly for P256), so the layout needs no kind field. Statements are stored in a grow-only `Map<StatementHash, PersonaStatement>`. A commitment is revealed by `Commitment.of(<verified entry>.committedKey(), inception.salt)`, never `Commitment.of(signer, salt)`, which would not reveal a passkey (1.3). The rule model's key carries kind and rpId (`Committed`). The reveal reads only from an entry that verified, and each named key verifies in the kind its layout fixes: an inception's first key and a device dot are P256. `Abandoned.abandons(target)` also needs `target.seq < abandon.seq` on the proposer's chain, checked here or in the engine. Merge follows ruling B on #3971: for the single-signer kinds it keeps the layout and the proposer's smallest signature *that verifies*, and discards every other entry, so the stored bytes are the same on every replica whatever arrived first. The stored-signature choice is per committed key, and a reveal reads the proposer's verified entry only. It builds envelopes through the init-checked constructor with the proposer first, so a merged statement can't be malformed. The graph collapses copies by layout hash before `v1Admissible`, which reads layouts only, and drops amendments and abandons without storing or relaying them. The proposer is judged by key (1.1), a dispatcher decision on #3971 for Iain to confirm. No receipts decode in phase 1.
- [ ] **Step 5:** Run on JVM, `macosArm64` and `:kuilt-identity:wasmJsBrowserTest --tests "us.tractat.kuilt.identity.PersonaGraph*"` (a leading wildcard matches nothing on the browser task). Expected: PASS on all three.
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
- `public suspend fun incept(first: PersonaDeviceKey, recovery: List<RecoveryKeySource>, random: Random): PersonaGraph`.
- `public suspend fun PersonaGraph.endorse(by: PersonaDeviceKey, key: DidKey, sealingKey: PersonaSealingKey, rank: DeviceRank): PersonaWrite<PersonaStatement.Endorsement>`, and the same shape for `revoke(by, key, keep)` and `retire(by)`.
- `public suspend fun PersonaGraph.endorseAsRecovery(by: StatementSigner, …)`, and the same for revoke and retire. These are recovery-signed: the layout names the signing recovery key (`0x02 · signer · context`) and carries no dot, so no counter is needed. The proposer is that signer.

**How a device-signed write works.** It calls `by.signNext { seq, prev -> layout with authorityContext(by.id) }` (see § Plan decisions), and refuses when the row's signer requirement is not met in the authority context.

**A revocation always keeps the writer's own chain (#4010 ruling D).** Before it signs a revocation, the writer judges its authority context with the revocation added. It refuses with `Refused` when that leaves `by` without a chain. When it revokes the first key, `keep` must name the key `by`'s own chain passes through, and a `keep` the caller passed is extended to do so. A device that cut itself cannot sign again until it gets a fresh endorsement of its own: a recovery method's re-endorsement of its ancestor makes it valid but does not let it sign (ruling A).

- [ ] **Step 1: Write the failing tests.**
  - `inceptThenEndorseMakesTwoValidKeys`.
  - `ordinaryKeyCannotEndorse`.
  - `revokedKeyCannotWrite`.
  - `revokeWithKeepReplacesTheFirstDevice`.
  - `aRevocationAlwaysKeepsTheWritersOwnChain`. A device two below the first key revokes the first key with an empty `keep`, and the written revocation keeps its chain, so the device still signs afterwards. Its revocation of its own parent is `Refused`.
  - `revokedOwnerSignsFromItsAuthorityContextAndRevokesTheThief` (P10 end to end).
  - `retireByKeyIsRefusedWhenAnInceptionRecoveryMethodExists`.
  - `recoverySignedRetireCounts`.
  - `twoDevicesViaFixtureConvergeWhateverTheMergeOrder`.
  - `writesCarryNoTimestamp`.
  - `twoProcessesOnOneKeyForkAndTheForkIsReported`. Two store instances share one backing **without** a cross-process lock, which is the case Decided 28 accepts. Both write, the merge reports a `PersonaFork`, and both keys stay valid.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it on the 1.2 builders.
- [ ] **Step 4:** Run on JVM and `macosArm64`. Expected: PASS. Run `updateKotlinAbi`, add the `@sample`, the skill rows and the cookbook entry, then `G`. Commit: `identity: incept, endorse, revoke and retire a persona (#3907)`.

### Task 2.4: Amendments co-signed by every trusted key, and abandoning one

**Moved to phase 4 (#3971 S2).** The v1 rules refuse amendments and abandons, so nothing in phase 1 builds this. It is kept here as phase 4's starting point, with the spec's § Phase 4 riders; no sub-issue opens for it in phase 1.

**Ruled (Iain, 2026-12-01):** the proposal below is accepted as written. Skip the post-and-stop step and implement it. Per #3971, the co-signers are the **trusted** keys, not every valid key.

**Design wall (resolved).** The proposal to post, from the third review: `PersonaGraph.proposeAmendment(by, added, removed): PendingAmendment` spends the proposer's dot through `signNext` at proposal time. Its members:
- `layout`
- `required: Set<DidKey>`
- `suspend fun coSign(by: PersonaDeviceKey)`, which does not advance the co-signer's chain
- `fun addSignature(signature)`

The pending amendment is publishable at any point. How its signatures merge is phase 4's design (ruling B on #3971: an amendment's standing growing with its signer set after other statements cite its hash is accepted debt). A proposer that gives up signs an `Abandoned` statement naming the layout hash, which spends its dot publicly, so the dot is never reused.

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
- [ ] **Step 5:** Run on JVM and `macosArm64`. Expected: PASS. Run `updateKotlinAbi`, add the skill row and cookbook entry, then `G`. Commit: `identity: amendments co-signed by every trusted key, and abandoning one (#3907)`.


### Task 2.5: `PersonaCache`, a host's bounded view of other people's personas

`GrantTrust` (4.3) and the hub (7.2) both read the cache, so it lands in `:kuilt-identity` before them. 5.4 wires it into rooms.

**Files:**
- Create: `kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/PersonaCache.kt`.
- Test: `PersonaCacheTest.kt`.

**Depends on:** 2.1.

**Interfaces:**
- `public class PersonaCache`. `companion { public fun inMemory(bound: Int): PersonaCache; public suspend fun open(store: DurableStore, bound: Int, scheme: KeyScheme): PersonaCache }`.
- `suspend fun merge(statements, admittedOrIssued: Boolean): PersonaMerge?`.
- `fun graph(persona): PersonaGraph?`.
- `suspend fun recordPassIssuedTo(persona)`.
- `fun isRetired(persona): Boolean`.

Forks for a cached persona are kept as evidence. The bound and eviction are the builder's, within the spec's two never-rules.

- [ ] **Step 1: Write the failing tests.**
  - `throwawayInceptionsBuyNoSpace`.
  - `revocationForACachedPersonaIsMergedFromAnyone`.
  - `tombstoneIsNeverEvictedAndReplacesTheEntry`.
  - `revocationForAPersonaWithIssuedPassesIsNeverEvicted`.
  - `issuedSetSurvivesReopen`.
  - `inMemoryCacheWritesNothing`, which 8.1 relies on.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it.
- [ ] **Step 4:** Run on JVM and `macosArm64`. Expected: PASS. Run `updateKotlinAbi`, add the skill row, then `G`. Commit: `identity: PersonaCache, a host's bounded view of personas (#3907)`.

---

## Slice 3: storage

### Task 3.0: Raise kuilt's `minSdk` from 24 to 31 (#3980)

**Ruled (Iain, 2026-12-01).** The Keystore supports ECDH only from API 31, so raising `minSdk` keeps a persona's sealing key hardware-backed with no fallback. #3980 carries the full brief and the list of who is excluded.

**Depends on:** none. It blocks 3.6.

- [ ] Set `android-minSdk = "31"` in `gradle/libs.versions.toml`.
- [ ] Remove the `SDK_INT` and `VERSION_CODES` branches that served only API 24–30, and keep those gated at 33 and above.
- [ ] Remove comments that cite `minSdk` 24.
- [ ] Run `updateKotlinAbi` if a dump moves.
- [ ] **Breaking for consumers:** the PR body says that a consumer below `minSdk` 31 fails its manifest merge, and that fireworks-compose (at 26) must move to 31 when it takes the release.
- [ ] Gate: the touched modules' `testDebugUnitTest` and `jvmTest`, plus `rootGuards`. PR CI runs the full Android build.

### Task 3.1: `PersonaKeyStore` with the chain head beside each key, its suite, and the in-memory store

**Why storage does not wait for the model checker.** 3.1 and the platform stores 3.3–3.7 need only 1.1's *types*: `StatementHash`, `StatementSignature` and `PersonaSealingKey`. Each store keeps a key's last statement as opaque wire bytes and never parses it. A rule change from 0.2 therefore changes no record these tasks write. The dot/`prev` chain that `signNext` composes is Decided 27, a ruling, not something the checker settles. So 3.1 stacks on 1.1's branch as soon as 1.1's types are pushed, and 3.3–3.7 stack on 3.1. They merge in order behind 1.1.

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
  - `forgetErasesEveryPersonaKeyAndHead`: this property becomes part of `DeviceKeyStoreConformanceSuite` at the fold (3.8).
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement the interface, `InMemoryPersonaKeyStore` (an atomicfu `reentrantLock` per key, with the suspend sign kept outside the locked section through a per-key in-flight gate), and the fake.
- [ ] **Step 4:** Run on JVM and `macosArm64`. Expected: PASS. Run `updateKotlinAbi` for `:kuilt-identity` and `:kuilt-conformance`, add the skill row, then `G`. Commit: `identity: per-persona keys with their chain head, and their suite (#3907)`.

### Task 3.2: `PersonaStore`: this device's personas, handles, graphs and local device ids

**Files:**
- Create: `PersonaStore.kt`, `PersonaStoreLayout.kt`.
- Test: `PersonaStoreTest.kt`.

**Depends on:** 2.3, 3.1.

**Interfaces:**
- `public class StoredPersona(public val id: PersonaId, public val key: PersonaDeviceKey, public val generation: Int, public val localDeviceId: String)`. The `localDeviceId` follows Decided 16: 16 random bytes as 32 lowercase hex, minted with the persona, kept in the persona store and forgotten with it. It never derives from the `PersonaId`, the key or any other persona's id.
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
  - `localDeviceIdIsRandomPerPersonaAndSurvivesReopen`: two personas get two ids, and neither appears in any statement.
  - `adoptKeepsThePersonasLocalDeviceIdAcrossGenerations`.
  - `mergeIsKeptAndReadBack`.
  - `adoptAfterRevocationIsTheNextGeneration`.
  - `unmappedHandleWithAHeadIsReBoundFromIt`.
  - `unmappedHandleWithoutAHeadIsPendingNotDeleted`.
  - `degradedListingNeverDeletesAKey`.
  - `reclaimPendingIsTheOnlyDelete`.
  - `oneDamagedRecordDoesNotHideTheOtherPersonas`: a record whose `personaKey()` throws is isolated per handle.
  - `damagedRecordThrowsIllegalStateStaysListedAndCanBeForgotten`: the `PersonaKeyStore` contract.
  - `afterAThrowFromOutsideTheStoreLastSignedIsTheSourceOfTruth`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement. The write order is: the key, then the inception through `signNext`, then the mapping together with the `localDeviceId`. (Superseded by #3958: a mint with recovery methods writes its plan, a pending mint on the new key, between the key and the inception, and the mapping's write drops it.) `PersonaStore` isolates each handle's `personaKey()` so one damaged record cannot hide every persona. A damaged record throws `IllegalStateException`, stays listed, and can be forgotten (the `PersonaKeyStore` contract). After a throw from outside the store, `lastSigned()` is the source of truth.
- [ ] **Step 4:** Run on JVM and `macosArm64`. Expected: PASS. Run `updateKotlinAbi`, add the `@sample` and a cookbook entry ("an identity with no sign-up, and a per-persona device id" routes to `PersonaStore.mint` and `StoredPersona.localDeviceId`), then `G`. Commit: `identity: PersonaStore, a device's personas and their graphs (#3907)`.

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

**Ruled (Iain, 2026-12-01), a change from the original proposal.** kuilt's `minSdk` goes from 24 to 31 (Task 3.0, #3980), so Keystore ECDH (`PURPOSE_AGREE_KEY`) is always available. The sealing key always lives in the Keystore. There is **no software fallback and no API-level branch**. Fire tablets and phones stuck on Android 11 or earlier are excluded; Iain confirmed that. The statement format is unchanged.

**Files:**
- Modify: `androidMain/…/AndroidKeystoreDeviceKeyStore.kt`, `KeystoreBackend.kt`.
- Test: `androidUnitTest/…/AndroidKeystorePersonaKeyStoreConformanceTest.kt` (over `FakeKeystore`), and an `androidInstrumentedTest` twin.

**Depends on:** 3.1, 3.0 (#3980).

- [ ] **Step 1:** Confirm `android-minSdk` is 31 on your base, and that no `SDK_INT` branch below 31 remains in `:kuilt-identity`.
- [ ] **Step 2:** Subclass the suite on both.
- [ ] **Step 3:** Run `./gradlew :kuilt-identity:testDebugUnitTest --tests "*AndroidKeystorePersonaKeyStore*"`. Expected: FAIL.
- [ ] **Step 4:** Implement with alias = handle. Both halves, the signing key and the sealing key, are Keystore keys, made first and never rewritten. The head goes in one file per handle under `noBackupFilesDir`, written atomically (temp file and rename) as one write, under a `FileChannel.lock` on a per-handle `.lock` file across the sign, as the JVM store does.
- [ ] **Step 5:** Run it (PASS), plus the instrumented suite on a device; paste the counts. Run `updateKotlinAbi` and `G`. Commit: `identity: the Android Keystore store keeps persona keys and their heads (#3907)`.

### Task 3.7: The wasmJs WebCrypto store keeps persona keys and heads

**Files:**
- Modify: `wasmJsMain/…/WebCryptoDeviceKeyStore.kt`.
- Test: `wasmJsTest/…/WebCryptoPersonaKeyStoreConformanceTest.kt`.

**Depends on:** 3.1.

- [ ] **Step 1:** Subclass the suite. Add `signNextTakesTheWebLock`: two store instances on one origin serialise through `navigator.locks.request` on the handle.
- [ ] **Step 2:** Run `:kuilt-identity:wasmJsBrowserTest --tests "us.tractat.kuilt.identity.WebCryptoPersonaKeyStore*"`. Expected: FAIL.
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
  - `forgetErasesPersonaPasses`, a conformance property.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Key `keeping` by `(issuer, scope, subject)`, and teach both filters about `GrantSubject.Persona`.
- [ ] **Step 4:** Run `G` (PASS). Run `updateKotlinAbi`. Commit: `identity: passes per persona (#3907)`.

### Task 3.10: The local recovery index, forgetting one persona, and forgetting everything

**Files:**
- Modify: `PersonaStore.kt`.
- Test: `PersonaStoreForgetTest.kt`.

**Depends on:** 3.2, 3.9.

**Interfaces:**
- `recordRecovery(persona, method: DidKey, credentialId: ByteArray?)`. A WebAuthn method keeps its credential id (8.3).
- `recoveryMethodsServingOnly(persona): List<DidKey>`.
- `forget(persona)`: drops every generation's key with its head, the graph and the `localDeviceId`, and sweeps `persona-*.tmp` leftovers. A retired persona keeps its tombstone.
- `forgetAll()`: the whole-device form (spec § Storage). It erases:
  - every persona key and head, through `PersonaKeyStore.forget…`;
  - the handle map, pending handles and graphs;
  - the recovery index;
  - persona passes;
  - tombstones.

  After it, nothing on the device names any persona. `DeviceKeyStore.forget()` (today's contract) erases persona keys, heads and passes, and the suite covers that (3.8, 3.9).

- [ ] **Step 1: Write the failing tests.**
  - `methodServingTwoPersonasIsNotOnlyEither`.
  - `indexIsLocalAndNeverInAStatement`.
  - `forgetDropsEveryGenerationsKeyHeadAndLocalDeviceId`.
  - `forgetKeepsARetiredPersonasTombstone`.
  - `forgetSweepsPersonaTmpLeftovers`.
  - `forgetPublishesNothing`.
  - `forgetAllLeavesNothingNamingAnyPersona`: after `forgetAll()`, the `DurableStore` and the key store hold no entry, and no persona id appears in any remaining byte.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it.
- [ ] **Step 4:** Run `G` (PASS). Run `updateKotlinAbi` and add the skill row. Commit: `identity: the recovery index, and forgetting one persona or all of them (#3907)`.

---

## Slice 4: passes

### Task 4.1: Grant v2

**Files:**
- Modify: `Grant.kt`, `StoredGrants.kt`.
- Create: `GrantSubject.kt`, `GrantAuthority.kt`.
- Test: `GrantTest.kt`, `StoredKeyAndGrantsTest.kt`.
- Migrate every caller in `:kuilt-identity`, `:kuilt-session` and `:kuilt-websocket`.

**Depends on:** 0.2, 1.1.

**Why this one does wait for 0.2, to merge.** A v2 grant's golden vectors embed a `PersonaId`, the hash of the inception's layout. If 0.2's rule fixes change the layout of an inception or a recovery statement, those vectors move. #3971 already asks whether a recovery-signed layout should name its signer. So develop 4.1 as a Draft stacked on 1.1, and merge it only after 0.2 is green.

**Interfaces:**
- `public sealed interface GrantSubject`, with two arms:
  - `Key(key: DidKey)`
  - `Persona(persona: PersonaId)`
- `public sealed interface GrantAuthority { val signer: DidKey }`, with two arms:
  - `Key(signer)`
  - `Persona(persona, signer)`
- `Grant.issuer: GrantAuthority`, `Grant.subject: GrantSubject`.
- `Grant.issue(issuer: DeviceKey, authority, subject, scope, issuedAt, notAfter)`. *Deviation, accepted on #4020:* a `DeviceKey`, not a `StatementSigner`, since `asStatementSigner()` refuses any layout outside `kuilt/persona*` and a passkey signature does not fit a grant's 64-byte wire. A `PersonaDeviceKey` is a `DeviceKey`.
- `issue` writes v1 when authority and subject are both `Key`, and v2 otherwise.
- `StoredGrants.decode` skips a framed element with a `kuilt/grant` header that `Grant.decode` refuses, and carries its bytes through the next `keep`; framing damage still drops the record.
- `kuilt/grant` v2 has its parent slot reserved, and it must be empty.

- [ ] **Step 1: Write the failing tests.**
  - Golden vectors for all four subject/authority pairs: v1 for key to key, v2 for the three with a persona, plus a decode-only key-to-key v2 vector.
  - `v1GrantStillDecodesAsKeyToKey`.
  - `keyToKeyIsWrittenAsV1`, `aPersonaArmIsWrittenAsV2`.
  - `parentSlotMustBeEmpty`.
  - `noExpiryGrantToAPersonaSubjectRoundTrips`, the format half. *Deviation, accepted on #4020:* the revocation half (`…IsCutOffByRevocation`) moves to 4.2/4.3, since `RevocationList` revokes only keys until 4.2 and `GrantTrust` checks persona subjects only from 4.3.
  - `aGrantThisBuildCannotReadIsSkippedAndTheRestRead`, red on the build before it.

  **Phase-3 constraint on the layout:** the parent slot is a variable-length framed field, so it can later hold a delegation that has no expiry and is cut off through the `RevocationList`. The subject names a key or persona, never the device that holds the key, so a host can hold an agent's key on its behalf. Neither is built here; the freeze must not preclude them.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement, and migrate the callers mechanically.
- [ ] **Step 4:** Run `G` (PASS). Run `updateKotlinAbi` on every touched module, and name the ABI break in the PR body. Commit: `identity: Grant v2, key-or-persona subject and issuer (#3907)`.

### Task 4.2: `RevocationList` by subject

**Files:**
- Modify: `RevocationList.kt`, `RevocationListLayout.kt`.
- Test: `RevocationListTest.kt`, `RevocationListPersistenceTest.kt`.

**Depends on:** 4.1.

The list **keeps writing the v1 persisted layout until a persona subject is first revoked**. An older build that reads the file would otherwise throw on unreadable revocations (spec § Rooms, bee's rollback), so a host that only ever revokes keys stays readable by the build before it.

- [ ] **Step 1: Write the failing tests.**
  - `revokingAPersonaCutsOffItsPasses`.
  - `keyAndPersonaCutoffsAreIndependent`.
  - `v1PersistedLayoutStillReads`.
  - `keyOnlyListIsWrittenAsV1`: assert the bytes equal today's encoder's output.
  - `firstPersonaRevocationSwitchesToV2`.
  - `monotoneForPersonaSubjects`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement `revoke(subject: GrantSubject, notBefore)`, with the layout version chosen on each write.
- [ ] **Step 4:** Run `G` (PASS). Run `updateKotlinAbi`. Commit: `identity: revocation by key or persona (#3907)`.

### Task 4.3: `GrantTrust` for persona subjects and issuers, with its callers

**Files:**
- Create: `GrantHost.kt`, `GrantPresenter.kt`.
- Modify: `GrantTrust.kt`, `DeviceProofGate.kt`, and the callers:
  - `kuilt-session/…/SeamRoom.kt:1158`
  - `kuilt-session/…/admit/GrantChecks.kt`
  - `kuilt-websocket/src/jvmAndAndroidMain/…/KtorDeviceProof.kt`
- Test: `GrantTrustTest.kt`, plus the callers' existing tests unchanged.

**Depends on:** 2.5, 4.2.

**Interfaces.** These replace the two nullable graphs of the earlier draft:
- `public sealed interface GrantHost`, with two arms:
  - `Key(key: DidKey)`
  - `Persona(persona: PersonaId, cache: PersonaCache)`
- `public sealed interface GrantPresenter`, with two arms:
  - `Key(key: DidKey)`
  - `PersonaKey(key: DidKey, graph: PersonaGraph)`
- `GrantTrust(host: GrantHost, revocations, scheme)` and `verify(grant, presenter: GrantPresenter, scope, now)`.

A persona-issued pass is trusted only when `cache.graph(persona)?.isValid(grant.issuer.signer)` holds **now**. A persona subject matches only a `PersonaKey` presenter whose graph shows the key valid. Callers hosting as a device pass `GrantHost.Key` and `GrantPresenter.Key`, so their behaviour is unchanged.

- [ ] **Step 1: Write the failing tests.**
  - `personaPassAdmitsASecondDeviceOfThatPersona`.
  - `devicePassToPersonaAdmitsItsSecondDevice`: a device host issued the pass to a persona subject.
  - `passSignedByARevokedSiblingIsUntrusted`.
  - `personaPassFromSkewedSiblingHonouredWithinAllowance` and `…refusedPastAllowance`.
  - `personaSubjectPresentedByAKeyPresenterIsWrongSubject`.
  - `keyPassesBehaveAsBefore`.
  - `checkOrderUnchanged`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it, and migrate the three callers.
- [ ] **Step 4:** Run `G` + `:examples:test` (PASS). Run `updateKotlinAbi` and add the skill row. Commit: `identity: GrantTrust for persona passes (#3907)`.

---

## Slice 5: the wire

### Task 5.0: Proof sizing, chunking, and the hub URL budget

**Ruled (Iain, 2026-12-03, on #3944): recommendation A.** The measurements and the proposal are on #3944; the ruling is spec Decided 32. The minimal proof rides as a list of statement wires beside the signed Proof v2, news gets `budgetBytes = 16_384` and is dropped when it does not fit, and a host refuses a minimal proof over 256 KiB. 5.2 and 5.3 carry the constraints.

**Files:**
- Test: `kuilt-identity/src/jvmTest/…/PersonaProofSizeTest.kt`, which measures and records.

**Depends on:** 2.2.

- [x] **Step 1:** Measure `proofFor` sizes for:
  - a fresh persona;
  - 5 devices;
  - 50 revocations;
  - a removed key's 1,000 junk revocations.

  Compare them against the admission frame's limit and the 64 KiB field cap. `PersonaProofSizeTest` records the honest shapes and asserts each stays under a quarter of the ruled ceiling. The 1,000-junk shape is #4047's, and its test lands with that fix.
- [x] **Step 2:** Measure the hub URL that 7.1 will build: the persona id, the key, a v2 pass and the nonce signature, base64url in the query string. Compare it against a 4 KiB request line (Netty's default initial-line limit) with today's path and other parameters included. The spec puts only these four items in the URL; the graph goes in the first frame or comes from the cache. Measured: 703 bytes today, 793 with v2, 861 with a separate persona parameter.
- [x] **Step 3:** Post the proposal. It decides where the admission proof rides: in the Proof, or in a frame beside it. It also gives the `budgetBytes` passed to `proofFor`, whether news is chunked over later frames or dropped, and the URL's measured headroom. Stop.

### Task 5.1: Challenge v2 and admission proof v2, beside v1

**Files:**
- Modify: `Challenge.kt`, `AdmissionProof.kt`.
- Test: `ChallengeTest.kt`, `AdmissionProofTest.kt`.

**Depends on:** 0.2, 1.1.

There is no wire change here: v1 stays decodable, and session is untouched.

What the v2 layouts sign, ruled on #3990 from the ProVerif model (spec § Rooms). Every field below is **inside** the signed bytes, never beside the signature:
- **Challenge v2** adds the host's persona id (F2) and the target room the joiner's `Hello` named (F4), null when the `Hello` named none.
- **Proof v2** adds the joiner's persona id and the **host's** persona id (F1).

- [ ] **Step 1: Write the failing tests.**
  - Golden v2 vectors, with and without a persona.
  - `personaIdIsInsideTheSignedBytes`: the joiner's, in the proof.
  - `hostPersonaIdIsInsideTheSignedChallenge` (F2): a golden vector, where changing the id breaks the signature.
  - `hostPersonaIdIsInsideTheSignedProof` (F1).
  - `targetRoomIsInsideTheSignedChallenge` (F4).
  - `v1StillDecodes`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it.
- [ ] **Step 4:** Run `G` (PASS). Run `updateKotlinAbi`. Commit: `identity: Challenge v2 and admission proof v2 (#3907)`.

### Task 5.2: A joiner admitted as a persona (PV)

**Files:**
- Modify in `kuilt-session/…/`: `admit/AdmitMessage.kt`, `admit/KeyAdmission.kt`, `admit/AdmissionPolicy.kt`, `Member.kt`, `SeamRoom.kt`, `RoomDevice.kt`, `admit/ProtocolVersion.kt`.
- Test: `PersonaAdmissionTest.kt`, `RoomConformanceSuite.kt`.

**Depends on:** 5.0, 5.1, 6.1, and #4047. #4047 is fixed first, so a thief cannot choose the size of an honest key's proof.

v1 stays readable for `ActAs.Device` (Decided 30). `MIN_SUPPORTED` stays 9.

The 5.0 ruling (spec Decided 32), which this task must meet:
- **Where the proof goes.** The minimal proof travels as a list of statement wires added to `AdmitMessage.Proof`, outside the signed `Layout`. The list is not signed as a whole: each statement carries its own signature and links by hash back to the persona id the signed Proof v2 names.
- **News.** The joiner calls `proofFor` with `budgetBytes = 16_384` in all. News that does not fit is dropped, not chunked.
- **Ceiling.** The host refuses a minimal proof over 256 KiB with a typed reject, a new `RejectCode`. Compaction is the remedy, not a cut path.
- **Trust.** The host trusts only statements that verify and hash-link back to the persona id named in the signed Proof. Nothing from the list is cached until it has been judged. A left-out statement leaves the key unproven, so the host refuses it. A left-out revocation is defended by the host's own cache and, later, by sync (#4049); the transport does not defend it.

Two handshake rules from #3990 (spec § Rooms):
- **The joiner checks the room it is signed into (F4).** `KeyAdmission.answerChallenge` refuses a v2 challenge whose signed target is not the target its own `Hello` sent. `Hello.targetRoom` travels unsigned, so the host's existing target check guards against accidents only.
- **The host checks revocation when it decides, never at the `Hello` (F5).** Read the persona's revocations under the deciding lock, as `SeamRoom` already does for device keys. Nothing remembered from the `Hello` counts. 5.4 carries the test.

- [ ] **Step 1: Write the failing tests.**
  - `joinerRefusesAChallengeForAnotherRoom` (F4).
  - `joinerAsPersonaAppearsWithItsPersonaOnTheRoster`.
  - `aThirdMemberSeesTheJoinersPersona`: member C's roster view carries `Member.persona` for joiner B, not only the host's `AdmissionRequest`.
  - `policySeesThePersona`.
  - `keyValidOnlyInAnotherPersonaIsRefused`.
  - `proofNotShowingTheKeyValidIsRejected`.
  - `oversizedProofIsRejected`: a minimal proof over 256 KiB gets the typed reject.
  - `aStatementFromAnotherPersonaIsIgnored`: a list carrying a valid statement of another persona beside an honest proof neither proves the key nor enters the host's cache, and the honest key is still admitted. With the stray statement alone in the list, the key is refused.
  - `aForgedSignatureIsIgnored`: a statement whose signature does not verify proves nothing and is not cached, and a list whose only path to the key runs through it is refused.
  - `nothingIsCachedBeforeItIsJudged`: a refused joiner's statements that do not verify or link to the signed persona id leave the host's cache unchanged.
  - `joinerAsDeviceIsUnchanged`.
  - `v9DeviceJoinerIsAdmittedByThisHost`: a recorded v1 Hello, Challenge reply and Proof from today's build, replayed.
  - Room conformance: `everyMemberSeesMemberPersona`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it, following the 5.0 ruling. Bump `ProtocolVersion.CURRENT` and `MAX_SUPPORTED` by 1, and add the new `RejectCode`s.
- [ ] **Step 4:** Run `G` + `:examples:test :kuilt-cluster:jvmTest` (PASS). Run `updateKotlinAbi`. Add the skill row and a cookbook entry: "recognise a person, not a device: merge rows on `member.persona ?: member.key`". Commit: `session: join a room as a persona (#3907)`.

### Task 5.3: A host proves its persona in the Welcome (PV)

**Files:**
- Modify: `AdmitMessage.kt`, `SeamRoom.kt`, `ProtocolVersion.kt`.
- Test: `PersonaHostTest.kt`.

**Depends on:** 5.2.

Two handshake rules from #3990 (spec § Rooms):
- **The host signs the `Welcome` (F3)** with the key that signed the challenge, over the room, both persona device keys, both personas and both nonces. The signed bytes are a tagged layout of their own, built and decoded like `Challenge`'s. The joiner refuses a `Welcome` that key did not sign before it reads the host's graph part. A v1 exchange keeps today's unsigned `Welcome` (Decided 30).
- **The host refuses a proof naming another host persona (F1).** Proof v2 signs the host's persona id (5.1); the host compares it with the persona it challenged as.

The host's graph part follows 5.2's ruling (spec Decided 32): a list of statement wires beside the signed `Welcome` layout, news within 16 KiB, a 256 KiB ceiling the joiner refuses past, and the same trust rule, with the joiner trusting only statements that verify and hash-link to the host persona the signed `Welcome` names.

- [ ] **Step 1: Write the failing tests.**
  - `helloGetsNoGraphBack`.
  - `welcomeCarriesTheHostProofAfterTheJoinersProofVerifies`.
  - `joinerRefusesAWelcomeWhoseProofDoesNotShowTheChallengeKeyValid`.
  - `joinerRefusesAWelcomeNotSignedByTheChallengeKey` (F3).
  - `proofNamingAnotherHostPersonaIsRefused` (F1).
  - `everyMemberSeesTheHostPersona`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it, and bump `ProtocolVersion` by 1.
- [ ] **Step 4:** Run `G` + `:examples:test :kuilt-cluster:jvmTest` (PASS). Run `updateKotlinAbi`. Commit: `session: a host proves its persona in the Welcome (#3907)`.

### Task 5.4: Rooms keep a persona cache, with tombstones and fork evidence

**Files:**
- Modify: `kuilt-session/…/admit/AdmissionPolicy.kt` (`HostAdmission` gains `personas: PersonaCache`), `SeamRoom.kt`.
- Test: `PersonaCacheRoomTest.kt`, `RoomConformanceSuite.kt`.

**Depends on:** 5.3, 2.5, 4.3.

Revocation is checked when the host decides, never at the `Hello` (F5, #3990; spec § Rooms). A revocation merged into the cache between a joiner's `Hello` and its proof refuses that proof.

- [ ] **Step 1: Write the failing tests.**
  - `revocationFromARefusedJoinerIsStillMerged`.
  - `retiredPersonaIsRefusedAtAdmission`.
  - `revokedPersonaKeyIsRefusedOnceTheHostHeardTheRevocation`.
  - `revocationArrivingMidHandshakeIsRefused` (F5): the thief's `Hello` arrives, then the owner's revocation, then the thief's proof, which is refused.
  - Room conformance: `revokedPersonaDeviceKeyIsRefusedOnceAnyDeviceCarriedTheRevocation`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it.
- [ ] **Step 4:** Run `G` + `:examples:test :kuilt-cluster:jvmTest` (PASS). Run `updateKotlinAbi`. Commit: `session: rooms keep a persona cache and its tombstones (#3907)`.

### Task 5.5: A persona hosts: persona-keyed tables and persona passes (PV if a frame changes)

**Ruled (Iain, 2026-12-01):** the proposal below is accepted as written. Skip the post-and-stop step and implement it.

**Design wall (resolved).** The proposal to post, from the third review: a held seat in `DepartedMembers` (`DepartedMembers.kt:54`) is keyed by the **persona** when the departed member had one, so any valid device of the persona takes it back. `GrantTrust` (`SeamRoom.kt:1158`) is keyed by the host's persona, and `RevocationList` by the member's.

**Also in 5.5 (Iain, 2026-12-03, #4102; spec Decided 34):**
- **A1's reject code.** `RejectCode.UnsupportedAlgorithm` is what a host answers when it refuses a joiner's persona statement for `UnsupportedAlgorithm` (the reason from Task 1.4). An older peer decodes it as `RejectCode.Unknown`.
- **A9, `HostWelcome` version 2** (#4094). It signs version 1's seven fields, then four more, as § Crypto agility A9 gives the layout:
  - `membership`;
  - the return kind;
  - the previous peer id;
  - a grant digest: SHA-256 of the grant's wire, or empty when no grant rides.

  The host signs version 2 for a joiner that declared 13 or later and version 1 for one that declared 12. The joiner refuses a version-2 `Welcome` whose outer fields differ from the signed ones.

**Files:**
- Modify: `SeamRoom.kt`, `admit/DepartedMembers.kt`, `admit/GrantIssuer.kt`, `admit/GrantChecks.kt`, `RoomDevice.kt`.
- Modify (A1, A9): `admit/RejectCode.kt`, `admit/AdmitMessage.kt` (the `Welcome` KDoc), `admit/ProtocolVersion.kt` (the version-13 note), `admit/KeyAdmission.kt`, `kuilt-identity/…/HostWelcome.kt`, `docs/superpowers/formal/admission-v2.pv` (`welcomeSigned` gains the membership and the grant digest, plus a query that a rewritten membership is refused; one short run).
- Test: `PersonaHostTablesTest.kt`, `RoomConformanceSuite.kt`.
- Test (A1, A9): `RejectCodeWireCompatTest.kt`, `HostWelcomeTest.kt`, `AdmitMessageTest.kt`, and a new `WelcomeSignedFieldsTest.kt`.

**Depends on:** 5.4, 1.4.

- [ ] **Step 1:** Post the proposal. Stop.
- [ ] **Step 2 (after the ruling): Write the failing tests.**
  - `passIssuedByLaptopAdmitsThroughPhone`.
  - `revokingTheHostingDeviceVoidsItsPasses`.
  - `deviceHostKeepsPerDevicePasses`.
  - `heldSeatReturnsToAnotherDeviceOfThePersona`, as ruled.
  - Room conformance: `personaPassAdmitsASecondDeviceOfThatPersona`.
  - A1: `statementWithAnUnsupportedAlgorithmIsRejectedWithItsCode`, and `unsupportedAlgorithmDecodesAsUnknownOnAnOlderPeer` in `RejectCodeWireCompatTest`.
  - A9: `welcomeV2SignsMembershipReturnKindPreviousPeerIdAndGrantDigest`, `rewrittenMembershipIsRefused`, `swappedOrStrippedGrantIsRefused`, and `v12JoinerStillGetsVersion1`.
  - A9's enforcer: `WelcomeSignedFieldsTest` reads `AdmitMessage.Welcome.serializer().descriptor`'s element names. It asserts they equal the fields `HostWelcome` signs plus a listed set left unsigned on purpose, each with its reason. Signed under other names: `roomId`, `key`, `persona`, `answers`. Each of the rest (`assignedPeerId`, `displayName`, `sessionId`, `deviceId`, `hostWelcome`, `hostPersonaStatements`) gets a written reason, or gets signed.
- [ ] **Step 3:** Run. Expected: FAIL.
- [ ] **Step 4:** Implement it. Bump `ProtocolVersion` by 1 if any frame changed, and the PR says which.
- [ ] **Step 5:** Run `G` + `:examples:test :kuilt-cluster:jvmTest` (PASS). Run `updateKotlinAbi` and add the cookbook entry. Commit: `session: a persona hosts and honours its own passes (#3907)`.

---

## Slice 6: choosing a persona, and ids per persona

### Task 6.1: `ActAs`, a required provider on every room factory and cluster entry point

The spec now fixes the shape (§ Rooms, *Choosing a persona*), so this task has no design wall.

**Files:**
- Create: `kuilt-session/…/ActAs.kt`.
- Modify:
  - `Room.kt`, `SeamRoom.kt` (`SeamRoomFactory`, `SeamHostRoomFactory`, `electLobby` at `:325`), `election/ElectionLobby.kt` (`awaitRoom` at `:173`), `RoomHost.kt`, `RoomDevice.kt`;
  - `kuilt-nw/…/NwRoomHost.kt`, `kuilt-multipeer/…/MultipeerRoomHost.kt`, `kuilt-websocket/…/KtorRoomHost.kt`;
  - `kuilt-cluster/src/commonMain/…/ClusterClient.kt` (`CoroutineScope.clusterClient`, `:264`), `kuilt-cluster/src/jvmAndAndroidMain/…/ServerCluster.kt` (the factories at `:282`, `:314`, `:369`);
  - every caller in tests, samples and `:examples`.

**Depends on:** 3.2.

**Interfaces:**
- `public sealed interface ActAs`, with two arms:
  - `public data object Device`
  - `public class Persona(public val persona: StoredPersona)`

  8.1 adds `Ephemeral`. There is no overload taking a bare `PersonaId`.
- Every room factory takes `actAs: () -> ActAs` as a required constructor parameter. It is read once at each `join`, `host` and `electLobby`; the election reads it before deciding host or joiner.
- A room keeps the `ActAs` it was made with for every adopt, resume and readmit.
- `clusterClient(…, actAs: ActAs)` and the `serverCluster` factories take a required `actAs`.
- `RoomDevice.of(store, actAs)` picks the signing key.

- [ ] **Step 1: Write the failing tests.**
  - `actAsDeviceIsTodaysBehaviour`: a join and host round trip sends frames byte-identical to `main`'s, captured as a fixture first.
  - `providerIsReadOncePerJoinHostAndElection`.
  - `switchingPersonaMidRoomNeverReadmitsTheSeatAsSomeoneElse`: the provider changes after join, then a resume and a readmit both keep the original `ActAs`.
  - `electionFixesTheChoiceBeforeDecidingRole`.
  - `clusterClientCarriesItsActAs`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it, and migrate every caller to `{ ActAs.Device }`.
- [ ] **Step 4:** Run `G` + `checkKotlinAbi` + `:examples:test :kuilt-cluster:jvmTest` (PASS). Run `updateKotlinAbi`, and confirm in the dump diff that no entry point defaults `actAs`. Add the skill row and cookbook entry. Commit: `session: who to act as is a required provider on every room and cluster entry point (#3907)`.

### Task 6.2: `deviceId` derived from `ActAs`

Decided 16 has been rewritten: kuilt owns the per-persona id, and there is no per-persona provider.

**Files:**
- Modify: `SeamRoom.kt` (`joiningDevice()`), the `Member.kt` KDoc.
- Test: `PersonaDeviceIdTest.kt`.

**Depends on:** 6.1, 3.2, 5.2.

The id sent comes from the `ActAs`:
- `ActAs.Device`: the factory's existing `deviceId: () -> String` provider, unchanged.
- `ActAs.Persona`: `persona.localDeviceId`, and the provider is not called.
- `ActAs.Ephemeral` (8.1): no id.

- [ ] **Step 1: Write the failing tests.**
  - `personaJoinSendsItsLocalDeviceIdAndNeverCallsTheProvider`.
  - `twoPersonasSendTwoIds`.
  - `deviceJoinStillCallsTheProvider`.
  - The KDoc says an app that keeps one id in its own frames links its personas above kuilt.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it.
- [ ] **Step 4:** Run `G` + `:examples:test` (PASS). Run `updateKotlinAbi` and add the cookbook entry. Commit: `session: the device id comes from the persona (#3907)`.

### Task 6.4: An explicit election priority

A key-derived peer id removes the lever apps use today to bias an election by peer-id prefix (spec § Rooms). So the explicit input must land before 6.3 changes the ids.

**Files:**
- Modify: `election/SeamElectionLobby.kt`, `election/LobbyMessage.kt` (if the priority travels), `SeamRoom.kt` (`electLobby`).
- Test: `ElectionPriorityTest.kt`.

**Depends on:** 6.1.

**Interfaces:** `electLobby(pattern, priority: Int)`. The priority is required and has no default; existing callers pass `0`. A higher priority wins, and ties fall back to today's rule.

- [ ] **Step 1: Write the failing tests.**
  - `higherPriorityBecomesHost`.
  - `tieFallsBackToTodaysRule`.
  - `priorityIsIndependentOfPeerId`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it. Bump `ProtocolVersion` if a lobby frame changes. It did (`LobbyMessage.Priority`), and 6.4 took 10, first in the chain, ahead of 5.2, 5.3 and 5.5 (#4058).
- [ ] **Step 4:** Run `G` + `:examples:test` (PASS). Run `updateKotlinAbi` and add the cookbook entry. Commit: `session: an explicit election priority (#3907)`.

### Task 6.3: Peer ids per (persona, room), chosen through `weave`

**Ruled (Iain, 2026-12-01): approved, with a sizing step only.** Step 1 posts the loom inventory and the proposal, then **proceeds** without waiting. It stops only if the change touches more looms than the inventory below expects, or changes a wire frame.

**Design wall (reduced to sizing), on the fabric change only.** The spec settles the behaviour. The peer id is:
- deterministic per (persona, room), so it survives a restart;
- chosen through `weave`, not by building a loom per persona;
- always overridden by an explicit caller peer id;
- exposed before any configuration needs it.

On a keyed hub link, the label stays the caller's. Step 1 sizes the change and posts it:
- list every `Loom` whose `selfId` is fixed at construction (`KtorClientLoom.selfPeerId`, `NwLoom.selfId`, …) and what each needs;
- propose a per-session `selfId` on `Rendezvous`;
- propose the derivation, for example base58 of the first 16 bytes of `SHA-256(persona device key ‖ room id or tag)`, prefixed so it never collides with `freshPeerId()`.

**Files:** per the ruling.
- Test: `PersonaPeerIdTest.kt`.

**Depends on:** 6.2, 6.4. It also waits on 7.2 in the `ProtocolVersion` chain if a frame changes.

**Interfaces:**
- `SeamRoomFactory.derivedPeerId(actAs: ActAs, room: RoomId): PeerId`, exposed before join so a caller can configure with it.
- `join(…, peerId: PeerId?)`. The explicit id wins. This is the one nullable here, and it selects between two values rather than gating behaviour.

- [ ] **Step 1:** Post the sizing and the proposal, then proceed. Stop only on the two conditions above.
- [ ] **Step 2: Write the failing tests.**
  - `derivedPeerIdIsStableAcrossARestart`: a new factory over the same stores gives the same id.
  - `twoPersonasInOneRoomGetDifferentIds`.
  - `onePersonaInTwoRoomsGetsDifferentIds`.
  - `explicitPeerIdAlwaysWins`.
  - `derivedIdIsAvailableBeforeJoin`.
  - `switchingPersonaDoesNotTearDownTheFabric`: the loom's advertiser and hub link stay up.
  - `keyedHubLabelStaysTheCallers`.
- [ ] **Step 3:** Run. Expected: FAIL.
- [ ] **Step 4:** Implement the ruled change.
- [ ] **Step 5:** Run `G` + `checkKotlinAbi` if `:kuilt-nw` moved + `:examples:test` (PASS). Run `updateKotlinAbi` and add the cookbook entry. Commit: `session: peer ids per persona and room (#3907)`.

### Task 6.5: Two personas on one device send nothing in common

**Files:**
- Test: `kuilt-conformance/…/RoomConformanceSuite.kt` (`twoPersonasOnOneDeviceSendNothingInCommon`).

**Depends on:** 6.2, 6.3.

- [ ] **Step 1: Write the test.** One device joins room 1 as A and room 2 as B, and an unrelated device C joins both. Capture every byte A, B and C send through admission and one app frame. Assert that no 8-byte run, at any offset, appears in both A's and B's captures unless it also appears in C's.
- [ ] **Step 2: Positive controls.**
  - `sharedDeviceIdIsCaught`: an `ActAs.Persona` whose two personas share a `localDeviceId`, through a test-only constructor; the check reds.
  - `sharedPeerIdIsCaught`: one explicit peer id for both; the check reds.
- [ ] **Step 3:** Run. Expected: the main test PASSES on the 6.2/6.3 code, and both controls red. Revert 6.2's derivation locally, confirm the main test reds, and restore it.
- [ ] **Step 4:** Run `G`. Commit: `conformance: two personas on one device send nothing in common (#3907)`.

---

## Slice 7: hub links

### Task 7.1: `DeviceProof` v2

**Files:**
- Modify: `DeviceProof.kt`, `DeviceProofGate.kt`.
- Test: `DeviceProofTest.kt`, `DeviceProofGateTest.kt`.

**Depends on:** 0.2, 2.5, 5.0.

The v2 layout carries the persona id, the key, the pass and the nonce signature, and **no graph**. The graph arrives in the first frame after the upgrade, or comes from the host's `PersonaCache` (spec § Rooms, *Hub links*). v1 stays readable (Decided 30).

The v2 signature covers the subject, the persona id, the audience, the path (`resource`) and the nonce (F6, #3990). A signature that leaves out the persona id lets the network move a victim's key into a persona of its own and re-label the victim's hub link.

- [ ] **Step 1: Write the failing tests.**
  - Golden v2 vectors, with and without a persona.
  - `changedPersonaIdIsBadSignature` (F6): a golden v2 vector with its persona id changed gets `DeviceProofVerdict.BadSignature` from the gate.
  - `v2UrlFitsTheRequestLineBudget`, measured against 5.0's figure.
  - `gateProvesAPersonaWhenTheGraphShowsTheKeyValid`.
  - `gateUsesTheCacheWhenNoGraphFrameArrives`.
  - `gateRefusesARevokedPersonaKey`.
  - `v1DeviceProofStillAccepted`.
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
  - `graphPartIsTheFirstFrameAfterUpgrade`.
  - `keyedPeerIdKeyIsThePersonaDeviceKeyAndLabelIsTheCallers`.
  - `eachPersonaGetsItsOwnLink`.
  - `v1DialerStillAdmittedAsDevice`.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it. Bump `ProtocolVersion.CURRENT` and `MAX_SUPPORTED` by 1 over 5.5's number.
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

Retirement completes locally with no host reachable. A bee host serves exactly one board and ends with it (spec § Rooms).

- [ ] **Step 1: Write the failing tests.**
  - `retireWorksOfflineWithNoHostToTell`: no network, an empty `hostsToTell`, and the tombstone is kept.
  - `retirementKeepsATombstoneOnTheOwnersDevices`.
  - `retirementPrunesPassesNamingThePersona`.
  - `hostsToTellAreEveryIssuerOfAHeldPass`.
  - `recoveryMethodsToOfferServeOnlyThisPersona`.
  - `retiredPersonaIsRefusedByAHostThatHeardIt`.
  - `retiredPersonaIsStillAdmittedByAHostThatNeverHeard`, which pins the limit the spec states.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3:** Implement it.
- [ ] **Step 4:** Run `G` + `:examples:test` (PASS). Run `updateKotlinAbi` and add the cookbook entry. Commit: `identity: retiring a persona, with its tombstone and clean-up answer (#3907)`.

### Task 8.3: Browser passkeys as a recovery method (wasmJs, Decided 31)

**Files:**
- Create: `kuilt-identity/src/wasmJsMain/…/BrowserPasskeys.kt`, `commonMain/…/CosePublicKey.kt` (internal: COSE_Key EC2 P-256 to `DidKey`).
- Modify: `kuilt-identity/build.gradle.kts`, for the virtual-authenticator task.
- Test: `CosePublicKeyTest.kt`, `wasmJsTest/…/BrowserPasskeysTest.kt`, `BrowserPasskeysVirtualAuthenticatorTest.kt`.

**Depends on:** 1.3 (its ruling), 2.3, 3.10, 8.2.

**Interfaces:**
- `public sealed interface PasskeyAvailability`, with these arms:
  - `Available`
  - `RpIdIsAnIpAddress`, because a WebAuthn RP ID cannot be an IP, so a LAN-IP board never holds a passkey
  - `InsecureContext`
  - `Unsupported`
- `public object BrowserPasskeys`, with three members:
  - `availability(rpId: String): PasskeyAvailability`;
  - `suspend fun create(rpId: String, userName: String): BrowserPasskey`, through `navigator.credentials.create`, ES256 only;
  - `recoveryKeySource(rpId, userName): RecoveryKeySource`.
- `public class BrowserPasskey(public val credentialId: ByteArray, override val key: DidKey) : StatementSigner`. Its `sign` calls `navigator.credentials.get` with the unpadded base64url of the layout's hash as the challenge, and returns a `SignatureKind.WebAuthn` signature.

Native passkeys stay in phase 4.

**The rpId must be dedicated to persona signing and never used for ordinary logins.** Verification cannot enforce this: a login assertion and a persona-statement assertion are both a touch over a challenge the page chooses, so a relying party that also does logins could set a login challenge to the hash of a recovery statement it wrote. `create` and `recoveryKeySource` say so in their KDoc, and slice 9's guide says it (Iain's amended ruling on #3924).

- [ ] **Step 1: Write the failing tests.**
  - `coseEc2P256ConvertsToTheSameDidKeyAsTheRawPoint`: fixtures from a real attestation.
  - `coseWithAnotherCurveOrAlgorithmIsRefused`.
  - `ipRpIdIsUnavailable`: both IPv4 and IPv6.
  - `localhostIsAvailable`.
  - In wasmJs, over a fake `navigator.credentials`:
    - `createReturnsTheCredentialsKey`
    - `signProducesAWebAuthnSignatureThatVerifies`
    - `inceptWithABrowserPasskeyCommitsItAndARecoverySignedRetireCounts`
- [ ] **Step 2: The real browser.** Register `:kuilt-identity:wasmJsBrowserPasskeyTest`, which exists only under `-Pidentity.webauthn.tests=true`. It installs a CDP virtual authenticator (`WebAuthn.addVirtualAuthenticator`) before the run, and its test first asserts the authenticator is present (the rig fired).
- [ ] **Step 3:** Run them. Expected: FAIL.
- [ ] **Step 4:** Implement it. `recordRecovery` stores the credential id (3.10).
- [ ] **Step 5:** Run `G` + `:kuilt-identity:wasmJsTest`, then the virtual-authenticator task once; paste its count. Run `updateKotlinAbi`, then add the skill row and a cookbook entry ("protect a board with Touch ID or a passkey" routes to `BrowserPasskeys`). Commit: `identity: browser passkeys as a persona recovery method (#3907)`.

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

**Depends on:** 8.3, 6.5, 7.2. Not 10.1 (Iain, 2026-12-01): phase 1's docs must not wait on his go for the v1 drop. 10.1 fixes any doc line about the v1 overlap.

- [ ] **Step 1:** Write the section top-down, following AGENTS.md's "Write top-down" and `docs/voice.md`.
  - **The first screen is plain language** and carries two stories:
    - fireworks-compose's "many names across my devices": one person, three names, phone and laptop, nobody can tell they are one person;
    - bee's "me, my agent, a throwaway whiteboard".
  - **Depth comes after.** These sub-pages cover:
    - devices and ranks (trusted and ordinary);
    - pairing and recovery, as coming phases;
    - revocation, with what it does and does not protect, taken from the spec's section of that name;
    - ephemeral and scoped personas, including a board served over plain HTTP on a LAN;
    - protecting a board with a browser passkey, why a LAN-IP board cannot hold one, and that the passkey's rpId must be dedicated to persona signing and never used for ordinary logins, because verification cannot enforce it.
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

**Depends on:** 5.5. It needs the shapes as built, not as planned. Amendments (2.4) are phase 4's, so the doc describes them as planned, not as built.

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

**Depends on:** 8.3, 6.5, 7.2. Not 10.1 (Iain, 2026-12-01): phase 1's docs must not wait on his go for the v1 drop. 10.1 fixes any doc line about the v1 overlap.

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

## Slice 10: closing the wire chain

### Task 10.1: Drop the v1 wire (Decided 30's final bump)

**Gate: Iain's explicit go.** Dropping v1 strands every consumer that has not moved, so the PR body states each consumer's status in plain words, without linking other repositories (AGENTS.md references policy).

**Files:**
- Modify: `Challenge.kt`, `AdmissionProof.kt`, `DeviceProof.kt` (remove v1 decode), `ProtocolVersion.kt` (`MIN_SUPPORTED` = `MAX_SUPPORTED` = `CURRENT`, each +1), and the session and websocket paths that still accept v1.
- Test: the v1 tests flip, from `…StillDecodes` / `…StillAdmitted` to `…IsRefused`.

**Depends on:** 5.5, 6.3, 6.4, 7.2, 8.1, 8.2, 8.3. It is the last link of the `ProtocolVersion` chain.

- [ ] **Step 1:** Flip the v1 tests. Expected: FAIL.
- [ ] **Step 2:** Remove the v1 paths and bump.
- [ ] **Step 3:** Run `G` + `:examples:test :kuilt-cluster:jvmTest` (PASS). Run `updateKotlinAbi`, and note the dump change in the PR. Commit: `session: drop the v1 admission and hub proofs (#3907)`.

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
| § Testing's three room-conformance checks | 5.4, 5.5, 6.5 |
| Decided 16 (kuilt-owned `localDeviceId`) | 3.2, 6.2 |
| Decided 24 and § Rooms on peer ids, and the election priority | 6.3, 6.4 |
| Decided 30 (overlap, then one drop) | the constraints, 5.2, 7.1, 7.2, 10.1 |
| Decided 31 (browser passkeys) | 8.3 |
| `Member.persona` on every roster | 5.2 |
| Whole-device `forget()` | 3.8, 3.9, 3.10 |
| Hub URL budget, graph in the first frame | 5.0, 7.1, 7.2 |
| Ephemeral over insecure HTTP; a pass held in memory | 8.1 |
| Retirement offline | 8.2 |
| `RevocationList` writes v1 until it must | 4.2 |
| Sealed `GrantTrust` inputs | 2.5, 4.3 |
| Phase-3 room in Grant v2's parent slot | 4.1 |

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
  - the `ProtocolVersion` chain is serialised (6.4 = 10, then 5.2 → 5.3 → 5.5 from 11, then 7.2 → 6.3 → 10.1);
  - 2.1 is split from the proof (2.2).
- `revokedPersonaKeyIsRefused` moved to 5.4.
- 6.3 has positive controls and an 8-byte window at any offset.
- 3.2 follows the spec's pending-handle rule.
- The design-wall answers are written in as proposals.
- The freeze issues are settled: no root `dot` or `persona` on `PersonaStatement`, and the grace window comes from the inception.

### Consumer-review revision (spec `1162536868`), what changed

- **Revised tasks:**
  - 3.2: `localDeviceId`.
  - 3.10: `forgetAll`.
  - 4.2: v1 writes.
  - 4.3: sealed `GrantHost` and `GrantPresenter`.
  - 5.0: the URL budget.
  - 5.2: the third member sees the persona; a v9 replay.
  - 6.1: an `actAs` provider; `electLobby` and `awaitRoom`; the cluster entry points. No longer a design wall, since the spec fixes the shape.
  - 6.2: derived ids, no provider.
  - 6.3: deterministic, through `weave`; an explicit id wins.
  - 7.1 and 7.2: the URL carries four items; the graph comes in the first frame or from the cache; v1 is kept.
  - 8.1: a software key without `SubtleCrypto`; a pass held in memory; a reload is a stranger.
  - 8.2: offline.
- **New tasks:**
  - 2.5: `PersonaCache` moves to `:kuilt-identity` ahead of 4.3, which needs the type.
  - 6.4: the election priority.
  - 6.5: the unlinkability check, split from 6.3.
  - 8.3: browser passkeys.
  - 10.1: drop v1.
- **Rationale removed:** the plan carries no fireworks-compose#3862 or server-pool rationale.


### Gaps found

1. ~~The B1–B5 counterexamples are not supplied.~~ Supplied in 0.2's table.
2. **§ Rooms contradicts § Size.** § Rooms still says a joiner presents "every revocation … it knows". § Size says a minimal proof, never every revocation. The plan follows § Size (2.2, 5.0).
3. **Stale wording in the spec.** § Testing and § *Left to the builder* still say "the two earlier rule sets" and "the two reviews"; there are now three. § Rejected's second-draft entry still says "rules 1–9".
4. **What "a check" means before reclaiming an orphan handle.** The spec does not say. The plan re-binds a handle from its stored head and otherwise leaves reclaiming to an explicit app call (3.2).
5. **No cross-process lock on the iOS Keychain.** A fork there is an alert under Decided 28; the KDoc states it. Android keeps the head in a file and takes a `FileChannel.lock` on a per-handle `.lock` file beside it (3.6).
6. **WebAuthn field checks** (1.3).
7. **Amendment signature collection** (2.4, moved to phase 4).
8. **Android's sealing key below API 31** (3.6).
9. **`DepartedMembers` keying** (5.5).
10. **Per-persona peer ids** (6.3).
11. **The `ActAs` API** (6.1).
12. ~~**Where the proof rides, and chunking** (5.0).~~ Ruled on #3944: spec Decided 32.

Gaps 6–12 are design walls, each with a proposal written in.
13. **The derived peer id's room input is unsettled.** The spec says per (persona, room). A host making a new room from a `Pattern` has no tag until `weave`, and `RoomId` is optional, so what "room" means for the derivation is left to 6.3's wall.
14. **`ActAs.Device` keeps the app's own `deviceId` provider.** The spec's Decided 16 speaks only of personas; the plan keeps today's behaviour for a device acting as itself (Decided 17).
15. **10.1 strands consumers that have not moved.** The spec says "when the chain ends" but names no condition, so the plan makes it Iain's explicit go.
16. **The test rigs for 8.1 and 8.3 are unproven.** 8.1's real insecure-context run needs Karma served over HTTP on a non-loopback address, and 8.3's real-browser run needs a CDP virtual authenticator under Karma. Both are task-gated, and each must assert its rig fired. If Karma cannot reach CDP, the fallback is a Playwright-driven page, which `:kuilt-identity`'s WebKit task already pulls in.
17. **Whether the election priority travels in a lobby frame** decides whether 6.4 bumps `ProtocolVersion`.
