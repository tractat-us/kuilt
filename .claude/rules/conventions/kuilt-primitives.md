---
paths:
  - ".claude/skills/kuilt-primitives/**"
  - "docs/agent-cookbook.md"
  - "docs/agent-cookbook/**"
---
# The `kuilt-primitives` skill is part of the public surface

Moved out of `CLAUDE.md`. The rule that a new public primitive updates this skill in the same PR
is in `docs-sync.md` beside this file, because it fires on Kotlin source.

`.claude/skills/kuilt-primitives/` is how a coding agent working in a *consumer* repo discovers
what this library already provides. It is **source of truth**: consumers vendor a byte-identical
copy of the whole directory and refresh it on a daily sync job, so whatever is here propagates
outward unreviewed. It is a router and its reference files (#3601): `SKILL.md` carries the
`description`, the few routes everyone hand-rolls, and a family table naming
`reference/<family>.md`, which holds that family's rows. The cookbook is the long form — the skill
intercepts, the cookbook explains — and the cookbook is an index (`docs/agent-cookbook.md`) over
seven family files (`docs/agent-cookbook/<family>.md`), so a route names one family file, not the
whole thing. The seven families are the same seven everywhere: `.claude/rules/`, the cookbook, and
`reference/`. `verifySkillReferences` holds `reference/` to `.claude/rules/` in both directions.

kuilt is where this pattern started and two sibling libraries (`fgn`, `hanab-kt`) copy it, so treat
the rules below as the reference version rather than a local convention.


- **But the `description` is a fixed budget, so adding a trigger means removing one.** The router
  body and the reference files are free of *that* cap — both are lazy. A compact index routes,
  prose does not: the router body is capped at **8,192 bytes (8 KiB)** of UTF-8 after the closing
  frontmatter delimiter, and each reference file at **4,096 bytes (4 KiB)** whole, both enforced by
  `verifySkillBodyBudget` in `check` and in the `doc-citations` CI job. A reference file is read
  whole to find one route, so its cap is the point to split a family into
  `reference/<family>/<section>.md`, not a number to raise. The measured sizes are recorded in
  `build/verification/verify-skill-body-budget.ok`. The `description:` is **eager**,
  loaded on every turn of every session and every subagent in every repo that vendors this file,
  and the Agent Skills spec caps it at **1,024 characters**, the cap `verifySkillDescriptionBudget`
  enforces (#4211). Claude Code truncates it at `skillListingMaxDescChars`, **default 1,536
  characters**. Past that a phrase is not weak, it is **absent**: it never reaches the deciding
  model, so it routes nothing, and nothing reports it.
  This repo's own advice caused the failure — the same-PR bullet (in `docs-sync.md`) says "add the trigger phrases", so a
  skill that wasn't firing kept getting phrases appended, and `kuilt-primitives` reached 8,155
  characters of which **81% had never been seen by any model** (#2662). The receipt is #2572, and it
  is the whole argument in one line: `6e80d89b` fixed a skill that was failing to route by
  **appending** its `pumpIn` trigger — *"OR collecting a flow for the life of a session — a
  background pump, a long-lived collector, `launchIn`, …"* — as a 562-character run landing at
  offset 6,878, with `pump` at 6,942 and `launchIn` at 6,973 against a 1,536 cap. **The routing fix
  for a routing failure was itself unroutable**, and nothing said so. Appending is the natural
  remedy and is precisely the operation that cannot work.

  **And this is not archaeology — it was still happening the night the guard landed.** `2903e32b`
  (#2688) added a discovery-isolation route, correctly, in the same PR as the primitive, exactly as
  the same-PR bullet requires; it appended 252 characters at offset 5,256, putting its `discovery`
  trigger at **5,294** of an 8,155-character description. Written, reviewed and merged by people
  following the documented process, and it would have routed nothing, forever. That is what makes
  this a guard rather than a note: every party was doing as instructed, and the instruction was
  wrong.

  Explanatory prose belongs in the cookbook. The body is outside the eager cap but capped at
  **8,192 bytes (8 KiB)**, each reference file at 4 KiB, by `verifySkillBodyBudget`; a trigger only earns its place by
  displacing another. `verifySkillDescriptionBudget` (root build,
  in `check` and in the `doc-citations` CI job, since a SKILL.md edit is docs-only) enforces the cap,
  and also parses the frontmatter as YAML (#4217). It reds when the frontmatter does not parse,
  which stops the skill loading altogether, and also when it repeats a key. It reds when
  `description` is not one whole string: a comment cuts it short, or it reads as null, a bool or a
  list. **That half has already happened too, and it is not a near-miss:** before
  `e0aa31a4` (#2541) one bare `: ` inside the scalar made the frontmatter **invalid YAML**, so the
  skill was absent from every listing — routing nothing at all — until that commit replaced the
  colon with an em-dash by hand. Note what #2541 is *filed* as: vendored drift, and the fix as
  "repair the canonical skill". It was not drifting, it was **broken** — and the reason nobody could
  tell is the reason this guard exists, since an unparseable frontmatter and a merely-absent skill
  look identical from outside. So **both** things the guard checks have already bitten here, and
  neither announced itself.
- **It must never be more than 7 days behind the library.** `.github/workflows/skill-staleness.yml`
  opens a tracking issue when published `commonMain` moves and the skill doesn't; it deliberately
  does not fail a build, because a stale skill is not a reason to block someone else's merge. The
  same job makes the same comparison **per family** — each family's modules, read out of
  `.claude/rules/<family>.md`'s `paths:`, against the newest of that file,
  `docs/agent-cookbook/<family>.md` and the skill's `reference/<family>.md` (or
  `reference/<family>/`), under its own issue title. A reference file never counts toward the
  whole-library comparison, for the reason that follows. That arm exists because one touch of
  `SKILL.md` clears the whole-library comparison for all seven families at once, so a cookbook page
  nobody has opened in a year sits behind a green check.
- **Renaming or removing a primitive means fixing the route, not leaving it dangling.** A route
  naming the wrong symbol is worse than no route — it is confident, and the agent trusts it over
  its own reading. Verify against the declaration in source, never against a doc page.
- **Route to a symbol a consumer can actually reference.** `→ use the CRDT module` is prose and
  changes no behaviour; naming `LWWRegister` does. And check the visibility: the rejoin route named
  `SeamRoom` for a year, which is `internal`.
- **The frontmatter is parsed as YAML — keep it parseable.** The `description` is one enormous
  unquoted plain scalar, so a bare `: ` or ` #` inside it breaks the whole block and the skill stops
  loading. Prefer an em-dash. `ruby -ryaml -e 'YAML.safe_load(File.read(ARGV[0]).split(/^---$/)[1])'`
  settles it in a second.
- **The directory is the unit, and every file in it must survive the consumer's sync.** A copy of
  `SKILL.md` alone delivers a router pointing at files that are not there. The sync mirrors the
  directory and refuses the *whole* skill on anything but regular, non-executable `.md` files whose
  path components match `[A-Za-z0-9._-]` and do not start with `.` (and past 200 files, 1 MiB a
  file, 4 MiB in all), so a script or a dotfile dropped in here freezes every consumer on its last
  copy. A route-check script belongs under `.github/scripts/`. `verifySkillReferences` (in `check`
  and the `doc-citations` job) refuses five things: a reference file the router never names
  (ORPHAN), a name with no file (DANGLING), a `Jump to` anchor no cookbook heading carries (JUMP),
  a reference file outside every `.claude/rules/<family>.md` family or a family with no reference
  file (FAMILY), and anything the sync would refuse, a file containing a `\r` included (SYNC).
- **Never hand-edit a vendored copy in a consumer repo.** It is a cache; fix it here and let the
  sync carry it down. The corollary is that this copy is the last line of defence — an auto-sync
  propagates corruption just as faithfully as content (#2541).
