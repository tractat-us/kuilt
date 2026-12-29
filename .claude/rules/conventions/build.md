---
paths:
  - "**/*.gradle.kts"
  - "build-logic/**"
  - "gradle.properties"
  - "gradle/**"
  - ".github/**"
---
# Build logic, guards and the receipts behind the build commands

Moved out of `AGENTS.md`, which keeps the commands and the pre-merge gate. This file holds the
conventions for build scripts and the measured reasons behind those commands, so nobody re-derives
them.

## Build conventions

- **Build logic is centralized** in `build-logic/`: `kuilt.kmp-library` defines
  the standard target set + Android namespace (`us.tractat.kuilt.<module>`);
  `kuilt.publish` wires the in-tree `TigrisStaging` (file://) Maven repo that
  `publish.yml` stages publications into. New modules apply
  `id("kuilt.kmp-library")` and almost nothing else. A module that deliberately
  does **not** — a bench harness, a KSP processor, a demo app — needs no extra
  lint wiring: there is no Kotlin linter, and the root build's guards are source scans
  that reach every module by construction (#2540 removed `kuilt.detekt-jvm`,
  `kuilt.detekt-kmp` and the `forbidUnlintedModule` guard that policed them).
  A published module needs a third edit beyond `settings.gradle.kts` and its
  module-table row (in `AGENTS.md`): a branch in `moduleDescription()` in
  `build-logic/src/main/kotlin/kuilt.publish.gradle.kts`, the POM description
  Maven Central search and klibs.io show a reader. It has no fallback — the
  `else -> error(...)` arm fires at the eager, configuration-time call site
  (`description.set(moduleDescription(project.name))`), so an omitted module
  fails *before* any task runs, including `verifyModuleTable` itself. Hit for
  real extracting `:kuilt-store` (see #2498). Since #2770 there is a **fourth**
  edit, and it is mechanical: run `python3 .github/scripts/llms-txt.py` and commit
  the result, because that same POM description is what the generated `llms.txt`
  shows a coding agent in a consumer repo. CI reds with the command if you forget.
  The index derives its module list from exactly the branches of
  `moduleDescription()`, so that missing fallback is also what keeps the index
  complete rather than merely current.
- **A per-build value lives in a module that only its readers depend on, and it is never a
  `const` (#3464).** Every snapshot publishes at a new `-Pversion`, so whatever the version
  reaches recompiles on every snapshot. Through five `api` edges onto `:kuilt-base` it reached
  nearly every compile, and the publish job grew from 2 to 30+ minutes. A klib carries every
  literal, so on native and wasm only staying off the module helps. The stamp-invariance step
  enforces it: `.github/scripts/stamp-invariance.sh`, in `build-jvm` and in `apple-nightly`,
  re-runs the compile and JVM test tasks at a changed version and fails on any that re-ran outside
  `.github/stamp-invariance-allowlist.txt`. A module that starts reading `KuiltVersion` adds
  itself there in the same PR.

## Why the build commands are what they are

**Why a module with a cinterop has its API checked on macOS only.** Linux cannot build its Apple klibs, and KGP then infers their dump from wasmJs, so a wasm-only declaration lands in the Apple targets and the check goes red with no code change. The convention plugin therefore skips `checkKotlinAbi` and `updateKotlinAbi` for those modules off macOS, and the PR build does not check their API at all, JVM and Android included.

**The gate carries a positive control**: `.github/scripts/abi-gate-control.sh`, the last Gradle step of build-jvm, plants drift in `:kuilt-math` and fails unless `checkKotlinAbi` executes, passes on a matching dump and reds naming exactly the drifted declarations. It also dry-runs build-jvm's `./gradlew build` command, read from `ci.yml`, and fails unless that build runs `:kuilt-math:checkKotlinAbi`. Run it locally after any change to the plugin's ABI wiring, the build step's `-x` list or the Kotlin pin. The plugin has two switches, because KGP activates validation on any read of `kotlin.abiValidation` as well as on the call: the `abiValidation()` call (`kuilt.kmp-library.gradle.kts:33`) and the read in the off-macOS skip (`:265`). Deleting the call alone leaves the gate on.

**The wire formats have a gate beside the ABI's (#4572).** `:kuilt-wire-dump` loads a module's JVM classes and reads every serializer in them, private and hand-written ones too, so no list of types or modules is kept. A serializer that it cannot make fails the dump. These turn it red:

- `:<module>:checkWireFormats`: the code writes something else than `api/wire/<module>.wire` says. `check` and `checkKotlinAbi` run it. `updateKotlinAbi` deliberately does not run `updateWireFormats`.
- `verifyWireFormats`, in `rootGuards`: a type has no mark, or one that cannot be true, such as an enum that grows.
- `verifyWireFormats`, in a module with a type inside the floor: a hex string of 16 digits or more, or a file named for golden vectors, that no `// wire vectors: <name>` or `// not wire vectors: <reason>` line covers. Shorter hex and plain numbers look like any other test data, so registering those is on you.
- `verifyWireFormats` once `v<kuiltFloor>` is tagged: a type changed in a way that its mark at some release since does not allow, or a registered vector of one has gone or changed. `.github/scripts/fetch-releases.sh` fetches the tags in CI; run it yourself for the same answer. Before the floor's release the task says that it compared nothing. Afterwards a `kuiltFloor` without a tag fails.

It does not see `@EncodeDefault`, the value of a default, a layout written byte by byte, a name or number in the code (a channel, a store key, a hash seed), a codec's settings, a bare list or map sent as a whole, or a type that the JVM does not compile. Golden vectors have to cover those, and nothing finds one that is missing. So a change that adds such a thing adds its vector.

`.github/scripts/abi-gate-control.sh` proves the wiring: the PR build's plan has both tasks, and `checkWireFormats` fails on a planted type.

**What the root guards see.** Most are source scans, so unlike a linter's per-source-set task graph they cover **every** source set on **every** platform, `:spike` and `commonTest` included. Most of the rest read the build itself: `forbidSourcelessKmpTarget` reads KGP's target model, and `forbidImplementationTypeInPublicApi` checks each module's committed ABI dumps against what Gradle's dependency model exports to its consumers. `verifyTimeoutShapeHostSleep` is neither: it replays a fixed log through the timeout reporter, a self-test of the reporter.

**Why there is no Kotlin linter, so nobody re-derives it.** detekt ran here until #2540 and enforced nothing that was both working and unique. `buildUponDefaultConfig = false` meant only five rules were live. The four production ones all need **type resolution**, and detekt 1.23.8 pinned a Kotlin 2.0.21 frontend whose metadata **read ceiling** is `[2,1,0]` while every binary on the classpath is `[2,2,0]`–`[2,4,0]`; metadata a frontend cannot read is **silence, not an error**, so those rules saw only compiler built-ins, Java/JDK types, and declarations in the task's own source files (#2471). `val m: MutableMap<Long, String> = mutableMapOf(); m.remove(k)!!` was REPORTED while `val m = mutableMapOf<Long, String>(); m.remove(k)!!` was SILENT — same file, same task — and repo-wide `detektAll` was green on 12 true-positive `!!`. The fifth rule, `ForbiddenImport` on `Dispatchers`/`GlobalScope` in test sources, was a strict **subset** of `forbidProductionDispatcherInTests`: proved by experiment on four planted probes before removal — both import shapes in `jvmTest` red on both; the same import in `commonTest` and a member import `Dispatchers.Default` in `jvmTest` red on the guard and **blind** to detekt. What dropping it did cost: the built-in- and Java-typed sliver of `UnnecessaryNotNullOperator` and `CastNullableToNonNullableType`, the two rules with no lexical substitute — accepted deliberately. Re-adopting a linter is not foreclosed (detekt 2.x under `dev.detekt` pins this repo's exact Kotlin and would restore type resolution in full), but a proposal has to beat that measurement, not the idea of linting.

**Android Lint is the same shape one layer over, and it sits *inside* `ci-required` (#2595).** `lint` runs from `check` → `build` → `ci-required` with AGP's default `abortOnError = true`, across every `kuilt.kmp-library` module × three analyze tasks — and it is **blind to every Kotlin *library* symbol**. Lint 31.13.2 (AGP 8.13.2) bundles `com.android.tools.external.com-intellij:kotlin-compiler`, whose `META-INF/compiler.version` reads `2.2.20-Beta1-for-lint`, so its read ceiling is `[2,3,0]` while kotlin-stdlib/kotlin-test 2.4.10, play-services-nearby and every sibling `us.tractat.kuilt_*.kotlin_module` are all `[2,4,0]`. Unreadable metadata is **silence**, so lint prints "No issues found" in both states. Silently unenforced: every check keyed on a Kotlin library symbol — stdlib, coroutines, serialization, Ktor, any sibling kuilt module. Still live: everything keyed on **Java/JDK/Android** APIs, which is what the positive controls fired on (four Java/Android arms red, both kotlin-stdlib arms silent, and forcing `kotlin-stdlib:2.2.20` onto one module made the silent arms fire — causation, not correlation). The **Kotlin compile is fine** — `androidUnitTest` resolves a full classpath; the emitter is lint alone. **There is nothing to bump**: lint's frontend is pinned by AGP, the same trade detekt's was before #2540 dropped it. So the decision, recorded rather than left implicit, is that **lint stays in `check`** — a partial gate beats none for a library with this thin an Android surface — and `forbidLintFrontendSkew` in the root build reds when AGP's bundled frontend catches up, so this paragraph cannot quietly become false. What was **not** measured: whether any *real* finding is missed repo-wide. Treat a green `lint` as evidence about Java/Android APIs only.

**Why scoped, not whole-project and cached: the build cache never serves a Kotlin/Native test.** KGP marks `KotlinNativeTest` `@DisableCachingByDefault`, so `macosArm64Test` is skipped only when it is up to date *in the same worktree*. A fresh worker worktree has run nothing, and CI's remote cache holds Linux results only, so a whole-project `macosArm64Test` re-runs every module's Apple suite. That is ~15 minutes for `:kuilt-heddle-core` alone, paid on PRs that never touched it. JVM test tasks do cache, so the cost is all in the Apple half.

**Point (4) of the pre-merge gate paragraph** (the gate and points (1)–(3) are in `AGENTS.md`):
(4) **`--rerun-tasks` alone is not "cache-disabled": it does not clear Kotlin's incremental-compilation state, which is why `clean` leads the command (#1913).** That state is not a tracked task *output*, so re-executing a task need not delete it. Measured on Kotlin 2.4.10, and again on 2.4.20 and 2.4.21 with the same result, by planting a sentinel file in every Kotlin IC directory and running one `:kuilt-core:build --rerun-tasks`: the IC directories of ordinary **compile** tasks *are* cleared (**0 of 9** sentinels survived — Gradle's stale-output cleanup reaches them), while the IC directory of the Kotlin/Wasm **link** task `compileTestDevelopmentExecutableKotlinWasmJs` is **not** (**1 of 1** survived, with that task confirmed `> Task` `EXECUTED` in the same run, so this is the task family and not a skipped task). A task therefore re-runs "from scratch" while still reading state an earlier, differently-shaped execution wrote — the condition that produced #1893's ICE. **`clean` is the mechanism because it is a *task*, and only a task runs on a configuration-cache hit.** With `org.gradle.configuration-cache=true` (the default here) a hook in `settings.gradle.kts` on `gradle.startParameter.isRerunTasks` — the fix #1913 originally proposed — **never runs**: `--rerun-tasks` *reuses* the configuration-cache entry, so settings is not evaluated at all, and a `-P` gate flag fares no better, firing once on the invocation that changes it and silently no-oping on every one after. Both were measured with a `println` in `settings.gradle.kts`; it prints only under `--no-configuration-cache`. **Do not "optimise" this into a wipe keyed to specific paths** — the paths move, and have already: #1913's own table named `<module>/build/klib/cache` (37 dirs when filed), which is **0** today because of `kotlin.incremental.wasm=false`, while the path that table recorded as empty is the live one. `clean` is backend-agnostic and cannot rot. That matters because a new retaining family is one property away. Kotlin/Native link IC (`kotlin.incremental.native`) was on by default in 2.4.20-Beta2 and is off again in 2.4.20 and 2.4.21; opted in on 2.4.20, its `build/kotlin-native-ic-cache/` kept **3 of 3** sentinels through `--rerun-tasks` and lost them to `clean`. #1914 may also restore wasm IC. Two caveats: root `clean` does not reach the `build-logic` **included build**, whose two IC directories belong to ordinary compile tasks and so are covered by the mechanism above; and `clean` is a separate invocation (`&&`) rather than a task in the same one because `org.gradle.parallel=true` makes intra-invocation `clean`-versus-build ordering a thing to reason about rather than rely on.
