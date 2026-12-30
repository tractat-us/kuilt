plugins {
    id("kuilt.kmp-library")
    alias(libs.plugins.kotlinSerialization)
}

// Every `*ConcurrencyTest` in this module is a real-threaded probe (the name is the
// contract — deliberately NOT an enumeration, which is what went stale as probes were
// added). They run on real threads (not
// virtual time), so their background pump coroutines get starved of CPU when the
// machine is saturated by sibling test JVMs. On an idle box they finish in ~0.45s;
// under CI's full parallel `./gradlew build` (load ~40) their unbounded awaits can
// take tens of seconds and blow the per-Test task budget → the task is killed and
// writes no XML (the #1135 hang). So they are EXCLUDED from the normal test run and
// only run when -Pconcurrency.stress.tests=true is passed — a dedicated CI job runs
// them on their own runner with no co-scheduled test JVMs (see ci.yml). Mirrors the
// -Pmdns.multicast.tests precedent in kuilt-mdns/build.gradle.kts. See #1158.
val runConcurrencyStress = providers.gradleProperty("concurrency.stress.tests").orNull == "true"
tasks.withType<Test>().configureEach {
    // Apply the exclusion only when the flag is OFF. With the flag ON the exclusion
    // is absent, so a command-line `--tests "*ConcurrencyTest"` include filter runs
    // them (a build-defined exclude would otherwise win over the include and match
    // nothing).
    if (!runConcurrencyStress) {
        filter { excludeTestsMatching("*ConcurrencyTest") }
    } else {
        // The probe harness installs DebugProbes to dump *coroutine* stacks on a hang (#1784), which
        // attaches a java agent at runtime. JDK 21+ warns on stderr when that happens (JEP 451), and
        // stderr cleanliness is itself evidence on these hangs — an uncaught-exception flood in
        // `system-err` is how #1787's defect was found. Pre-approving the attach keeps that channel
        // meaningful. Scoped to the stress runs, so the normal build's test JVMs are untouched.
        jvmArgs("-XX:+EnableDynamicAgentLoading")
    }
}

// Installing DebugProbes loads JNA (a coroutines-debug dependency), and JNA's `System.load` is a
// restricted method: from JDK 24 the JVM prints a native-access warning on stderr the first time it
// is called (#2842). Same argument as the agent flag above — stderr cleanliness is itself evidence —
// but NOT scoped to the stress runs, because `CompositePumpCensusTest` installs DebugProbes in the
// normal run too. `ALL-UNNAMED` because JNA sits on the test classpath, not the module path.
tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

// `*AppLoadTest` keeps every core busy for some seconds (#4978), so it is left out of every test task unless
// `-Papple.load.tests=true`. The nightly passes that on macosArm64, in a step of its own once the other tests are through.
// On `AbstractTestTask`, since a native test task is no `Test`. What is left out has no row in the results
// (`forbidRuntimeSelfSkippingProbe`).
val runAppleLoad = providers.gradleProperty("apple.load.tests").orNull == "true"
tasks.withType<AbstractTestTask>().configureEach {
    if (!runAppleLoad) filter.excludeTestsMatching("*AppLoadTest")
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.atomicfu)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.core)
        }
        commonTest.dependencies {
            implementation(project(":kuilt-test"))
            // The WireCodecConformanceSuite TCK. `:kuilt-conformance` api's THIS module in its main
            // source set, so a commonTest dependency here is not a cycle: Gradle sees
            // :kuilt-core main -> :kuilt-conformance main -> :kuilt-core test. Same shape as
            // :kuilt-store's DurableStore TCK.
            implementation(project(":kuilt-conformance"))
            implementation(libs.kotlinx.coroutines.test)
            // `BoundedCbor` wraps whatever CBOR format it is given, so only its tests and sample need a real one.
            implementation(libs.kotlinx.serialization.cbor)
        }
        // JVM-only, test-only. `DebugProbes` is what lets the concurrency-probe harness dump
        // *coroutine* stacks on a hang; a thread dump shows only threads, and a suspended coroutine
        // has none — the gap that made #1784 cost four investigation cycles. Confined to jvmTest so
        // no other target, and nothing published, sees it.
        jvmTest.dependencies {
            implementation(libs.kotlinx.coroutines.debug)
            // PeerWriterLincheckTest: Lincheck runs a mesh's writer through its interleavings (#4572).
            implementation(libs.lincheck)
        }
    }
}

// ── PeerWriterLincheckTest runs in a task of its own, with no Kover agent (#4572) ──────────────
//
// `:kuilt-heddle-coroutines` does the same for the same reason: under the agent that `jvmTest`
// attaches, Lincheck takes loops over instrumented classes for a livelock. A `Test` task registered
// here gets no agent. `check` runs it, so CI's `build` does too. Its results directory holds one
// class, so `verifyTestResultParity` lists it as a single-suite run.
val peerWriterLincheckClass = "us.tractat.kuilt.core.fabric.PeerWriterLincheckTest"
val jvmTestTask = tasks.named<Test>("jvmTest") {
    filter.excludeTestsMatching(peerWriterLincheckClass)
}
val peerWriterLincheck = tasks.register<Test>("peerWriterLincheck") {
    description = "Runs a mesh's writer against the swap of its link under Lincheck, without the Kover agent (#4572)."
    group = "verification"
    testClassesDirs = jvmTestTask.get().testClassesDirs
    classpath = jvmTestTask.get().classpath
    filter.includeTestsMatching(peerWriterLincheckClass)
}
tasks.named("check") { dependsOn(peerWriterLincheck) }
