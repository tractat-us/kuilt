#!/bin/sh
# Runs TLC on CompositeOrder.tla. Nothing is installed; see README.md § Running it.
#
#   TLA2TOOLS=<path to tla2tools.jar> OUT=<scratch dir> run-tlc.sh <variant> <scope> <property>
#       checks one property of one variant in one scope, and prints its verdict and state count.
#   TLA2TOOLS=... OUT=... run-tlc.sh --matrix
#       checks every row of expected.txt, prints the verdicts, and fails if any differs, or if a scope has
#       no row for the design.
#
# A variant is the design, or the design with one rule taken out or one promise of a ply broken.
# JAVA defaults to $JAVA_HOME/bin/java. JOBS, how many runs the matrix makes at once, defaults to 2, and
# WORKERS, the threads of each, to 2. Each run gets a fresh directory under OUT, and leaves its log there.
set -eu

here=$(cd "$(dirname "$0")" && pwd)
: "${TLA2TOOLS:?set TLA2TOOLS to a tla2tools.jar}"
: "${OUT:?set OUT to a scratch directory outside the repo}"
JAVA=${JAVA:-${JAVA_HOME:?set JAVA_HOME or JAVA}/bin/java}
export TLA2TOOLS OUT JAVA
mkdir -p "$OUT"

if [ "${1:-}" = "--matrix" ]; then
    # A scope that nobody has given a verdict was once left out of the matrix, and it had a failure in it.
    sed -n '/^case $2 in/,/^esac/s/^    \([A-Za-z]*\)).*/\1/p' "$0" | while read -r scope; do
        grep -q "^design $scope Safe " "$here/expected.txt" ||
            { echo "expected.txt has no row 'design $scope Safe'" >&2; exit 1; }
    done
    grep -v '^#' "$here/expected.txt" | cut -d' ' -f1-3 |
        xargs -P "${JOBS:-2}" -L 1 "$here/run-tlc.sh" > "$OUT/verdicts.txt"
    sort "$OUT/verdicts.txt"
    cut -d' ' -f1-4 "$OUT/verdicts.txt" | sort > "$OUT/actual.txt"
    grep -v '^#' "$here/expected.txt" | sort | diff - "$OUT/actual.txt" && echo "as expected"
    exit
fi

[ $# -eq 3 ] || { echo "usage: run-tlc.sh <variant> <scope> <property> | --matrix" >&2; exit 2; }
echo=TRUE fresh=TRUE retry=TRUE retryKept=TRUE countHello=TRUE start=TRUE high=TRUE lock=TRUE every=TRUE
overlap=TRUE keep=TRUE live=TRUE again=TRUE mark=TRUE allRuns=TRUE nameLink=FALSE first=TRUE ownUp=TRUE nameRun=TRUE runInData=TRUE askAgain=TRUE askKeeps=TRUE readsFirst=TRUE seen=TRUE order=TRUE
refuseGone=FALSE challenge=FALSE onlyNamed=FALSE lateHellos=FALSE
case $1 in
    design) ;;
    noEcho) echo=FALSE ;;
    nameIsPly) fresh=FALSE ;;
    noRetry) retry=FALSE ;;
    retryLost) retryKept=FALSE ;;
    waitFromStart) countHello=FALSE ;;
    noStart) start=FALSE ;;
    noHighWater) high=FALSE ;;
    noFirst) first=FALSE ;;
    alwaysFirst) ownUp=FALSE ;;
    firstForAnyone) nameRun=FALSE ;;
    noRunInData) runInData=FALSE ;;
    neverAsks) askAgain=FALSE ;;
    askDrops) askKeeps=FALSE ;;
    noLock) lock=FALSE ;;
    onePly) every=FALSE ;;
    newRunEndsOld) overlap=FALSE ;;
    forgetGone) keep=FALSE ;;
    ownListOnly) live=FALSE ;;
    startOnce) again=FALSE ;;
    noMark) mark=FALSE ;;
    latestRunOnly) allRuns=FALSE ;;
    lateReads) readsFirst=FALSE ;;
    unseenSwap) seen=FALSE ;;
    swapOutOfOrder) order=FALSE ;;
    swapOutOfOrderNamed) order=FALSE nameLink=TRUE ;;
    lateHello) order=FALSE lateHellos=TRUE ;;
    lateHelloRefuseGone) order=FALSE lateHellos=TRUE refuseGone=TRUE ;;
    lateHelloChallenge) order=FALSE lateHellos=TRUE challenge=TRUE ;;
    lateHelloOnlyNamed) order=FALSE lateHellos=TRUE onlyNamed=TRUE ;;
    refuseGone) refuseGone=TRUE ;;
    challenge) challenge=TRUE ;;
    onlyNamed) onlyNamed=TRUE ;;
    swapOutOfOrderChallenge) order=FALSE challenge=TRUE ;;
    swapOutOfOrderOnlyNamed) order=FALSE onlyNamed=TRUE ;;
    swapOutOfOrderBoth) order=FALSE challenge=TRUE onlyNamed=TRUE ;;
    *) echo "variant: $1" >&2; exit 2 ;;
