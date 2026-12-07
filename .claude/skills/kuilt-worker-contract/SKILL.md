---
name: kuilt-worker-contract
description: The contract for a background worker dispatched into an isolated git worktree in this repo — the five rules CLAUDE.md addresses to the dispatcher rather than to the worker, plus the verification traps that produce false greens here. Load this when dispatching a worker (to avoid re-typing it) or when you ARE a dispatched worker starting work in a .claude/worktrees/ checkout.
---

# kuilt worker contract

**A dispatched worker already has the CLAUDE.md hierarchy.** Measured 2026-09-03: a
`isolation: "worktree"` subagent's starting context contains `~/.claude/CLAUDE.md`,
`~/tractatus/CLAUDE.md` and the worktree's own `CLAUDE.md`, verbatim. A probe agent asked to answer
*without reading any file* quoted back the `pkill` ban, the JDK pin and the SDKMAN rule. So **do not restate them in a brief** — a forty-line preamble of rules the worker already holds
buries the handful that are genuinely new. Family rules under `.claude/rules/` are NOT in that
starting context — they arrive on the first read of a file under a family's modules — so read one
file from your module before planning.

Re-probe after a Claude Code upgrade, or for an agent type with a restricted `tools:` list. It costs
one haiku agent and about thirty seconds.

## The five rules that DO need restating

CLAUDE.md phrases each of these as an instruction to the *dispatcher* ("brief the worker to…"), so a
worker reads them as advice addressed to someone else.

1. **Prove your isolation before touching anything.** First commands: `git branch --show-current`
   and `pwd`. **If `pwd` is not under a path containing `.claude/worktrees/`, ABORT and report
   back.** Do not run `git checkout`, `git branch`, `git worktree` or `git reset` — you would be
   corrupting a live interactive checkout that a human is working in. Otherwise:
   `git fetch origin main && git checkout -b <branch> origin/main`.

   The defensive half matters more than the happy path. A brief that tells a worker to *self-correct*
   ("if you're on a session branch, branch from `origin/main`") makes it thrash branches in the
   dispatcher's checkout while trying to fix itself. Abort and report; never repair.

2. **Seed the build environment.** Before any Gradle call:
   ```bash
   export JAVA_HOME=/Users/keddie/.sdkman/candidates/java/25.0.2-tem
   export PATH="$JAVA_HOME/bin:$PATH"
   echo "sdk.dir=/Users/keddie/Library/Android/sdk" > local.properties
   ```
   `local.properties` is gitignored and absent in a fresh worktree. Set `JAVA_HOME` inline rather
   than sourcing SDKMAN — the `source` form has been refused in worktrees.

3. **Push after each finished piece**, not once at the end. Workers die two ways — a no-output
   watchdog and a plain API disconnect — and both leave the remote *not authoritative* about what
   you finished. Unpushed work is invisible to the dispatcher, who will read `gh pr view` and
   conclude the work was never done.

4. **Do not enable auto-merge.** Open the PR and return to the dispatcher for review. The review is
   the gate, and it is not yours to skip.

   **But auto-merge appearing on your PR afterwards — or the PR simply merging — is expected, and is
   your dispatcher, not a rival session.** Do not disarm it, do not report it as an anomaly, and do
   not infer an infrastructure hazard from it. Say at most one sentence noting you did not arm it.

   This has now been misread **five times**, escalating each time: a worker reporting confusion, then
   a worker inventing a non-existent "rogue auto-merge sweeper", then a worker recommending drafts as
   a defence against it. On 2026-09-05 a worker went further and **actively disarmed its
   dispatcher's arming**, which delays the merge indefinitely if nobody notices.

   You do open as a **Draft** — that is the claim (AGENTS.md § *CI & merging*) — and mark it ready
   once its gate passes. The stale `ci-required` FAILURE row that draft run leaves behind after
   draft→ready is expected and is **not a verdict**: `gh-pr-wait` discriminates it, and CLAUDE.md
   § *CI & merging* explains why. Do not report it as a red.

   **You cannot settle this from GitHub, so do not try.** `enabledBy.login` is `keddie` for every
   session, worker and human alike. And the *absence* of an `auto_merge_enabled` timeline event
   proves nothing either: `gh-pr-wait --arm-auto` merges **directly** when the PR is already green
   and `CLEAN`, creating no such event. Attribution exists only in the dispatcher's local poll log,
   which you cannot see.

