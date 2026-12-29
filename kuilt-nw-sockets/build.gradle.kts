import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.plugin.KotlinSourceSetTree

plugins {
    id("kuilt.kmp-library")
}

// The interop test loads `libkuilt.dylib` through JNA, whose `System.load` prints a native-access
// warning from JDK 24 on. Same flag, same reason, as :kuilt-nw.
tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // DesktopBonjourTest multicasts on the real network, so it runs only with -Pmdns.multicast.tests=true.
    providers.gradleProperty("mdns.multicast.tests").orNull?.let { systemProperty("mdns.multicast.tests", it) }
}

kotlin {
    // NwPsk and NwPskMaterial: the key derivation is :kuilt-nw's, shared rather than copied.
    compilerOptions { optIn.add("us.tractat.kuilt.nw.NwInternalApi") }

    // Lets the device tests share the source set the other tests share.
    androidTarget {
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        instrumentedTestVariant { sourceSetTree.set(KotlinSourceSetTree.test) }
    }

    sourceSets {
        commonMain.dependencies {
            // `api`: what the factories here give back is an `NwLoom`.
            api(project(":kuilt-nw"))
            implementation(project(":kuilt-stream"))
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
        // `@RequiresApi` alone, which nobody needs at run time.
        androidMain.dependencies { compileOnly(libs.androidx.annotation) }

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
            // Prints the fabric's log lines for whoever reads the test output. Without it they go to
            // SLF4J's no-op logger (#3765).
            runtimeOnly(libs.logback)
        }
        // The real NsdManager, and everything the unit tests do once more, because those run on the host's JDK:
        // BouncyCastle and asynchronous sockets are Android's own here. With a device or an emulator attached, run
        // `:kuilt-nw-sockets:connectedDebugAndroidTest`. Nothing in `build` does, since a PR runner has none.
        getByName("androidInstrumentedTest") {
            dependsOn(jvmAndAndroidTest)
            dependencies {
                implementation(libs.kotlin.testJunit)
                implementation(libs.androidx.test.runner)
            }
        }
    }
}

android {
    defaultConfig { testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }
    // Several jars bring one of each, and an APK cannot hold two: BouncyCastle the first, and what the tests use the
    // others. The only APK built here is the device tests'.
    packaging { resources.excludes += listOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/LICENSE*.md") }
}

// Compiled in every build, although they run in none.
tasks.named("check") { dependsOn("compileDebugAndroidTestKotlinAndroid") }

// DesktopNwCheck and all it needs in one folder, `build/desktop-check`, to copy to a Windows or Linux
// computer that has Java and nothing else. No CI machine has an iPhone on its Wi-Fi (#4362).
val desktopCheckClasses = tasks.register<Jar>("desktopCheckClasses") {
    archiveBaseName = "desktop-check"
    from(kotlin.jvm().compilations.named("main").map { it.output.allOutputs })
    from(kotlin.jvm().compilations.named("test").map { it.output.allOutputs })
}
tasks.register<Sync>("desktopCheck") {
    // Without Logback, which would bury what the program says under JmDNS's own account of every packet.
    val libraries = configurations.named("jvmTestRuntimeClasspath")
        .map { jars -> jars.filter { it.extension == "jar" && !it.name.startsWith("logback") } }
    from(desktopCheckClasses, libraries)
    into(layout.buildDirectory.dir("desktop-check"))
}
