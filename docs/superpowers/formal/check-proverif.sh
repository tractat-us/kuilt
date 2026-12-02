#!/bin/sh
# Runs every row of proverif-expected.txt and fails when a verdict differs from the recorded one.
#
#   PROVERIF=<command> OUT=<dir outside the repo> docs/superpowers/formal/check-proverif.sh
#
# A row is: <model.pv> <switches, comma-separated, or "shipped"> <one verdict per query, in file
# order: T (true), F (false), ? (cannot be proved)>. Lines starting with # are comments.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
out=${OUT:?set OUT to a scratch directory outside the repository}
mkdir -p "$out"
report="$out/check-proverif.report"
: > "$report"
grep -v '^#' "$here/proverif-expected.txt" | grep -v '^ *$' | while read -r model switches expected; do
  args=$(if [ "$switches" = shipped ]; then echo; else echo "$switches" | tr ',' ' '; fi)
  # shellcheck disable=SC2086
  got=$("$here/run-proverif.sh" "$here/$model" $args | tail -n +2 |
    sed -E 's/.* is true\.?$/T/; s/.* is false\.?$/F/; s/.* cannot be proved\.?$/?/' | tr -d '\n')
  if [ "$got" = "$expected" ]; then
    echo "ok   $model $switches $got" | tee -a "$report"
  else
    echo "DIFF $model $switches expected $expected got $got" | tee -a "$report"
  fi
done
! grep -q '^DIFF' "$report"
