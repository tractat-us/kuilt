plugins { id("kuilt.kmp-library") }

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(project(":kuilt-raft"))
            implementation(libs.kotlinx.coroutines.core)
            // Ships MultiNodeRaftSim (runTest / StandardTestDispatcher / TestScope / assertTrue) in
            // MAIN so other modules' tests can use the published simulation harness without adding
            // separate deps. Pattern mirrors kuilt-deal-test's CommutativeSchemeConformanceSuite.
            api(libs.kotlinx.coroutines.test)
            api(kotlin("test"))
            // FakeRaftNode's close-once latch (#2328). `implementation`: the atomic is private.
            implementation(libs.kotlinx.atomicfu)
        }
        commonTest.dependencies {
            implementation(project(":kuilt-test"))
            implementation(libs.kotlinx.coroutines.test)
        }
        jvmTest.dependencies {
            // Prints what the real RaftNodes the harness drives log, for whoever reads the test
            // output. Without it those lines go to SLF4J's no-op logger (#3765).
            runtimeOnly(libs.logback)
        }
        androidUnitTest.dependencies {
            // As in jvmTest, for testDebugUnitTest (release runs none, #4132).
            runtimeOnly(libs.logback)
        }
    }
}
