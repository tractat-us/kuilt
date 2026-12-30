# AGENTS.md

## What this is

**kuilt** is a peer-symmetric, multiplatform networking library. It moves
opaque byte frames between peers over interchangeable *fabrics* (WebSocket,
mDNS-discovered LAN, Apple Network.framework, WebRTC, Android Nearby) behind one
contract. It knows nothing about the application semantics that ride on top —
that's the consumer's job.

Published to Maven Central under `us.tractat.kuilt:*` (tagged releases), with
continuous snapshots on Tigris. Kotlin Multiplatform
(JVM, Android, iOS, macOS, wasmJs). See `docs/architecture.md` for the design
and `docs/usage.md` for how to consume it.

> **Status: in active development (pre-1.0).** The API and module layout are
> still moving as the extraction lands. Bias toward **aggressive, low-ceremony
> merging** — small PRs, auto-merge once green, fix-forward over long review
> cycles. The only hard gate is the `ci-required` check (below); everything else
> (up-to-date branches, reviews, signed-off discussions) is intentionally relaxed
> while the foundation settles.

## Module structure & dependency direction

"all" = the `kuilt.kmp-library` default target set: JVM, Android, iOS
(`iosArm64`/`iosSimulatorArm64`), macOS (`macosArm64`), wasmJs. One line per module here; the
full rows — what each module holds and depends on — are in [`docs/modules.md`](docs/modules.md).

**Contract & core**

| Module | Targets | Purpose |
|--------|---------|---------|
| `:kuilt-base` | all | `KuiltVersion`, the running kuilt's version; no kuilt module depends on it. |
| `:kuilt-core` | all | The contract (`Loom`/`Seam`/`Swatch`), `InMemoryLoom`, `MuxSeam`, `CompositeLoom`. |

**Libraries layered on the contract**

| Module | Targets | Purpose |
|--------|---------|---------|
| `:kuilt-math` | all | Overflow-safe integer arithmetic: `plusOrNull`, `Int128`, `mulDiv`, `WideSum`. |
| `:kuilt-crdt` | all | The delta-state CRDT zoo (`ORSet`, `LWWRegister`, `Rga`, …). |
| `:kuilt-store` | all | Durable key→bytes storage: `DurableStore` and its per-platform implementations. |
| `:kuilt-seal` | all | Public-key sealed boxes: `SealedBox.seal`/`open`. |
| `:kuilt-identity` | all | Device keys (`did:key`), admission statements, grants, personas, key stores. |
| `:kuilt-bolt` | all | Write-only operation archive kept beside a live replica (`Bolt`). |
| `:kuilt-quilter` | all | Live CRDT replication over a `Seam` (`Quilter`). |
| `:kuilt-gossip` | all | Relay overlay: `GossipSeam` floods to every link, or to a k-regular sample (`RandomKRegular`). |
| `:kuilt-deal` | all | Fair card dealing (`DealSession`) and `FairRandom` seed agreement. |
| `:kuilt-game` | all | Turn-based game facade over Raft: `GameSession`, `TurnSequencer`. |
| `:kuilt-raft` | all | Raft consensus over a `Seam`, with `DurableStoreRaftStorage`. |
| `:kuilt-cluster` | all (server side JVM/Android) | Server cluster over Raft: `ServerCluster` voters, `ClusterClient` learners. |
| `:kuilt-heddle-core` | all | A fair-share scheduler in one process, no network: `LocalHeddle`. |
| `:kuilt-heddle-coroutines` | all | `FairSharePool`: suspend until fair share grants a slot. |
| `:kuilt-heddle` | all | Fair-share scheduling across peers over a replicated, partition-tolerant ledger. |
| `:kuilt-liveness` | all | Peer-liveness detection over a `Seam` (`HeartbeatPartitionDetector`). |
| `:kuilt-session` | all | Membership-aware `Room` over a `Loom` (`SeamRoom`): admission, roster, return. |
| `:kuilt-presence` | all | Who is nearby right now: `LeasedPresence`, signed heartbeats relayed between devices. |
| `:kuilt-stream` | all | Byte stream → framed message link (`framed()`), for stream fabrics. |

