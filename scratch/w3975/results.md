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

## B. JVM acquire+complete, pass 1: one point after another right after its build, ns/cycle, JDK 25.0.2-tem, 1-min load 6.2 / 8.4 / 9.5 / 10.6 / 13.5 at P0..P4. All five kexes built 2026-12-07 00:05-00:09 ET.
### 4571b2d28c
```
W3975 flat3 cycles=5000 repeats=15 ns/cycle median=7245 p25=7172 p75=7277 min=7078 max=7618
W3975 flat5 cycles=5000 repeats=15 ns/cycle median=9510 p25=9466 p75=9522 min=9303 max=9780
W3975 flat8 cycles=5000 repeats=15 ns/cycle median=13211 p25=13086 p75=13302 min=12954 max=13486
W3975 nested2x4 cycles=5000 repeats=15 ns/cycle median=15958 p25=15893 p75=16003 min=15845 max=16186
```
### 32b903cf5f
```
W3975 flat3 cycles=5000 repeats=15 ns/cycle median=7303 p25=7205 p75=7325 min=7107 max=7576
W3975 flat5 cycles=5000 repeats=15 ns/cycle median=9611 p25=9487 p75=9674 min=9400 max=9921
W3975 flat8 cycles=5000 repeats=15 ns/cycle median=13420 p25=13282 p75=13485 min=13135 max=13631
W3975 nested2x4 cycles=5000 repeats=15 ns/cycle median=16642 p25=16516 p75=16657 min=16273 max=21332
```
### 7c9baf8546
```
W3975 flat3 cycles=5000 repeats=15 ns/cycle median=7192 p25=7121 p75=7279 min=7075 max=7328
W3975 flat5 cycles=5000 repeats=15 ns/cycle median=9451 p25=9350 p75=9501 min=9301 max=9658
W3975 flat8 cycles=5000 repeats=15 ns/cycle median=13445 p25=13335 p75=13470 min=13298 max=13866
W3975 nested2x4 cycles=5000 repeats=15 ns/cycle median=16227 p25=16141 p75=16261 min=16046 max=16968
```
### f4fd0392ad
```
W3975 flat3 cycles=5000 repeats=15 ns/cycle median=9399 p25=9345 p75=9451 min=9202 max=9790
W3975 flat5 cycles=5000 repeats=15 ns/cycle median=12419 p25=11744 p75=13833 min=11385 max=16746
W3975 flat8 cycles=5000 repeats=15 ns/cycle median=14955 p25=14742 p75=15019 min=14711 max=16410
W3975 nested2x4 cycles=5000 repeats=15 ns/cycle median=21429 p25=21344 p75=21631 min=21142 max=23891
```
### a65270b308
```
W3975 flat3 cycles=5000 repeats=15 ns/cycle median=9153 p25=9100 p75=9258 min=8953 max=9416
W3975 flat5 cycles=5000 repeats=15 ns/cycle median=11260 p25=11161 p75=11319 min=11044 max=11465
W3975 flat8 cycles=5000 repeats=15 ns/cycle median=14364 p25=14304 p75=14426 min=14236 max=14641
W3975 nested2x4 cycles=5000 repeats=15 ns/cycle median=20503 p25=20345 p75=20682 min=20277 max=20718
```

