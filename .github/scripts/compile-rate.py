#!/usr/bin/env python3
"""Kotlin compile tasks that analysed source unusually slowly, as a Markdown summary (#4152).

    python3 .github/scripts/compile-rate.py [report-dir] [--summary FILE]

Reads the Kotlin build reports (`*.txt`) that `-Pkotlin.build.report.output=file` writes, by default
under `build/reports/kotlin-build`. Each compile task's section gives the lines it analysed and the
rate. One file that sent type inference exponential took its module to 149 lines/s for over a minute,
and nothing in the build said so.

A task is listed when its rate is under `--min-rate` (400 lines/s) AND its analysis took at least
`--min-seconds` (30 s). Both numbers come from CI, whose runner is several times slower than a
laptop: on #4451's run the median rate was 2,191 lines/s. #4152 proposed 1,000, and on that run
1,000 flagged a healthy compile (`:kuilt-identity`'s Android tests, 911 lines/s for 34 s). The time
limit is there because a small module on a cold compiler daemon reads as slow; the same run had
`:kuilt-crdt-test` at 481 lines/s for 9 s. The number of tasks it excused is printed, and so is the
median, so a drift in either is visible.

Kotlin/Native compiles are counted and not judged, because their sections carry no line count. The
cause seen so far was in the frontend, so it slows the JVM compile of the same source too. Wasm link
tasks (`compile…Executable…`) are left out: they link klibs and analyse no source.

It only warns: it always exits 0. It never passes in silence either. A missing report, a report in a
shape it does not know, and a build that compiled nothing each get their own line in the summary.
The controls are in test_compile_rate.py, which the doc-citations job runs.
"""
import argparse
import glob
import os
import re
import statistics

TASK = re.compile(r"^Task '([^']+)' (finished in|was skipped)")
RATE = re.compile(r"^\s*Analysis lines per second: (\d+)\s*$")
LINES = re.compile(r"^\s*Number of lines analyzed: (\d+)\s*$")
ANALYSIS = re.compile(r"^\s*Compiler code analysis: ([\d.]+) s\s*$")
# A Kotlin compile that ran. `Run native in process` marks the Kotlin/Native ones.
COMPILED = re.compile(r"^\s*Run compilation in Gradle worker:")
NATIVE = re.compile(r"^\s*Run native in process:")

HEADING = "### Kotlin compile rate"


def parse(text):
    """The report's task sections, or an empty list when the text holds none."""
    tasks = []
    for line in text.splitlines():
        if m := TASK.match(line):
            tasks.append({"task": m.group(1), "compiled": False, "native": False,
                          "rate": None, "lines": None, "seconds": None})
        elif not tasks:
            continue  # the build-wide totals above the first section
        elif m := RATE.match(line):
            tasks[-1]["rate"] = int(m.group(1))
        elif m := LINES.match(line):
            tasks[-1]["lines"] = int(m.group(1))
        elif m := ANALYSIS.match(line):
            tasks[-1]["seconds"] = float(m.group(1))
        elif COMPILED.match(line):
            tasks[-1]["compiled"] = True
        elif NATIVE.match(line):
            tasks[-1]["native"] = True
    return tasks


def report(texts, min_rate, min_seconds):
    """(markdown lines, warning messages) for the text of each report file."""
    if not texts:
        message = "No Kotlin build report was found, so no compile was judged."
        return [message], [message]
    parsed = [parse(text) for text in texts]
    if not all(parsed):
        message = "A Kotlin build report has no task sections this script recognises; its format may have changed."
        return [message], [message]
    compiles = [t for tasks in parsed for t in tasks if t["compiled"] and "Executable" not in t["task"]]
    if not compiles:
        return ["No Kotlin compile ran (every one was up to date, cached or skipped), so none was judged."], []

    rated = [t for t in compiles if None not in (t["rate"], t["lines"], t["seconds"])]
    native = [t for t in compiles if t not in rated and t["native"]]
    unread = [t for t in compiles if t not in rated and not t["native"]]
    under = sorted((t for t in rated if t["rate"] < min_rate), key=lambda t: t["rate"])
    slow = [t for t in under if t["seconds"] >= min_seconds]

    median = round(statistics.median(t["rate"] for t in rated)) if rated else 0

    out, warnings = [], []
    if slow:
        out += [f"**{len(slow)} compile task(s) analysed under {min_rate:,} lines/s for {min_seconds:g} s or more.** "
                "Look for one file that is slow to type-check: compile the module's files one at a time.",
                "", "| task | lines/s | lines | analysis |", "|---|---:|---:|---:|"]
        out += [f"| {t['task']} | {t['rate']:,} | {t['lines']:,} | {t['seconds']:.1f} s |" for t in slow]
        out.append("")
        warnings += [f"{t['task']} analysed {t['rate']:,} lines/s for {t['seconds']:.0f} s; "
                     f"this build's median is {median:,} (#4152)." for t in slow]
    elif rated:
        slowest = min(rated, key=lambda t: t["rate"])
        out.append(f"No slow compile. The lowest rate was {slowest['rate']:,} lines/s, "
                   f"{slowest['task']} ({slowest['lines']:,} lines in {slowest['seconds']:.1f} s).")
    if rated:
        out.append(f"The median rate was {median:,} lines/s.")
    out.append(f"Judged {len(rated)} compile task(s); {len(under) - len(slow)} read under {min_rate:,} lines/s "
               f"but took under {min_seconds:g} s. Not judged: {len(native)} Kotlin/Native, which report no line count.")
    if unread:
        message = (f"{len(unread)} other compile task(s) reported no analysis rate, so the report's format may have "
                   f"changed: {', '.join(t['task'] for t in unread[:5])}{', …' if len(unread) > 5 else ''}.")
        out.append(message)
        warnings.append(message)
    return out, warnings


def read_all(directory):
    texts = []
    for path in sorted(glob.glob(os.path.join(directory, "*.txt"))):
        with open(path, errors="replace") as f:
            texts.append(f.read())
    return texts


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("directory", nargs="?", default="build/reports/kotlin-build")
    parser.add_argument("--min-rate", type=int, default=400)
    parser.add_argument("--min-seconds", type=float, default=30.0)
    parser.add_argument("--summary", help="file to append the Markdown to")
    args = parser.parse_args(argv)
    try:
        out, warnings = report(read_all(args.directory), args.min_rate, args.min_seconds)
    except Exception as e:  # warn-only: a defect in here must not cost the job its build
        message = f"The compile-rate summary failed and judged nothing: {type(e).__name__}: {e}"
        out, warnings = [message], [message]
    text = "\n".join([HEADING, "", *out]) + "\n"
    print(text)
    for w in warnings:
        print(f"::warning title=Kotlin compile rate::{w}")
    if args.summary:
        try:
            with open(args.summary, "a") as f:
                f.write(text + "\n")
        except OSError as e:
            print(f"::warning title=Kotlin compile rate::could not append to {args.summary}: {e}")


if __name__ == "__main__":
    main()
