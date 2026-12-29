// The Android app of spike/PHONE-CHECKS.md: two phones with it run the checks of `:kuilt-nearby` that no test can. Not published, and in the build
// only with `-PincludeSpike`, as `:spike` is.
//
// `-PoldKuilt=<version>` builds it on a released kuilt from Maven Central, under a name of its own, so that both fit on one phone.
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val oldKuilt: String? = providers.gradleProperty("oldKuilt").orNull?.ifBlank { null }

android {
    namespace = "us.tractat.spike.nearby"
    compileSdk = libs.versions.android.compileSdk.get().toInt()
    defaultConfig {
        applicationId = "us.tractat.spike.nearby"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.compileSdk.get().toInt()
        versionCode = 1
        versionName = oldKuilt ?: "this checkout"
        if (oldKuilt != null) applicationIdSuffix = ".old"
    }
    sourceSets["main"].kotlin.srcDir(if (oldKuilt != null) "src/old/kotlin" else "src/new/kotlin")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlin { compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11 } }
}

dependencies {
    if (oldKuilt != null) implementation("us.tractat.kuilt:kuilt-nearby:$oldKuilt") else implementation(project(":kuilt-nearby"))
    implementation(libs.kotlinx.coroutines.core)
}
