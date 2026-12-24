---
paths:
  - "**/src/*Test/**"
  - "**/src/test/**"
  - "**/src/commonSamples/**"
  - "kuilt-conformance/**"
  - "kuilt-*-test/**"
  - "**/build.gradle.kts"
---
# Tests, conformance suites and measurements

Moved out of `AGENTS.md`. The Kotlin conventions in `kotlin.md` beside this file apply to tests
too; these are the rules for tests, conformance suites and claims made from a test run.

## Writing tests and suites

- Test methods: no `test` prefix (the `@Test` annotation suffices); multi-assert
  tests use `assertAll()`.
- **A conformance property is only as strong as the weakest failure the REFERENCE implementation can
  reach.** When the in-memory reference makes a failure structurally impossible, nobody writes the
  property for it, the suite goes green, and every real backend has to invent the guard alone. In the
  `:kuilt-bolt` epic (#2240) two workers who never saw each other's code shipped the **identical**
  cross-segment defect, because `InMemoryBolt`'s segments are an in-process list that cannot lose an
  element — and the reference **carried that bug too**, so don't stop at "it can't reach the failure",
  ask whether it would even *detect* it. The remedy is copyable from `BoltConformanceSuite`: a
  **non-nullable** abstract fixture hook per unreachable failure, each KDoc'd with *why* non-nullable
  (an "I cannot reach this state" opt-out moves the vacuity one level up, where it is harder to see),
  and a property that asserts its own **precondition**, so a backend handing back a healthy fixture
  fails loudly instead of passing quietly. Where a state is unreachable for a *correct* reason — an
  in-memory bolt promises no durability, so it can never degrade — use a **two-armed sealed fixture**
  rather than a nullable hook, and state in KDoc what the arms cannot detect. Sweeping every suite in
  the repo for this is #2247.
- **A fixture's CONFIGURATION is a prescription too, and it drifts toward the setting where the
  property cannot fail.** Five instances in that one epic, and **twice the vacuous fixture was written
  by the very PR whose subject was fixture vacuity**: `segmentFrameBytes = 1L` (the one budget at which
  a segment has no pre-allocated zero tail, so the defect under test could not occur); 3 ops against a
  65,536-entry window (cannot distinguish "bounded" from "deferred by `N/M` rounds"); an async budget
  at which nothing ever rolls, so the rigged failure was never reached. Three habits catch it:
  enumerate the fixture's numeric knobs and ask what each one switches **off**; make every arm
  **assert its rig fired** — an unreached rig is green by absence, so count the rig's firings rather
  than inferring them from a side effect ("a roll happened" stays true when the bug under test is
  reintroduced); and read a red's **shape**, not just its presence, since #2244's mutation reddened
  one assertion of six and a reader scanning for "did it red" would have ticked it off. Where a suite
  already pairs subclasses over complementary configurations, **thread the budget through a new hook
  the way the existing hooks do** — hardcoding it collapses every subclass onto one configuration.
- **A root scope on real threads is a `RealThreadTestScope` (`:kuilt-test`), not a bare
  `CoroutineScope(SupervisorJob() + pool)`.** With no handler, a throw on the test's own threads
  fails the next `runTest` in the JVM as `UncaughtExceptionsBeforeTest`, and the test that threw
  passes. Put `scope.assertNoneEscaped()` in the test's assertions, or `use` the scope. Several
  scopes go in `closingAll(a, b) { … }`, which cancels them all before it checks any; a test that
  tears down in a `finally` calls `scope.closeAfter(failure)` there, so the body keeps its own
  failure. A plain `Job()` root has the same hazard, and so does one built from `runBlocking`'s
  context, which has no handler. One built from a `testApplication` (that is, `runTest`) context
  keeps the `TestScope`'s handler, which sees only throws *during* the test: a throw that lands
  after the test returns, from a coroutine still unwinding a `cancel()`, fails the next `runTest`
  with `UncaughtExceptionsBeforeTest` (#4424 measured both). Build that one as
  `RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())`. No scan enforces this, by decision: whether a throw can escape depends on what runs on
  the scope and on which context it inherits, which no lexical filter sees (#4416 has the
  measurement). Reading the symptom when it fires is in
  `docs/testing-coroutine-determinism.md` § *Diagnosing a cross-test `UncaughtExceptionsBeforeTest`*.

## Claims made from a run

**A cross-target CLAIM needs a cross-target RUN — `jvmTest` is not merely incomplete here, it is misleading (#2592).** Any statement of the form *"this arm never fires"*, *"this tolerance is inert"*, *"this branch is unreachable"* or *"`prefixSafety` is 0 across 80 runs"* is a claim about **every** target, and only `allTests` (or at least one native target plus `wasmJs`) can back it. The false greens under the pre-merge gate in `AGENTS.md` are about *compiling*; this one is about **executing a different trajectory**: a seeded property generator that walks a hash-ordered collection reaches different states on JVM and Kotlin/Native from the same seed (see the seeded-generator rule under *Coroutine test determinism* in `kotlin.md`). So a clean, well-run, 80-sample JVM measurement can be a *correct measurement of the wrong trajectory*, and nothing in the number says so. The near-miss that produced this rule: a JVM measurement of `0 / 80` justified deleting a tolerance, and `:kuilt-heddle:build` reddened on `iosSimulatorArm64` where the same seed reaches breach 17. Before deleting a tolerance, pinning a zero, or removing an "unreachable" arm on the strength of a measurement, run it on a native target too.

**And do not then treat one target as the representative — the coverage is the UNION (#1979).** Once you know JVM is blind to a determinism defect, the tempting economy is to run a native target *instead*. That is wrong in the other direction: measured on #1979 the two families reddened **disjoint arms of the same suite** — JVM caught the three *associativity* arms and passed `convergesAtSeedZero`, while `macosArm64` and `wasmJs` caught *permutation* and *commutativity* and passed all three associativity arms. Same seeds, same code; `HashMap` is bucket-ordered on JVM and insertion-ordered on Native/wasm, so each walks a different trajectory to the same defect. Run all three and read the rows together. Two corollaries that are easy to get backwards: a differing failure **count** across targets (5 vs 3) is usually different **arms**, not different severity — compare which assertions fired, never the total; and a **`failures=0` row taken PRE-fix is the vacuous case, not a pass** — that arm cannot see the defect at all, so its green afterwards proves nothing and is an evidence-grounds block whatever CI says.

**A `-P`-gated probe must never decide at runtime whether to run.** A self-skipping `@Test` is a
green XML row that says the same thing whether it did the work or none of it, which defeats the one
check that catches an un-run rig — count the test in `build/test-results/`. Duration is not the
fallback: `macosArm64Test` reports `time="0.0"` for a Kotlin/Native run that provably completed 3 000
iterations, so on the one target where a gate *must* be an env var the clock is not a witness at all.
Gate at the **task** level over `AbstractTestTask` (`Test` silently misses every native target — a
`KotlinNativeHostTest` is not a `Test` task) so an un-run probe is *absent* from the XML, or on the
JVM use `Assume.assumeTrue`, which is recorded as `skipped`. `forbidRuntimeSelfSkippingProbe` in the
root build enforces it. Separately, **every stress probe asserts its own iteration count** — on K/N
that is the only witness that the body ran, and it is what stops an arm asserting an *absence* from
passing by never having executed.
