plugins {
    id("kuilt.kmp-library")
    alias(libs.plugins.kotlinSerialization)
}

// Forward the two opt-in gates to the JVM test process so the tests that read them via
// System.getProperty() can actually run — without this a `-P` flag never leaves the Gradle JVM and
// both suites self-skip while reporting green, which is dead coverage that looks live (#1748).
//   -Pserver.realnet.tests=true   → WebSocketPeerLinkRealNetworkTest (real Netty + real OkHttp on a
//                                   loopback socket; opt-in because it binds a real port).
//   -Pintegration.tests=true      → WebSocketPeerLinkFactoryTest (Ktor testApplication, wall-clock
//                                   awaits rather than virtual time).
// Mirrors :kuilt-cluster's cluster.realsocket.tests and :kuilt-mdns's mdns.multicast.tests.
tasks.withType<Test>().configureEach {
    listOf("server.realnet.tests", "integration.tests").forEach { name ->
        val flag = providers.gradleProperty(name).orNull
        if (flag != null) systemProperty(name, flag)
    }
}

// The JVM tests run the Netty-backed server, and Netty's native-library loader calls
// `System.loadLibrary`, a restricted method: from JDK 24 the JVM prints a native-access warning on
// stderr the first time it is called (#2842). It refuses nothing today, but stderr cleanliness is
// evidence when a test here hangs or reds, so pre-approve the load rather than teach every reader
// to skim past it. `ALL-UNNAMED` because Netty sits on the test classpath, not the module path.
tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

// A `runTest` that times out names the wait it was stuck on, but only if coroutine debug probes are
// installed: its timeout handler dumps every live coroutine, with the frame it is parked in, to
// stderr, and otherwise does nothing (#3784). Without them a hung conformance row reds as a bare
// `UncompletedCoroutinesError` that says which test hung and not which `first { … }` or `toList()`
// it hung in. kotlinx-coroutines-core is itself the agent that installs them, and it is already on
// the test classpath. Creation stack traces stay off: they are the expensive half of the probes, and
// the dump needs only the frame each coroutine is parked in. The dump lands in the class's
// test-results XML (`system-err`), which CI already uploads on failure.
abstract class CoroutineDebugAgent : CommandLineArgumentProvider {
    @get:Classpath
    abstract val agent: ConfigurableFileCollection

    override fun asArguments(): List<String> = listOf(
        "-javaagent:${agent.singleFile.absolutePath}",
        "-Dkotlinx.coroutines.debug.enable.creation.stack.trace=false",
    )
}

