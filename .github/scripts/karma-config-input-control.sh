#!/usr/bin/env bash
# The Karma config input's positive control (#3608): an edited config fragment must re-run the browser
# tests that load it, and an unchanged tree must not.
#
#   .github/scripts/karma-config-input-control.sh [extra Gradle arguments…]
#
# Why a script: the property is one invocation's outcome given another's, which no Gradle task can see.
#
# How the fragment is edited: an init script appends a line to the generated `timeouts.js` as
# `generateKarmaTimeouts` finishes. Editing the generator in build-logic would prove nothing: it changes
# the classpath of the test task's own build-logic actions, which re-runs the task on its own. Editing
# the file by hand does nothing either, because the generator restores it.
#
# `:kuilt-math` because it applies `kuilt.kmp-library` and has a small browser run. The build cache is
# off, so an outcome is never a cache hit from an earlier run of this script. The next build
# regenerates the edited file. ci.yml runs this as build-native's last Gradle step.
set -euo pipefail

module=":kuilt-math"
logs="build/karma-config-input-control"
init="$logs/edit-fragment.init.gradle.kts"
extra=("$@")
mkdir -p "$logs"

cat >"$init" <<'KTS'
allprojects {
    tasks.matching { it.name == "generateKarmaTimeouts" }.configureEach {
        val fragment = outputs.files
        doLast { fragment.singleFile.appendText("\n// edited by karma-config-input-control.sh\n") }
    }
}
KTS

fail() {
  echo "karma-config-input-control: FAILED — $1" >&2
  tail -40 "$2" >&2
  exit 1
}

# Runs the browser tests and requires the exact outcome line for one task.
run() {
  local log="$1"
  shift
  ./gradlew "${module}:wasmJsBrowserTest" --console=plain --no-watch-fs --no-build-cache "$@" \
    ${extra[@]+"${extra[@]}"} >"$log" 2>&1 || fail "the build failed." "$log"
}
expect() {
  grep -qx "> Task ${module}:$1" "$2" || fail "$3 (wanted \"> Task ${module}:$1\")" "$2"
}

unchanged="$logs/1-unchanged.log"
run "$unchanged"
# The first run executes in a fresh checkout. After ci.yml's wasm tests it is already UP-TO-DATE.
if ! grep -qx "> Task ${module}:wasmJsBrowserTest UP-TO-DATE" "$unchanged"; then
  unchanged="$logs/2-unchanged.log"
  run "$unchanged"
fi
expect "wasmJsBrowserTest UP-TO-DATE" "$unchanged" "an unchanged tree re-ran the browser tests"
echo "karma-config-input-control: arm 1 ok — an unchanged tree is UP-TO-DATE"

run "$logs/3-edited.log" --init-script "$init"
expect "generateKarmaTimeouts" "$logs/3-edited.log" "the rig did not fire: the fragment was not regenerated"
expect "wasmJsBrowserTest" "$logs/3-edited.log" "an edited Karma fragment did not re-run the browser tests"
echo "karma-config-input-control: arm 2 ok — an edited fragment re-ran the browser tests"
