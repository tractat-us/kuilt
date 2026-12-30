"""Controls for release-check.py: which releases it lets out, and that publish.yml asks it before it uploads."""
import contextlib
import importlib.util
import io
from pathlib import Path
import re
import tempfile
import unittest

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
spec = importlib.util.spec_from_file_location('release_check', HERE / 'release-check.py')
check = importlib.util.module_from_spec(spec)
spec.loader.exec_module(check)


class ReleaseCheckTest(unittest.TestCase):
    def ask(self, version, properties, asked_for=None):
        """The exit code, and what it said. The maintainer has asked for [version] unless [asked_for] says otherwise."""
        with tempfile.TemporaryDirectory() as folder, contextlib.redirect_stdout(io.StringIO()) as said:
            path = Path(folder, 'gradle.properties')
            path.write_text(properties)
            return check.main([version, str(path), version if asked_for is None else asked_for]), said.getvalue()

    def test_the_floor_goes_out_with_no_old_kuilt_and_so_does_a_later_run_of_it(self):
        for _ in range(2):
            self.assertEqual(0, self.ask('0.8.0', 'kuiltFloor=0.8.0\noldKuilt=\n')[0])

    def test_a_release_that_nobody_asked_for_is_refused(self):
        for asked_for in ('', ' ', '0.8', '0.8.1', 'v0.8.0', '0.8.0-rc.1', '0.8.0 0.8.1', 'true'):
            code, said = self.ask('0.8.0', 'kuiltFloor=0.8.0\noldKuilt=\n', asked_for)
            self.assertEqual(1, code, asked_for)
            for part in ('0.8.0', 'MAVEN_CENTRAL_RELEASE'):
                self.assertIn(part, said)

    def test_what_comes_before_the_floor_goes_out(self):
        for version in ('0.7.10', '0.8.0-rc.1'):
            self.assertEqual(0, self.ask(version, 'kuiltFloor=0.8.0\noldKuilt=\n')[0], version)

    def test_a_later_release_is_refused_without_an_old_kuilt(self):
        # The numbers are numbers: as text, 0.10.0 comes before 0.8.0.
        for version in ('0.8.1', '0.8.1-rc.1', '0.10.0', '1.0.0'):
            for old in ('oldKuilt=\n', 'oldKuilt=  \n', '#oldKuilt=0.8.0\n', ''):
                code, said = self.ask(version, 'kuiltFloor=0.8.0\n' + old)
                self.assertEqual(1, code, (version, old))
                for part in (version, 'oldKuilt=0.8.0', 'gradle.properties'):
                    self.assertIn(part, said)

    def test_a_later_release_goes_out_with_an_old_kuilt(self):
        self.assertEqual(0, self.ask('0.8.1', 'kuiltFloor=0.8.0\noldKuilt=0.8.0\n')[0])

    def test_what_is_no_version_is_refused(self):
        for version, floor in (('v0.8.1', '0.8.0'), ('0.8', '0.8.0'), ('', '0.8.0'), ('0.8.0', ''), ('0.8.0', '0.8')):
            self.assertEqual(1, self.ask(version, f'kuiltFloor={floor}\noldKuilt=0.8.0\n')[0], (version, floor))

    def test_this_checkout_can_release_its_floor(self):
        properties = (ROOT / 'gradle.properties').read_text()
        floor = re.search(r'^kuiltFloor=(.+)$', properties, re.M).group(1)
        self.assertEqual(0, self.ask(floor, properties)[0])

    def test_the_release_job_asks_before_it_uploads(self):
        job = (ROOT / '.github/workflows/publish.yml').read_text().split('\n  maven-central:\n')[1]
        asks = job.find(
            '\n        env:\n          MAVEN_CENTRAL_RELEASE: ${{ vars.MAVEN_CENTRAL_RELEASE }}'
            '\n        run: python3 .github/scripts/release-check.py "$PUBLISH_VERSION"\n'
        )
        self.assertGreater(asks, job.index('PUBLISH_VERSION=$VERSION'))
        self.assertLess(asks, job.index(' publishToMavenCentral\n'))


if __name__ == '__main__':
    unittest.main()
