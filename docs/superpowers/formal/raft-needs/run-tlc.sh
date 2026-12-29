#!/bin/sh
# Runs TLC on RaftNeeds.tla. Nothing is installed; see README.md § Running it.
#
#   TLA2TOOLS=<path to tla2tools.jar> OUT=<scratch dir> run-tlc.sh <variant> <scope> <property>
#       checks one property of one variant in one scope, and prints its verdict and state count.
#   TLA2TOOLS=... OUT=... run-tlc.sh --matrix
#       checks every row of expected.txt, prints the verdicts, and fails if any differs, or if a scope has
#       no row for the design.
#
# A variant is the design, or the design with one rule changed. A scope whose name starts with "random" is
# not searched: each of the WORKERS takes WALKS random walks through it (2000), each of at most 600 steps. A run that LIMIT (2400
# seconds) stops before it is done says UNFINISHED, and that is no result.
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
    sed -n '/^case $2 in/,/^esac/s/^    \([A-Za-z0-9]*\)).*/\1/p' "$0" | while read -r scope; do
        grep -q "^design $scope All " "$here/expected.txt" ||
            { echo "expected.txt has no row 'design $scope All'" >&2; exit 1; }
    done
    grep -v '^#' "$here/expected.txt" | cut -d' ' -f1-3 |
        xargs -P "${JOBS:-2}" -L 1 "$here/run-tlc.sh" > "$OUT/verdicts.txt"
    sort "$OUT/verdicts.txt"
    cut -d' ' -f1-4 "$OUT/verdicts.txt" | sort > "$OUT/actual.txt"
    grep -v '^#' "$here/expected.txt" | sort | diff - "$OUT/actual.txt" && echo "as expected"
    exit
fi

[ $# -eq 3 ] || { echo "usage: run-tlc.sh <variant> <scope> <property> | --matrix" >&2; exit 2; }
stand=caretaker letsGo=hands caughtUp=TRUE toNewer=TRUE toOne=TRUE round=TRUE late=FALSE noOp=TRUE once=TRUE snap=TRUE forward=TRUE logCheck=TRUE ownTerm=TRUE gate=vouched
case $1 in
    design) ;;
    neverStands) stand=never ;;
    neverOnceCommitted) stand=neverOnceCommitted ;;
    leadsOn) stand=leadsOn ;;
    writesNothing) noOp=FALSE ;;
    sameAgain) round=FALSE ;;
    alwaysLate) late=TRUE ;;
    votesTwice) once=FALSE ;;
    stepsDown) letsGo=stepsDown ;;
    handsEarly) caughtUp=FALSE ;;
    handsToAnyone) toNewer=FALSE ;;
    handsToTwo) toOne=FALSE ;;
    snapshotSilent) snap=FALSE ;;
    forwardSilent) forward=FALSE ;;
    noLogCheck) logCheck=FALSE ;;
    countsOldTerms) ownTerm=FALSE ;;
    knowsOnlyItsOwn) gate=own ;;
    *) echo "variant: $1" >&2; exit 2 ;;
esac
# n1 to n4 know everything, m1 knows less, and o1 to o3 the least.
nodes="n1, n2, o1" old="o1" mid="" first= next= learners="" cut="" same="n1, n2"
moves=2 crashes=2 flaps=0 losses=0 compacts=0 changes=0 terms=9 begun=NoNode gated=
case $2 in
    moves) crashes=1 ;;
    crashes) moves=1 ;;
    flaps) moves=1 crashes=0 flaps=1 ;;
    flapsCrash) moves=1 crashes=1 flaps=1 ;;
    loses) moves=1 crashes=1 losses=1 ;;
    oldTerms) moves=0 crashes=3 ;;
    twoOld) nodes="n1, o1, o2" old="o1, o2" same="n1" moves=1 crashes=1 losses=1 ;;
    twoOldCrashes) nodes="n1, o1, o2" old="o1, o2" same="n1" moves=1 ;;
    threeBuilds) nodes="n1, m1, o1" mid="m1" same="n1" crashes=1 ;;
    snapshots) moves=1 crashes=1 compacts=1 ;;
    fourVoters) nodes="n1, n2, o1, o2" old="o1, o2" same="o1, o2" begun=n1 moves=0 crashes=1 ;;
    unevenLinks) nodes="n1, n2, o1, o2" old="o1, o2" same="n1" cut="{n1, n2}, {n1, o2}" begun=n1 moves=0 crashes=0 ;;
    learner) nodes="n1, n2, o1, o2" old="o1, o2" first="n1, o1, o2" learners="n2" same="n1" moves=1 crashes=1 ;;
    promotesNew) nodes="n1, n2, o1, o2" old="o1, o2" first="n1, o1, o2" next="n1, n2, o1" learners="n2" same="n1" begun=n1 moves=0 changes=1 crashes=1 ;;
    removesNew) nodes="n1, n2, o1, o2" old="o1, o2" first="n1, n2, o1" next="n1, o1, o2" learners="o2" same="n1" begun=n1 moves=0 changes=1 crashes=1 ;;
    addsNew) nodes="n1, n2, n3, n4" old="" first="n1, n2, n3" next="n1, n2, n3, n4" learners="n4" same="n2, n3" begun=n1 moves=0 changes=1 crashes=1 terms=4 gated=1 ;;
    replaces) nodes="n1, n2, n3, n4" old="" first="n1, n2, n3" next="n1, n3, n4" learners="n4" same="n1" begun=n1 moves=0 changes=1 crashes=1 terms=4 gated=1 ;;
    randomFive) nodes="n1, n2, n3, o1, o2" old="o1, o2" same="n1, n2, n3" moves=4 crashes=5 flaps=3 losses=2 compacts=2 terms=40 ;;
    randomFiveOld) nodes="n1, n2, m1, o1, o2" old="o1, o2" mid="m1" same="n1, n2" moves=4 crashes=5 flaps=3 losses=2 compacts=2 terms=40 ;;
    randomChange) nodes="n1, n2, n3, o1, o2, o3" old="o1, o2, o3" first="n1, n2, o1, o2, n3" next="n1, n2, o1, o2, o3" learners="o3" same="n1, n2" moves=4 crashes=5 flaps=3 losses=2 compacts=2 changes=2 terms=40 ;;
    *) echo "scope: $2" >&2; exit 2 ;;
