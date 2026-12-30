plugins {
    id("kuilt.kmp-library")
    alias(libs.plugins.kotlinSerialization)
}

// `*AppLoadTest` keeps every core busy for some seconds (#4978), so it runs only under `-Papple.load.tests=true`. See `kuilt-core/build.gradle.kts`.
val runAppleLoad = providers.gradleProperty("apple.load.tests").orNull == "true"
tasks.withType<AbstractTestTask>().configureEach {
    if (!runAppleLoad) filter.excludeTestsMatching("*AppLoadTest")
}

kotlin {
    compilerOptions { optIn.add("us.tractat.kuilt.core.CoreInternalApi") }

    sourceSets {
        commonMain.dependencies {
            api(project(":kuilt-core"))
            // `api`, not `implementation`: DurableStoreRaftStorage.open(store) takes a DurableStore,
            // so a consumer wiring one up needs the type on its own compile classpath. :kuilt-store
            // depends on nothing but coroutines + atomicfu — both already here — so this adds no
            // transitive weight beyond three suspend methods over opaque bytes.
            api(project(":kuilt-store"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.atomicfu)
            implementation(libs.kotlinx.serialization.core)
            implementation(libs.kotlinx.serialization.cbor)
            implementation(libs.kotlin.logging)
        }
        commonTest.dependencies {
            implementation(project(":kuilt-test"))
            implementation(libs.kotlinx.coroutines.test)
        }
        jvmTest.dependencies {
            // Prints the module's log lines for whoever reads the test output. Without it they go to
            // SLF4J's no-op logger, and the tests run the same (#3765). On the compile classpath because
            // UndecodableFrameLogTest reads the lines through a ListAppender.
            implementation(libs.logback)
        }
        androidUnitTest.dependencies {
            // As in jvmTest, for testDebugUnitTest (release runs none, #4132).
            runtimeOnly(libs.logback)
        }
    }
}

// ── Harness-discipline guard (issue #192) ──────────────────────────────────
// Consensus tests run a real RaftNode under UnconfinedTestDispatcher: a non-converging
// cluster keeps virtual time advancing (heartbeat loop), so runTest never auto-idles and a
// hang is only caught by the (long) default timeout — surfacing as an opaque, state-less
// failure. Two rules make that architecturally impossible:
//
//   1. Every runTest(...) in a test source must carry an explicit `timeout =`, OR go through
//      the raftRunTest { } wrapper (UnconfinedTestDispatcher + tight 5s default).
//   2. Cluster-state awaits must use RaftSimulation's bounded, dump-on-timeout helpers —
//      raw commitIndex.first / commitIndex.filter / role.first in a test body can hang.
//
// Wired into `check`, so the existing `./gradlew build` (and thus the ci-required gate) runs it.
val verifyRaftHarnessDiscipline by tasks.registering {
    group = "verification"
    description = "Fail if raft tests use unbounded runTest/awaits (issue #192)."
    val testDir = layout.projectDirectory.dir("src")
    inputs.dir(testDir)
    doLast {
        val violations = mutableListOf<String>()
        val sanctionedHelpers = setOf("RaftSimulation.kt", "RaftTestFixtures.kt")
        testDir.asFile.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.path.contains("Test") }
            .forEach { file ->
                file.readLines().forEachIndexed { i, raw ->
                    val line = raw.substringBefore("//")
                    val loc = "${file.name}:${i + 1}"
                    // Rule 1: bare runTest( without an explicit timeout, not the raftRunTest wrapper.
                    val callsRunTest = Regex("""(^|[^A-Za-z])runTest\(""").containsMatchIn(line)
                    if (callsRunTest && !line.contains("raftRunTest") && !line.contains("timeout")) {
                        violations += "$loc: runTest(...) without an explicit `timeout =` — " +
                            "use raftRunTest { } or pass timeout=."
                    }
                    // Rule 2: unbounded cluster-state awaits outside the sanctioned helpers.
                    if (file.name !in sanctionedHelpers) {
                        if (Regex("""\b(commitIndex|role)\.(first|filter)\b""").containsMatchIn(line)) {
                            violations += "$loc: raw commitIndex/role .first/.filter await — " +
                                "use sim.awaitCommit / awaitLeader / awaitRole (bounded + dump-on-timeout)."
                        }
                    }
                }
            }
        if (violations.isNotEmpty()) {
            throw GradleException(
                "Raft harness discipline (issue #192) violated:\n" +
                    violations.joinToString("\n") { "  - $it" },
            )
        }
    }
}

tasks.named("check") { dependsOn(verifyRaftHarnessDiscipline) }
