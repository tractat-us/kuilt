#!/bin/sh
# Runs TLC on Election.tla. Nothing is installed; see README.md § Running it.
#
#   TLA2TOOLS=<path to tla2tools.jar> OUT=<scratch dir> run-tlc.sh <variant>
#       checks one variant's config, every property at once.
#   TLA2TOOLS=... OUT=... run-tlc.sh --matrix
#       runs every row of election.expected, one property at a time, and fails when a verdict
#       differs from the recorded one. A property expected to fail that holds is a failure too.
#
# JAVA defaults to $JAVA_HOME/bin/java, WORKERS to 2 and HEAP to 3g. VARIANTS, a space-separated
# list, limits the matrix to those variants. MAX_FAULTS replaces each config's own MaxFaults.
set -eu

here=$(cd "$(dirname "$0")" && pwd)
: "${TLA2TOOLS:?set TLA2TOOLS to a tla2tools.jar}"
: "${OUT:?set OUT to a scratch directory outside the repo}"
JAVA=${JAVA:-${JAVA_HOME:?set JAVA_HOME or JAVA}/bin/java}
WORKERS=${WORKERS:-2}
HEAP=${HEAP:-3g}
mkdir -p "$OUT"
# TLC looks for a config beside its spec, so both run from OUT.
cp "$here/Election.tla" "$here"/Election-*.cfg "$OUT/"

tlc() { # tlc <cfg> <tag>
    # A temporal property is checked once, over the whole graph, not again and again as it grows.
    timeout 900 "$JAVA" "-Xmx$HEAP" -XX:+UseParallelGC -XX:ActiveProcessorCount="$WORKERS" \
        -cp "$TLA2TOOLS" tlc2.TLC -nowarning -workers "$WORKERS" -lncheck final \
        -metadir "$OUT/meta-$2" -config "$1" "$OUT/Election.tla" > "$OUT/$2.log" 2>&1 || true
    rm -rf "$OUT/meta-$2"
}

verdict() { # verdict <log>
    if grep -q "No error has been found" "$1"; then
        echo holds
    elif grep -q -e "is violated" -e "Temporal properties were violated" "$1"; then
        echo violated
    else
        echo error
    fi
}

constants() { # constants <variant>: its CONSTANTS block, with MAX_FAULTS if one was given
    sed -n '/^CONSTANTS/,/MaxHeals/p' "$OUT/Election-$1.cfg" | if [ -n "${MAX_FAULTS:-}" ]; then
        sed "s/MaxFaults = .*/MaxFaults = $MAX_FAULTS/"
    else
        cat
    fi
}

if [ "${1:-}" != "--matrix" ]; then
    variant=${1:?usage: run-tlc.sh <variant> | --matrix}
    tlc "$OUT/Election-$variant.cfg" "$variant"
    grep -e "states generated" -e "Error:" -e "is violated" -e "No error" \
        -e "depth of the complete" "$OUT/$variant.log" || true
    exit 0
fi

# Each TLC log is named for its variant and check, so an unexpected verdict can be read there.
report="$OUT/matrix.report"
: > "$report"
grep -v -e '^#' -e '^ *$' "$here/election.expected" > "$OUT/rows"
while read -r variant check expected; do
    if [ -n "${VARIANTS:-}" ]; then
        case " $VARIANTS " in *" $variant "*) ;; *) continue ;; esac
    fi
    tag="$variant-$check"
    {
        constants "$variant"
        case $check in
            *Admitted*) printf 'SPECIFICATION FairSpec\nPROPERTIES\n    %s\n' "$check" ;;
            *)          printf 'SPECIFICATION Spec\nINVARIANTS\n    %s\n' "$check" ;;
        esac
        echo "CHECK_DEADLOCK FALSE"
    } > "$OUT/$tag.cfg"
    start=$(date +%s)
    tlc "$OUT/$tag.cfg" "$tag" < /dev/null
    secs=$(($(date +%s) - start))
    got=$(verdict "$OUT/$tag.log")
    states=$(grep -Eo '[0-9,]+ distinct states found' "$OUT/$tag.log" | tail -1 | cut -d' ' -f1)
    trace=$(grep -c '^State [0-9]*:' "$OUT/$tag.log" || true)
    if [ "$got" = "$expected" ]; then mark="ok  "; else mark=DIFF; fi
    detail="${states:-?} states, ${secs}s"
    if [ "$got" = violated ]; then detail="$detail, trace of $trace"; fi
    printf '%s %-23s %-27s %-9s (%s)\n' "$mark" "$variant" "$check" "$got" "$detail" | tee -a "$report"
done < "$OUT/rows"
rows=$(wc -l < "$report")
bad=$(grep -c '^DIFF' "$report" || true)
echo "$rows checks, $bad not as expected"
[ "$rows" -gt 0 ] && [ "$bad" -eq 0 ]
