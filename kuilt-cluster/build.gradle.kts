plugins {
    id("kuilt.kmp-library")
    alias(libs.plugins.kotlinSerialization)
}

// Forward -Pcluster.realsocket.tests=true to the JVM test process so that the real-socket voter-mesh
// tests can read it via System.getProperty() and self-skip otherwise. Every one of them asserts
// downstream of a live loopback WebSocket upgrade, which a saturated box can lose — so they are an
// opt-in smoke, never the gate: ci-required covers them with the deterministic, virtual-time
// VoterMeshReconnectionTest and VoterMeshFormationTimeoutTest. Mirrors the mdns multicast opt-in.
tasks.withType<Test>().configureEach {
    val flag = providers.gradleProperty("cluster.realsocket.tests").orNull
    if (flag != null) systemProperty("cluster.realsocket.tests", flag)
    // Those tests start a Netty server per voter, and Netty's native-library loader calls
    // `System.loadLibrary`, a restricted method: JDK 24+ prints a native-access warning on stderr
    // for it (#2842). Stderr cleanliness is evidence when a real-socket run hangs or reds, so
    // pre-approve the load. Scoped to that lane — the normal run loads no native code.
    if (flag == "true") jvmArgs("--enable-native-access=ALL-UNNAMED")
}

// Every `*ConcurrencyTest` in this module is a real-threaded probe (the name is the contract, not an
// enumeration — the same convention as `:kuilt-core`, `:kuilt-nearby` and `:kuilt-nw`). They run on real threads rather than virtual time, so their coroutines depend on the
// OS scheduling a `Dispatchers.Default` worker; a box saturated by sibling test JVMs can delay that
// far past any budget the probe sets, and the probe then reds — or is killed and writes no XML — for
// a reason that has nothing to do with the code under test (#1135 / #1158). So they are EXCLUDED
// from the normal run and only execute under -Pconcurrency.stress.tests=true, on a runner with no
// co-scheduled test JVMs.
//
// The cost, stated rather than discovered later: that job is deliberately NON-BLOCKING and is not
// aggregated into `ci-required`, so the merge gate does NOT pin `ManagedSeam`'s roster guard.
// Nothing cheaper is available — a single-threaded test cannot distinguish a guarded roster publish
// from an unguarded one, because an unguarded one is *correct* when nothing runs between the read
// and the write, which is precisely what a test dispatcher guarantees. The deterministic
// obligations (`close()` collapses, every emission carries `selfId`) stay pinned by
// `ManagedSeamRosterTest` in the normal run.
val runConcurrencyStress = providers.gradleProperty("concurrency.stress.tests").orNull == "true"
tasks.withType<Test>().configureEach {
    // Apply the exclusion only when the flag is OFF. With the flag ON the exclusion is absent, so a
    // command-line `--tests "*ConcurrencyTest"` include filter runs them (a build-defined exclude
    // would otherwise win over the include and match nothing — the CI job would be green by vacuity).
    if (!runConcurrencyStress) {
        filter { excludeTestsMatching("*ConcurrencyTest") }
    } else {
        // The probe harness installs DebugProbes to dump *coroutine* stacks on a hang (#1784), which
        // attaches a java agent at runtime. JDK 21+ warns on stderr when that happens (JEP 451), and
        // stderr cleanliness is itself evidence on these hangs. Scoped to the stress runs.
        jvmArgs("-XX:+EnableDynamicAgentLoading")
        // Installing DebugProbes also loads JNA (a coroutines-debug dependency), whose `System.load`
        // is a restricted method: JDK 24+ prints a native-access warning on stderr for it (#2842).
        // Same argument, same scope.
        jvmArgs("--enable-native-access=ALL-UNNAMED")
    }
}