## A. Round 1 (00:10-00:21 ET, all five kexes concurrent per class; raw rows in rounds.tsv)
User CPU s, P0 / P1 / P2 / P3 / P4:
- LocalHeddleOverflowPropertyTest: 122.6 / 123.1 / 122.9 / 177.8 / 177.8  (load 10.0-10.8)
- WakeCreditSlotTest:              148.3 / 148.4 / 148.6 / 172.5 / 172.4  (load 10.8-8.0)
- LocalHeddleLongRunTest:          105.2 / 105.4 / 105.4 / 129.0 / 129.0  (load 8.0-10.9)
- BurstLagTest (control):           95.6 /  96.0 /  95.8 /  96.0 /  96.3  (load 10.9-10.1)  FLAT -> run valid
- W3975SmallTreeBench (whole run):  91.7 /  91.7 /  91.9 /  97.7 /  97.6
Step is entirely at P3 = f4fd0392ad (#3908): +45% / +16% / +23%. P1 (#3859) and P2 (#3864) are within 0.5% of P0. P4 (#3964) adds nothing.
Native small-tree bench (debug kexe, ns/cycle median): flat3 165k -> 185k (+12%), flat5 220k -> 231k (+5%), flat8 301k -> 294k (-2%), nested2x4 364k -> 409k (+13%); P0=P1=P2, P3=P4.

## B. JVM pass 2: reverse order P4 -> P0, 00:31-00:33 ET, 1-min load 5.1 -> 4.1; P3/P4 also ran the scan twin (readsIndex = false) in the same JVM, interleaved repeat by repeat
### 4571b2d28c
```
W3975SmallTreeBench[jvm]" tests="1" skipped="0" failures="0" errors="0" timestamp="2026-12-07T05:32:45.257Z" hostname="tractatus.local" time="6.614">
W3975SmallTreeBench" time="6.611"/>
W3975 flat3 cycles=5000 repeats=15 ns/cycle median=7250 p25=7139 p75=7275 min=7092 max=7447
W3975 flat5 cycles=5000 repeats=15 ns/cycle median=9413 p25=9347 p75=9451 min=9268 max=9718
W3975 flat8 cycles=5000 repeats=15 ns/cycle median=13214 p25=13158 p75=13231 min=13073 max=13334
W3975 nested2x4 cycles=5000 repeats=15 ns/cycle median=16042 p25=15968 p75=16081 min=15862 max=16268
```
### 32b903cf5f
```
W3975SmallTreeBench[jvm]" tests="1" skipped="0" failures="0" errors="0" timestamp="2026-12-07T05:32:34.699Z" hostname="tractatus.local" time="6.5">
W3975SmallTreeBench" time="6.497"/>
W3975 flat3 cycles=5000 repeats=15 ns/cycle median=7023 p25=6934 p75=7087 min=6885 max=7241
W3975 flat5 cycles=5000 repeats=15 ns/cycle median=9239 p25=9079 p75=9266 min=9039 max=9390
W3975 flat8 cycles=5000 repeats=15 ns/cycle median=12869 p25=12809 p75=12903 min=12721 max=13054
W3975 nested2x4 cycles=5000 repeats=15 ns/cycle median=15822 p25=15730 p75=15884 min=15637 max=16021
```
### 7c9baf8546
```
W3975SmallTreeBench[jvm]" tests="1" skipped="0" failures="0" errors="0" timestamp="2026-12-07T05:32:23.564Z" hostname="tractatus.local" time="6.499">
W3975SmallTreeBench" time="6.496"/>
W3975 flat3 cycles=5000 repeats=15 ns/cycle median=7089 p25=7003 p75=7149 min=6944 max=7406
W3975 flat5 cycles=5000 repeats=15 ns/cycle median=9245 p25=9152 p75=9262 min=9116 max=9439
W3975 flat8 cycles=5000 repeats=15 ns/cycle median=12793 p25=12721 p75=12873 min=12672 max=13070
W3975 nested2x4 cycles=5000 repeats=15 ns/cycle median=15860 p25=15744 p75=15948 min=15675 max=16087
```
### f4fd0392ad
```
W3975ScanTwinBench[jvm]" tests="1" skipped="0" failures="0" errors="0" timestamp="2026-12-07T05:31:58.860Z" hostname="tractatus.local" time="10.552">
W3975ScanTwinBench" time="10.55"/>
W3975twin flat3 indexed cycles=5000 repeats=15 ns/cycle median=8812 p25=8781 p75=8861 min=8759 max=8901
W3975twin flat3 scan cycles=5000 repeats=15 ns/cycle median=6873 p25=6845 p75=6896 min=6838 max=6958
W3975twin flat5 indexed cycles=5000 repeats=15 ns/cycle median=10831 p25=10765 p75=10918 min=10724 max=11065
W3975twin flat5 scan cycles=5000 repeats=15 ns/cycle median=8710 p25=8598 p75=8744 min=8538 max=8851
W3975twin flat8 indexed cycles=5000 repeats=15 ns/cycle median=13906 p25=13761 p75=14004 min=13649 max=14114
W3975twin flat8 scan cycles=5000 repeats=15 ns/cycle median=11925 p25=11897 p75=11981 min=11844 max=12122
W3975twin nested2x4 indexed cycles=5000 repeats=15 ns/cycle median=19938 p25=19800 p75=20005 min=19644 max=20314
W3975twin nested2x4 scan cycles=5000 repeats=15 ns/cycle median=14992 p25=14958 p75=15014 min=14862 max=15197
W3975SmallTreeBench[jvm]" tests="1" skipped="0" failures="0" errors="0" timestamp="2026-12-07T05:32:09.414Z" hostname="tractatus.local" time="7.339">
W3975SmallTreeBench" time="7.339"/>
W3975 flat3 cycles=5000 repeats=15 ns/cycle median=9123 p25=8964 p75=9199 min=8828 max=10750
W3975 flat5 cycles=5000 repeats=15 ns/cycle median=11026 p25=10829 p75=11120 min=10771 max=12332
W3975 flat8 cycles=5000 repeats=15 ns/cycle median=13892 p25=13800 p75=13941 min=13703 max=14065
W3975 nested2x4 cycles=5000 repeats=15 ns/cycle median=19976 p25=19827 p75=20150 min=19594 max=22167
```
### a65270b308
```
W3975ScanTwinBench[jvm]" tests="1" skipped="0" failures="0" errors="0" timestamp="2026-12-07T05:31:29.871Z" hostname="tractatus.local" time="10.83">
W3975ScanTwinBench" time="10.827"/>
W3975twin flat3 indexed cycles=5000 repeats=15 ns/cycle median=9016 p25=8965 p75=9037 min=8939 max=9084
W3975twin flat3 scan cycles=5000 repeats=15 ns/cycle median=6984 p25=6922 p75=7003 min=6863 max=7110
W3975twin flat5 indexed cycles=5000 repeats=15 ns/cycle median=11225 p25=11169 p75=11278 min=10977 max=11436
W3975twin flat5 scan cycles=5000 repeats=15 ns/cycle median=8890 p25=8777 p75=8993 min=8745 max=9073
W3975twin flat8 indexed cycles=5000 repeats=15 ns/cycle median=14408 p25=14228 p75=14521 min=14162 max=14684
W3975twin flat8 scan cycles=5000 repeats=15 ns/cycle median=12256 p25=12123 p75=12294 min=12058 max=12434
W3975twin nested2x4 indexed cycles=5000 repeats=15 ns/cycle median=20477 p25=20365 p75=20545 min=20280 max=20835
W3975twin nested2x4 scan cycles=5000 repeats=15 ns/cycle median=15225 p25=15174 p75=15281 min=15114 max=15455
W3975SmallTreeBench[jvm]" tests="1" skipped="0" failures="0" errors="0" timestamp="2026-12-07T05:31:40.703Z" hostname="tractatus.local" time="7.201">
W3975SmallTreeBench" time="7.201"/>
W3975 flat3 cycles=5000 repeats=15 ns/cycle median=9152 p25=9002 p75=9172 min=8920 max=9292
W3975 flat5 cycles=5000 repeats=15 ns/cycle median=11187 p25=11070 p75=11217 min=10985 max=11240
W3975 flat8 cycles=5000 repeats=15 ns/cycle median=14311 p25=14231 p75=14400 min=14099 max=14476
W3975 nested2x4 cycles=5000 repeats=15 ns/cycle median=20450 p25=20401 p75=20524 min=20156 max=20913
```

## A. Round 2 (00:21-00:30 ET, order rotated, load 7.1 -> 5.6 -> 6.9 -> 6.2)
User CPU s, P0 / P1 / P2 / P3 / P4:
- Overflow:  122.4 / 122.5 / 122.9 / 171.4 / 171.5
- Wake:      135.9 / 135.7 / 136.2 / 156.2 / 156.3
- LongRun:    94.8 /  94.9 /  95.1 / 118.6 / 118.8
- BurstLag:   96.2 /  96.0 /  96.0 /  96.2 /  96.3   FLAT -> valid
- Bench run:  91.7 /  91.8 /  91.9 /  97.9 /  97.7
Replicates round 1. Third round skipped: within-round spread <=0.5%, step 15-45%.

## Native scan twin, P4 kexe with W3975ScanTwinBench, run alone 00:33-00:36 ET (load 4.9 -> 2.5)
indexed -> scan (readsIndex=false), median us/cycle: flat3 178 -> 151, flat5 221 -> 199, flat8 280 -> 268, nested2x4 390 -> 332.

## Verdict
#3908 (f4fd0392ad) carries the whole step; #3859 alone is free. Scan twin recovers P0 cost or better on every small tree,
JVM and native. Posted to #3975.
