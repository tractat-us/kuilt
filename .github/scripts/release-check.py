"""Refuses a release after the floor that no test has run beside the floor (#4572).

From the floor on, every kuilt shares a room and its data with the later ones. The tests of `:examples` run the build that
`oldKuilt` in gradle.properties names beside this checkout. While it is empty this checkout plays both sides, and they pass
without an old build. Nothing can name the floor before it is on Maven Central, so the floor itself goes out without one.

It asks that the line is there, and not whether the tests passed: that is what CI on the tagged commit says.
"""
from pathlib import Path
import re
import sys

VERSION = re.compile(r'(\d+)\.(\d+)\.(\d+)(-.+)?')


def order(version):
    """What two versions compare by: a pre-release comes before its release. None for what is no version."""
    match = VERSION.fullmatch(version)
    return match and (*map(int, match.groups()[:3]), match.group(4) is None)


def problem(version, properties):
    """Why [version] may not go out, or None."""
    values = dict(re.findall(r'^(\w+)=(.*)$', properties, re.M))
    floor, old = (values.get(name, '').strip() for name in ('kuiltFloor', 'oldKuilt'))
    if order(version) is None:
        return f'"{version}" is no version. It has to look like 0.8.1.'
    if order(floor) is None:
        return f'kuiltFloor in gradle.properties is "{floor}", and that is no version.'
    if old or order(version) <= order(floor):
        return None
    return (
        f'{version} has not been tested beside {floor}, the release it has to share rooms and data with. '
        f'Set oldKuilt={floor} in gradle.properties on main, wait for a green CI there, and release that commit.'
    )


def main(arguments):
    version, path = arguments
    why = problem(version, Path(path).read_text())
    print(f'::error::{why}' if why else f'{version} may go out.')
    return 1 if why else 0


if __name__ == '__main__':
    sys.exit(main([sys.argv[1], sys.argv[2] if len(sys.argv) > 2 else 'gradle.properties']))
