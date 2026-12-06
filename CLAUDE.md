@AGENTS.md

**Do this first, before answering or acting on anything:** if no text from `AGENTS.md` appears above this line, your session started below the repository root and the `@AGENTS.md` import was skipped. Use the Read tool on `AGENTS.md` at the repository root now (and on any `AGENTS.md` in the directory you are working in), then follow it — it holds this repo's rules.

## Claude Code

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Families

kuilt's agent-facing docs are split per family: a path-scoped rule file loads
automatically when an agent reads a file under one of that family's modules, and
the matching cookbook file is where the symptom→primitive snippets live.

| Family | Rule file | Cookbook file |
|---|---|---|
| Fabrics | `.claude/rules/fabrics.md` | `docs/agent-cookbook/fabrics.md` |
| Session | `.claude/rules/session.md` | `docs/agent-cookbook/session.md` |
| Replication | `.claude/rules/replication.md` | `docs/agent-cookbook/replication.md` |
| Consensus | `.claude/rules/consensus.md` | `docs/agent-cookbook/consensus.md` |
| Heddle | `.claude/rules/heddle.md` | `docs/agent-cookbook/heddle.md` |
| Warp | `.claude/rules/warp.md` | `docs/agent-cookbook/warp.md` |
| Otel | `.claude/rules/otel.md` | `docs/agent-cookbook/otel.md` |

Cross-cutting rules that are scoped by file type rather than by family live one level down, in
`.claude/rules/conventions/` (`AGENTS.md` § *Conventions specific to this repo* lists them). They
sit in a subdirectory because every file directly under `.claude/rules/` is read as a family by
`verifyFamilyRules`, `verifySkillReferences` and `skill-staleness.yml`; Claude Code loads rule
files from subdirectories too.

## CI & merging

**Don't hand-roll a merge poll — run `~/.claude/bin/gh-pr-wait <PR> --arm-auto`.**
It exits on a terminal state (`0` merged, `1` gate failed, `2` conflict, `3`
timeout, `4` closed, `5` blocked) and encodes the traps below. This paragraph
used to describe those traps and expect you to apply them by hand; that failed
twice in one session while landing #1760, which is why the fix is now executable.

**The trap, and why the obvious fix is also wrong.** A drafted-then-readied PR
keeps a STALE `ci-required` FAILURE in `statusCheckRollup`: opening as Draft
skips the `build-jvm` / `build-native` jobs, so the aggregator records a
`FAILURE` for that draft run, and marking the PR ready starts a fresh run while
GitHub leaves **both** entries under the `ci-required` name. Scanning the rollup
for the substring `FAILURE` false-alarms on every iteration. **But keying the
verdict to the newest run id — the fix this file used to recommend — is also
wrong:** for ~30 s after `gh pr ready` the post-ready run does not exist yet, so
the newest row *is* the stale draft row. The sound discriminator is structural:
**a run whose non-aggregator jobs are all `SKIPPED` executed nothing, and is
never a verdict.** Do not avoid it by opening the PR ready: the claim is the
Draft PR (see AGENTS.md), so this stale row is the expected cost of every
draft→ready PR.
