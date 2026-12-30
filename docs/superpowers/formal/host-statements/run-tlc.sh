#!/bin/sh
# Runs TLC on HostStatements.tla. Nothing is installed; see README.md § Running it.
#
#   TLA2TOOLS=<path to tla2tools.jar> OUT=<scratch dir> run-tlc.sh <variant> <scope> <property>
#       checks one property of one variant in one scope, and prints its verdict and state count.
#   TLA2TOOLS=... OUT=... run-tlc.sh --matrix
#       checks every row of expected.txt, prints the verdicts, and fails if any differs.
#
# A variant is the design, the design with one fix taken out, or a stage before it. JAVA defaults to
# $JAVA_HOME/bin/java. JOBS, how many runs the matrix makes at once, defaults to 2, each on 2 workers.
# Each run gets a fresh directory under OUT, and leaves its log there.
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

[ $# -eq 3 ] || { echo "usage: run-tlc.sh <variant> <scope> <property> | --matrix" >&2; exit 2; }
sign=TRUE seat=TRUE notice=TRUE name=TRUE live=TRUE hold=TRUE resend=TRUE
case $1 in
    design) ;;
    v19) sign=FALSE seat=FALSE notice=FALSE name=FALSE live=FALSE hold=FALSE resend=FALSE ;;
    signedOnly) seat=FALSE notice=FALSE name=FALSE live=FALSE hold=FALSE resend=FALSE ;;
    ruling2) live=FALSE ;;
    noNoticeNumbers) notice=FALSE ;;
    noRun) name=FALSE ;;
    noHold) hold=FALSE ;;
    noResend) resend=FALSE ;;
    *) echo "variant: $1" >&2; exit 2 ;;
esac
hellos=2 held=2 copies=1
case $2 in
    attacker) net=attacker peers='{x}' seats=3 notices=2 runs=1 ;;
    attackerTwo) net=attacker peers='{x, y}' seats=3 notices=1 runs=1 held=1 ;;
    attackerRestart) net=attacker peers='{x}' seats=2 notices=1 runs=2 held=1 ;;
    fifo) net=fifo peers='{x}' seats=2 notices=2 runs=1 held=9 ;;
    fifoTwo) net=fifo peers='{x, y}' seats=2 notices=1 runs=1 held=9 ;;
    fifoWide) net=fifo peers='{x, y}' seats=2 notices=2 runs=1 held=9 ;;
    fifoChurn) net=fifo peers='{x, y}' seats=3 notices=0 runs=1 held=9 ;;
    attackerCopies) net=attacker peers='{x}' seats=2 notices=2 runs=1 copies=2 ;;
    fifoCopies) net=fifo peers='{x}' seats=2 notices=2 runs=1 held=9 copies=2 ;;
    fifoTwoCopies) net=fifo peers='{x, y}' seats=2 notices=1 runs=1 held=9 copies=2 ;;
    fifoRestart) net=fifo peers='{x}' seats=2 notices=1 runs=2 held=9 ;;
    *) echo "scope: $2" >&2; exit 2 ;;
esac
# TLC looks for a config beside its spec, and unpacks its modules into java.io.tmpdir. Runs are
# concurrent, so each has a directory of its own for both.
dir=$(mktemp -d "$OUT/$1-$2-$3.XXXXXX")
mkdir "$dir/tmp"
cp "$here/HostStatements.tla" "$dir/"
cat > "$dir/HostStatements.cfg" <<CFG
SPECIFICATION Spec
CONSTANTS
    x = x
    y = y
    Net = "$net"
    Peers = $peers
    MaxSeats = $seats
    MaxNotices = $notices
    MaxRuns = $runs
    MaxHellos = $hellos
    Copies = $copies
    MaxHeld = $held
    SignNotices = $sign
    NumberSeats = $seat
    NumberNotices = $notice
    NameRun = $name
    LiveList = $live
    HoldForWelcome = $hold
    Resend = $resend
INVARIANT $3
SYMMETRY Symmetry
CHECK_DEADLOCK FALSE
CFG
(cd "$dir" && timeout 900 "$JAVA" -Xmx3g -XX:+UseParallelGC -XX:ActiveProcessorCount=2 \
    -Djava.io.tmpdir="$dir/tmp" -cp "$TLA2TOOLS" tlc2.TLC -nowarning -workers 2 \
    -metadir "$dir/meta" HostStatements.tla > "$dir/log" 2>&1) || true
if grep -q 'No error has been found' "$dir/log"; then
    verdict=holds
elif grep -q 'is violated' "$dir/log"; then
    verdict=VIOLATED
else
    verdict=ERROR
fi
states=$(sed -n -E 's/.* ([0-9,]+) distinct states found.*/\1/p' "$dir/log" | tail -1)
echo "$1 $2 $3 $verdict $states"
