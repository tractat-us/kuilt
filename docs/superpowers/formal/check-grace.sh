#!/bin/sh
# Runs TLC on every config in grace.expected and fails when a verdict differs from the recorded one.
#
#   TLA2TOOLS=<path to tla2tools.jar> OUT=<dir outside the repo> docs/superpowers/formal/check-grace.sh [cfg ...]
#
# A row of grace.expected is: <config.cfg> <holds|violated:Invariant>. The invariant is named, so a
# run that broke a different one is a DIFF, never a pass; the trace is in the log. With arguments,
# only those configs run, and one with no row is a DIFF. The model and its configs are copied into
# OUT and TLC runs there, so its states directory and any trace file never land in the repository.
# Each run is fenced by `timeout 1200`. WORKERS is TLC's worker count (default: one per core). JAVA
# picks the java binary (default: java on PATH); TLC 1.7.4 needs Java 11 or newer.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
out=${OUT:?set OUT to a scratch directory outside the repository}
jar=${TLA2TOOLS:?set TLA2TOOLS to the pinned tla2tools.jar}
java=${JAVA:-java}
workers=${WORKERS:-auto}
mkdir -p "$out"
cp "$here/grace.tla" "$here"/grace*.cfg "$out/"
report="$out/check-grace.report"
: > "$report"
# Every config on disk and every row, so neither can be missing the other unnoticed.
[ $# -gt 0 ] || set -- $( (cd "$here" && ls grace*.cfg && awk '/^[^#]/ { print $1 }' grace.expected) | sort -u)
for cfg in "$@"; do
  expected=$(awk -v cfg="$cfg" '$1 == cfg { print $2 }' "$here/grace.expected")
  log="$out/${cfg%.cfg}.log"
  start=$(date +%s)
  (cd "$out" && timeout 1200 "$java" -XX:+UseParallelGC -cp "$jar" tlc2.TLC \
     -config "$cfg" -workers "$workers" -metadir "$out/meta-${cfg%.cfg}" grace.tla) \
     > "$log" 2>&1 || true
  secs=$(( $(date +%s) - start ))
  states=$(grep -Eo '[0-9,]+ distinct states found' "$log" | tail -1 | cut -d' ' -f1)
  broken=$(sed -n 's/^Error: Invariant \(.*\) is violated.*/\1/p' "$log" | head -1)
  if grep -q 'No error has been found' "$log"; then got=holds
  elif [ -n "$broken" ]; then got=violated:$broken
  else got=error
  fi
  if [ "$got" = "$expected" ]; then
    echo "ok   $cfg $got (${states:-?} distinct states, ${secs}s)" | tee -a "$report"
  else
    echo "DIFF $cfg expected ${expected:-no row} got $got (see $log)" | tee -a "$report"
  fi
done
! grep -q '^DIFF' "$report"
