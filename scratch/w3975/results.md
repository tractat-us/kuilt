# #3975 bisect: raw results (worker w3975, branch w3975-bisect)

Points: P0 = 4571b2d28c (parent of 32b903cf5f), P1 = 32b903cf5f (#3859 index), P2 = 7c9baf8546 (#3864 permit lattice),
P3 = f4fd0392ad (#3908 indexed pick), P4 = a65270b308 (#3964 forgotten-edge guard).

Range verified: `git log --oneline df42adf5d4..2b6b802d3a -- kuilt-heddle-core kuilt-crdt kuilt-math` lists exactly these four
(2b6b802d3a is off main). The four measured test classes are unchanged across the range. No build-logic or version changes in
4571b2d28c..a65270b308 besides root guard tasks.

Harness: scratch/w3975/W3975SmallTreeBench.kt, copied into kuilt-heddle-core/src/commonTest/kotlin/us/tractat/kuilt/heddle/ at
each point (so it is in both jvmTest and the kexe), deleted before switching back.
Kexes: /private/tmp/claude-501/s/554681123607/scratchpad/w3975/<sha>.kexe (scratchpad; lost on reboot, rebuild per point if gone).

Per point:
    git switch --detach <sha>
    cp scratch-copy/W3975SmallTreeBench.kt kuilt-heddle-core/src/commonTest/kotlin/us/tractat/kuilt/heddle/
    timeout 900 ./gradlew :kuilt-heddle-core:linkDebugTestMacosArm64 --max-workers=6 --console=plain --no-watch-fs
    cp kuilt-heddle-core/build/bin/macosArm64/debugTest/test.kexe $SP/<sha>.kexe
    timeout 900 ./gradlew :kuilt-heddle-core:jvmTest --tests '*W3975SmallTreeBench*' --max-workers=6 --console=plain --no-watch-fs
    (ns/cycle lines from kuilt-heddle-core/build/test-results/jvmTest/TEST-us.tractat.kuilt.heddle.W3975SmallTreeBench.xml)

## Builds
