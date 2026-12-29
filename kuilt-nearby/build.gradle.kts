plugins {
    id("kuilt.kmp-library")
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(project(":kuilt-core"))  // public API exposes Loom/PeerId — expose the contract transitively
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlin.logging)
            implementation(libs.kotlinx.atomicfu)
        }
        // Real Google Nearby Connections binding lives Android-only; the pure
        // adapter logic in commonMain stays GMS-free and JVM-testable.
        androidMain.dependencies {
            implementation(libs.play.services.nearby)
            implementation(libs.kotlinx.coroutines.playServices)
        }
        commonTest.dependencies {
            implementation(project(":kuilt-conformance"))
            implementation(project(":kuilt-test")) // TEST_WEDGE_BACKSTOP
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }
        jvmTest.dependencies {
            implementation(libs.logback)
        }
        androidUnitTest.dependencies {
            implementation(libs.robolectric)
            // Robolectric reflects all GoogleApiAvailability methods, including its optional
            // ActivityResultLauncher overload; GMS's transitive Activity version predates it.
            runtimeOnly(libs.androidx.activity)
            // Prints the fabric's log lines, links that were cut among them, for
            // whoever reads the test output. Without it they go to SLF4J's no-op logger (#3765).
            runtimeOnly(libs.logback)
        }
    }
}

android {
    testOptions.unitTests.isIncludeAndroidResources = true
}