// kuilt-conformance ships kotlin-test-junit in commonMain; resolve the
// kotlin-test-framework-impl capability conflict to the JUnit4 variant so
// kuilt-conformance and the default kotlin-test wiring don't clash.
configurations.configureEach {
    resolutionStrategy.capabilitiesResolution.withCapability(
        "org.jetbrains.kotlin:kotlin-test-framework-impl",
    ) {
        candidates.firstOrNull { (it.id as? ModuleComponentIdentifier)?.module == "kotlin-test-junit" }
            ?.let { select(it) }
    }
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(project(":kuilt-core"))
            api(project(":kuilt-raft"))
            api(project(":kuilt-session"))
            // The attachment directory: a replicated LWWMap (crdt) driven by a
            // Quilter (quilter) over the inter-server seam, feeding a TwoTier
            // topology policy (gossip). These types appear in AttachmentDirectory's
            // public surface, so they are api, not implementation.
            api(project(":kuilt-crdt"))
            api(project(":kuilt-quilter"))
            api(project(":kuilt-gossip"))
            implementation(libs.kotlinx.atomicfu)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.cbor)
            // RoutedUnicastRouter logs best-effort cross-core drops at debug (KMP-safe;
            // same kotlin-logging used across other commonMain modules e.g. :kuilt-gossip).
            implementation(libs.kotlin.logging)
        }

        // jvmAndAndroidMain: ServerCluster uses KtorRoomHost which is JVM/Android-only.
        // Mirrors the pattern in :kuilt-websocket. Adding a manual intermediate disables
        // the plugin's hierarchy auto-wiring — no ios/macos/wasm intermediates are needed
        // here since cluster has no platform-specific deps on those targets.
        val jvmAndAndroidMain by creating {
            dependsOn(commonMain.get())
            dependencies {
                api(project(":kuilt-websocket"))
                implementation(libs.kotlin.logging)
                // Dial peer voters to form the inter-server WebSocket mesh (voterMeshOverWebSockets).
                implementation(libs.ktor.client.core)
                implementation(libs.ktor.client.websockets)
            }
        }
        jvmMain.get().dependsOn(jvmAndAndroidMain)
        androidMain.get().dependsOn(jvmAndAndroidMain)

        commonTest.dependencies {
            // SingleSeamConformanceSuite, for ManagedSeam.
            implementation(project(":kuilt-conformance"))
            implementation(project(":kuilt-raft-test"))
            implementation(project(":kuilt-test"))
            // Fake device keys for the rooms these tests build: no WebCrypto wait on wasmJs.
            implementation(project(":kuilt-identity-test"))
            implementation(libs.kotlinx.coroutines.test)
        }
        jvmTest.dependencies {
            // FakeRoom, for the jvmAndAndroidMain-only ServerCluster admit path (#2292). A shipped
            // double rather than a local one: a hand-rolled Room in this module would be a second,
            // divergent implementation of the same contract.
            implementation(project(":kuilt-session-test"))
            // implementation (not runtimeOnly) so RoutedRaftTransportMisWiredRelayTest can attach a
            // logback ListAppender at compile time to assert the one-time mis-wired-relay WARN.
            implementation(libs.logback)
            // Real-socket voter-mesh reconnection test: a Netty embedded server per voter + a CIO
            // client dialing across a severable loopback proxy (half-open injection). CIO honours the
            // Ktor client pingInterval (OkHttp does not), so half-open detection actually fires.
            implementation(libs.ktor.serverNetty)
            implementation(libs.ktor.serverWebsockets)
            implementation(libs.ktor.client.cio)
            // `DebugProbes`, which `runConcurrencyStress` installs to dump *coroutine* stacks on a
            // hang (#1784) — a thread dump shows only threads, and a suspended coroutine has none.
            implementation(libs.kotlinx.coroutines.debug)
        }
        androidUnitTest.dependencies {
            runtimeOnly(libs.logback)
        }
    }
}

// ── Harness-discipline guard (mirrors :kuilt-raft) ─────────────────────────
// Consensus tests run real RaftNodes under a test dispatcher: a non-converging
// cluster keeps virtual time advancing forever. Two rules prevent unbounded hangs:
//   1. Every runTest(...) must carry an explicit timeout = .
//   2. Cluster-state awaits must use the sim's bounded helpers — not raw .first/.filter.
val verifyRaftHarnessDiscipline by tasks.registering {
    group = "verification"
    description = "Fail if cluster tests use unbounded runTest/awaits."
    val testDir = layout.projectDirectory.dir("src")
    inputs.dir(testDir)
    doLast {
        val violations = mutableListOf<String>()
        testDir.asFile.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.path.contains("Test") }
            .forEach { file ->
                file.readLines().forEachIndexed { i, raw ->
                    val line = raw.substringBefore("//")
                    val loc = "${file.name}:${i + 1}"
                    val callsRunTest = Regex("""(^|[^A-Za-z])runTest\(""").containsMatchIn(line)
                    if (callsRunTest && !line.contains("timeout")) {
                        violations += "$loc: runTest(...) without an explicit `timeout =` — pass timeout=."
                    }
                    if (Regex("""\b(commitIndex|role)\.(first|filter)\b""").containsMatchIn(line)) {
                        violations += "$loc: raw commitIndex/role .first/.filter await — use sim bounded helpers."
                    }
                }
            }
        if (violations.isNotEmpty()) {
            throw GradleException(
                "Raft harness discipline violated:\n" +
                    violations.joinToString("\n") { "  - $it" },
            )
        }
    }
}

tasks.named("check") { dependsOn(verifyRaftHarnessDiscipline) }
