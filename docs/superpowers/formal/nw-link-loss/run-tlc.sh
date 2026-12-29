#!/bin/sh
# Runs TLC on NwLinkLoss.tla. Nothing is installed; see README.md § Running it.
#
#   TLA2TOOLS=<path to tla2tools.jar> OUT=<scratch dir> run-tlc.sh <variant> <check>
#       checks one property of one variant, NwLinkLoss-<variant>.cfg. <check> is an invariant
#       (NoReorder, NoDup, NothingLost), a liveness property (DrainsEnd, Agree, Accounted), or
#       lost:<tag>, which is checked as "no frame is ever lost with this excuse".
#       For example: run-tlc.sh mergedTwo Agree
#   TLA2TOOLS=... OUT=... run-tlc.sh --matrix
#       checks every row of expected.txt, prints the verdicts, and fails if any differs.
#
# Rejoin, OnLive and NothingHeld are liveness properties too. NoDeadKept, NoDeadFirst, NoSplit, NoRound and OneRound are invariants.
# So are ByeLast and NoOldFrames, for the peer... variants.
# TIMEOUT, in seconds, fences one run and defaults to 900. A run that does not finish prints ERROR: no verdict.
# JAVA defaults to $JAVA_HOME/bin/java. JOBS, how many runs the matrix makes at once, defaults to 2.
# VARIANTS, a space-separated list, limits the matrix to those variants.
set -eu

here=$(cd "$(dirname "$0")" && pwd)
: "${TLA2TOOLS:?set TLA2TOOLS to a tla2tools.jar}"
: "${OUT:?set OUT to a scratch directory outside the repo}"
JAVA=${JAVA:-${JAVA_HOME:?set JAVA_HOME or JAVA}/bin/java}
export TLA2TOOLS OUT JAVA
mkdir -p "$OUT"

rows() {
    grep -v -e '^#' -e '^ *$' "$here/expected.txt" | while read -r variant check verdict; do
        case " ${VARIANTS:-$variant} " in *" $variant "*) echo "$variant $check $verdict" ;; esac
    done
}

if [ "${1:-}" = "--matrix" ]; then
    rows | cut -d' ' -f1-2 > "$OUT/rows.txt"
    xargs -P "${JOBS:-2}" -L 1 "$here/run-tlc.sh" < "$OUT/rows.txt" > "$OUT/verdicts.txt"
    sort "$OUT/verdicts.txt"
    cut -d' ' -f1-3 "$OUT/verdicts.txt" | sort > "$OUT/actual.txt"
    rows | sort | diff - "$OUT/actual.txt" && echo "as expected"
    exit
fi

[ $# -eq 2 ] || { echo "usage: run-tlc.sh <variant> <check> | --matrix" >&2; exit 2; }
watch='"none"'
case $2 in
    NoReorder | NoDup | NothingLost | ByeLast | NoOldFrames | NoDeadKept | NoDeadFirst | NoSplit | NoRound | OneRound) check="INVARIANT $2" ;;
    DrainsEnd | Agree | Accounted | NothingHeld | Rejoin | OnLive) check="PROPERTY $2" ;;
    lost:*) check="INVARIANT NeverLostAs" watch="\"${2#lost:}\"" ;;
    *) echo "check: $2" >&2; exit 2 ;;
esac
# TLC looks for a config beside its spec, and unpacks its modules into java.io.tmpdir. Runs are
# concurrent, so each has a directory of its own for both.
run=$OUT/$1-$(echo "$2" | tr ':' '-')
rm -rf "$run"
mkdir -p "$run/tmp"
cp "$here/NwLinkLoss.tla" "$run/"
{
    echo "SPECIFICATION Spec"
    echo "CONSTANTS"
    grep -v '^\\\*' "$here/NwLinkLoss-$1.cfg" | sed 's/^/    /'
    # The constants that came with #4572. A variant that does not name them gets what the code did before.
    for default in 'Queue = "link"' 'CloseWaits = TRUE' 'Leftover = "none"' 'TailWaits = FALSE' \
        'Doubt = "never"' 'DoubtCounts = FALSE' 'OpenWaits = "never"' 'Prune = "none"'; do
        grep -q "^${default%% *} = " "$here/NwLinkLoss-$1.cfg" || echo "    $default"
    done
    echo "    Watch = $watch"
    echo "$check"
    # A constraint that leaves nothing out would still slow every run down.
    grep -q '^Prune = ' "$here/NwLinkLoss-$1.cfg" && echo "CONSTRAINT Kept"
    echo "CHECK_DEADLOCK FALSE"
} > "$run/NwLinkLoss.cfg"
# A liveness check runs once, on the finished graph (-lncheck final): much faster than at each step.
(cd "$run" && timeout "${TIMEOUT:-900}" "$JAVA" -Xmx3g -XX:+UseParallelGC -XX:ActiveProcessorCount=2 \
    -Djava.io.tmpdir="$run/tmp" -cp "$TLA2TOOLS" tlc2.TLC -nowarning -workers 2 -lncheck final -metadir "$run/meta" NwLinkLoss.tla > "$run/log" 2>&1) || true
rm -rf "$run/meta" "$run/tmp"
if grep -q 'No error has been found' "$run/log"; then
    verdict=holds
elif grep -q -e 'is violated' -e 'were violated' "$run/log"; then
    verdict=VIOLATED
else
    verdict=ERROR
fi
states=$(sed -n -E 's/.* ([0-9,]+) distinct states found.*/\1/p' "$run/log" | tail -1)
steps=$(grep -c '^State [0-9]*:' "$run/log" || true)
echo "$1 $2 $verdict $states states, trace $steps"
