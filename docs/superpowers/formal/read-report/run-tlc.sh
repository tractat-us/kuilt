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
pieces='"none"' afterbye=FALSE handclock=FALSE openrule='"handshake"' closeonbye=FALSE repeat=FALSE often=FALSE
pause='"none"'
case $1 in
    today|report|inline|standstill|window|windowWaits|windowCredit|windowAnyData) rule=$1 slices=TRUE ;;
    # The rule, with its clock read off the wall.
    reportWall) rule=report slices=FALSE ;;
    standstillWall) rule=standstill slices=FALSE ;;
    windowWall) rule=window slices=FALSE ;;
    # windowCredit, with frames cut into pieces, reports after a goodbye, and a clock on what is refused.
    pieces) rule=windowCredit slices=TRUE pieces='"join"' afterbye=TRUE handclock=TRUE ;;
    # The same, less one part.
    piecesAtInbox) rule=windowCredit slices=TRUE pieces='"inbox"' afterbye=TRUE handclock=TRUE ;;
    piecesByeEnds) rule=windowCredit slices=TRUE pieces='"join"' afterbye=FALSE handclock=TRUE ;;
    piecesNoHandClock) rule=windowCredit slices=TRUE pieces='"join"' afterbye=TRUE handclock=FALSE ;;
    piecesCloseOnBye) rule=windowCredit slices=TRUE pieces='"join"' afterbye=TRUE handclock=TRUE closeonbye=TRUE ;;
    # pieces, with a peer that is listed at its hello, before it has said that its end is open.
    piecesOpenWaits) rule=windowCredit slices=TRUE pieces='"join"' afterbye=TRUE handclock=TRUE openrule='"waits"' ;;
    piecesOpenClock) rule=windowCredit slices=TRUE pieces='"join"' afterbye=TRUE handclock=TRUE openrule='"clock"' ;;
    # pieces, with a report that is repeated while a frame waits behind those of other peers.
    piecesRepeat) rule=windowCredit slices=TRUE pieces='"join"' afterbye=TRUE handclock=TRUE repeat=TRUE ;;
    # The same, with no pause between two of them.
    piecesRepeatOften) rule=windowCredit slices=TRUE pieces='"join"' afterbye=TRUE handclock=TRUE repeat=TRUE often=TRUE ;;
    # piecesRepeat, where a report of less than a window waits for a timer that may fire late or never (#4978).
    piecesRepeatTimer) rule=windowCredit slices=TRUE pieces='"join"' afterbye=TRUE handclock=TRUE repeat=TRUE pause='"timer"' ;;
    # The same, and a report also goes out at once when the room holds nothing more for the app.
    piecesRepeatDrained) rule=windowCredit slices=TRUE pieces='"join"' afterbye=TRUE handclock=TRUE repeat=TRUE pause='"drained"' ;;
    # The same, and also at once when the last report is a tick old. RateOnly leaves the empty room out.
    piecesRepeatRate) rule=windowCredit slices=TRUE pieces='"join"' afterbye=TRUE handclock=TRUE repeat=TRUE pause='"rate"' ;;
    piecesRepeatRateOnly) rule=windowCredit slices=TRUE pieces='"join"' afterbye=TRUE handclock=TRUE repeat=TRUE pause='"rateOnly"' ;;
    *) echo "rule: $1" >&2; exit 2 ;;
