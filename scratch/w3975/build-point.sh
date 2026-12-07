#!/bin/zsh
# Usage: build-point.sh <label>  (run from the worktree root, already switched to the point)
set -u
WT=/Users/keddie/tractatus/kuilt/.claude/worktrees/agent-a200a4623222b3718
SP=/private/tmp/claude-501/s/554681123607/scratchpad/w3975
label=$1
cd $WT || exit 9
export JAVA_HOME=$HOME/.sdkman/candidates/java/25.0.2-tem
export PATH=$JAVA_HOME/bin:$PATH
dest=kuilt-heddle-core/src/commonTest/kotlin/us/tractat/kuilt/heddle/W3975SmallTreeBench.kt
cp $SP/W3975SmallTreeBench.kt $dest
echo "load before link: $(uptime)"
timeout 900 ./gradlew :kuilt-heddle-core:linkDebugTestMacosArm64 --max-workers=6 --console=plain --no-watch-fs -q > $SP/build-$label.log 2>&1
rc=$?
echo "link rc=$rc"
if [ $rc -ne 0 ]; then tail -30 $SP/build-$label.log; rm -f $dest; exit $rc; fi
cp kuilt-heddle-core/build/bin/macosArm64/debugTest/test.kexe $SP/$label.kexe
echo "load before jvm bench: $(uptime)"
timeout 900 ./gradlew :kuilt-heddle-core:jvmTest --tests '*W3975SmallTreeBench*' --max-workers=6 --console=plain --no-watch-fs -q > $SP/jvm-$label.log 2>&1
rc=$?
echo "jvm rc=$rc"
grep -ho 'W3975 [^<]*' kuilt-heddle-core/build/test-results/jvmTest/TEST-us.tractat.kuilt.heddle.W3975SmallTreeBench.xml | tee $SP/jvm-$label.txt
echo "load after: $(uptime)"
rm -f $dest
exit $rc
