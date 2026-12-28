---
paths:
  - "**/*.kt"
---
# Kotlin source

Moved out of `AGENTS.md`. These apply to every Kotlin change, production and test alike; the
rules for tests alone are in `tests.md` beside this file, and the rule for a new public primitive
is in `docs-sync.md`.

- **`explicitApi()` is enforced** (set in the `kuilt.kmp-library` convention
  plugin). Every public declaration needs an explicit visibility modifier or the
  build fails. New public types get `public`.
- **Internals shared across a module split take a `@…InternalApi` opt-in marker, and nothing
  else does.** When one module has to read another's internals — `:kuilt-heddle`'s control plane
  reading `:kuilt-heddle-core`'s ledger, for instance — `internal` cannot cross the boundary, so
  make those declarations `public`, annotate them with a
  `@RequiresOptIn(level = ERROR)` marker that says there is no stability promise
  (`HeddleInternalApi` is the pattern), and opt in through `compilerOptions.optIn` in the
  modules that need them. The ABI dump shows them; do not filter them out. It is not a way to
  publish an API you are unsure about: Java callers ignore opt-in, so it only marks the surface.
- **Spec-critical refactors get a spec-conformance review, not just a behavior-preservation
  review** — see `.claude/rules/consensus.md`.
- **A documented fixed width is enforced in the wire type's `init { require(...) }`, not in the
  decoder** — see `.claude/rules/fabrics.md` (its exemplars `LogRecord`/`SpanRecord`/`MetricKey` live
  in `:kuilt-otel`).
- **After fixing anything, ask what the fix itself is now unpinned on.** The same defect recurs one
  level up, and on the `:kuilt-bolt` epic it landed *inside* the fix for the previous instance twice.
  Make it the explicit closing step of every fix and every review: name the property the fix now rests
  on, and whether anything reds when that property breaks. Carrying the question is what caught a fix
  whose obvious implementation would have re-vacuated the very property it repaired.
