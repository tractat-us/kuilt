plugins {
    id("kuilt.kmp-library")
}

kotlin {
    // The frame is `:kuilt-identity`'s signed presence statement, which carries no stability promise
    // outside kuilt's own modules.
    compilerOptions { optIn.add("us.tractat.kuilt.identity.IdentityInternalApi") }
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
