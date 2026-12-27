plugins { id("kuilt.kmp-library") }

kotlin {
    compilerOptions {
        // The seam this module plugs into is `:kuilt-identity`'s `KeyScheme`, which carries no
        // stability promise outside kuilt's own modules.
        optIn.add("us.tractat.kuilt.identity.IdentityInternalApi")
    }
    sourceSets {
        commonMain.dependencies {
            api(project(":kuilt-identity"))
            // The fake signature is SHA-512 over the key and the message. KotlinCrypto's is plain
            // Kotlin on every target, so it never waits on a WebCrypto promise, which is the point of
            // this module. Already in the build for `:kuilt-deal`'s commit-reveal hashing.
            implementation(libs.kotlincrypto.hash.sha2)
            // The lock `FakeKeyScheme` draws key points under, so one scheme can be shared across threads.
            implementation(libs.kotlinx.atomicfu)
            // The mutex a fake store makes its one key under, as `InMemoryDeviceKeyStore` does.
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(project(":kuilt-test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
