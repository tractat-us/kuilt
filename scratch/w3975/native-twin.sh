#!/bin/zsh
# Build a P4 kexe with the scan-twin harness and run it (worktree already at a65270b308).
set -u
WT=/Users/keddie/tractatus/kuilt/.claude/worktrees/agent-a200a4623222b3718
SP=/private/tmp/claude-501/s/554681123607/scratchpad/w3975
cd $WT || exit 9
export JAVA_HOME=$HOME/.sdkman/candidates/java/25.0.2-tem
export PATH=$JAVA_HOME/bin:$PATH
d=kuilt-heddle-core/src/commonTest/kotlin/us/tractat/kuilt/heddle
cp $SP/W3975SmallTreeBench.kt $SP/W3975ScanTwinBench.kt $d/
timeout 900 ./gradlew :kuilt-heddle-core:linkDebugTestMacosArm64 --max-workers=6 --console=plain --no-watch-fs -q > $SP/build-twin.log 2>&1
rc=$?
rm -f $d/W3975SmallTreeBench.kt $d/W3975ScanTwinBench.kt
echo "link rc=$rc"
[ $rc -ne 0 ] && { tail -30 $SP/build-twin.log; exit $rc; }
cp kuilt-heddle-core/build/bin/macosArm64/debugTest/test.kexe $SP/a65270b308-twin.kexe
echo "load before: $(uptime)"
/usr/bin/time -l $SP/a65270b308-twin.kexe --ktest_filter='us.tractat.kuilt.heddle.W3975ScanTwinBench.*' > $SP/native-twin.out 2> $SP/native-twin.time
echo "run rc=$?"
grep 'W3975twin\|OK\|FAIL' $SP/native-twin.out
grep ' real ' $SP/native-twin.time
echo "load after: $(uptime)"