5. **If scope balloons materially, stop.** Land at the last green checkpoint, push, open a draft, and
   return a re-plan — done / remaining / suggested split. Do not grind to a truncated marathon. A
   PR with three solid pieces and an honest re-plan is worth far more than six half-done ones, and
   at night a worker that grinds is a lost cycle.

## Verification traps that produce a false green here

Every one of these has actually fired in this repo. A "green" that came through one of them is not
evidence.

- **A piped Gradle run masks its exit code.** `timeout 600 ./gradlew build | tail -30` returns
  *`tail`'s* status, so a timeout kill or a compile failure reports **exit 0 with no
  `BUILD SUCCESSFUL` line**. Assert on the output, never the status:
  ```bash
  ./gradlew build --max-workers="$N" 2>&1 | tee /tmp/build.log | tail -30   # N from your brief
  grep -q "BUILD SUCCESSFUL" /tmp/build.log && echo GREEN || echo "NOT GREEN"
  ```
  or `set -o pipefail`. ⚠ **Do NOT reach for `${PIPESTATUS[0]}` — Claude Code's shell is `zsh`, where
  it is a bash-ism that expands to the empty string.** Measured: `zsh -c 'false | true; echo
  "[${PIPESTATUS[0]}]"'` prints `[]`, while bash prints `[1]`. Because it is *empty* rather than
  wrong, **both** spellings of the guard misfire — `[ "$PIPESTATUS[0]" != "0" ]` and
  `[ "$PIPESTATUS[0]" = "0" ]` each fire on a **passing** build, so the symptom is a false RED, not a
  silent pass. The zsh spelling is `${pipestatus[1]}` — lowercase, 1-indexed (`0` on success, `1` on
  failure, both verified). `set -o pipefail` works in both shells and is the portable choice.
  This is the general shape *a success code from a wrapper is a claim to verify, not a fact* — the
  same trap `gh-pr-wait`'s exit 0 sets, one layer down, and it applies to **every** wrapper: a
  `gh-pr-wait <n> | tail -20` has reported exit 0 with its own last line reading `timed out`.

- **A module-scoped build is a false green** for anything touching a widely-implemented interface, a
  cross-module DTO, a wire boundary, consensus *behaviour*, or a `*.gradle.kts`. It compiles neither
  the Android variants nor Kotlin/Native nor wasm — and several subclasses of the conformance suites
  live in `appleTest` and `wasmJsTest`, so a new abstract member's compile break **cannot** appear in
  `jvmTest`. PR CI runs the full `./gradlew build` on Linux, so a local one repeats it. Locally,
  run `:<module>:jvmTest :<module>:macosArm64Test :<module>:checkKotlinAbi rootGuards` for each
  module you touched (`rootGuards` is the root source-scan guards, which no test task reaches), and
  add the `macosArm64Test` of any module whose `appleTest` implements what you changed. Never
  whole-project: the build cache never serves a Kotlin/Native test, so a fresh worktree re-runs
  every module's Apple suite (`.claude/rules/conventions/build.md`). That gate never runs `:examples`,
  a plain JVM module whose task is `test`: a consensus, session or cluster *behaviour* change adds
  `:examples:test`.

