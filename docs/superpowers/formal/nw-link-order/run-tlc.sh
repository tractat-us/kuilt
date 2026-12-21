#!/bin/sh
# Runs TLC on NwLinkOrder.tla. Nothing is installed; see README.md § Running it.
#
#   TLA2TOOLS=<path to tla2tools.jar> OUT=<scratch dir> run-tlc.sh <hello> <goodbye> <lossy> <property>
#       checks one property of one design. <lossy> is none, one or both: the peers that may miss an
#       opened event. For example: run-tlc.sh helloFirst firstCloses one Delivered
#   TLA2TOOLS=... OUT=... run-tlc.sh --matrix
#       checks every row of expected.txt, prints the verdicts, and fails if any differs.
#
# JAVA defaults to $JAVA_HOME/bin/java. JOBS, how many runs the matrix makes at once, defaults to 2.
set -eu

here=$(cd "$(dirname "$0")" && pwd)
: "${TLA2TOOLS:?set TLA2TOOLS to a tla2tools.jar}"
: "${OUT:?set OUT to a scratch directory outside the repo}"
JAVA=${JAVA:-${JAVA_HOME:?set JAVA_HOME or JAVA}/bin/java}
export TLA2TOOLS OUT JAVA
mkdir -p "$OUT"

if [ "${1:-}" = "--matrix" ]; then
    cut -d' ' -f1-4 "$here/expected.txt" | xargs -P "${JOBS:-2}" -L 1 "$here/run-tlc.sh" > "$OUT/verdicts.txt"
    sort "$OUT/verdicts.txt"
    cut -d' ' -f1-5 "$OUT/verdicts.txt" | sort > "$OUT/actual.txt"
    sort "$here/expected.txt" | diff - "$OUT/actual.txt" && echo "as expected"
    exit
fi

[ $# -eq 4 ] || { echo "usage: run-tlc.sh <hello> <goodbye> <lossy> <property> | --matrix" >&2; exit 2; }
case $3 in none) lossy='{}' ;; one) lossy='{"a"}' ;; both) lossy='{"a", "b"}' ;; *) echo "lossy: $3" >&2; exit 2 ;; esac
case $4 in HelloFirst | NothingLost | LastWordKept | NoneCutOff) kind=INVARIANT ;; *) kind=PROPERTY ;; esac
# TLC looks for a config beside its spec, and unpacks its modules into java.io.tmpdir. Runs are
# concurrent, so each has a directory of its own for both.
run=$OUT/$1-$2-$3-$4
rm -rf "$run"
mkdir -p "$run/tmp"
cp "$here/NwLinkOrder.tla" "$run/"
cat > "$run/NwLinkOrder.cfg" <<CFG
SPECIFICATION Spec
CONSTANTS
    HelloFix = "$1"
    ByeFix = "$2"
    OpenedLossy = $lossy
    Fillers = 1
$kind $4
CHECK_DEADLOCK FALSE
CFG
# A liveness check runs once, on the finished graph (-lncheck final): much faster than at each step.
(cd "$run" && timeout 1200 "$JAVA" -Xmx2g -XX:+UseParallelGC -XX:ActiveProcessorCount=2 \
    -Djava.io.tmpdir="$run/tmp" -cp "$TLA2TOOLS" tlc2.TLC -nowarning -workers 2 -lncheck final -metadir "$run/meta" NwLinkOrder.tla > "$run/log" 2>&1) || true
rm -rf "$run/meta" "$run/tmp"
if grep -q 'No error has been found' "$run/log"; then
    verdict=holds
elif grep -q -e 'is violated' -e 'were violated' "$run/log"; then
    verdict=VIOLATED
else
    verdict=ERROR
fi
states=$(sed -n -E 's/.* ([0-9,]+) distinct states found.*/\1/p' "$run/log" | tail -1)
echo "$1 $2 $3 $4 $verdict $states"