esac
calls=2 downs=1 ups=3 cancels=1 refusals=1 aRuns=1 bRuns=1 others=0 forgets=0 asks=0 losses=0 slow=0
case $2 in
    small) downs=0 ups=2 ;;
    redial) ;;
    twoCancels) downs=0 ups=2 cancels=2 ;;
    threeCalls) calls=3 downs=0 ups=2 ;;
    senderRestarts) downs=0 aRuns=2 cancels=0 ;;
    receiverRestarts) downs=0 bRuns=2 cancels=0 ;;
    bothRestart) downs=0 aRuns=2 bRuns=2 cancels=0 ;;
    others) downs=0 ups=2 cancels=0 others=2 ;;
    forgets) cancels=0 others=1 forgets=1 ;;
    asks) downs=0 cancels=0 asks=2 ;;
    asksRedial) cancels=0 asks=1 ;;
    asksCancel) downs=0 asks=2 ;;
    asksARestart) downs=0 aRuns=2 cancels=0 asks=1 ;;
    asksBRestart) downs=0 bRuns=2 cancels=0 asks=1 ;;
    othersARestart) downs=0 aRuns=2 cancels=0 others=1 ;;
    othersBRestart) downs=0 bRuns=2 cancels=0 others=1 ;;
    restartsForgets) downs=0 bRuns=2 cancels=0 others=1 forgets=1 ;;
    lostHello) downs=0 ups=2 cancels=0 asks=2 losses=1 ;;
    refusedSlowly) downs=0 ups=2 slow=1 ;;
    refusedRedial) cancels=0 slow=1 ;;
    refusedAsks) downs=0 ups=2 cancels=0 asks=2 slow=2 ;;
    twoLosses) downs=2 cancels=0 ;;
    lossARestart) aRuns=2 cancels=0 ;;
    lossBRestart) bRuns=2 cancels=0 ;;
    wide) calls=3 cancels=2 ;;
    *) echo "scope: $2" >&2; exit 2 ;;
esac
# TLC looks for a config beside its spec, and unpacks its modules into java.io.tmpdir. Runs are
# concurrent, so each has a directory of its own for both.
dir=$(mktemp -d "$OUT/$1-$2-$3.XXXXXX")
mkdir "$dir/tmp"
cp "$here/CompositeOrder.tla" "$dir/"
cat > "$dir/CompositeOrder.cfg" <<CFG
SPECIFICATION Spec
CONSTANTS
    p1 = p1
    p2 = p2
    Plies = {p1, p2}
    MaxCalls = $calls
    MaxDowns = $downs
    MaxUps = $ups
    MaxCancels = $cancels
    MaxRefusals = $refusals
    MaxARuns = $aRuns
    MaxBRuns = $bRuns
    MaxOthers = $others
    MaxForgets = $forgets
    MaxAsks = $asks
    MaxLosses = $losses
    MaxSlowRefusals = $slow
    Echo = $echo
    FreshNames = $fresh
    Retry = $retry
    RetryKept = $retryKept
    CountHello = $countHello
    LiveList = $live
    StartAgain = $again
    SendStart = $start
    LeaveMark = $mark
    HighWater = $high
    SayFirst = $first
    OwnUp = $ownUp
    NameRun = $nameRun
    RunInData = $runInData
    AskAgain = $askAgain
    OneLock = $lock
    EveryPly = $every
    RunsOverlap = $overlap
    AskKeeps = $askKeeps
    KeepGone = $keep
    AllRuns = $allRuns
    NameLink = $nameLink
    RefuseGone = $refuseGone
    Challenge = $challenge
    OnlyNamed = $onlyNamed
    LateHellos = $lateHellos
    ReadsFirst = $readsFirst
    SeenSwap = $seen
    SwapInOrder = $order
INVARIANT $3
SYMMETRY Symmetry
CHECK_DEADLOCK FALSE
CFG
workers=${WORKERS:-2}
(cd "$dir" && timeout "${LIMIT:-900}" "$JAVA" -Xmx3g -XX:+UseParallelGC -XX:ActiveProcessorCount="$workers" \
    -Djava.io.tmpdir="$dir/tmp" -cp "$TLA2TOOLS" tlc2.TLC -nowarning -workers "$workers" \
    -metadir "$dir/meta" CompositeOrder.tla > "$dir/log" 2>&1) || true
if grep -q 'No error has been found' "$dir/log"; then
    verdict=holds
elif grep -q 'is violated' "$dir/log"; then
    verdict=VIOLATED
else
    verdict=ERROR
fi
states=$(sed -n -E 's/.* ([0-9,]+) distinct states found.*/\1/p' "$dir/log" | tail -1)
echo "$1 $2 $3 $verdict $states"
