plugins {
    id("kuilt.kmp-library")
}

// `*AppLoadTest` keeps every core busy for some seconds (#4978), so it runs only under `-Papple.load.tests=true`. See `kuilt-core/build.gradle.kts`.
val runAppleLoad = providers.gradleProperty("apple.load.tests").orNull == "true"
tasks.withType<AbstractTestTask>().configureEach {
    if (!runAppleLoad) filter.excludeTestsMatching("*AppLoadTest")
}

kotlin {
    // The frame is `:kuilt-identity`'s signed presence statement, which carries no stability promise
    // outside kuilt's own modules.
    compilerOptions { optIn.addAll("us.tractat.kuilt.identity.IdentityInternalApi", "us.tractat.kuilt.core.CoreInternalApi") }
    sourceSets {
        commonMain.dependencies {
            // `api`, all three: `LeasedPresence.open` takes a `Seam`, a `DeviceKey` and a `TopologyPolicy`.
            api(project(":kuilt-core"))
            api(project(":kuilt-identity"))
            api(project(":kuilt-gossip"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.atomicfu)
            implementation(libs.kotlin.logging)
        }
        commonTest.dependencies {
            implementation(project(":kuilt-test"))
            // `inMemoryGossipMeshOf`: a lobby where not every device links to every other.
            implementation(project(":kuilt-gossip-test"))
            // Signatures that never wait on WebCrypto, so wasmJs stays on virtual time.
            implementation(project(":kuilt-identity-test"))
            implementation(libs.kotlinx.coroutines.test)
        }
        jvmTest.dependencies {
            runtimeOnly(libs.logback)
        }
        androidUnitTest.dependencies {
            runtimeOnly(libs.logback)
        }
    }
}
