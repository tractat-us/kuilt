---
paths:
  - "**/src/**/*.kt"
  - "**/module.md"
  - "Writerside/**"
  - "docs/**"
---
# Keeping docs in sync with code

Moved out of `AGENTS.md` and `CLAUDE.md`. Scoped to Kotlin source because a public-API change is
what triggers these rules.

**`@sample` functions are compiled as part of `commonTest`** (wired by the `kuilt.kmp-library` convention plugin — any `src/commonSamples/kotlin/` directory is added to `commonTest` source roots). A typo or API change that breaks a sample breaks the build. Treat sample functions as load-bearing.

**The `@sample` *link* is enforced too — `verifySampleLinks` (in the root `build.gradle.kts`, wired into `check`, and run in the `doc-citations` CI job so a docs-only `module.md` edit is covered) fails the build on a tag Dokka cannot resolve (#2259), and on **any** `@sample` in a `module.md`, which Dokka never expands there (#2206).** A tag resolves only when it **starts its KDoc line** (written mid-line Dokka does not parse it as a tag at all — no sample, no warning), is **fully qualified** (a bare name never resolves, even in the sample's own package), names a **function**, and lives in the **citing module's own** `src/commonSamples/kotlin`. That last one is the quiet trap: the convention plugin gives each module only its own samples root, so a tag naming a real sample in a *sibling* module compiles, reads correctly, and renders nothing.

When you change public API:
- Update the KDoc on the changed declaration.
- Update (or add) the matching `@sample` function in `src/commonSamples/kotlin/`.
- If the type has a `crdt-<type>.md` Writerside topic, update its inlined snippet so it still matches the source, and update the `<!-- verbatim from … -->` citation if the function was renamed.

When you rename or remove a test function that a Writerside snippet cites, update the `<!-- verbatim from … -->` comment and the inlined code block in the corresponding topic file.

**Citations are enforced — `verifyDocCitations` (in the root `build.gradle.kts`, wired into `check`, and run as its own `doc-citations` CI job so docs-only PRs are covered too) fails the build on a citation that has drifted from, or dangles off, the source it names (#1792).** Two markers, two strengths:

- `<!-- verbatim from <path>#<symbol> -->` — the block must still appear in the cited declaration character-for-character, modulo indentation. Accepted forms: the whole declaration (including its leading `@annotations`), its body with braces stripped, or a *contiguous* run of either (which is what lets one long test back several walkthrough blocks). A citation with no `#symbol` is matched against the whole file.
- `<!-- condensed from <path>#<symbol> -->` — the block is deliberately abridged or reworded; only the path and symbol have to resolve.

**A bare `// …` line marks an omission and keeps the block `verbatim` (#1825).** It is for the shape a contiguous run cannot express — most often a class shell with members left out:

```kotlin
class InMemoryLoomConformanceTest : SeamConformanceSuite() {
    private val loom = InMemoryLoom()
    override fun newLoomPair(): Pair<Loom, Loom> = loom to loom
    // …
}
```

The marker *adds* an assertion — "source was omitted here" — it does not relax one. Each part between markers must still be a contiguous, character-for-character run of the source; the parts must appear in **source order**, must not overlap, and every marker must elide **at least one real line** (so a marker between two adjacent lines is rejected, not waved through). A marker at the start or end of a block, or two in a row, is rejected too — it would assert an omission on one side and nothing on the other. Reach for it instead of `condensed from` whenever the only reason a block isn't verbatim is that you left the middle out.

**A block using the marker must name a `#symbol`.** Without one the block is matched against the whole file, and elision over a whole file would let it draw its parts from two unrelated declarations and present them as one flow — every line real, every line in order, and the block still misrepresenting the source. Naming the declaration bounds the match to it (and buys rename protection on that declaration for free).

So when a block stops being a literal quote — you dropped the source's own comments, trimmed an assertion message, reworded a line — **relabel it `condensed from` rather than leaving a `verbatim from` that lies.** A block that claims to be verbatim and isn't is worse than no citation, because a reader stops checking. Run `./gradlew verifyDocCitations` (about a second) after touching either side.

**Relabel only when the block *cannot* be a literal quote — otherwise re-copy it, or mark the gaps.** `condensed from` is the cheapest way past a red gate and it is a **one-way door**: that block is never content-checked again. Reach for it when the snippet is genuinely illustrative or reworded; not when re-copying is a two-line edit, and **not merely because you left the middle out** — a block that splices non-adjacent chunks, or abridges a class down to the members being discussed, stays `verbatim` with a `// …` at each gap. And relabelling never hides a *rename* — a `condensed` citation whose symbol disappears still fails.

## A public primitive updates the `kuilt-primitives` skill

`.claude/skills/kuilt-primitives/` is how a coding agent in a consumer repo finds what kuilt
provides; its structure, budgets and sync rules are in `kuilt-primitives.md` beside this file.

- **Adding a public primitive means updating the skill in the SAME PR** — a row in its family's
  `reference/<family>.md` (and in the router's headline table only if it is one of the few every
  consumer hand-rolls), the trigger phrases in `description` that should reach it, and a symptom→primitive
  entry in the family file the route names, `docs/agent-cookbook/<family>.md`, quoting a compiled
  snippet (`<!-- verbatim from … -->`), with its row in the `docs/agent-cookbook.md` index
  alongside. A primitive nobody is routed to gets reinvented downstream. Same obligation for a
  fabric, a `Room`/reconnect entry point, a CRDT, a liveness detector, a consensus/`GameSession`
  entry point, a dealing/gossip primitive — anything a consumer would otherwise hand-roll.
