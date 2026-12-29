#!/usr/bin/env bash
# Fetch the tag of every release from the floor on, for `verifyWireFormats` (#4572).
#
# Before the floor is released there is none, and then the newest release is fetched alone: with it the task can tell a
# floor that is still to come from a `kuiltFloor` that names no release. Each tag comes without its history.
set -euo pipefail

floor="v$(sed -n 's/^kuiltFloor=//p' gradle.properties)"
releases="$(git ls-remote --tags --refs origin 'v*' | sed -nE 's#^.*refs/tags/(v[0-9]+\.[0-9]+\.[0-9]+)$#\1#p' | sort -V)"
[ -n "$releases" ] || { echo "origin has no release tag" >&2; exit 1; }

# From the floor's line to the last one. Without such a line, the last one.
wanted="$(sed -n "/^${floor//./\\.}\$/,\$p" <<<"$releases")"
[ -n "$wanted" ] || { echo "$floor is not released"; wanted="$(tail -1 <<<"$releases")"; }

echo "fetching" $wanted
refspecs=()
for tag in $wanted; do refspecs+=("refs/tags/$tag:refs/tags/$tag"); done
git fetch --no-tags --depth=1 origin "${refspecs[@]}"
