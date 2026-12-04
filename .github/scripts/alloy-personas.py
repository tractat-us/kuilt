#!/usr/bin/env python3
"""Run every command in the persona rules' Alloy model and check each verdict.

`docs/superpowers/formal/personas.als` is the gate for a change to the persona
rules (#4002). This script runs every `check` and `run` in it headless, each in
its own JVM under its own timeout, and compares each command's verdict with
`docs/superpowers/formal/personas.expected`. It fails, naming the command, when:

  * a verdict differs from the expected one;
  * a command timed out, crashed, or printed no verdict (a timeout is never a
    pass: it has no verdict at all);
  * the model has a command the expected file does not list, or the reverse;
  * any of the positive controls in POSITIVE_CONTROLS is missing from the model
    or is not SAT. That is checked here, apart from the expected file, so
    editing the file cannot quietly turn one off. Each control weakens one rule
    and must keep finding the hole that rule closes: a model that finds nothing
    would pass every UNSAT line.

`check` SAT means Alloy found a counterexample; `run` SAT means it found an
instance. UNSAT means none exists within the command's scope.

Alloy comes from its GitHub release as one pinned jar, checked against the
SHA-256 below before it runs. Java 17 or newer is needed: `$JAVA_HOME/bin/java`
if set, else `java` on the PATH.

Usage:

    python3 .github/scripts/alloy-personas.py                   # run and compare
    python3 .github/scripts/alloy-personas.py --write-expected  # regenerate the file
    python3 .github/scripts/alloy-personas.py --only P5_six,P8_deviceRetires

The `alloy-personas` job in ci.yml runs it on every PR that is not docs-only. A
change to personas.als or personas.expected is never docs-only, but a spec-only
`.md` edit to the persona rules is, and does not run the model. A full solve takes about
4 minutes there (214 s on #4003, the two `P3P10_six*` checks being the slow ones)
and about 70 s on a 16-core laptop.

`--write-expected` refuses to write when any command has no verdict. A
rule-change PR updates the model and the expected file together, and its body
says which verdicts moved and why.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.request
from dataclasses import dataclass
from pathlib import Path

ALLOY_VERSION = "6.2.0"
ALLOY_URL = (
    "https://github.com/AlloyTools/org.alloytools.alloy/releases/download/"
    f"v{ALLOY_VERSION}/org.alloytools.alloy.dist.jar"
)
ALLOY_SHA256 = "6b8c1cb5bc93bedfc7c61435c4e1ab6e688a242dc702a394628d9a9801edb78d"

SOLVER = "glucose"
# Each weakens one rule through a `Flag` and must find the hole that rule closes. They are pinned
# here as well as in the expected file, so a control cannot be dropped by editing that file alone.
POSITIVE_CONTROLS = (
    ("check", "K3_noJoinedContext", "SAT"),
    ("check", "K3_recoveryKillsOnlyWhatItSaw", "SAT"),
    ("check", "P8_deviceRetires", "SAT"),
    ("run", "item2_perStatement_answerFalls", "SAT"),
    # #4068's short reason: judging a revocation in part of its context counts too much (the
    # self-cut), and dropping either half of the sufficient condition lets that through.
    ("run", "short_selfCut", "SAT"),
    ("check", "short_condition_noRetireHalf", "SAT"),
    ("check", "short_condition_noRevokeHalf", "SAT"),
)

ROOT = Path(__file__).resolve().parents[2]
MODEL = ROOT / "docs/superpowers/formal/personas.als"
EXPECTED = ROOT / "docs/superpowers/formal/personas.expected"

EXPECTED_HEADER = """\
# Expected verdict of every command in personas.als, one per line: <run|check> <name> <SAT|UNSAT>.
# A check that is SAT found a counterexample; a run that is SAT found an instance.
# Checked in CI by .github/scripts/alloy-personas.py, which fails on any changed verdict.
# A rule-change PR updates personas.als and this file together. Regenerate with
#   python3 .github/scripts/alloy-personas.py --write-expected
# then read every changed line before committing it.
"""

COMMAND_LINE = re.compile(r"^\s*(\d+)\s*\.\s+(Run|Check)\s+(\S+)\s+for\b")
VERDICT_LINE = re.compile(r"^\s*(\d+)\.\s+(run|check)\s+(\S+)\s.*\b(SAT|UNSAT)\s*$")


@dataclass(frozen=True)
class Command:
    index: int
    kind: str  # "run" or "check"
    name: str
    size: int  # the sum of the numbers in its scope; a rough proxy for how long it solves


@dataclass
class Outcome:
    command: Command
    verdict: str | None  # "SAT", "UNSAT", or None when there is no verdict
    seconds: float
    problem: str | None = None


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def fetch_jar(directory: Path) -> Path:
    directory.mkdir(parents=True, exist_ok=True)
    jar = directory / f"alloy-{ALLOY_VERSION}.jar"
    if jar.exists() and sha256(jar) == ALLOY_SHA256:
        return jar
    partial = directory / f"alloy-{ALLOY_VERSION}.jar.part"
    print(f"Downloading Alloy {ALLOY_VERSION} from {ALLOY_URL}", flush=True)
    for attempt in range(1, 4):
        try:
            with urllib.request.urlopen(ALLOY_URL, timeout=120) as response, partial.open("wb") as out:
                shutil.copyfileobj(response, out)
            break
        except OSError as failure:
            if attempt == 3:
                raise SystemExit(f"error: could not download Alloy: {failure}")
            time.sleep(5 * attempt)
    actual = sha256(partial)
    if actual != ALLOY_SHA256:
        partial.unlink()
        raise SystemExit(
            f"error: Alloy jar checksum mismatch: expected {ALLOY_SHA256}, got {actual}. "
            "Refusing to run it."
        )
    partial.replace(jar)
    return jar


def java_binary() -> str:
    home = os.environ.get("JAVA_HOME")
    java = str(Path(home) / "bin" / "java") if home else shutil.which("java")
    if not java:
        raise SystemExit("error: no Java found; set JAVA_HOME or put java on the PATH (17+).")
    probe = subprocess.run([java, "-version"], capture_output=True, text=True)
    match = re.search(r'version "(\d+)', probe.stderr + probe.stdout)
    if not match or int(match.group(1)) < 17:
        raise SystemExit(f"error: Alloy needs Java 17+; {java} reports: {probe.stderr.strip()}")
    return java


def alloy(java: str, jar: Path, *args: str, timeout: float | None = None) -> subprocess.CompletedProcess:
    return subprocess.run(
        [java, "--enable-native-access=ALL-UNNAMED", "-jar", str(jar), *args],
        capture_output=True,
        text=True,
        timeout=timeout,
        cwd=ROOT,
    )


def list_commands(java: str, jar: Path, model: Path) -> list[Command]:
    listed = alloy(java, jar, "commands", str(model), timeout=300)
    commands = []
    for line in listed.stdout.splitlines():
        match = COMMAND_LINE.match(line)
        if match:
            scope = line[match.end():]
            size = sum(int(number) for number in re.findall(r"\d+", scope))
            commands.append(Command(int(match.group(1)), match.group(2).lower(), match.group(3), size))
    if listed.returncode != 0 or not commands:
        raise SystemExit(
            f"error: Alloy could not list the model's commands (exit {listed.returncode}).\n"
            f"{listed.stdout}\n{listed.stderr}"
        )
    names = [command.name for command in commands]
    duplicates = sorted({name for name in names if names.count(name) > 1})
    if duplicates:
        raise SystemExit(f"error: command names must be unique; repeated: {', '.join(duplicates)}")
    return commands


def run_one(java: str, jar: Path, model: Path, command: Command, timeout: float, scratch: Path) -> Outcome:
    output = scratch / f"{command.index:03d}-{command.name}"
    started = time.monotonic()
    try:
        done = alloy(
            java, jar, "exec", "-f", "-s", SOLVER, "-t", "none",
            "-o", str(output), "-c", str(command.index), str(model),
            timeout=timeout,
        )
    except subprocess.TimeoutExpired:
        return Outcome(command, None, time.monotonic() - started, f"timed out after {timeout:.0f} s")
    seconds = time.monotonic() - started
    log = (done.stdout + "\n" + done.stderr).replace("\b", "")
    if done.returncode != 0:
        return Outcome(command, None, seconds, f"Alloy exited {done.returncode}:\n{log.strip()[-2000:]}")

    # The verdict line numbers the commands this exec ran from 00, not by their index in the
    # model, so it is matched on kind and name. Exactly one line must name this command.
    printed = [match.group(4) for match in map(VERDICT_LINE.match, log.splitlines())
               if match and match.group(2) == command.kind and match.group(3) == command.name]
    if len(printed) > 1:
        return Outcome(command, None, seconds, f"Alloy printed {len(printed)} verdicts:\n{log.strip()[-2000:]}")
    printed = printed[0] if printed else None
    if printed is None:
        return Outcome(command, None, seconds, f"Alloy printed no verdict:\n{log.strip()[-2000:]}")

    # Second witness: the receipt carries a solution exactly when the command was SAT.
    try:
        receipt = json.loads((output / "receipt.json").read_text())
        has_solution = bool(receipt["commands"][command.name].get("solution"))
    except (OSError, KeyError, ValueError) as failure:
        return Outcome(command, None, seconds, f"unreadable receipt.json: {failure}")
    if has_solution != (printed == "SAT"):
        return Outcome(command, None, seconds, f"Alloy printed {printed} but the receipt disagrees")
    return Outcome(command, printed, seconds)


def read_expected(path: Path) -> dict[str, tuple[str, str]]:
    expected: dict[str, tuple[str, str]] = {}
    for number, raw in enumerate(path.read_text().splitlines(), start=1):
        line = raw.split("#", 1)[0].strip()
        if not line:
            continue
        fields = line.split()
        if len(fields) != 3 or fields[0] not in ("run", "check") or fields[2] not in ("SAT", "UNSAT"):
            raise SystemExit(f"error: {path}:{number}: expected '<run|check> <name> <SAT|UNSAT>', got: {raw}")
        if fields[1] in expected:
            raise SystemExit(f"error: {path}:{number}: {fields[1]} is listed twice")
        expected[fields[1]] = (fields[0], fields[2])
    return expected


def summary_table(outcomes: list[Outcome], expected: dict[str, tuple[str, str]]) -> str:
    rows = ["| # | Command | Expected | Actual | Seconds |", "|---|---|---|---|---|"]
    for outcome in sorted(outcomes, key=lambda o: o.command.index):
        command = outcome.command
        want = expected.get(command.name, ("", "—"))[1]
        got = outcome.verdict or "**none**"
        mark = "" if outcome.verdict == want else " ❌"
        rows.append(f"| {command.index} | `{command.kind} {command.name}` | {want} | {got}{mark} | {outcome.seconds:.1f} |")
    return "\n".join(rows)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n", 1)[0])
    parser.add_argument("--timeout", type=float, default=600,
                        help="seconds allowed to each command before it fails (default 600)")
    parser.add_argument("--jobs", type=int, default=os.cpu_count() or 1,
                        help="commands solved at once (default: the CPU count)")
    parser.add_argument("--jar-dir", type=Path,
                        default=Path(os.environ.get("RUNNER_TEMP", tempfile.gettempdir())) / "alloy",
                        help="where the Alloy jar is downloaded and cached")
    parser.add_argument("--model", type=Path, default=MODEL)
    parser.add_argument("--expected", type=Path, default=EXPECTED)
    parser.add_argument("--only", help="comma-separated command names to run (no completeness check)")
    parser.add_argument("--write-expected", action="store_true",
                        help="write the actual verdicts to the expected file instead of comparing")
    args = parser.parse_args()

    java = java_binary()
    jar = fetch_jar(args.jar_dir)
    commands = list_commands(java, jar, args.model)
    if args.only:
        wanted = set(args.only.split(","))
        unknown = wanted - {command.name for command in commands}
        if unknown:
            raise SystemExit(f"error: no such command: {', '.join(sorted(unknown))}")
        commands = [command for command in commands if command.name in wanted]

    print(f"Java: {java}", flush=True)
    print(f"Alloy {ALLOY_VERSION}, solver {SOLVER}: {len(commands)} commands, "
          f"{args.jobs} at a time, {args.timeout:.0f} s each", flush=True)
    started = time.monotonic()
    outcomes: list[Outcome] = []
    with tempfile.TemporaryDirectory(prefix="alloy-personas-") as scratch, \
            concurrent.futures.ThreadPoolExecutor(max_workers=args.jobs) as pool:
        # Largest scopes first, so a slow command never starts last and stretches the wall time.
        futures = [pool.submit(run_one, java, jar, args.model, command, args.timeout, Path(scratch))
                   for command in sorted(commands, key=lambda c: (-c.size, c.index))]
        for future in concurrent.futures.as_completed(futures):
            outcome = future.result()
            outcomes.append(outcome)
            print(f"  {outcome.command.kind:5} {outcome.command.name:28} "
                  f"{outcome.verdict or 'NO VERDICT':10} {outcome.seconds:7.1f} s", flush=True)
    wall = time.monotonic() - started
    print(f"Wall time {wall:.0f} s", flush=True)

    failures: list[str] = []
    for outcome in sorted(outcomes, key=lambda o: o.command.index):
        if outcome.problem:
            failures.append(f"{outcome.command.name}: no verdict — {outcome.problem}")

    if args.write_expected:
        if failures:
            print("\n".join(["error: not writing the expected file:", *failures]), file=sys.stderr)
            return 1
        lines = [f"{o.command.kind} {o.command.name} {o.verdict}"
                 for o in sorted(outcomes, key=lambda o: o.command.index)]
        args.expected.write_text(EXPECTED_HEADER + "\n".join(lines) + "\n")
        print(f"Wrote {len(lines)} verdicts to {args.expected}")
        return 0

    expected = read_expected(args.expected)
    by_name = {outcome.command.name: outcome for outcome in outcomes}
    for outcome in sorted(outcomes, key=lambda o: o.command.index):
        command = outcome.command
        if command.name not in expected:
            failures.append(f"{command.name}: in the model but not in {args.expected.name}; add its verdict")
            continue
        kind, verdict = expected[command.name]
        if kind != command.kind:
            failures.append(f"{command.name}: expected file says {kind}, the model says {command.kind}")
        if outcome.verdict and outcome.verdict != verdict:
            failures.append(f"{command.name}: verdict changed — expected {verdict}, got {outcome.verdict}")
    if not args.only:
        for name in sorted(set(expected) - set(by_name)):
            failures.append(f"{name}: in {args.expected.name} but not in the model; remove the line")

    for control_kind, control_name, control_verdict in POSITIVE_CONTROLS:
        if args.only and control_name not in by_name:
            continue
        control = by_name.get(control_name)
        if control is None or control.command.kind != control_kind:
            failures.append(f"positive control: the model has no `{control_kind} {control_name}`")
        elif control.verdict != control_verdict:
            failures.append(f"positive control: {control_name} must be {control_verdict}, got "
                            f"{control.verdict or 'no verdict'}; the model has stopped finding "
                            "the hole it plants")

    table = summary_table(outcomes, expected)
    step_summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if step_summary:
        with open(step_summary, "a") as out:
            out.write(f"### Persona rules Alloy model\n\nWall time {wall:.0f} s, "
                      f"{args.jobs} at a time.\n\n{table}\n")

    if failures:
        for failure in failures:
            print(f"::error::{failure.splitlines()[0]}" if os.environ.get("GITHUB_ACTIONS") else f"FAIL {failure}",
                  file=sys.stderr)
            if os.environ.get("GITHUB_ACTIONS") and "\n" in failure:
                print(failure, file=sys.stderr)
        return 1
    print(f"All {len(outcomes)} verdicts match {args.expected.name}; "
          f"the {len(POSITIVE_CONTROLS)} positive controls are SAT.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