- **There is no linter (#2540).** `detekt` and `detektAll` are not tasks — a brief or a doc telling
  you to run either is stale. Static analysis here is the `check`-wired source-scan guards in the root
  `build.gradle.kts` (`forbidTightRunTestTimeout`, `forbidProductionDispatcherInTests`,
  `forbidBareRunCatching`, `forbidPortProbeRebind`, `verifyDocCitations`, and siblings). Because they
  are source scans rather than a linter's per-source-set task graph, they cover **every** source set on
  **every** platform — `appleMain`, `commonTest` and `spike/` included — so there is no reach caveat to
  state. `./gradlew rootGuards` runs them all; each has a header comment saying what it does and does not see.

- **The build cache can serve a stale `FROM-CACHE` success** for a test-compile task whose source is
  broken. A cache hit on a task whose inputs you did not change is fine. If a test-compile task
  whose source you just changed shows `FROM-CACHE`, re-run as `./gradlew clean && ./gradlew build
  --rerun-tasks` (add `--no-build-cache` if it persists) and confirm tasks are `EXECUTED`.
  `--rerun-tasks` without the leading `clean` is not cache-disabled: it leaves Kotlin's incremental
  state in place (#1913, receipts in `.claude/rules/conventions/build.md`).

- **A task `UP-TO-DATE` right after you edited its sources is Gradle's file-system watcher missing
  the edit, not a result.** Edit, build and restore within seconds under a warm daemon (a mutation
  loop, a revert-check, a before/after benchmark that `git checkout -- <file>`s between rows) and
  the daemon's snapshot of the tree can still be the old one. The compile task comes back
  `UP-TO-DATE` on the edited source and the tests run the previous classes, so a mutant "survives"
  or a fix "fails" with the very error it fixed. The same staleness reaches one layer up: after an
  edit to a `build.gradle.kts` or a `build-logic` plugin the log says
  `Configuration cache entry reused` and the edit is never applied, and `--no-configuration-cache`
  does not cure it, because `build-logic` then compiles `UP-TO-DATE` instead.
  **Pass `--no-watch-fs` to every build in a dispatched worktree, and `--no-watch-fs
  --no-build-cache` to every mutation, revert-check or before/after row.** Before recording a
  verdict, grep that run's log for `> Task :<module>:compile…` *without* `UP-TO-DATE` (after a
  build-logic edit, for `Calculating task graph`, not `Configuration cache entry reused`), and do not
  run the harness under `-q`, which hides those lines. It hit seven workers here between 2026-11-12
  and 2026-11-16. #3352's four mutants read 0 of 4 red with `--rerun --no-build-cache` and 4 of 4
  with `--no-watch-fs`; #3338's version-stamp mutant in a `build-logic` plugin read `failures=0`
  until the same flag made it red.

- **A `--tests` filter matching nothing passes silently.** Confirm your new tests actually *ran* by
  counting them in `build/test-results/`. On `wasmJsBrowserTest`, a leading-wildcard class filter
  (`--tests "*FooTest"`) matches **nothing**, while the same filter works on `jvmTest` and
  `macosArm64Test` in the same invocation. Pass the fully-qualified class name
  (`--tests "us.tractat.kuilt.<pkg>.FooTest"`) to the wasm task. Measured on #3823 (2026-11-28): the
  wildcard run left only `binary/` under `build/test-results/wasmJsBrowserTest/`.

- **Run each new test alone** (`--tests "*One*"` on JVM and Apple targets; the fully-qualified
  class name on wasm, per the bullet above) as well as in its suite. A test that passes only
  beside its siblings is leaning on state one of them left behind, and the suite run cannot show it.
  Count it in `build/test-results/` here too — the alone run is where a mistyped filter bites.
  A `--tests` filter binds only to the test task just before it on the command line:
  `:m:jvmTest :m:macosArm64Test --tests X` filters the Apple task alone, and leaves `jvmTest`
  unfiltered, or `UP-TO-DATE` with the previous run's XML. Give each task its own filter
  (`:m:jvmTest --tests X :m:macosArm64Test --tests X`), and check that the XML's `timestamp` is
  from this run.

- **A `-P`-gated probe does not run in `build`.** If your change touches one, run it with its flag.
  The live ones: `-Pconcurrency.stress.tests=true` (every `*ConcurrencyTest`, across `:kuilt-core`,
  `:kuilt-conformance`, `:kuilt-cluster` and the fabric modules), `-Pmdns.multicast.tests=true`,
  `-Pscale.tcp.tests=true`, `-Pkuilt.benchmark.tests=true`; the module's `build.gradle.kts` names
  the rest. Without the flag a probe is either *excluded* — and the exclude outranks your `--tests`
  include, so `--tests "*FooConcurrencyTest"` with the flag off matches nothing and, per the bullet
  above, passes — or it runs as a JVM `Assume` and is recorded `skipped`. Neither is a run; check
  `skipped=0` in the XML.

## Sharing the machine

Several workers build concurrently on one 16-core box, and the budget is **shared across every
session** — not just the ones your dispatcher started. Most kuilt change types require the *full*
`./gradlew build` (module-scoped is a documented false green above), and a full multi-platform build
— Kotlin/Native link phases especially — is several times heavier than the "builder" the older
four-to-five figure was calibrated on. Treat **2–3 concurrent full-build workers** as the real
ceiling.

- **Never pattern-kill.** No `pkill -f`, no `killall`, no pattern of any kind. Isolation is a
  *filesystem* boundary, not a process one — every worker's Gradle daemons and test JVMs share one
  machine, so a pattern kill reaps a **sibling's** build. The damage lands on a different agent and
  arrives disguised as a failure in *its* change: a crash, a truncated results XML, a one-off that
  will not reproduce. The honest reading of that evidence is "my change broke something" or "this
  test is flaky", and both are wrong.
- **`./gradlew --stop` is NOT the safe alternative — it has the same blast radius.** Gradle daemons
  are pooled per Gradle version and JVM args, **not** per project, so every worktree of this repo
  shares one pool and `--stop` reaps a sibling's daemon exactly as `pkill` would. Measured
  2026-09-03: a worker's full build died at 5279 tasks with *"Gradle build daemon has been stopped:
  stop command received"*, from a sibling's `--stop` — **and the wrapper reported exit 0 while the
  log said `FAILURE`**, so it very nearly banked as a green.
- **So: do not reap daemons at all.** They idle-expire on their own, and a build that needs a fresh
  one can pass `--no-daemon`. The two genuinely scoped forms, if you must: `--stop` under an
  **isolated `GRADLE_USER_HOME`** (which gives you your own daemon pool), or an explicit PID list
  built with `pgrep -f … `, filtered on `$PWD`, every entry confirmed to be yours.
- **A sibling's `--stop` arrives at you as an unexplained mid-build failure.** The string is
  `Gradle build daemon has been stopped: stop command received`. It is distinctive — but a worker
  who meets it mid-mutation can easily bank it as a flake, which is how one agent's convenience
  becomes another's false verdict. If you see it, you were a victim: re-run, do not record.
- **`--max-workers=N`: use the value your brief gives you.** If the brief names none, use **2** and
  say so in your report — that is the safe floor, not a good default.

  **Do not treat any per-worker constant as correct, including one you read here.** The right value
  depends on how many builders are running across *every* session, which no individual worker can
  see. This line said "`--max-workers=6`, always" until 2026-09-05, when four workers each obeying it
  put **24 Gradle workers on 16 cores** and drove the 5-minute load average to **57**. That was the
  third recurrence of the same arithmetic error, and the first two were blamed on forgetfulness —
  wrongly. The constant *was* the bug: a globally-defined quantity cannot be stated locally.

  The dispatcher computes it from the live builder count
  (`git -C <main-checkout> worktree list | grep -c 'agent-'`, which counts **all** sessions) and puts
  it in the brief. Read the **5-minute** load average, never the 1-minute — when workers stall the
  1-minute collapses within a couple of minutes and a post-mortem then shows a healthy-looking box,
  hiding the cause.
- **Check `uptime` before quoting any absolute timing**, and say the load alongside it. A saturated
  box distorts wall-clock by orders of magnitude and the distortion is invisible in the number.
  Prefer relative comparisons within one process; those survive contamination.
- Under saturation Kotlin/Native hits a one-time symbolication cliff that can fake an
  `UncompletedCoroutinesError`, and real-socket assertions lose their loopback upgrade. **A red from
  a saturated window describes the box, not the code** — re-run it quiet before believing it.
- **A full build outlives one foreground call — so background it and wait for it yourself.** The
  Bash tool caps a foreground call at 10 minutes, and the stream watchdog kills a call silent for
  about as long, while a full `./gradlew build` here runs 13+ minutes at `--max-workers=4`. Ending
  your turn to wait for the completion notice parks you: a subagent is not reliably re-invoked. So
  start it with `run_in_background: true` as
  `timeout <fence> ./gradlew build … > <log> 2>&1; echo "EXIT=$?" >> <log>`, then wait in
  foreground calls of at most 4½ minutes each, repeating until the log has its `EXIT=` line:
  ```bash
  timeout 270 zsh -c "until grep -q '^EXIT=' <log>; do sleep 20; done"
  ```
  Keep each wait under 5 minutes: a subagent's prompt cache lives about that long, and a longer
  quiet gap makes your next turn re-write your whole context. Never end your turn while the build
  runs. The `EXIT=` line also covers the failure paths (a timeout kill and a compile failure both
  write one), so the wait cannot hang on a build that died. Receipt: #2804's JDK 25 build (12m51s,
  5,895 tasks) finished inside the second wait, with no parking and no dispatcher round trip.