- **Then ask the converse: what does this fix now INVALIDATE?** A different question, and the one
  that is *not* answerable by reading the diff — the claims a change falsifies are usually in files
  it never touched, so nothing in review puts them in front of you. Three instances landed on
  2026-09-05 alone, one created and caught the same afternoon. The sharpest: #2634 made the seam
  **decorators** publish a payload budget without enforcing it, and several hundred lines away
  `Seam.kt` still said the over-budget obligation is *"one every in-tree seam that publishes one now
  meets"* — true while only fabric seams published a budget, false the moment the decorators did
  (#2644). The other two were **citations**, which are the cheap half of the same class: a comment
  naming `#N` asserts a world-state, so a CLOSED issue silently inverts the claim it backs (#2419
  citing closed #1539; #2634 citing closed #2069). A citation to an issue is fine as *provenance*
  for where a principle was established — it is a claim only when it says the work is outstanding.
  So the closing step is to grep for the **concept** you changed rather than the files you edited,
  and re-read every claim and open-issue citation that lands.
  The **citation** half has a backstop: `.github/workflows/citation-staleness.yml` runs
  `.github/scripts/stale-citations.sh` nightly and opens a tracking issue when a comment says work
  is outstanding under an issue that has since closed. It is deliberately **not** in `ci-required` —
  the verdict needs GitHub's issue state, which no offline Gradle task can resolve, and a stale
  citation is not a reason to block someone else's merge. It triggers only on the four verbs that
  take an issue as their grammatical object (`tracked by`, `blocked on`, `deferred to`,
  `stays open under`); the looser "openness word near a number" formulation was measured at ~57%
  precision on this tree, every false positive being `open` attached to a *seam* or a *gap*, so it
  is not the trigger. A deliberate provenance citation to a closed issue clears with a line-tight
  `ALLOW-staleCitation: <reason>`, reason mandatory. **It does not see the larger half** — the
  `Seam.kt` shape above, a claim falsified while its issue is still OPEN, and any outstanding-work
  claim phrased some other way. Grepping the concept is still the mechanism; this automates only
  the cheap half, and the script's header lists what it misses.
- **Coroutine test determinism:** types that own a `CoroutineScope` take an
  injectable dispatcher (production default), or inherit `currentCoroutineContext()`;
  tests inject a test dispatcher rather than letting a real production dispatcher run
  under `runTest` (the cause of a past Kotlin/Native flake). Use
  `StandardTestDispatcher(testScheduler)` (FIFO at each virtual instant) for any
  system with concurrent timers + messages — e.g. `RaftNode`'s election/heartbeat
  loops, which switched to it in #383; `UnconfinedTestDispatcher(testScheduler)` is
  fine only where eager-inline ordering doesn't matter. See
  `docs/testing-coroutine-determinism.md`.
  - **Multi-node / consensus tests run through the canonical simulation harness — never hand-roll
    one** — see `.claude/rules/consensus.md` (cited from heddle and warp tests too).
  - **A seeded generator must impose its own total order on any collection it walks.** The sibling
    of the per-node seeded election RNG rule in `.claude/rules/consensus.md`, and the half that is
    invisible when it breaks: `Random(seed)` is
    portable across targets, `HashSet`/`HashMap` iteration order is **not** — bucket layout differs
    between the JVM and Kotlin/Native, so the *same seed* walks a *different trajectory* on each
    target. Sort at the point the generator walks it (`state.store.entries.keys.sorted()` in
    `CausalDotMapConvergenceTest`, `chargersIn` in `EntitlementLedgerConservationTest`) — in the
    **test**, not in the production accessor, which has no reason to pay for it.
    `forbidHashOrderedSeededDraw` in the root build (wired into `check`) catches the greppable
    half — a `.random(`/`.shuffled(` whose receiver came, inline or via a local two lines up, from a
    `Map` view or a `HashSet` — with no baseline (there is nothing to grandfather) and an
    `// ALLOW-hashOrderedDraw: <reason>` escape hatch whose reason is mandatory. **Its green is
    evidence about explicit `Set`/`Map`-view draws and nothing else.** The hazard is not limited to
    an explicit `HashSet`: any draw or branch keyed on `Map.keys`, `Set` iteration or `groupBy`
    output over a hash-backed collection has it, and **that set is not greppable by container
    name** — `groupBy` returns a `LinkedHashMap`, so its non-determinism lives one hop away in its
    input, where no scan can see it. Taint also does not cross a helper or a function return, and
    `.first()`/`.last()`/`[i]` are deliberately not treated as draws (measured: including them took
    the population from 1 real site to 15, the other 14 benign). So the tell you still have to spot
    by eye is a `.random(`/`.first()`/`[i]` whose receiver came out of a `Set` or a `Map`'s entries
    rather than out of a `List` the test built.
    Two properties make this the nastiest failure shape in the repo. **It is invisible in the
    number** — nothing about `0 / 80` hints the walk is target-dependent — and **it inverts the
    usual asymmetry**: "green on JVM, red on native" normally means a native bug; here it means the
    JVM measurement was not measuring the thing at all. It also defeats the standard vacuity drill,
    since a control derived from the JVM observation can sit *inside* the breach the other target
    reaches. Measured on #2592: the honest arms of `EntitlementLedgerConservationTest`, which never
    reach the unordered draw, were byte-identical on JVM and `macosArm64` while the under-acked
    arms, which do, disagreed on every counter from one seed.
  - **No real-dispatcher defaults.** A factory/helper that owns a scope makes the
    `scope`/dispatcher a **required** parameter — never `= CoroutineScope(Dispatchers.Unconfined)`
    or similar. A default real dispatcher silently decouples the work from `runTest`'s
    virtual clock; a `backgroundScope` (lazy `StandardTestDispatcher`) silently breaks
    tests that assume eager delivery. Both bit us; required injection makes the caller choose.
  - **Production dispatchers are banned in test sources** (`Dispatchers.{Unconfined,Default,IO,Main}`,
    `GlobalScope`), enforced by `forbidProductionDispatcherInTests` in the root build (#1934). The
    rare deliberate real-threading harness (a true-parallelism stress test, a callback-thread
    regression test, a `runBlocking` benchmark) declares itself with a line-tight
    `// ALLOW-realDispatcher: <reason>` on its `import kotlinx.coroutines.Dispatchers`, and the
    reason is mandatory. **An `@Suppress("…")` is not a mechanism here** — those name detekt rules,
    and the repo has no detekt (#2540). Even when it did, `ForbiddenMethodCall` was configured
    nowhere and never fired (#1329, 21 such annotations swept by #1934), and
    `@file:Suppress("ForbiddenImport")` named a rule that only ever reached `jvmTest` and the two
    `androidUnitTest` source sets. The marker is the only mechanism.
  - **Thread-safety of scope-owning types — use real primitives, never single-thread confinement.**
    kuilt is a genuinely multi-threaded library: a scope-owning type (`Seam`/`Loom`/`Room` impl) MUST be
    correct under a **multi-threaded** dispatcher. Guard shared mutable state (`var`s, mutable collections)
    with **explicit, local primitives** — atomicfu `reentrantLock` (suspend calls kept *outside* the locked
    section) or `kotlinx.atomicfu` atomics, or genuinely thread-safe structures (`Channel`, `MutableStateFlow`).
    **Do NOT use `Dispatchers.X.limitedParallelism(1)` + `withContext` as a substitute for mutual exclusion.**
    Relying on single-threaded dispatch to serialize access to otherwise-unguarded state is a banned *retreat*:
    it conflates scheduling with locking, masks races under test dispatchers (everything is serial under
    `runTest`), and breaks the instant the type runs on a real multi-threaded scope. Correctness must be a
    local, explicit property of each field — never an emergent property of where coroutines happen to run.
    The review question: *"is this still correct if the dispatcher is multi-threaded?"* If no, it needs a
    lock/atomic. **Still legitimate** (proper primitives, not confinement crutches): a single dedicated writer
    coroutine draining a `Channel` for FIFO ordering; the single-collection `incoming` contract (ADR-034, one
    event loop per session); running coroutines on an injected dispatcher purely for *scheduling*. The line: a
    dispatcher may decide *where* work runs, but must never be the *only* thing preventing a data race.
    Exemplars: `Quilter`/`SeamRoom`/`CompositeSeam` (lock-guarded). `CompositeSeam`/`CompositeLoom`'s
    old `limitedParallelism(1)` confinement is gone — migrated to `reentrantLock` + `SeamStateGate`,
    and the #2752 audit found no use left in either file — so do not cite it as the shape to avoid;
    the dispatcher *defaults* in `:kuilt-tcp`/`:kuilt-websocket` are scheduling, which is permitted.
- **Exception discipline — never swallow cancellation.** Bare `runCatching` is banned in any
  `suspend`/coroutine context: it catches `CancellationException` and turns a structured-concurrency
  cancel into a normal `Result`, a silent bug. What replaces it turns on one question — **whose
  cancellation would this be, mine or the callee's?** Mine must propagate. But a callee can *mint*
  one and throw it at me while my job stays perfectly alive: `withTimeout` inside a
  consumer-authored `Seam.close`/`sendTo`/`Loom.weave` throws `TimeoutCancellationException` **to
  its caller** without cancelling that caller. Rethrowing *that* one is #1834, and it is maximally
  silent — the escaping throwable *is* a `CancellationException`, so my coroutine is **cancelled
  rather than failed**: no handler runs, no stack trace, and every obligation behind the guard is
  skipped.

  **`currentCoroutineContext().ensureActive()` is the discriminator.** It throws only when *this*
  job really is cancelled and falls through on a callee-minted one; type cannot tell the two apart,
  which is why `runCatchingCancellable { … }` (`:kuilt-core`) rethrows both. So the full form is
  `try { … } catch (_: Throwable) { currentCoroutineContext().ensureActive(); logger.debug { … } }`,
  and **unshielded, with anything the caller still owes following the guarded call, it is the only
  correct guard.** The trigger is *"does work follow"*, **not** *"is it a loop"*: #1834 first scoped
  itself to two multi-item loops and was wrong about three single-item closes.
  `MeshSeam.closeBestEffort` carries the full argument; `CompositeSeam.reconcile` and `SeamRoom`'s
  admit fan-out writer are the others. There are exactly two legitimate elisions of it:

  - **`runCatchingCancellable`, where a wrong rethrow costs nothing** — a best-effort call with no
    obligation behind it (`runCatchingCancellable { seam.broadcast(frame) }.onFailure { logger.debug { … } }`),
    or one on `sendTo`/`broadcast`/`weave`, which the contract forbids to mint at all — there the
    elision rests on the callee's obligation rather than on consequence. This stays the default for
    ordinary best-effort sends.
  - **A plain `catch` inside `withContext(NonCancellable)`** (#1803, #1824) — the degenerate case:
    my job cannot be cancelled there, so `ensureActive` is dead code and every reachable
    `CancellationException` is necessarily callee-minted. One guard **per** cleanup item; that bans
    `runCatchingCancellable` **and** the hand-written `if (e is CancellationException) throw e`,
    either of which aborts the very cleanup the shield exists to guarantee.
    `NwLoom.discardUnreturnedSeam` and `CompositeSeam.discardOrphanedPly` are the patterns.

  ```kotlin
  // Unshielded, work follows: `ensureActive` is LIVE — my own cancel ends the loop, a minted one doesn't.
  losers.forEach { conn ->
      try { conn.close() } catch (_: Throwable) { currentCoroutineContext().ensureActive() }
  }
  // Shielded: `ensureActive` could never fire, so this is the same guard with the dead branch elided.
  withContext(NonCancellable) {
      seams.forEach { seam ->
          try { seam.close() } catch (failure: Throwable) { logger.debug { "close failed: $failure" } }
      }
  }
  ```

  **A NARROW catch is not a safer one — `catch (e: IllegalStateException)` swallows cancellation
  too.** Every shape above is a *broad* catch, which is precisely why the eight sites #2535 found
  sat here unremarked: this one is specific, it names a plausible exception, and it looks nothing
  like the thing this section warns about. The receipt is one line —

  ```
  IllegalStateException.class.isAssignableFrom(java.util.concurrent.CancellationException.class) == true
  ```

  — so a `CancellationException` **is** an `IllegalStateException`, and an arm catching one catches
  both. In a test the cost lands on the *diagnosis* rather than the behaviour, which is what makes
  it invisible: an arm with an assertion in it throws an `AssertionError` **instead of** the
  `TimeoutCancellationException` the wedge harness watches for, so a hung test reports a failed
  assertion inside the arm and the dump that would have named the wedge is destroyed. Measured, on
  a real hang. Same remedy as everywhere else — `currentCoroutineContext().ensureActive()` at the
  top of the arm — unless nothing inside the `try` can suspend, in which case keep the arm and say
  so in a line-tight `// ALLOW-ise: <reason>` marker. The reason is not paperwork: it is a claim
  that stops being true the moment that body gains its first suspension point.

  If a cancellable bound (`withTimeout`/`withTimeoutOrNull`) intervenes *inside* the shield, its
  premise is false at that position — hoist the `try`/`catch` outside the bound rather than
  swallowing within it. **On most of this the prose is the enforcement.** Three `check`-wired root
  guards scan lexically, and all three are backstops rather than proofs. Two cover production
  `*Main` sources. `forbidRunCatchingCancellableUnderNonCancellable` looks for the
  `runCatchingCancellable` **token** inside a shield: it cannot see the hand-written rethrow, and
  sees neither form when reached through a helper called from the shield.
  `forbidCancellationRethrowAroundBound` (#2292) takes the one **unshielded** case where the
  ambiguity is decidable — a rethrow written *directly around a `withTimeout`*, where the
  cancellation reaching it can only be the bound's own — in both its `try`/`catch` and its
  `runCatchingCancellable` spellings. It also takes the opposite mistake (#4393), any
  `catch (…: TimeoutCancellationException)`: a caller's own shorter `withTimeout` arrives as the
  same type and is reported as yours, and so does a `withTimeout` inside your block. An
  `ensureActive()` in that clause does **not** fix it and does not clear the guard (#4406). It asks
  whether your *caller* cancelled you, which settles the first case only: a timeout from inside the
  block leaves your job active, so it falls through and is reported as your own expiry. Use
  `withTimeoutOrNull(…) ?: throw …`, which answers `null` only for its own expiry. If the block can
  itself return `null`, bound its type `T : Any` or wrap the result, so the two stay apart. The third,
  `forbidCancellationSwallowingCatch` (#2598), covers the narrow-catch shape above across the WHOLE
  tree, production and test: it clears an arm carrying `ensureActive()`, an arm sitting behind an
  earlier `catch (…: CancellationException) { throw … }` on the same `try`, or an `// ALLOW-ise:`
  marker with a non-empty reason. It is the one of the three that is not production-only, and
  deliberately so — in a **test** a swallowed cancellation costs the *diagnosis* (the hang report is
  destroyed); in **production** it costs *behaviour* (the cancel is never observed and the coroutine
  carries on), which is the stronger case, not the weaker one. Everywhere else unshielded the two cancellations
  really are lexically ambiguous, and one helper hop defeats every one of the three.
  `ensureActive()` remains the only thing that decides it at runtime.

- **A long-lived pump is launched through `Flow.pumpIn` (`:kuilt-core`, public), never a bare
  `onEach { … }.launchIn(scope)`.** A pump has no restart and no backstop, so an escaping throw is
  permanent — and on Kotlin/Native it is **fatal**, because an unhandled coroutine exception reaches
  the runtime default and aborts the process (measured on #1788; a `SupervisorJob` is the mechanism,
  not the protection, and kuilt installs no `setUnhandledExceptionHook` anywhere). **A pump dies two
  ways and a hand-written `try` covers one of them.** `onEach { … }.launchIn(scope)` desugars to
  `scope.launch { flow.onEach { … }.collect() }`, so the `try` is *inside* the collector: it sees what
  the body throws and structurally cannot see a throw raised by the flow itself, which ends the flow
  and escapes the `launch`. That is why `pumpIn` is **one call owning both halves** rather than a
  guarded-launch helper plus a `.catch` — a helper doing only the first reads as "handled" at every
  call site while leaving process death open, which is worse than no helper because it stops anyone
  looking. `PumpFailure.ITEM`/`UPSTREAM` puts the second half in the signature. Where the next item should
  cancel the last one's work, use its sibling `Flow.pumpLatestIn` rather than `collectLatest`.

  Two things this costs, stated rather than discovered later. **It is public and in `:kuilt-core`
  deliberately** — the sibling remedy `SeamStateGate` was correct and `internal`, and four fabrics
  outside the module then hand-rolled it, three of them writing the exact race its KDoc bans (#1803):
  an `internal` pump helper is a known-failed design. And **centralising the guard blinds the two
  lexical root guards** (`forbidRunCatchingCancellableUnderNonCancellable`,
  `forbidCancellationRethrowAroundBound`), both of which are already defeated by one helper hop — so
  the discipline inside `pumpIn` is now reviewed once, in one file, instead of scanned for. The rule
  that makes it unavoidable is `forbidBareLaunchIn` in the root build (#1803 Shape B): no bare
  `.launchIn(` in production `*Main/` source. Its population is **20 sites across 11 files**, measured
  by running it with its baseline emptied — #1803 says 26 in the body and 24 in the STATUS block, and
  both count the token where it appears in *prose*, including three times in `PumpIn.kt`'s own KDoc.
  Those 20 are a per-file **count ratchet**, i.e. migration debt that may only shrink; an
  `// ALLOW-bareLaunchIn: <reason>` marker is for the different case of a flow that genuinely
  *completes*, where there is no long-lived pump to lose. It cannot see a pump spelled as a bare
  `scope.launch { flow.collect { … } }`.

- **Keep the throwable on a log line. Drop it only where the failure is *routine* and the
  exception's type and message are the whole diagnosis.** The qualifying cases are narrow — an
  unreachable telemetry collector on a best-effort drain, an entry that was never meant to decode —
  and there the trace under it is the same framework frames every time
  (`WarpOtlpBridge.drain`, `HeddleControlPlane.applyEntry` are the two in-tree examples, #1596).
  Where the failure is unexpected, or the throwable came out of the **consumer's own** code, the
  trace *is* the diagnostic: keep it. Interpolate (`"… : ${r.exceptionOrNull()}"`) rather than
  attach when you do drop it — type and message survive, and it stays inside the lazy lambda.

  The cost has two parts, and only the first argues against a sweep. On Apple targets the
  **first** stack trace a process materializes pays a one-time symbolizer init that collapses under
  load (~65 ms idle, ~6 s saturated; measured on a debug `.kexe` on a dev Mac under synthetic
  saturation). Because that part is **one-time**, no single site can be "the expensive one" —
  trimming a handful removes none of it, and the lever is the consuming app's
  `sourceInfoType=libbacktrace` (flat under load, `file:line` preserved), documented in
  `docs/usage.md`. The second part is **per trace**, and it is not small: measured during #3532 in
  a `macosArm64` debug test binary, every rendered trace cost ~25 ms with `libbacktrace` and ~23 ms
  with `coresymbolication` on a 16-core dev Mac at load 8–22, and 50–70 ms on the 3-vCPU
  apple-nightly runner (448 refused commits: 12.2 s on the Mac, 23–31 s on the runner, 0.03 s
  without the throwable). `libbacktrace` does not remove it; a
  throwable-free `logger.warn { … }` never symbolizes at all. So a site that logs a throwable
  **per event** on a routine path pays that per event, and that site — not a sweep — is where
  dropping the trace is worth weighing. The rule above still decides it: `SpeculativeSequencer`'s
  `onCommit` logs a refusal from the consumer's own `apply` once per refused commit, and keeps the
  throwable because the trace is the consumer's diagnostic (#3537). A release build and a real
  device are unmeasured for both parts.

- **Debugging bugs a local suite can't see** (hardware/network/contention-only) follows the
  process rules in [`docs/debugging-process.md`](../../../docs/debugging-process.md): don't `closes #N` a
  hardware-reproduced bug until validated against the reproducer (a `FakeSeam`-injected test proves
  the consumer's *reaction*, not the transport's *emission*); after one failed fix round, ship
  **evidence capture** (log identities+`state`, not sizes) before a second hypothesis; and a
  contract-impossible value is a **fork** — probe both the measurement bug and the contract-violation
  bug. Distilled from the #1466 post-mortem.

**`!!` is banned by `forbidNotNullAssertionInUnresolvedSource`**, a per-file count ratchet over every source set under a module's `src/` (887 Kotlin sources in the task's output, #2039/#2471), and it is now the only thing in the repo that sees the operator. It sees neither a typealias nor a helper. `commonTest`/`commonSamples`/`jvmAndAndroidTest` are the one carve-out, too big to baseline today (#1960).
