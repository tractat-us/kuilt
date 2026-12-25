plugins {
    id("kuilt.kmp-library")
    alias(libs.plugins.kotlinSerialization)
}

// Every `*ConcurrencyTest` in this module is a real-threaded probe (the name is the contract, not an
// enumeration — the same convention as `:kuilt-core` and `:kuilt-cluster`). They run on real threads
// rather than virtual time, so a box saturated by sibling test JVMs can delay them past any budget
// and red them for a reason unrelated to the code under test (#1135 / #1158). So they are EXCLUDED
// from the normal run and only execute under -Pconcurrency.stress.tests=true, in the
// `concurrency-probes` CI job, on a runner with no co-scheduled test JVMs.
//
// The cost, stated rather than discovered later: that job is deliberately NON-BLOCKING and is not
// aggregated into `ci-required`, so the merge gate does NOT pin `SeamRoom`'s guard that removes an
// admission and its roster entries in one critical section (`AdmissionRosterConcurrencyTest`).
// Nothing cheaper is available — a single-threaded test cannot distinguish the guarded removal from
// the unguarded one it replaced, because the unguarded code had no suspension point between the
// map removal and the roster write: a re-admission can only land between them when a second thread
// runs there, which is precisely what a test dispatcher never does.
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
        // A probe drives thousands of iterations through INFO/DEBUG production logging, and captured
        // stdout lands in the results XML: `ProvenRestoreConcurrencyTest` wrote 1.37 GB of it (#3686).
        // The console gets WARN and above; the rest goes to the last ~40 MB of a rolling file outside
        // `test-results/`. The config file's header says why, and where the log ends up.
        val stressLogDir = layout.buildDirectory.dir("reports/tests/concurrency-stress-logs/$name").get().asFile
        val stressLogConfig = rootProject.file("gradle/concurrency-stress-logback.xml")
        // An input, so an edit to it re-runs the probes instead of reading as UP-TO-DATE.
        inputs.file(stressLogConfig).withPathSensitivity(PathSensitivity.NONE)
        systemProperty("logback.configurationFile", stressLogConfig.path)
        systemProperty("kuilt.stress.logDir", stressLogDir.path)
        // The rolling appender always appends, so a previous run's tail would otherwise lead this one's.
        doFirst { stressLogDir.deleteRecursively() }
    }
}

kotlin {
    // The module that declares @SessionInternalApi is the one place it is not a warning sign.
    compilerOptions {
        optIn.add("us.tractat.kuilt.session.SessionInternalApi")
        // The admit exchange signs and checks the identity module's protocol-only statements
        // (`Challenge`, `AdmissionProof`) in the room's own `KeyScheme` (#3211).
        optIn.add("us.tractat.kuilt.identity.IdentityInternalApi")
    }
    sourceSets {
        commonMain.dependencies {
            api(project(":kuilt-core"))
            // `api`: `:kuilt-identity` types are in this module's public surface — `AdmissionRequest.key`
            // is a `DidKey`, `HostAdmission.revocations` a `RevocationList`, and `DeviceKeyStore` sits in
            // `SeamRoomFactory`'s public constructor — so a consumer writing an `AdmissionPolicy` or
            // building a factory needs them on its compile classpath (#3208).
            api(project(":kuilt-identity"))
            // `api`: `RoomReplicator` returns a `Quilter` and takes its `QuilterConfig` and its
            // `MonotonicMillis` clock (#3623), so a consumer calling it must name those types.
            api(project(":kuilt-quilter"))
            // `api`: `LoomRoomHost`, `SeamRoomFactory` and `SeamHostRoomFactory` take a `HeartbeatConfig`.
            api(project(":kuilt-liveness"))
            // `api`: `RoomReplicator` takes a `Quilted`, and `MemberMetadata.set` a `ReplicaId`.
            api(project(":kuilt-crdt"))
            implementation(libs.kotlin.logging)
            implementation(libs.kotlinx.atomicfu)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.core)
            implementation(libs.kotlinx.serialization.cbor)
            // The platform CSPRNG behind each Hello's joiner nonce, a challenge's host nonce and a
            // seat's membership id (#3210, #3215) — the same source `:kuilt-otel-tap` mints its join
            // codes from.
            implementation(libs.kotlincrypto.random.crypto.rand)
        }
        commonTest.dependencies {
            implementation(project(":kuilt-test"))
            // `fakeKeyStore(n)`: rooms in tests sign and check with a scheme that never waits on
            // WebCrypto, so wasmJs room tests stay on virtual time (#3280).
            implementation(project(":kuilt-identity-test"))
            // The WireCodecConformanceSuite TCK, for the Hello's fixed-width joiner nonce (#3210).
            // `:kuilt-conformance` api's THIS module in its main source set, so the edge is
            // :kuilt-session main -> :kuilt-conformance main -> :kuilt-session test, with no cycle:
            // the same shape as `:kuilt-core`'s test dependency on it.
            implementation(project(":kuilt-conformance"))
            // `starOverlay`: a room's goodbye over an overlay that queues its sends (#4368). No cycle:
            // `:kuilt-gossip` depends on `:kuilt-core` and `:kuilt-liveness` alone.
            implementation(project(":kuilt-gossip"))
            implementation(project(":kuilt-crdt"))
            implementation(project(":kuilt-quilter"))
            implementation(libs.kotlinx.coroutines.test)
            // SHA-256 for a fake passkey's assertion, which hashes the rpId and the client data as a
            // real authenticator does (#4291). Plain Kotlin on every target, so no WebCrypto wait.
            implementation(libs.kotlincrypto.hash.sha2)
        }
        // SLF4J backend for kotlin-logging on the JVM + Android unit-test variants.
        // SeamReplicator (consumed here via RoomReplicator / Room.channel) initialises a
        // file-level kotlin-logging logger; without a backend, SeamReplicatorKt class-init
        // throws NoClassDefFoundError: org/slf4j/LoggerFactory and poisons every test that
        // merely constructs a replicator. Mirrors :kuilt-crdt (raft issue #222).
        jvmTest.dependencies {
            // Compile scope, not runtimeOnly: `RoomKeyMismatchRedactionTest` reads what the room
            // actually logged through a Logback `ListAppender` (#4122).
            implementation(libs.logback)
            // `DebugProbes`, which `runConcurrencyStress` installs to dump *coroutine* stacks on a
            // hang (#1784) — a thread dump shows only threads, and a suspended coroutine has none.
            implementation(libs.kotlinx.coroutines.debug)
        }
        androidUnitTest.dependencies {
            runtimeOnly(libs.logback)
        }
    }
}
