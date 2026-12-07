#!/bin/sh
# Runs TLC on Publish.tla. Nothing is installed; see README.md § Running it.
#
#   TLA2TOOLS=<path to tla2tools.jar> OUT=<scratch dir> run-tlc.sh <variant>
#       checks one variant's config, every property at once.
#   TLA2TOOLS=... OUT=... run-tlc.sh --matrix
#       checks each variant against each property alone and prints one row
#       per variant: pass, or FAIL with the depth of the shortest trace.
#
# JAVA defaults to $JAVA_HOME/bin/java. WORKERS defaults to 2. VARIANTS, a space-separated
# list, limits the matrix to those variants.
set -eu

here=$(cd "$(dirname "$0")" && pwd)
: "${TLA2TOOLS:?set TLA2TOOLS to a tla2tools.jar}"
: "${OUT:?set OUT to a scratch directory outside the repo}"
JAVA=${JAVA:-${JAVA_HOME:?set JAVA_HOME or JAVA}/bin/java}
WORKERS=${WORKERS:-2}
mkdir -p "$OUT"
# TLC looks for a config beside its spec, so both run from OUT.
cp "$here/Publish.tla" "$here"/Publish-*.cfg "$OUT/"

tlc() { # tlc <cfg> <tag>
    timeout 900 "$JAVA" -XX:+UseParallelGC -XX:ActiveProcessorCount="$WORKERS" \
        -cp "$TLA2TOOLS" tlc2.TLC -nowarning -workers "$WORKERS" \
        -metadir "$OUT/meta-$2" -config "$1" "$OUT/Publish.tla" > "$OUT/$2.log" 2>&1 || true
}

verdict() { # verdict <log>
    if grep -q "No error has been found" "$1"; then
        echo pass
    elif grep -q -e "is violated" -e "Deadlock reached" "$1"; then
        echo "FAIL@$(grep -c '^State [0-9]*:' "$1")"
    else
        echo ERROR
    fi
}

if [ "${1:-}" != "--matrix" ]; then
    variant=${1:?usage: run-tlc.sh <variant> | --matrix}
    tlc "$OUT/Publish-$variant.cfg" "$variant"
    grep -e "states generated" -e "Error:" -e "is violated" -e "Deadlock reached" \
        -e "No error" -e "depth of the complete" "$OUT/$variant.log" || true
    exit 0
fi

checks="Deadlock NoLockAtCollector NeverFalls OwnWriteOnReturn AtRest PubIsAState PubWithinCur NoLostStitch"
checks="$checks WitnessNestedWriteReturns WitnessTwoPublishersRace WitnessRestAfterAllWrites"
checks="$checks WitnessNoOpWriteReturns WitnessControlCallerResumes"
checks="$checks WitnessNestedHoldDrains WitnessTwoWriteApply WitnessStitchRacesDisconnect"
printf '%-19s' variant
for check in $checks; do printf ' %-9.9s' "$check"; done
echo
for variant in ${VARIANTS:-underLock plainSet versionGuard join joinDelta joinDeltaGuarded drainFlag deferred deferredUnderControl released releasedEager releasedLeftInLock consumerToday consumerOutside consumerUnder consumerReadsState consumerEager}; do
    row=$(printf '%-19s' "$variant")
    for check in $checks; do
        cfg="$OUT/$variant-$check.cfg"
        # The variant's constants, then exactly one check.
        sed -n '/^CONSTANTS/,/^SPECIFICATION/p' "$OUT/Publish-$variant.cfg" > "$cfg"
        echo "SYMMETRY Perms" >> "$cfg"
        case $check in
            Deadlock)   echo "CHECK_DEADLOCK TRUE" >> "$cfg" ;;
            NeverFalls) printf 'PROPERTIES\n    NeverFalls\nCHECK_DEADLOCK FALSE\n' >> "$cfg" ;;
            *)          printf 'INVARIANTS\n    %s\nCHECK_DEADLOCK FALSE\n' "$check" >> "$cfg" ;;
        esac
        tlc "$cfg" "$variant-$check"
        row="$row $(printf '%-9s' "$(verdict "$OUT/$variant-$check.log")")"
    done
    echo "$row"
done
