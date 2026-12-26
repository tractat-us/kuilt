#!/bin/bash
# What a room does when iOS stops one of its phones (#4368).
#
# Three peers: one phone broadcasts, one phone reads and is stopped part-way, and this Mac reads throughout.
# The `background` way puts Settings in front of the reader, so that iOS suspends it as it would for a person
# who switches app. The `freeze` way stops its process with `devicectl device process suspend`.
#
# Both phones need the app installed (see CONNECTIVITY-SUITE.md, Building) and must be unlocked. Build the Mac's
# peer with `./gradlew -PincludeSpike :spike:linkReleaseExecutableMacosArm64`.
#
# The reader says nothing, unless BEAT is set to a number of milliseconds: it then broadcasts 12 bytes that often.
#
# Usage: stalled-reader.sh <SEND_DEVICE> <READ_DEVICE> <background|freeze> <OUT_DIR> [frame bytes] [gap ms] [stopped s] [after s]
set -uo pipefail
SEND="${1:?sending device}"; READ="${2:?reading device}"; WAY="${3:?background or freeze}"; OUT="${4:?output folder}"
FRAME="${5:-65536}"; GAP="${6:-100}"; STOPPED="${7:-25}"; AFTER="${8:-20}"; BEFORE=5
BID=us.tractat.spike.nw
MAC="$(dirname "$0")/build/bin/macosArm64/releaseExecutable/spike.kexe"
TOTAL=$((BEFORE + STOPPED + AFTER))
mkdir -p "$OUT"
now() { python3 -c 'import time; print(int(time.time()*1000))'; }
note() { echo "$(now) [run] $*" | tee -a "$OUT/run.log"; }
device() { xcrun devicectl device "$@" --timeout 20 2>&1; }

PIDS=()
# Only what this run started, never by pattern (#2537).
# shellcheck disable=SC2329  # invoked by the EXIT trap
cleanup() {
  [ -n "${READER:-}" ] && device process terminate --device "$READ" --pid "$READER" --kill >/dev/null
  for pid in "${PIDS[@]}"; do kill "$pid" 2>/dev/null; done
}
trap cleanup EXIT

"$MAC" $((TOTAL + 60)) > "$OUT/mac.log" 2>&1 & PIDS+=($!)
# The reader has no console: a console holds the app in a way a person's phone would not. Its log is pulled later.
device process launch --terminate-existing --device "$READ" --json-output "$OUT/reader.json" "$BID" \
  stall-read ${BEAT:+frame=12 gap=$BEAT} "seconds=$((TOTAL + 60))" > "$OUT/reader-launch.log" || { cat "$OUT/reader-launch.log"; exit 1; }
READER=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["result"]["process"]["processIdentifier"])' "$OUT/reader.json")
xcrun devicectl device process launch --terminate-existing --console --device "$SEND" "$BID" \
  stall-send "frame=$FRAME" "gap=$GAP" "seconds=$TOTAL" > "$OUT/send.log" 2>&1 & PIDS+=($!)

for _ in $(seq 1 60); do grep -q READY "$OUT/send.log" && break; sleep 1; done
grep -q READY "$OUT/send.log" || { note "the three never met"; exit 1; }
sleep "$BEFORE"
note "stopping the reader ($WAY)"
if [ "$WAY" = freeze ]; then device process suspend --device "$READ" --pid "$READER" >> "$OUT/run.log"
else device process launch --device "$READ" com.apple.Preferences >> "$OUT/run.log"; fi
note "stopped"
sleep "$STOPPED"
note "bringing the reader back"
if [ "$WAY" = freeze ]; then device process resume --device "$READ" --pid "$READER" >> "$OUT/run.log"
else device process launch --device "$READ" "$BID" >> "$OUT/run.log"; fi
note "back"
for _ in $(seq 1 $((AFTER + 30))); do grep -q PROBE-END "$OUT/send.log" && break; sleep 1; done
mkdir -p "$OUT/reader"
device copy from --device "$READ" --domain-type appDataContainer --domain-identifier "$BID" \
  --source Documents --destination "$OUT/reader" > "$OUT/collect.log" || note "could not pull the reader's log"
READLOG=$(find "$OUT/reader" -name '*stall-read.log' | sort | tail -1)
echo; grep -hE '^[^ ]* ?[0-9]+ \[|^\[probe\]|^[^ ]+Z [0-9]{13} |nw\.seam\.(stall|evict)' "$OUT/run.log" "$OUT/send.log" "$OUT/mac.log" "${READLOG:-/dev/null}" \
  | grep -vE 'heard [0-9]+ last' | sed -E 's/^\[probe\] //; s/^[^ ]+Z ([0-9]{13} )/\1/' | sort -s -n -k1,1 | cut -c1-230
