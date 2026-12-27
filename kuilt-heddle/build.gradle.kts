plugins {
    id("kuilt.kmp-library")
    alias(libs.plugins.kotlinSerialization)
}

// Every `*ConcurrencyTest` in this module is a real-threaded probe (the name is the contract, as in
// `:kuilt-core`). A box saturated by sibling test JVMs delays its coroutines far past anything useful,
// so it is EXCLUDED from the normal run and executes only under -Pconcurrency.stress.tests=true, on
// the isolated runner of the deliberately non-blocking `concurrency-probes` job. So `ci-required` does
// not pin `HeddleControlPlane.submit`'s atomic check-and-register: a test dispatcher cannot reach that
// window at all. The deterministic halt behaviour stays pinned by `HeddleControlLogFailClosedTest`.
val runConcurrencyStress = providers.gradleProperty("concurrency.stress.tests").orNull == "true"
tasks.withType<Test>().configureEach {
    // The exclusion applies only when the flag is OFF: a build-defined exclude would otherwise win over
    // a command-line `--tests "*ConcurrencyTest"` include and match nothing.
    if (!runConcurrencyStress) {
        filter { excludeTestsMatching("*ConcurrencyTest") }
    } else {
        // The probe harness installs DebugProbes, which attaches an agent and loads JNA; both warn on
        // stderr on current JDKs unless pre-approved, and stderr cleanliness is evidence on a hang.
        jvmArgs("-XX:+EnableDynamicAgentLoading", "--enable-native-access=ALL-UNNAMED")
    }
}

kotlin {
    // The control plane reads ledger state no consumer should (the relocation fence's finals and
    // the edge projections behind them). Those declarations live in :kuilt-heddle-core behind
    // @HeddleInternalApi, because `internal` cannot cross the module boundary.
    // It also asks its ledger's Quilter whether a waiter is running on one of the replicator's
    // writes (#3820), which :kuilt-quilter gates behind @QuilterInternalApi for the same reason.
    compilerOptions {
        optIn.add("us.tractat.kuilt.core.CoreInternalApi")
        optIn.add("us.tractat.kuilt.heddle.HeddleInternalApi")
        optIn.add("us.tractat.kuilt.quilter.QuilterInternalApi")
    }
    sourceSets {
        commonMain.dependencies {
            api(project(":kuilt-heddle-core"))
            api(project(":kuilt-crdt"))
            api(project(":kuilt-core"))
            api(project(":kuilt-raft"))
            // MonotonicMillis (heddleStatic's and heddleGoverned's `replicationClock`) and QuilterConfig
            // (HeddleConfig.quilter) are on the public surface, so kuilt-quilter is an api dep.
            api(project(":kuilt-quilter"))
            implementation(project(":kuilt-math"))
            // `api`: HeddleConfig.heartbeat is a HeartbeatConfig, and HeddleNode.partitionEvents a
            // Flow<PartitionEvent>.
            api(project(":kuilt-liveness"))
            implementation(libs.kotlinx.serialization.core)
            implementation(libs.kotlinx.serialization.cbor)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.atomicfu)
            implementation(libs.kotlin.logging)
        }
        commonTest.dependencies {
            implementation(project(":kuilt-test"))
            implementation(project(":kuilt-raft-test"))
            // No :kuilt-conformance (#4132): nothing here uses it since the ledger moved to
            // :kuilt-heddle-core, and it put identity, session and store on this test classpath,
            // so a change to any of them re-ran every heddle test.
            implementation(libs.kotlinx.serialization.json)
        }
        jvmTest.dependencies {
            runtimeOnly(libs.logback)
        }
        androidUnitTest.dependencies {
            runtimeOnly(libs.logback)
        }
    }
}
