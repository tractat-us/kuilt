#!/bin/zsh
# Usage: jvm-point.sh <label> [twin]   (worktree already switched to the point)
set -u
WT=/Users/keddie/tractatus/kuilt/.claude/worktrees/agent-a200a4623222b3718
SP=/private/tmp/claude-501/s/554681123607/scratchpad/w3975
label=$1
twin=${2:-}
cd $WT || exit 9
export JAVA_HOME=$HOME/.sdkman/candidates/java/25.0.2-tem
export PATH=$JAVA_HOME/bin:$PATH
d=kuilt-heddle-core/src/commonTest/kotlin/us/tractat/kuilt/heddle
cp $SP/W3975SmallTreeBench.kt $d/
filter='*W3975SmallTreeBench*'
if [ -n "$twin" ]; then cp $SP/W3975ScanTwinBench.kt $d/; fi
rm -f kuilt-heddle-core/build/test-results/jvmTest/TEST-us.tractat.kuilt.heddle.W3975*.xml
echo "load before: $(uptime)"
if [ -n "$twin" ]; then
  timeout 900 ./gradlew :kuilt-heddle-core:jvmTest --rerun --tests '*W3975SmallTreeBench*' --tests '*W3975ScanTwinBench*' --max-workers=6 --console=plain --no-watch-fs -q > $SP/jvm2-$label.log 2>&1
else
  timeout 900 ./gradlew :kuilt-heddle-core:jvmTest --rerun --tests '*W3975SmallTreeBench*' --max-workers=6 --console=plain --no-watch-fs -q > $SP/jvm2-$label.log 2>&1
fi
rc=$?
echo "jvm rc=$rc"
if [ $rc -ne 0 ]; then tail -30 $SP/jvm2-$label.log; fi
grep -ho 'timestamp="[^"]*"' kuilt-heddle-core/build/test-results/jvmTest/TEST-us.tractat.kuilt.heddle.W3975*.xml
grep -ho 'W3975[^<]*' kuilt-heddle-core/build/test-results/jvmTest/TEST-us.tractat.kuilt.heddle.W3975*.xml | tee $SP/jvm-$label-p2.txt
echo "load after: $(uptime)"
rm -f $d/W3975SmallTreeBench.kt $d/W3975ScanTwinBench.kt
exit $rc
