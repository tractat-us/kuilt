#!/bin/zsh
# Usage: run-round.sh <round#>
# For each class (order rotated by round), run all five kexes CONCURRENTLY with that class's filter,
# so all five points see the same load. Records user/sys/real CPU per (round, class, point).
set -u
SP=/private/tmp/claude-501/s/554681123607/scratchpad/w3975
round=$1
points=(4571b2d28c 32b903cf5f 7c9baf8546 f4fd0392ad a65270b308)
classes=(LocalHeddleOverflowPropertyTest WakeCreditSlotTest LocalHeddleLongRunTest BurstLagTest W3975SmallTreeBench)
n=${#classes}
out=$SP/rounds.tsv
[ -f $out ] || echo "round\tclass\tpoint\tuser_s\tsys_s\treal_s\trc\tload1_start\tload1_end\tstarted" > $out
mkdir -p $SP/runs
for ((k = 0; k < n; k++)); do
  idx=$(( (k + round - 1) % n + 1 ))
  cls=${classes[$idx]}
  load0=$(sysctl -n vm.loadavg | awk '{print $2}')
  started=$(date '+%H:%M:%S')
  pids=()
  for p in $points; do
    /usr/bin/time -l $SP/$p.kexe --ktest_filter="us.tractat.kuilt.heddle.$cls.*" > $SP/runs/r$round-$cls-$p.out 2> $SP/runs/r$round-$cls-$p.time &
    pids+=($!)
  done
  i=1
  rcs=()
  for pid in $pids; do wait $pid; rcs+=($?); done
  load1=$(sysctl -n vm.loadavg | awk '{print $2}')
  for ((j = 1; j <= ${#points}; j++)); do
    p=${points[$j]}
    line=$(grep ' real ' $SP/runs/r$round-$cls-$p.time)
    real=$(echo $line | awk '{print $1}')
    user=$(echo $line | awk '{print $3}')
    sys=$(echo $line | awk '{print $5}')
    echo "$round\t$cls\t$p\t$user\t$sys\t$real\t${rcs[$j]}\t$load0\t$load1\t$started" >> $out
  done
  echo "round $round $cls done (load $load0 -> $load1)"
done