esac
[ -n "$gated" ] || gate=anyone
if [ $begun = NoNode ]; then begunIs="= NoNode"; else begunIs="<- cBegun"; fi
case $2 in random*) mode="-simulate num=${WALKS:-2000} -depth 600" ;; *) mode="" ;; esac
# TLC looks for a config beside its spec, and unpacks its modules into java.io.tmpdir. Runs are
# concurrent, so each has a directory of its own for both.
dir=$(mktemp -d "$OUT/$1-$2-$3.XXXXXX")
mkdir "$dir/tmp"
cp "$here/RaftNeeds.tla" "$dir/"
{
    echo "---- MODULE Run ----"
    echo "EXTENDS RaftNeeds, TLC"
    echo "CONSTANTS $nodes"
    if [ $begun = NoNode ]; then :; else echo "cBegun == $begun"; fi
    echo "cNodes == {$nodes}"
    echo "cOld == {$old}"
    echo "cMid == {$mid}"
    echo "cCut == {$cut}"
    echo "cFirst == {${first:-$nodes}}"
    echo "cNext == {$next}"
    echo "cLearners == {$learners}"
    echo "Symmetry == Permutations({$same})"
    echo "===="
} > "$dir/Run.tla"
{
    echo "SPECIFICATION Spec"
    echo "CONSTANTS"
    for n in $(echo "$nodes" | tr -d ','); do echo "    $n = $n"; done
    cat <<CFG
    NoNode = NoNode
    Begun $begunIs
    Nodes <- cNodes
    Old <- cOld
    Mid <- cMid
    Cut <- cCut
    FirstVoters <- cFirst
    NextVoters <- cNext
    Learners <- cLearners
    MaxMoves = $moves
    MaxCrashes = $crashes
    MaxFlaps = $flaps
    MaxLosses = $losses
    MaxCompacts = $compacts
    MaxChanges = $changes
    MaxTerm = $terms
    Stand = "$stand"
    LetsGo = "$letsGo"
    HandCaughtUp = $caughtUp
    HandToNewer = $toNewer
    HandToOne = $toOne
    GoesRound = $round
    StandsLate = $late
    VotesOnce = $once
    AddsNoOp = $noOp
    SnapSays = $snap
    ForwardSays = $forward
    LogCheck = $logCheck
    OwnTermOnly = $ownTerm
    Gate = "$gate"
INVARIANT $3
CHECK_DEADLOCK FALSE
CFG
    [ -n "$mode" ] || echo "SYMMETRY Symmetry"
} > "$dir/Run.cfg"
workers=${WORKERS:-2}
limit=${LIMIT:-2400}
(cd "$dir" && timeout "$limit" "$JAVA" -Xmx3g -XX:+UseParallelGC -XX:ActiveProcessorCount="$workers" \
    -Djava.io.tmpdir="$dir/tmp" -cp "$TLA2TOOLS" tlc2.TLC -nowarning -workers "$workers" $mode \
    -metadir "$dir/meta" Run.tla > "$dir/log" 2>&1) || true
states=$(sed -n -E 's/.* ([0-9,]+) distinct states found.*/\1/p' "$dir/log" | tail -1)
if grep -q 'is violated' "$dir/log"; then
    verdict=VIOLATED
elif grep -q 'No error has been found' "$dir/log"; then
    verdict=holds
elif grep -q '^Error' "$dir/log" || ! grep -q '^Progress' "$dir/log"; then
    verdict=ERROR
elif [ -n "$mode" ]; then
    states=$(sed -n 's/^Progress: \([0-9]*\) states checked.*/\1/p' "$dir/log" | tail -1)
    if grep -q '^Finished in' "$dir/log"; then verdict=holds; else verdict=UNFINISHED; fi
else
    verdict=UNFINISHED
fi
echo "$1 $2 $3 $verdict $states"
