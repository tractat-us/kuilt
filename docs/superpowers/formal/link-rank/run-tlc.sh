#!/bin/sh
# Runs TLC on LinkRank.tla. Nothing is installed; see README.md § Running it.
#
#   TLA2TOOLS=<path to tla2tools.jar> OUT=<scratch dir> run-tlc.sh <rule> <scope> <property>
#       checks one property of one rule in one scope, and prints its verdict and state count. <property> may be several,
#       with commas in between.
#   TLA2TOOLS=... OUT=... run-tlc.sh --matrix [file]
#       checks every row of expected.txt, or of expected-long.txt, prints the verdicts, and fails if any differs.
#
# JAVA defaults to $JAVA_HOME/bin/java. JOBS, how many runs the matrix makes at once, defaults to 2, and
# WORKERS, the threads of each, to 2. HEAP is the memory of each, 3g. Each run gets a fresh directory under OUT, and
# leaves its log there. A run that passes LIMIT seconds (600) is reported as ERROR, which is no verdict.
set -eu

here=$(cd "$(dirname "$0")" && pwd)
: "${TLA2TOOLS:?set TLA2TOOLS to a tla2tools.jar}"
: "${OUT:?set OUT to a scratch directory outside the repo}"
JAVA=${JAVA:-${JAVA_HOME:?set JAVA_HOME or JAVA}/bin/java}
export TLA2TOOLS OUT JAVA
mkdir -p "$OUT"

if [ "${1:-}" = "--matrix" ]; then
    rows="$here/${2:-expected.txt}"
    grep -v '^#' "$rows" | cut -d' ' -f1-3 |
        xargs -P "${JOBS:-2}" -L 1 "$here/run-tlc.sh" > "$OUT/verdicts.txt"
    sort "$OUT/verdicts.txt"
    cut -d' ' -f1-4 "$OUT/verdicts.txt" | sort > "$OUT/actual.txt"
    grep -v '^#' "$rows" | sort | diff - "$OUT/actual.txt" && echo "as expected"
    exit
fi

[ $# -eq 3 ] || { echo "usage: run-tlc.sh <rule> <scope> <property> | --matrix [file]" >&2; exit 2; }
keeps='"links"' early=FALSE
case $1 in
    sum|past|later) rule=$1 keeps='"loom"' ;;
    fresh|newest) rule=$1 ;;
    freshLoom) rule=fresh keeps='"loom"' ;;     # with a number of its own, and not its links'
    freshEarly) rule=fresh early=TRUE ;;        # with the number read as the dial begins
    *) echo "rule: $1" >&2; exit 2 ;;
esac
# N links are opened in all. A fault is a link that dies unnoticed, an end that starts again or whose seam ends, or an
# end that forgets the other. A doubt is a dial over a listed peer, as a redial or as an ordinary dial.
restarts=TRUE forgets='"idle"' doubts=1
case $2 in
    deaths) n=3 faults=1 restarts=FALSE forgets='"never"' ;;    # links die, and nothing else goes wrong
    small) n=3 faults=1 ;;
    redials) n=3 faults=1 doubts=3 ;;
    wide) n=3 faults=2 ;;                                       # minutes, and about 10 GB of disk
    forgets) n=3 faults=2 forgets='"any"' ;;                    # an end forgets the other while a link is opening
    *) echo "scope: $2" >&2; exit 2 ;;
esac
# TLC looks for a config beside its spec, and unpacks its modules into java.io.tmpdir. Runs are
# concurrent, so each has a directory of its own for both.
dir=$(mktemp -d "$OUT/$1-$2-$3.XXXXXX")
mkdir "$dir/tmp"
cp "$here/LinkRank.tla" "$dir/"
cat > "$dir/LinkRank.cfg" <<CFG
SPECIFICATION Spec
CONSTANTS
    Rule = "$rule"
    N = $n
    Faults = $faults
    Restarts = $restarts
    Forgets = $forgets
    Doubts = $doubts
    Keeps = $keeps
    Early = $early
INVARIANT $(echo "$3" | tr , " ")
CHECK_DEADLOCK FALSE
CFG
workers=${WORKERS:-2}
(cd "$dir" && timeout "${LIMIT:-600}" "$JAVA" -Xmx"${HEAP:-3g}" -XX:+UseParallelGC -XX:ActiveProcessorCount="$workers" \
    -Djava.io.tmpdir="$dir/tmp" -cp "$TLA2TOOLS" tlc2.TLC -nowarning -workers "$workers" \
    -metadir "$dir/meta" LinkRank.tla > "$dir/log" 2>&1) || true
if grep -q 'No error has been found' "$dir/log"; then
    verdict=holds
elif grep -q 'is violated' "$dir/log"; then
    verdict=VIOLATED
else
    verdict=ERROR
fi
states=$(sed -n -E 's/.* ([0-9,]+) distinct states found.*/\1/p' "$dir/log" | tail -1)
rm -rf "$dir/meta"
echo "$1 $2 $3 $verdict $states"