**Fabrics & discovery**

| Module | Targets | Purpose |
|--------|---------|---------|
| `:kuilt-websocket` | all | Ktor WebSocket fabric; its server side is JVM/Android only. |
| `:kuilt-tcp` | JVM, Android | Raw TCP fabric: `TcpLoom.host`/`join`, real IO only. |
| `:kuilt-nw` | all (Apple impl) | Apple Network.framework full-mesh fabric (`appleNwLoom`, `NwRoomHost`). |
| `:kuilt-nw-sockets` | JVM, Android | `desktopNwLoom`, `androidNwLoom`: a Windows or Linux JVM, or an Android phone, in a room with iPhones. |
| `:kuilt-nearby` | all (Android impl) | Google Nearby Connections fabric. |
| `:kuilt-webrtc` | all (browser/wasmJs) | WebRTC data-channel fabric. |
| `:kuilt-mdns` | JVM, Android, iOS | Bonjour/mDNS discovery. |

**Conformance & test support**

| Module | Targets | Purpose |
|--------|---------|---------|
| `:kuilt-conformance` | all | The TCKs: `SeamConformanceSuite`, `RoomConformanceSuite`, the store suites. |
| `:kuilt-test` | all | Shared test utilities and fakes on `:kuilt-core`. |
| `:kuilt-session-test` | all | Session test support (`FakeRoomFactory`, …). |
| `:kuilt-raft-test` | all | Raft test harness (`FakeRaftNode`, …). |
| `:kuilt-identity-test` | all | `FakeKeyScheme`, synchronous test signatures behind `@TestOnlyKeyScheme`. |
| `:kuilt-crdt-test` | all | The lattice-law TCK (`LatticeLawSuite`) and `QuiltedConformanceSuite` for any `Quilted` type. |
| `:kuilt-deal-test` | all | `CommutativeSchemeConformanceSuite` for any `CommutativeScheme`. |
| `:kuilt-gossip-test` | all | `inMemoryStarOf(n)`, an in-memory star of `GossipSeam`s; `inMemoryGossipMeshOf(shape)`, a partial mesh. |
| `:kuilt-warp-test` | all | Warp's sandbox TCK and the `MultiNodeWarpSim` virtual-time harness. |
| `:kuilt-otel-tap-test` | all | `awaitLog` helpers for live-tailing a tapped device. |
| `:kuilt-scale` | JVM | Scaling/bench harness (`MeteredSeam`, `buildInMemoryMesh`); not published. |
| `:kuilt-wire-dump` | JVM | Writes and checks `<module>/api/wire/<module>.wire`, the committed wire formats; not published. |

**Observability**

| Module | Targets | Purpose |
|--------|---------|---------|
| `:kuilt-otel` | all | Offline-first OpenTelemetry that reconciles across devices. |
| `:kuilt-otel-tap` | all | Read a device's logs by joining it as a peer (`LogTapClient`). |
| `:kuilt-otel-logging` | all | `installLogCapture`: route `kotlin-logging` output into the buffer. |
| `:kuilt-otel-logback` | JVM, Android | Capture Logback output into the same buffer. |
| `:kuilt-otel-log4j2` | JVM, Android | Capture Log4j2 output into the same buffer. |
| `:kuilt-otel-sdk` | JVM, Android | Bridge an existing OpenTelemetry SDK into the buffer. |
| `:kuilt-otel-otlp` | all | Forward buffered telemetry to an OTLP/HTTP collector. |
| `:kuilt-otel-bench` | JVM | Cost measurements for the telemetry buffer; not published. |

**Warp** — the coordination-free distributed scheduler. Pre-1.0 playground: outside the stability surface, API may change.

