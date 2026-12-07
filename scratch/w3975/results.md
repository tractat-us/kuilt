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
