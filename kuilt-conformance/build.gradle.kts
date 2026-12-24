plugins {
    id("kuilt.kmp-library")
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.kover)
}

// Every `*ConcurrencyTest` in this module is a real-threaded probe (the name is the contract,
// mirroring :kuilt-core and :kuilt-nw — deliberately not an enumeration, which is what went stale
// there as probes were added). They race dedicated OS threads rather than coroutines, so sibling
// test JVMs saturating the box starve them; they are EXCLUDED from the normal test run and only run
// under -Pconcurrency.stress.tests=true, on a dedicated CI runner with no co-scheduled test forks
// (the `concurrency-probes` job in ci.yml). See #1158.
val runConcurrencyStress = providers.gradleProperty("concurrency.stress.tests").orNull == "true"
tasks.withType<Test>().configureEach {
    // Apply the exclusion only when its flag is OFF. With the flag ON the exclusion is absent, so a
    // command-line `--tests "*ConcurrencyTest"` include filter runs them (a build-defined exclude
    // would otherwise win over the include and match nothing).
    if (!runConcurrencyStress) {
        filter { excludeTestsMatching("*ConcurrencyTest") }
    } else {
        // The probe harness installs DebugProbes to dump *coroutine* stacks on a hang (#1784),
        // attaching a java agent at runtime; JDK 21+ warns on stderr when that happens (JEP 451),
        // and stderr cleanliness is itself evidence on these hangs. Scoped to the stress runs.
        jvmArgs("-XX:+EnableDynamicAgentLoading")
        // Installing DebugProbes also loads JNA (a coroutines-debug dependency), whose `System.load`
        // is a restricted method: JDK 24+ prints a native-access warning on stderr for it (#2842).
        // Same argument, same scope — the normal run loads no native code.
        jvmArgs("--enable-native-access=ALL-UNNAMED")
    }
}

// Shareable transport-contract conformance harness. Unlike a normal module's
// commonTest (which sibling modules cannot see), this lives in commonMain so
// every fabric adapter can subclass SeamConformanceSuite from its own test
// source set. It therefore exposes kotlin-test / coroutines-test as `api`.
kotlin {
    // DeviceKeyStoreConformanceSuite checks that a store's key signs for its name with the raw
    // DeviceKey.sign, which is @IdentityInternalApi (#3600).
    compilerOptions { optIn.add("us.tractat.kuilt.identity.IdentityInternalApi") }
    sourceSets {
        commonMain.dependencies {
            api(project(":kuilt-core"))
            api(project(":kuilt-liveness"))
            api(project(":kuilt-session"))
            api(project(":kuilt-raft"))
            api(project(":kuilt-crdt"))
            api(project(":kuilt-store"))
            // DeviceKeyStoreConformanceSuite: every device-key store, in :kuilt-identity or a
            // consumer's, subclasses it. :kuilt-identity's own tests reach back here test-only.
            api(project(":kuilt-identity"))
            // RoomConformanceSuite's default harness builds its rooms on fake device keys, so the
            // suite stays on virtual time on wasmJs, where a real key waits on WebCrypto.
            implementation(project(":kuilt-identity-test"))
            api(project(":kuilt-test"))
            // The lattice-law TCK moved to :kuilt-crdt-test (#4132), and `QuiltedConformanceSuite`
            // with its bindings followed it (#4158). `api`, so a consumer that reached either
            // through this module still compiles: the suite kept its package,
            // `us.tractat.kuilt.conformance`, which this module and :kuilt-crdt-test now share.
            // It costs nothing in build time: :kuilt-crdt-test depends only on :kuilt-crdt, which
            // this module already exports. In-repo bindings depend on :kuilt-crdt-test directly,
            // so they do not inherit identity, session, raft and store on their test classpath.
            api(project(":kuilt-crdt-test"))
            // canonicalDigest hashes a value's canonical CBOR encoding. `implementation`, not
            // `api`: Cbor appears only inside its body, so no consumer of this module needs it on
            // their compile classpath (KSerializer itself comes from serialization-core, already
            // api-transitive via :kuilt-crdt).
            implementation(libs.kotlinx.serialization.cbor)
            // This module intentionally ships a kotlin-test-based suite in MAIN
            // (not commonTest) so other modules' tests can subclass it. That means
            // each platform's main compilation needs the kotlin.test framework
            // backing that is normally auto-wired only for test source sets.
            api(kotlin("test"))
            api(libs.kotlinx.coroutines.test)
            implementation(libs.kotlinx.coroutines.core)
            // DelayedWovenSeam's close-once latch (#2328). `implementation`: the atomic is private,
            // so no consumer of this module sees it.
            implementation(libs.kotlinx.atomicfu)
            // PersonaKeyStoreConformanceSuite checks each `prev` against SHA-256 of the layout before
            // it, computed here rather than through the store's own (internal) hash.
            implementation(libs.kotlincrypto.hash.sha2)
        }
        // JVM & Android resolve kotlin.test.Test via a JUnit typealias — supply it.
        jvmMain.dependencies { api(kotlin("test-junit")) }
        androidMain.dependencies { api(kotlin("test-junit")) }
        // SLF4J backend for kotlin-logging on the JVM + Android unit-test variants.
        // RoomConformanceSuite constructs SeamRoom, which (via HeartbeatPartitionDetector
        // and its own file-level logger) initialises kotlin-logging. kuilt-session /
        // kuilt-liveness declare kotlin-logging as `implementation` (non-transitive), so
        // slf4j-api never reaches this module's test runtime classpath; the first logger
        // call on the room-startup path then throws NoClassDefFoundError:
        // org/slf4j/LoggerFactory and poisons every conformance test. logback brings the
        // slf4j-api + a backend. Mirrors :kuilt-session (raft issue #222).
        jvmTest.dependencies {
            runtimeOnly(libs.logback)
        }
        androidUnitTest.dependencies {
            runtimeOnly(libs.logback)
        }
    }
}

// koverVerify is NOT bound to the check lifecycle — coverage verification is
// opt-in via: ./gradlew koverVerify koverHtmlReport
// onCheck = false keeps the threshold rules available for explicit invocation
// without paying the kover instrumentation cost on every CI build.
kover {
    reports {
        total {
            verify {
                onCheck = false
                rule("Minimum 70% line coverage") {
                    // Initial threshold: softer than :kuilt-crdt because commonMain here is
                    // a test-harness library exercised by consumer modules' test runs, not its own.
                    // Initial threshold: set from first measurement — raise via follow-up issues.
                    minBound(70)
                }
            }
        }
    }
}
