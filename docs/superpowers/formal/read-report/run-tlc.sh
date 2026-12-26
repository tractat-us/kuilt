#!/bin/sh
# Runs TLC on ReadReport.tla. Nothing is installed; see README.md § Running it.
#
#   TLA2TOOLS=<path to tla2tools.jar> OUT=<scratch dir> run-tlc.sh <rule> <scope> <property>
#       checks one property of one rule in one scope, and prints its verdict and state count.
#   TLA2TOOLS=... OUT=... run-tlc.sh --matrix
#       checks every row of expected.txt, prints the verdicts, and fails if any differs.
#
# JAVA defaults to $JAVA_HOME/bin/java. JOBS, how many runs the matrix makes at once, defaults to 2, and
# WORKERS, the threads of each, to 2. Each run gets a fresh directory under OUT, and leaves its log there.
# A run that passes LIMIT seconds (600) is reported as ERROR, which is no verdict.
set -eu

here=$(cd "$(dirname "$0")" && pwd)
: "${TLA2TOOLS:?set TLA2TOOLS to a tla2tools.jar}"
: "${OUT:?set OUT to a scratch directory outside the repo}"
JAVA=${JAVA:-${JAVA_HOME:?set JAVA_HOME or JAVA}/bin/java}
export TLA2TOOLS OUT JAVA
mkdir -p "$OUT"

if [ "${1:-}" = "--matrix" ]; then
    grep -v '^#' "$here/expected.txt" | cut -d' ' -f1-3 |
        xargs -P "${JOBS:-2}" -L 1 "$here/run-tlc.sh" > "$OUT/verdicts.txt"
    sort "$OUT/verdicts.txt"
    cut -d' ' -f1-4 "$OUT/verdicts.txt" | sort > "$OUT/actual.txt"
    grep -v '^#' "$here/expected.txt" | sort | diff - "$OUT/actual.txt" && echo "as expected"
    exit
fi

[ $# -eq 3 ] || { echo "usage: run-tlc.sh <rule> <scope> <property> | --matrix" >&2; exit 2; }
case $1 in
    today|report|inline|standstill|window|windowWaits) rule=$1 slices=TRUE ;;
    # The rule, with its clock read off the wall.
    reportWall) rule=report slices=FALSE ;;
    standstillWall) rule=standstill slices=FALSE ;;
    windowWall) rule=window slices=FALSE ;;
    *) echo "rule: $1" >&2; exit 2 ;;
esac
step=3 a=6 b=0 far='{}' sleep=FALSE
case $2 in
    oneWay) ;;                                # a sends, b only reads
    fineSteps) step=1 ;;                      # the same, and room is reported one frame at a time
    bothWays) a=5 b=5 ;;                      # each sends more than the other reads
    stops) a=6 b=3 far='{"stopped"}' ;;       # b freezes at some moment
    deaf) a=6 b=6 far='{"deaf"}' ;;           # b's app goes on sending and takes nothing more
    liar) far='{"liar"}' ;;                   # b reads nothing and reports that it has
    sleeps) a=4 b=4 sleep=TRUE ;;             # a is suspended for longer than the bound, and wakes
    *) echo "scope: $2" >&2; exit 2 ;;
esac
# TLC looks for a config beside its spec, and unpacks its modules into java.io.tmpdir. Runs are
# concurrent, so each has a directory of its own for both.
dir=$(mktemp -d "$OUT/$1-$2-$3.XXXXXX")
mkdir "$dir/tmp"
cp "$here/ReadReport.tla" "$dir/"
cat > "$dir/ReadReport.cfg" <<CFG
SPECIFICATION Spec
CONSTANTS
    Rule = "$rule"
    Cap = 3
    Step = $step
    Period = 2
    Bound = 5
    Window = 2
    SendsA = $a
    SendsB = $b
    FarModes = $far
    MaySleep = $sleep
    Slices = $slices
INVARIANT $3
CHECK_DEADLOCK FALSE
CFG
workers=${WORKERS:-2}
(cd "$dir" && timeout "${LIMIT:-600}" "$JAVA" -Xmx3g -XX:+UseParallelGC -XX:ActiveProcessorCount="$workers" \
    -Djava.io.tmpdir="$dir/tmp" -cp "$TLA2TOOLS" tlc2.TLC -nowarning -workers "$workers" \
    -metadir "$dir/meta" ReadReport.tla > "$dir/log" 2>&1) || true
if grep -q 'No error has been found' "$dir/log"; then
    verdict=holds
elif grep -q 'is violated' "$dir/log"; then
    verdict=VIOLATED
else
    verdict=ERROR
fi
states=$(sed -n -E 's/.* ([0-9,]+) distinct states found.*/\1/p' "$dir/log" | tail -1)
echo "$1 $2 $3 $verdict $states"