esac
step=3 a=6 b=0 far='{}' sleep=FALSE net=0 window=2 cap=3 bound=5 sizea=1 sizeb=1 retire=FALSE late=FALSE ahead=0
case $2 in
    oneWay) ;;                                # a sends, b only reads
    fineSteps) step=1 ;;                      # the same, and room is reported one frame at a time
    bothWays) a=5 b=5 ;;                      # each sends more than the other reads
    stops) a=6 b=3 far='{"stopped"}' ;;       # b freezes at some moment
    deaf) a=6 b=6 far='{"deaf"}' ;;           # b's app goes on sending and takes nothing more
    liar) far='{"liar"}' ;;                   # b reads nothing and reports that it has
    sleeps) a=4 b=4 sleep=TRUE ;;             # a is suspended for longer than the bound, and wakes
    # A network that carries one frame a tick, with readers as before, a bound of 8 ticks and a window of 4.
    # A bare round trip is 1 tick out, 2 for the reader and 1 back. b floods a, and a sends a little.
    slowNet) a=2 b=6 net=1 bound=8 cap=6 step=1 window=4 ;;
    slowNetSmall) a=2 b=6 net=1 bound=8 cap=6 step=1 window=1 ;;   # the same, with a window of one frame
    slowBothWays) a=4 b=4 net=1 bound=8 cap=6 step=1 window=4 ;;
    slowStops) a=2 b=5 net=1 bound=8 cap=6 step=1 window=4 far='{"stopped"}' ;;
    slowDeaf) a=3 b=6 net=1 bound=8 cap=6 step=1 window=4 far='{"deaf"}' ;;
    # Large frames on the same network. A whole frame of 6 units has 2 ticks more for each unit over one.
    bigFrame) a=2 b=0 sizea=6 net=1 bound=8 cap=6 step=1 window=4 ;;        # a sends two, b only reads
    bigBothWays) a=1 b=3 sizea=6 net=1 bound=8 cap=6 step=1 window=4 ;;     # and b sends small ones
    bigBoth) a=1 b=1 sizea=6 sizeb=6 net=1 bound=8 cap=6 step=1 window=4 ;; # each sends one large frame
    bigStops) a=2 b=0 sizea=6 net=1 bound=8 cap=6 step=1 window=4 far='{"stopped"}' ;;
    bigDeaf) a=2 b=2 sizea=3 sizeb=3 net=1 bound=8 cap=6 step=1 window=4 far='{"deaf"}' ;;
    # A network three times slower, where one frame of 12 units outlasts what a whole frame is allowed.
    bigSlow) a=1 b=0 sizea=12 net=3 bound=12 cap=6 step=1 window=4 ;;
    # a says goodbye at some moment, while b still reads what a sent.
    # a retires the link at some moment, while b still has frames for it. b answers when it has sent one more.
    goodbye) a=3 b=4 retire=TRUE ;;
    bigGoodbye) a=1 b=1 sizea=2 sizeb=6 retire=TRUE net=1 bound=8 cap=6 step=1 window=4 ;;
    # b sends and then freezes, so a's reports and its goodbye fill the transport. a sends no data.
    refused) a=0 b=6 retire=TRUE far='{"stopped"}' ;;
    # b says that its end is open when it likes. In openNever it may also freeze, before or after.
    openLate) a=3 b=2 late=TRUE ;;
    openNever) a=3 b=2 late=TRUE far='{"stopped"}' ;;
    # b's app takes 3 frames of other peers before each of a's. That is 6 ticks, and 8 until it has a's: more than a bound.
    behind) a=4 ahead=3 ;;
    behindBig) a=2 sizea=3 ahead=3 ;;                       # frames of three pieces
    behindBothWays) a=2 b=2 ahead=3 ;;
    behindSlow) a=1 b=2 ahead=4 net=1 bound=8 cap=6 step=1 window=4 ;;   # 10 ticks, and the bound is 8
    behindStops) a=4 ahead=3 far='{"stopped"}' ;;
    behindHangs) a=4 ahead=3 far='{"deaf"}' ;;              # b's app stops, and its seam goes on
    behindGoodbye) a=2 b=1 ahead=3 retire=TRUE ;;
    behindSleeps) a=3 ahead=3 sleep=TRUE ;;
    *) echo "scope: $2" >&2; exit 2 ;;
esac
# A third of the bound, rounded up.
gap=$(( (bound + 2) / 3 ))
[ $often = TRUE ] && gap=0
# TLC looks for a config beside its spec, and unpacks its modules into java.io.tmpdir. Runs are
# concurrent, so each has a directory of its own for both.
dir=$(mktemp -d "$OUT/$1-$2-$3.XXXXXX")
mkdir "$dir/tmp"
cp "$here/ReadReport.tla" "$dir/"
cat > "$dir/ReadReport.cfg" <<CFG
SPECIFICATION Spec
CONSTANTS
    Rule = "$rule"
    Cap = $cap
    Step = $step
    Period = 2
    Bound = $bound
    Window = $window
    Net = $net
    SendsA = $a
    SendsB = $b
    FarModes = $far
    MaySleep = $sleep
    Slices = $slices
    SizeA = $sizea
    SizeB = $sizeb
    Pieces = $pieces
    Allow = 2
    MayRetire = $retire
    AfterBye = $afterbye
    HandClock = $handclock
    LateOpen = $late
    OpenRule = $openrule
    CloseOnBye = $closeonbye
    Ahead = $ahead
    Gap = $gap
    Repeat = $repeat
    Pause = $pause
    Batch = $window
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