tasks.named<Test>("jvmTest") {
    jvmArgumentProviders.add(
        objects.newInstance<CoroutineDebugAgent>().apply {
            agent.from(
                configurations.named("jvmTestRuntimeClasspath").map { classpath ->
                    classpath.filter { it.name.startsWith("kotlinx-coroutines-core-jvm-") }
                },
            )
        },
    )
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(project(":kuilt-core"))  // public API returns Loom/Seam — expose the contract transitively
            // `DeviceProofDialer` takes a `DeviceKeyStore` and a `DidKey` in its public constructor
            // (#3778), and `KtorRoomHost` a `DeviceKeyStore` (#3208).
            // `KeyedPeerId` names a `DidKey` in its public constructor (#3781).
            api(project(":kuilt-identity"))
            // `api`: `KtorRoomHost` is a `RoomHost` and takes a `HostAdmission`.
            api(project(":kuilt-session"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.cbor)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.websockets)
            implementation(libs.kotlin.logging)
        }

        // The #1725 connectivity-observer fold and its fake are common code, so their tests are
        // too — kuilt-test supplies assertAll for the multi-assert cases.
        commonTest.dependencies {
            implementation(project(":kuilt-test"))
            // `DeviceProofDialerTest` signs on the fake key scheme, so it stays on virtual time on
            // every target, wasmJs included.
            implementation(project(":kuilt-identity-test"))
            implementation(libs.kotlinx.coroutines.test)
        }

        // jvmAndAndroidMain: Ktor server core ships only for JVM/Android targets —
        // there is no native (iOS/macOS) or wasmJs variant. KtorServerLoom lives here
        // so it compiles on both platforms without being visible to iOS/macOS/wasmJs
        // (which don't host a server).
        val jvmAndAndroidMain by creating {
            dependsOn(commonMain.get())
            dependencies {
                implementation(libs.ktor.serverCore)
                implementation(libs.ktor.serverWebsockets)
                // Shared by JVM and Android: the wss:// dev-cert helpers (tls/) use the OkHttp
                // client engine to pin a fingerprint, and Ktor's self-signed cert generator to
                // mint a DevTlsIdentity. Both APIs (KeyStore/X509TrustManager) exist on Android.
                implementation(libs.ktor.client.okhttp)
                implementation(libs.ktor.network.tls.certificates)
            }
        }
        jvmMain.get().dependsOn(jvmAndAndroidMain)
        androidMain.get().dependsOn(jvmAndAndroidMain)

        // jvmAndAndroidTest: the tls-helper coverage that needs no server engine runs on
        // both the JVM and Android unit-test variants (the Netty round-trip stays in jvmTest).
        // Wired by hand for the same reason as jvmAndAndroidMain — the manual intermediate
        // disables the plugin's default test-hierarchy auto-wiring.
        val jvmAndAndroidTest by creating { dependsOn(commonTest.get()) }
        jvmTest.get().dependsOn(jvmAndAndroidTest)
        androidUnitTest.get().dependsOn(jvmAndAndroidTest)

        // Shared Network.framework binding and callback tests for every Apple target.
        val appleMain by creating {
            dependsOn(commonMain.get())
            dependencies {
                implementation(libs.kotlinx.atomicfu)
                implementation(libs.ktor.client.darwin)
            }
        }
        val appleTest by creating {
            dependsOn(commonTest.get())
            dependencies { implementation(libs.kotlinx.coroutines.test) }
        }
        iosArm64Test.get().dependsOn(appleTest)
        iosSimulatorArm64Test.get().dependsOn(appleTest)
        macosArm64Test.get().dependsOn(appleTest)
        // A plain loopback far end for WeaveCancelledOnDarwinTest, where the JVM's java.net has no
        // counterpart. macOS only: an iOS simulator test needs a booted device to run.
        macosArm64Test.dependencies {
            implementation(libs.ktor.network)
        }

        // iosMain: intermediate for both iOS K/N targets. Wired explicitly because
        // adding a manual jvmAndAndroidMain intermediate disables the KMP plugin's
        // default hierarchy auto-wiring for other platform intermediates.
        val iosMain by creating {
            dependsOn(appleMain)
        }
        val iosArm64Main by getting { dependsOn(iosMain) }
        val iosSimulatorArm64Main by getting { dependsOn(iosMain) }

        // macosMain: intermediate for macosArm64 K/N target.
        val macosMain by creating {
            dependsOn(appleMain)
        }
        val macosArm64Main by getting { dependsOn(macosMain) }

        jvmMain.dependencies {
            // Netty engine for the JVM server actual.
            implementation(libs.ktor.serverNetty)
        }
        androidMain.dependencies {
            // CIO engine for the Android server actual.
            implementation(libs.ktor.serverCio)
            implementation(libs.ktor.client.cio)
        }
        val wasmJsMain by getting {
            dependencies {
                implementation(libs.ktor.client.js)
            }
        }
        jvmTest.dependencies {
            implementation(project(":kuilt-conformance"))
            // `KeyedHostedOverlayTest` runs a keyed hub as a consumer composes one, through
            // `hostedOverlay` (#3781). Test-only: `:kuilt-gossip` does not depend on this module.
            implementation(project(":kuilt-gossip"))
            implementation(libs.kotlin.testJunit)
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.serverTestHost)
            implementation(libs.ktor.serverWebsockets)
            implementation(libs.ktor.serverNetty)
            implementation(libs.ktor.client.websockets)
            // CIO client engine — the half-open ping test needs an engine that honours the Ktor
            // client `pingInterval` (the OkHttp engine ignores it in favour of its own knob).
            implementation(libs.ktor.client.cio)
            // Compile scope, not runtimeOnly: `ServerLog` reads what the server loom logs through an appender of its own.
            implementation(libs.logback)
        }
    }
}
