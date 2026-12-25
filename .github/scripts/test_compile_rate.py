"""Controls for compile-rate.py: a slow report warns, a normal one does not, and nothing passes in silence.

The task sections are cut from real Kotlin 2.4.21 reports of `:kuilt-crdt-test`. SLOW is a compile
with a six-op binding in the exponential shape of #4152 added. The CI_* sections carry the figures of
the two healthy compiles that came nearest the limits on #4451's build-jvm run.
"""
import contextlib
import importlib.util
import io
from pathlib import Path
import tempfile
import unittest

spec = importlib.util.spec_from_file_location('compile_rate', Path(__file__).with_name('compile-rate.py'))
rate = importlib.util.module_from_spec(spec)
spec.loader.exec_module(rate)

HEADER = """Gradle start parameters:
  tasks = [:kuilt-crdt-test:compileTestKotlinJvm]
Time metrics:
          Compiler code analysis: 8.483 s
Size metrics:
    Analysis lines per second: 317755
    Number of lines analyzed: 66070

"""


def rated(task, seconds, lines_per_second, lines):
    return f"""Task '{task}' finished in {seconds} s
Task info:
  Kotlin language version: 2.4
Time metrics:
  Total Gradle task time: {seconds} s
  Run compilation in Gradle worker: {seconds} s
    Run compilation: {seconds} s
      Incremental compilation in daemon: {seconds} s
        Sources compilation round: {seconds} s
          Compiler code analysis: {seconds} s
Size metrics:
    Analysis lines per second: {lines_per_second}
    Number of lines analyzed: {lines}

"""


SLOW = rated(':kuilt-crdt-test:compileTestKotlinJvm', 84.592, 52, 4411)
NORMAL = rated(':kuilt-crdt-test:compileTestKotlinJvm', 0.215, 20128, 4330)
CI_BRIEF = rated(':kuilt-crdt-test:compileTestKotlinJvm', 9.081, 481, 4369)
CI_LONG = rated(':kuilt-identity:compileDebugUnitTestKotlinAndroid', 34.291, 911, 31269)
SMALL = rated(':kuilt-base:compileKotlinJvm', 1.9, 26, 50)
WASM_LINK = """Task ':demo-web:compileProductionExecutableKotlinWasmJs' finished in 40.1 s
Time metrics:
  Run compilation in Gradle worker: 40.0 s

"""
NATIVE = """Task ':kuilt-crdt-test:compileTestKotlinMacosArm64' finished in 0.725 s
Time metrics:
  Total Gradle task time: 0.725 s
  Run compilation in Gradle worker: 0.690 s
    Compiler code analysis: 0.449 s
    Run native in process: 0.690 s
Size metrics:
  Start time of task action: 2026-12-25T01:49:19

"""
CACHED = "Task ':kuilt-crdt-test:compileTestKotlinJvm' was skipped: FROM-CACHE\n\n"


class CompileRateTest(unittest.TestCase):
    def run_main(self, *texts, directory=None):
        """(summary, stdout) of a run over `texts` as report files; any exit fails the test."""
        with tempfile.TemporaryDirectory() as temp:
            for i, text in enumerate(texts):
                Path(temp, f'report-{i}.txt').write_text(text)
            summary = Path(temp, 'summary.md')
            stdout = io.StringIO()
            with contextlib.redirect_stdout(stdout):
                rate.main([directory or temp, '--summary', str(summary)])
            return summary.read_text(), stdout.getvalue()

    def test_slow_compile_is_named_and_warned(self):
        summary, stdout = self.run_main(HEADER + SLOW + NATIVE)
        self.assertIn('| :kuilt-crdt-test:compileTestKotlinJvm | 52 | 4,411 | 84.6 s |', summary)
        self.assertIn('::warning title=Kotlin compile rate:::kuilt-crdt-test:compileTestKotlinJvm', stdout)

    def test_normal_compile_is_judged_and_not_warned(self):
        summary, stdout = self.run_main(HEADER + NORMAL + NATIVE)
        self.assertIn('No slow compile. The lowest rate was 20,128 lines/s', summary)
        self.assertIn('Judged 1 compile task(s)', summary)
        self.assertIn('1 Kotlin/Native', summary)
        self.assertNotIn('::warning', stdout)

    def test_a_small_cold_compile_is_excused_and_counted(self):
        summary, stdout = self.run_main(HEADER + SMALL + NORMAL)
        self.assertIn('1 read under 400 lines/s but took under 30 s', summary)
        self.assertNotIn('::warning', stdout)

    def test_healthy_compiles_on_a_slow_runner_are_not_warned(self):
        summary, stdout = self.run_main(HEADER + CI_BRIEF + CI_LONG + SLOW.replace('52', '399').replace('84.592', '29.9'))
        self.assertIn('Judged 3 compile task(s)', summary)
        self.assertNotIn('::warning', stdout)

    def test_a_wasm_link_is_not_read_as_a_compile(self):
        summary, stdout = self.run_main(HEADER + NORMAL + WASM_LINK)
        self.assertIn('Judged 1 compile task(s)', summary)
        self.assertNotIn('::warning', stdout)

    def test_a_missing_report_says_so(self):
        summary, stdout = self.run_main(directory='/nonexistent')
        self.assertIn('No Kotlin build report was found', summary)
        self.assertIn('::warning', stdout)

    def test_a_build_with_every_compile_cached_says_so(self):
        summary, stdout = self.run_main(HEADER + CACHED)
        self.assertIn('No Kotlin compile ran', summary)
        self.assertNotIn('::warning', stdout)

    def test_an_unknown_format_says_so(self):
        for text in ('', '{"tasks": []}', HEADER):
            with self.subTest(text=text):
                summary, stdout = self.run_main(text)
                self.assertIn('format may have changed', summary)
                self.assertIn('::warning', stdout)

    def test_a_renamed_metric_says_so(self):
        renamed = SLOW.replace('Analysis lines per second', 'Lines analysed per second')
        summary, stdout = self.run_main(HEADER + renamed)
        self.assertIn('reported no analysis rate', summary)
        self.assertIn('::warning', stdout)
        self.assertNotIn('No slow compile', summary)

    def test_a_crash_is_reported_and_not_raised(self):
        original = rate.parse
        self.addCleanup(setattr, rate, 'parse', original)
        rate.parse = lambda text: 1 / 0
        summary, _ = self.run_main(HEADER + SLOW)
        self.assertIn('judged nothing: ZeroDivisionError', summary)


if __name__ == '__main__':
    unittest.main()