| Module | Targets | Purpose |
|--------|---------|---------|
| `:kuilt-warp` | all | Spread work across connected peers, no boss, no duplicates (`WarpNode`). |
| `:kuilt-warp-runtime` | all | The sandboxed WASM engine that runs code another peer sent. |
| `:kuilt-warp-compiler` | JVM, Android | A compiler node's `WasmOptimizer`, exec'ing a bundled `wasm-opt`. |
| `:kuilt-warp-ksp` | JVM (build-time) | The `@WarpOp` symbol processor, applied via `kuilt.warp-ops`. |
| `:kuilt-warp-planning` | all | Coordination-cost model and planner over a `Draft` pipeline. |
| `:kuilt-warp-ml` | all | Federated learning over the mesh. |
| `:kuilt-warp-otel` | all | Records `WarpNode` execution metrics into a `WarpMetricExporter`. |
| `:kuilt-warp-heddle` | all | Fair share for warp, over `:kuilt-heddle`'s ledger. |

**Packaging**

| Artifact | Role |
|----------|------|
| `:kuilt-bom` | The BOM: aligns every kuilt module to one version. |

Fabric and feature modules depend on `:kuilt-core` (some also on sibling
libraries — e.g. `:kuilt-mdns` → `:kuilt-websocket`, `:kuilt-deal` →
`:kuilt-crdt`, `:kuilt-raft` → `:kuilt-store`). The dependency arrow never
points back into `:kuilt-core` — it must stay free of fabric-specific imports.

