plugins {
    id("kuilt.kmp-library")
}

// The interop test loads `libkuilt.dylib` through JNA, whose `System.load` prints a native-access
// warning from JDK 24 on. Same flag, same reason, as :kuilt-nw.
tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

kotlin {
    // NwPsk and NwPskMaterial: the key derivation is :kuilt-nw's, shared rather than copied.
    compilerOptions { optIn.add("us.tractat.kuilt.nw.NwInternalApi") }

    sourceSets {
        commonMain.dependencies {
            implementation(project(":kuilt-nw"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.atomicfu)
            implementation(libs.kotlin.logging)
        }

        // Wired by hand like :kuilt-tcp. BouncyCastle stays in this module: :kuilt-nw must not
        // depend on it, or on this module, so an Apple-only consumer never resolves it.
        val jvmAndAndroidMain by creating {
            dependsOn(commonMain.get())
            dependencies { implementation(libs.bouncycastle.tls) }
        }
        jvmMain.get().dependsOn(jvmAndAndroidMain)
        // Android has NsdManager for this, so JmDNS is the JVM's alone.
        jvmMain.dependencies { implementation(libs.jmdns) }
        androidMain.get().dependsOn(jvmAndAndroidMain)

        // The link ships on both, so its tests run on both.
        val jvmAndAndroidTest by creating {
            dependsOn(commonTest.get())
            dependencies {
                implementation(project(":kuilt-test"))
                implementation(project(":kuilt-conformance"))
                implementation(libs.kotlinx.coroutines.test)
            }
        }
        jvmTest.get().dependsOn(jvmAndAndroidTest)
        androidUnitTest.get().dependsOn(jvmAndAndroidTest)

        jvmTest.dependencies {
            implementation(libs.kotlin.testJunit)
            // The Network.framework half of the interop test, called through :kuilt-nw's dylib.
            implementation(libs.jna)
            runtimeOnly(libs.logback)
        }
        androidUnitTest.dependencies {
            implementation(libs.kotlin.testJunit)
            // kotlin-logging needs an SLF4J backend on this variant too, or the first log line throws.
            runtimeOnly(libs.logback)
        }
    }
}
