#!/bin/sh
# Runs TLC on DelegatedSeat.tla. Nothing is installed; see README.md § Running it.
#
#   TLA2TOOLS=<path to tla2tools.jar> OUT=<scratch dir> run-tlc.sh <variant> <check>
#       checks one property of one variant, DelegatedSeat-<variant>.cfg. <check> is an invariant
#       of the spec (TypeOK, SeatsVetted, PassesVetted, PinOnlyAfterYes) or a ghost tag, which is
#       checked as "no step leaves this tag". For example: run-tlc.sh asBuilt SeatNotAsShown
#   TLA2TOOLS=... OUT=... run-tlc.sh --matrix
#       checks every row of expected.txt, prints the verdicts, and fails if any differs.
#
# JAVA defaults to $JAVA_HOME/bin/java. JOBS, how many runs the matrix makes at once, defaults to 2.
# VARIANTS, a space-separated list, limits the matrix to those variants.
set -eu

here=$(cd "$(dirname "$0")" && pwd)
: "${TLA2TOOLS:?set TLA2TOOLS to a tla2tools.jar}"
: "${OUT:?set OUT to a scratch directory outside the repo}"
JAVA=${JAVA:-${JAVA_HOME:?set JAVA_HOME or JAVA}/bin/java}
export TLA2TOOLS OUT JAVA
mkdir -p "$OUT"

if [ "${1:-}" = "--matrix" ]; then
    grep -v -e '^#' -e '^ *$' "$here/expected.txt" | while read -r variant check _; do
        case " ${VARIANTS:-$variant} " in *" $variant "*) echo "$variant $check" ;; esac
    done > "$OUT/rows.txt"
    xargs -P "${JOBS:-2}" -L 1 "$here/run-tlc.sh" < "$OUT/rows.txt" > "$OUT/verdicts.txt"
    sort "$OUT/verdicts.txt"
    cut -d' ' -f1-3 "$OUT/verdicts.txt" | sort > "$OUT/actual.txt"
    grep -v -e '^#' -e '^ *$' "$here/expected.txt" | while read -r variant check verdict; do
        case " ${VARIANTS:-$variant} " in *" $variant "*) echo "$variant $check $verdict" ;; esac
    done | sort | diff - "$OUT/actual.txt" && echo "as expected"
    exit
fi

[ $# -eq 2 ] || { echo "usage: run-tlc.sh <variant> <check> | --matrix" >&2; exit 2; }
case $2 in
    TypeOK | SeatsVetted | PassesVetted | PinOnlyAfterYes) invariant=$2 watch='{}' ;;
    *) invariant=NoBad watch="{\"$2\"}" ;;
esac
# TLC looks for a config beside its spec, and unpacks its modules into java.io.tmpdir. Runs are
# concurrent, so each has a directory of its own for both.
run=$OUT/$1-$(echo "$2" | tr ':' '-')
rm -rf "$run"
mkdir -p "$run/tmp"
cp "$here/DelegatedSeat.tla" "$run/"
{
    echo "SPECIFICATION Spec"
    echo "CONSTANTS"
    grep -v '^\\\*' "$here/DelegatedSeat-$1.cfg" | sed 's/^/    /'
    echo "    Watch = $watch"
    echo "INVARIANT $invariant"
    echo "CHECK_DEADLOCK FALSE"
} > "$run/DelegatedSeat.cfg"
(cd "$run" && timeout 590 "$JAVA" -Xmx3g -XX:+UseParallelGC -XX:ActiveProcessorCount=2 \
    -Djava.io.tmpdir="$run/tmp" -cp "$TLA2TOOLS" tlc2.TLC -nowarning -workers 2 -metadir "$run/meta" DelegatedSeat.tla > "$run/log" 2>&1) || true
rm -rf "$run/meta" "$run/tmp"
if grep -q 'No error has been found' "$run/log"; then
    verdict=holds
elif grep -q 'is violated' "$run/log"; then
    verdict=VIOLATED
else
    verdict=ERROR
fi
states=$(sed -n -E 's/.* ([0-9,]+) distinct states found.*/\1/p' "$run/log" | tail -1)
steps=$(grep -c '^State [0-9]*:' "$run/log" || true)
echo "$1 $2 $verdict $states states, trace $steps"
