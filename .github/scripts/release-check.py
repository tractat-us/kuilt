"""Refuses a release that the maintainer has not asked for, and one after the floor that no test has run beside the floor.

Releases to Maven Central are off. The repository variable MAVEN_CENTRAL_RELEASE names the one version that may go out, and
it is empty or missing at all other times. PUBLISHING.md says who sets it.

From the floor on (#4572), every kuilt shares a room and its data with the later ones. The tests of `:examples` run the build that
`oldKuilt` in gradle.properties names beside this checkout. While it is empty this checkout plays both sides, and they pass
without an old build. Nothing can name the floor before it is on Maven Central, so the floor itself goes out without one.

It asks that the line is there, and not whether the tests passed: that is what CI on the tagged commit says.
"""
from pathlib import Path
import os
import re
import sys

VERSION = re.compile(r'(\d+)\.(\d+)\.(\d+)(-.+)?')


def order(version):
    """What two versions compare by: a pre-release comes before its release. None for what is no version."""
    match = VERSION.fullmatch(version)
    return match and (*map(int, match.groups()[:3]), match.group(4) is None)


def problem(version, properties, asked_for):
    """Why [version] may not go out, or None. [asked_for] is the one version that the maintainer has asked for."""
    values = dict(re.findall(r'^(\w+)=(.*)$', properties, re.M))
    floor, old = (values.get(name, '').strip() for name in ('kuiltFloor', 'oldKuilt'))
    if order(version) is None:
        return f'"{version}" is no version. It has to look like 0.8.1.'
    if order(floor) is None:
        return f'kuiltFloor in gradle.properties is "{floor}", and that is no version.'
    if version != asked_for.strip():
        return (
            f'Releases to Maven Central are off, and {version} is not the version that the maintainer has asked for. '
            f'Once they have, set the repository variable MAVEN_CENTRAL_RELEASE to {version} and run this job again.'
        )
    if old or order(version) <= order(floor):
        return None
    return (
        f'{version} has not been tested beside {floor}, the release it has to share rooms and data with. '
        f'Set oldKuilt={floor} in gradle.properties on main, wait for a green CI there, and release that commit.'
    )


def main(arguments):
    version, path, asked_for = arguments
    why = problem(version, Path(path).read_text(), asked_for)
    print(f'::error::{why}' if why else f'{version} may go out.')
    return 1 if why else 0


if __name__ == '__main__':
    sys.exit(main([sys.argv[1], 'gradle.properties', os.environ.get('MAVEN_CENTRAL_RELEASE', '')]))