**These tables are enforced, and so is `docs/modules.md` (same checks, same fence-skipping) — `verifyModuleTable` (in the root `build.gradle.kts`, wired into
`check`, and run in the `doc-citations` CI job so a docs-only edit is covered too) fails the build
when a `:kuilt-*` module in `settings.gradle.kts` has no row above or in `docs/modules.md`, or when a row names a module that
is no longer in the build (#2257).** There is no allowlist — adding a module means adding its row in
the same PR. Two things it leans on that are easy to move by accident: the `## Module structure &
dependency direction` heading, which bounds the scan (renaming it fails the build, deliberately), and
the row shape — a line beginning with the module path in backticks, in a real table rather than a
fenced example, since fenced blocks are skipped. It checks **presence and identity only, never a
row's content**: the prose, the targets and every type name in a row are unpinned, and two invented
type names reached review this way. Grep a symbol before you put it in a row.

## The contract (one-paragraph orientation)

`Loom` is a factory: `weave(Rendezvous): Seam` makes every session —
pass `Rendezvous.New(pattern)` to host a session or `Rendezvous.Existing(tag)` to
join one. Convenience wrappers `host(Pattern)` and `join(Tag)` delegate to `weave`.
`capability()` says what the fabric is, and `availability()`, derived from it,
whether it is usable on this runtime. Every `Loom` and `Seam` must give its
`capability`; neither has a default. `Seam` is one peer's *symmetric* view of a multi-peer session — there is
no client/server split at this layer; a 2-peer WebSocket connection is just the
degenerate `peers.size == 2` case. `Swatch` is the opaque, binary-only frame.
`incoming: Flow<Swatch>` is **single-collection** — collect it once per `Seam`;
fan out with `shareIn`, never collect twice. This is the cohered contract of
ADR-034 / ADR-002; the full rationale is in `docs/architecture.md`.

## Build & test commands

Non-interactive shells don't load `~/.zshrc`, so source SDKMAN and select JDK 25
first (the major CI builds on):

```bash
source ~/.sdkman/bin/sdkman-init.sh && sdk use java 25.0.4-tem
```

| Task | Command |
|------|---------|
| Full build + all tests | `./gradlew build` |
| JVM tests only (fast inner loop) | `./gradlew jvmTest` |
| One module's JVM tests | `./gradlew :kuilt-core:jvmTest` |
| A single test class | `./gradlew :kuilt-core:jvmTest --tests "*SwatchTest"` |
| All platforms' tests | `./gradlew allTests` |
| wasmJs / iOS sim / macOS | `./gradlew wasmJsTest` · `iosSimulatorArm64Test` · `macosArm64Test` |
| Static analysis | there is none — see below |
| Check / refresh the public-API dumps | `./gradlew checkKotlinAbi` · `updateKotlinAbi` |

**Every published module has a committed public-API dump, and `check` fails when the code drifts from it (#2684).** The `kuilt.kmp-library` plugin turns on KGP's ABI validation, which writes `<module>/api/jvm/<module>.api`, `api/android/<module>.api` and one `<module>.klib.api` for the native and wasm targets. A PR that changes public API on purpose runs `./gradlew updateKotlinAbi` and commits the diff, and the PR body says which change it records; updating the dump only to turn the build green hides the change the gate exists to show. **A module with a cinterop on any native compilation, test included, is checked on macOS only** (today `:kuilt-nw`, `:kuilt-otel-logging`, `:kuilt-warp-runtime`). Refresh their dumps on a Mac, or with `gh workflow run apple-nightly.yml --ref <branch> -f update_abi=true`, which uploads the dumps as the `abi-dumps` artifact. The nightly `abi` job catches their drift after merge.

**Every wire and stored format is committed too, in `<module>/api/wire/<module>.wire` (#4572).** `checkWireFormats` fails when a serializer differs from it, and `checkKotlinAbi` runs that check. From 0.8 on an old kuilt shares rooms, data and logs with a new one. So first read which changes an older member survives (`docs/architecture/session.md`, *The floor covers `Quilter` and Raft too*), then run `./gradlew :<module>:updateWireFormats` and say in the PR what changed. A new type is written as `unmarked`, and stays red until somebody puts `fixed`, `growing`, `open` or `outside` in front of it. What two states of a CRDT merge to is pinned beside this, in `MergeVectorTest`. A golden vector stands under a `// wire vectors: <name>` line and is never edited once released. A name or a number that goes on the wire or into a store without a serializer (a channel, a store key, a hash seed) shows in no dump, so give it a vector.

**kuilt has no Kotlin linter (#2540).** No detekt or ktlint. Vale checks documentation prose only (see *Readability checks* in `.claude/rules/conventions/docs.md`). `detektAll` and `detekt` are not tasks; a brief or a doc telling you to run either is stale. Static analysis here is **39 hand-rolled `check`-wired Gradle tasks** in the root `build.gradle.kts` (the dependencies of its `rootGuards` task, which `check` depends on) — including `verifyDocCitations`, `verifyModuleTable`, `verifySampleLinks`, `verifySamplesAreRun`, `verifySeamHarnessCoverage`, `forbidTightRunTestTimeout`, `forbidProductionDispatcherInTests`, `forbidNotNullAssertionInUnresolvedSource`, and `forbidBareRunCatching`. `./gradlew rootGuards` runs all of them without the rest of `check`; each has a long header comment saying exactly what it does and does not see.

**Verify before marking a PR ready: `./gradlew :<module>:jvmTest :<module>:macosArm64Test :<module>:checkKotlinAbi rootGuards --no-watch-fs` for each module you touched, and let PR CI run the rest.** While iterating, `--tests` on `:<module>:jvmTest` is enough. Never run a whole-project local gate. `rootGuards` is the root source-scan guards, which take seconds and which no test task reaches. PR CI runs on GitHub-hosted Linux: `build-jvm` runs the full `./gradlew build` (JVM, both Android variants, every `check` guard, the `:examples` E2E tests) and `build-native` runs `wasmJsTest`. What it cannot run is an Apple test, which runs only in `apple-nightly`, after merge. So the local gate's job is the Apple targets of what you changed, because a cross-target claim needs a cross-target run (`.claude/rules/conventions/tests.md`) and this is the one run CI cannot do. `macosArm64Test` is enough: `iosSimulatorArm64Test` walks the same Kotlin/Native trajectory and is left to the nightly. Add `wasmJsTest` for the module when the change is target-sensitive.

**Widen the scope when the change reaches other modules' Apple code.** A new abstract member on a conformance suite or a widely implemented interface can break a subclass in another module's `appleTest`, which no JVM or wasm run compiles. Add those modules' `macosArm64Test` (`git grep` the subclasses). Add `checkKotlinAbi` for a cinterop module (`:kuilt-nw`, `:kuilt-otel-logging`, `:kuilt-warp-runtime`), since CI skips their API check off macOS. A cache hit on a task whose inputs you did not change is a legitimate result, and so is CI's: the remote cache is written only by CI on `main` (`settings.gradle.kts`), so a hit there means the inputs match a build `main` ran. A full local `./gradlew build` is for what CI cannot tell you before you push, such as a `build-logic` change. Four false greens recur here, and each says which run covers it. (1) `jvmTest` (or a scoped `:module:jvmTest`) does **not** compile the Android variant — a `commonTest` source can compile on JVM yet fail `compileDebugUnitTestKotlinAndroid` (and Kotlin/Native test targets) on a type-inference difference the JVM compiler accepts. CI runs the full `./gradlew build`, so it catches this; your local `jvmTest` won't. (2) Gradle's **build cache** can serve a stale `FROM-CACHE` "success" for a test-compile task whose source is actually broken, so a re-run "passes locally" without executing the failing code. So when a test-compile task whose source you just changed shows `FROM-CACHE`, distrust it: re-run that module as `./gradlew clean && ./gradlew :<module>:build --rerun-tasks --no-build-cache` and confirm the tasks are genuinely `EXECUTED`. The same uncached run is the tool for a mutation or revert-check row and for an incremental-compilation symptom such as an ICE. "Built locally" via `jvmTest` is not proof the Android variants compile; CI's `build` is. (3) A **`:<module>:build`-scoped build is a false green for consensus/runtime *behavior* changes** — even the full *module* build (not just `jvmTest`) skips the downstream `:examples`/`:kuilt-cluster` **E2E cluster tests**, which exercise the whole runtime stack. A change to `:kuilt-raft` consensus *behavior* (election / replication / membership / forwarding) that passes every `:kuilt-raft` test can still break a cluster E2E invariant — e.g. a forward-reaping change broke `ClusterClientMultiClientHardeningE2ETest`'s "no double-apply", entirely invisible to `:kuilt-raft:build`. CI's full build runs them; the local gate above does **not**: `:examples` is a plain `kotlinJvm` module whose test task is `test`, so `jvmTest` never selects it. For such a change add `:examples:test` to the local gate (a `--tests` filter on the cluster E2E classes is enough). (4), why `clean` leads that command, is in `.claude/rules/conventions/build.md`.

The receipts behind these commands — the ABI gate's positive control, why there is no Kotlin
linter, Android Lint's blind spot, why the gate is scoped rather than cached — are in
`.claude/rules/conventions/build.md`; the `!!` ban is in `kotlin.md`, and cross-target claims and
`-P`-gated probes are in `tests.md`, both beside it.

## Conventions specific to this repo

**Remedy shape — a type before a guard, a guard before a paragraph (#2752).** The structural audit
behind #2752 measured which fixes ended their defect class and which kept producing instances.
Where a class got a *type* — `init { require(...) }` on the wire type plus its codec TCK (#1822) —
it stopped within a week. Where it got a lexical scan, a paragraph in this file, or a TCK
obligation for a property only a type can carry, the remedy's own blind spot became the next issue:
47 times in six weeks, the whole cancellation and roster families. So **before wiring a new scan,
write down whether the property is type-shaped, needs a type-resolving linter, or is genuinely
lexical, and why the stronger option was rejected — and commit a positive control the scan must red
on, in the same PR.**

The five recurring shapes — an available-but-optional primitive policed by a scan, a fabric
implementing `Seam` directly instead of composing `Connection`, a conformance suite whose reference
cannot fail, a decomposition tracker closed and never re-read, and appending the rationale here —
are enumerated with their receipts in #2752. This file carries the rule and the pointer rather than
the evidence, which is the fifth shape applied to itself.

The rest of this repo's conventions are scoped to the files they govern, under
`.claude/rules/conventions/`. Claude Code loads each one when a session touches a matching path;
any other agent reads the one that fits its task.

| File | Loads for | Holds |
|---|---|---|
| `kotlin.md` | any `*.kt` | `explicitApi()`, `@…InternalApi` markers, coroutine-test determinism, thread safety, exception and cancellation discipline, `pumpIn`, throwables on log lines, the `!!` ban, the two closing questions after any fix, hardware-only debugging |
| `tests.md` | test sources, conformance and `*-test` modules, build scripts | test naming, conformance-reference strength, fixture configuration, cross-target claims, `-P`-gated probes |
| `build.md` | `*.gradle.kts`, `build-logic/`, `gradle/`, `.github/` | adding a module, per-build values, the ABI gate's receipts, why no Kotlin linter, Android Lint, why the gate is scoped, why `clean` leads |
| `docs.md` | any `*.md`, `Writerside/`, `llms.txt` | the published surfaces, `llms.txt`, readability, top-down writing, the descent, session scratch |
| `docs-sync.md` | Kotlin source, `module.md`, `Writerside/`, `docs/` | `@sample` and citation rules; a new public primitive updates the `kuilt-primitives` skill |
| `kuilt-primitives.md` | that skill and the agent cookbook | the skill's budgets, parseability, sync and staleness rules |

The files directly under `.claude/rules/` are the per-family rules (fabrics, session, …).

## Documentation

Moved to `.claude/rules/conventions/docs.md` (surfaces, voice, readability, top-down writing) and
`docs-sync.md` (`@sample` and citation rules) beside it.

## CI & merging

`.github/workflows/ci.yml` uses an aggregator pattern: a cheap `detect` job
classifies the change, the heavy `build` job (`./gradlew build`) runs only when
the change is **not** docs-only, and `ci-required` aggregates them into the one
required status check. **Docs-only PRs** (every changed file is `*.md` or under
`docs/`) **skip the build** — `ci-required` goes green without it — so the many
documentation PRs don't wait on a KMP build. Touch any non-doc file and the full
build runs.

`main` is branch-protected to require only `ci-required` (no required reviews,
no up-to-date-branch requirement, admins not enforced — matching the aggressive
pre-1.0 posture). Auto-merge is enabled and head branches are deleted on merge,
so the normal flow is: open PR → `gh pr merge <n> --auto --squash` → it lands as
soon as `ci-required` is green.

**Before starting work on an issue, check whether someone already is.** Several
Claude sessions run against this repo concurrently. Two independent sessions
implemented #1556 in parallel on 2026-07-19; the second finished after the first
had already merged and closed the issue, so the whole second implementation was
thrown away. Two cheap checks prevent it:

```bash
gh issue view <N> --json closedByPullRequestsReferences \
  --jq '.closedByPullRequestsReferences[]? | select(.state == "OPEN")'
gh pr list --search "<N> in:body" --state open --json number,title,headRefName
```

An open PR referencing the issue means it is claimed — coordinate or pick
something else. Then **claim it yourself the same way**: open a Draft PR with
`closes #N` before the bulk of the work, so a parallel session sees your claim
too. This matters most for a long-running dispatched worker, which can spend an
hour on work that landed elsewhere in minute five.

**A worktree with uncommitted changes is ACTIVE, not abandoned.** The same
incident began with a session deleting a sibling worktree it read as dead. Both
signals it relied on point the other way: uncommitted edits are the signature of
a session *mid-edit*, and "no PR yet" means work *not yet claimed*, not work
never shipped. Before removing any worktree or branch you did not create, check
`git worktree list` for a lock, look for recent commits, and prefer asking over
deleting. If you delete anyway, commit the uncommitted work first so it survives
as a recoverable object — commits outlive a deleted branch, a dirty working tree
does not.

## Versioning & publishing

The `major.minor` version line lives in `kuiltVersionLine` in `gradle.properties`;
the full version is `<line>.<patch>`. Group is `us.tractat.kuilt`. Two axes move
independently:

- **Snapshots → internal, automatic.** Every push to `main` publishes a Tigris
  snapshot at `${kuiltVersionLine}.0-dev.<run_number>` — the patch is `0` and the
  `-dev.<run_number>` suffix (the CI run number) advances on its own with no PR
  and sorts *below* real releases in semver/Maven order. These are the continuous
  internal builds consumers iterate against; nobody hand-edits them.
- **Releases → external, off until the maintainer asks for one by version.** Never push a
  `v*` tag or set the variable `MAVEN_CENTRAL_RELEASE` without that request (`PUBLISHING.md`).
  PATCH by default. A Maven Central release
  is a `v<x.y.z>` tag on the target commit (the tag drives the version). **Default
  to a PATCH bump** (`v0.7.0` → `v0.7.1`) — no `kuiltVersionLine` change needed. A
  **minor** bump (`kuiltVersionLine` `0.7` → `0.8`, a one-line PR before the tag) is
  reserved for a deliberate breaking-API release and is a human call, not a default.
  Pre-1.0 low-ceremony: patch is the normal external cadence.

So: don't pin a concrete `0.4.0`-style number in prose or examples (it dates the
moment a snapshot publishes) — describe the line, and link consumers to the
"latest release". `build.gradle.kts` sets the local default to
`${kuiltVersionLine}.0-dev`.

There are **two publish channels**, by trigger:

**Tigris snapshots — every push to `main`** (plus manual `workflow_dispatch`).
Continuous `${kuiltVersionLine}.0-dev.<run_number>` builds; no tag required. Flow:

1. Gradle stages publications into `build/staged-maven-repo/` via the
   `TigrisStaging` Maven repo (file:// URL).
2. `aws s3 sync build/staged-maven-repo/ s3://buildcache/maven/` uploads the
   whole tree to **Tigris** (Fly's S3-compatible storage) in one parallel
   pass.

Wall time is ~5 min total, ~12–20 s for the upload itself. Bypassing Gradle's
native `s3://` transport is deliberate: it silently sets a request header (ACL
or storage-class) Tigris rejects with HTTP 400. The stage-then-`aws s3 sync`
pattern sidesteps it entirely. Consumers reading from Tigris hit the same
Gradle s3:// transport for GETs, but GETs don't set those headers so the read
path works.

**Maven Central releases — on a `v<x.y.z>` tag** (a patch by default, or a minor
bump on a deliberate breaking-API release; or a manual dispatch with
`release_to_central=true`), **never** on a plain main push. The
`maven-central` job derives the version from the tag (`v<x.y.z>` → `<x.y.z>`),
publishes signed artifacts as a **PENDING** deployment to the Central Portal that
a human then releases by hand at central.sonatype.com. The README carries no
concrete version: its snippets say `<version>` and its Maven Central badge shows
the latest (#2321). This is the
consumer-facing channel — the README's `mavenCentral()` setup and version badge
resolve here.

GitHub Packages still hosts the historical 0.1.x and 0.3.x artifacts
(read-only — consumers can still resolve them from
`https://maven.pkg.github.com/tractat-us/kuilt` if needed). New versions go to
Tigris (snapshots) and Maven Central (tagged releases).

## Composite-build consumption

Consumers should depend on kuilt via published coordinates
(`us.tractat.kuilt:kuilt-*:<version>`). For zero-latency iteration when a
consumer is developed alongside kuilt, the standard pattern is a
**presence-gated `includeBuild`** in the consumer's `settings.gradle.kts`:

```kotlin
if (file("../kuilt").exists()) includeBuild("../kuilt")
```

Absent the side-by-side checkout (CI, ephemeral worktrees), the published
artifact resolves. The public API and Maven coordinates are the compatibility
surface — keep them stable across patch versions.

## References policy

When documenting kuilt (KDoc, README, design docs, commit messages, PR bodies,
this file), follow two rules:

- **Don't reference external projects / issues / PRs without explicit approval.**
  Citations to third-party trackers date quickly and mislead future readers —
  what's "the bug" today may be "the fix" tomorrow (see #24's history: it cited
  gradle/gradle#8950 as the *cause* of serial publishes when that issue is
  actually where the fix landed in 2019). If a citation is genuinely necessary,
  ask first.
- **Avoid references to other `tractat-us/*` repos where possible.** kuilt
  ships as a standalone library; cross-repo references leak organisational
  context that doesn't belong in this codebase and become dangling if those
  repos move or restructure. Describe kuilt's own behaviour and contracts in
  terms that stand alone. (Wire identifiers shared with consumers — service
  types, dylib names, cdecl symbols — are the unavoidable exception and stay.)
