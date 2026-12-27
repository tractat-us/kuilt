plugins { id("kuilt.kmp-library") }

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(project(":kuilt-gossip"))
            api(project(":kuilt-test"))              // InMemoryConnectionSource/connectionPair are its public API surface
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
        }
        // Logback prints what the gossip star StarHarness drives (GossipSeam/HostedOverlay) logs, for
        // whoever reads the test output. Without it those lines go to SLF4J's no-op logger (#3765).
        jvmTest.dependencies {
            runtimeOnly(libs.logback)
        }
        androidUnitTest.dependencies {
            runtimeOnly(libs.logback)
        }
    }
}