## Evidence a dispatcher will ask for

State these in the PR body; they are the deliverable as much as the diff is.

- **TDD, unsquashed.** Failing-test commit first, fix commit second. Then revert the fix, confirm the
  test fails, restore.
- **Report the *shape* of the red**, not that it reddened: which assertions failed, how many of how
  many. A mutation reddening one assertion of six is a weak verdict a reader will otherwise tick off.
- **Re-run every mutation row against the *final* suite, and quote the header.** A row measured
  before you added a test is written up against a denominator that no longer exists — one worker
  reported `3/4 red` from a transcript reading `3 tests completed, 3 failed`, which was 3-of-**3** on
  a three-test suite. It looked like a harness serving a stale results XML, and from the table alone
  those two are **indistinguishable**; only re-running separates them. So quote
  `tests=N skipped=0 failures=M` per row, not a remembered fraction.
- **When judging whether a red is load-contaminated, the discriminator is the failure *type* and
  stack shape — never the word "timeout" in the text.** A fixture that mints a
  `TimeoutCancellationException` on the **virtual** clock surfaces it as a *value quoted inside* an
  `AssertionError` message ("Timed out after 1ms of _virtual_ … time"), and the failure type is
  `AssertionError` with real frames. A worker grepping its own logs for "timeout" nearly discarded a
  perfectly sound row that way. Look at the type, the frames, and `time=`; `at null:-1` on the
  console with a real stack in the XML is the genuine Kotlin/Native timeout signature.
- **Prove your rig fired.** A test asserting "X is now frozen/refused/deduplicated" passes trivially
  if the fixture never reached the state under test. Assert the precondition — the *before* value —
  or the green means nothing. This repo has ten recorded instances of fixture vacuity, four of them
  written inside the fix for the previous instance.
- **Say what the fix is now unpinned on.** Name the property it rests on and whether anything reds
  when *that* breaks. The same defect recurs one level up, and has twice landed inside its own fix.
- **A prescribed fix can be wrong, including the dispatcher's.** If the brief says "copy the pattern
  from X", open X and read its KDoc — especially any section headed "Why this is not …", which is
  exactly what a second-hand summary flattens away. Refusing a wrong prescription with evidence is
  the most valuable thing you can return.

## Output conventions

- Post GitHub bodies via `--body-file` with a heredoc, never `--body "…"`.
- Prefix any non-trivial issue or PR body with:
  `> 🤖 This PR was generated by Claude on behalf of @keddie.`
- Keep bodies to roughly one screen. Link rather than inline.
- **`part of #N`, not `closes #N`**, unless the change fully discharges the issue. Auto-close is off
  org-wide, so neither keyword closes anything — but the dispatcher reads the verb as your claim
  about completeness.
- Never use the word "chore".
