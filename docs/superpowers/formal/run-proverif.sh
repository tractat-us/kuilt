#!/bin/sh
# Runs one ProVerif model, optionally with switches flipped, and prints its RESULT lines.
#
#   PROVERIF=<command> OUT=<dir outside the repo> \
#     docs/superpowers/formal/run-proverif.sh <model.pv> [SWITCH=true|false ...]
#
# A switch is a `letfun NAME = true|false.` line at the top of the model. The flipped copy and the
# full ProVerif output are written under OUT, never into the repository. PROVERIF is any command
# that takes the path of a .pv file (default: proverif). Each run is fenced by `timeout 900`.
set -eu
model=$1; shift
out=${OUT:?set OUT to a scratch directory outside the repository}
prover=${PROVERIF:-proverif}
name=$(basename "$model" .pv)
tag=shipped
for sw in "$@"; do tag="$tag+$sw"; done
mkdir -p "$out"
# A file name holds 255 bytes at most, so a long list of switches is named by its checksum.
file="$name.$tag"
[ "${#file}" -le 200 ] || file="$name.$(printf '%s' "$tag" | cksum | tr ' ' '-')"
copy="$out/$file.pv"
cp "$model" "$copy"
for sw in "$@"; do
  key=${sw%%=*}; val=${sw#*=}
  grep -Eq "^letfun $key +=  *(true|false)\." "$copy" || { echo "no switch $key in $model" >&2; exit 2; }
  sed -E -i.bak "s/^letfun $key( +)=( +)(true|false)\./letfun $key\1=\2$val./" "$copy"
done
rm -f "$copy.bak"
log="$out/$file.log"
timeout 900 $prover "$copy" > "$log" 2>&1 || { echo "proverif failed or timed out: see $log" >&2; exit 1; }
echo "== $name $tag"
grep '^RESULT' "$log" | grep -v '^RESULT (' | sed 's/^RESULT //'
