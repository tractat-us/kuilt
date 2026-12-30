plugins {
    id("kuilt.kmp-library")
}

// `*AppLoadTest` keeps every core busy for some seconds (#4978), so it runs only under `-Papple.load.tests=true`. See `kuilt-core/build.gradle.kts`.
val runAppleLoad = providers.gradleProperty("apple.load.tests").orNull == "true"
tasks.withType<AbstractTestTask>().configureEach {
    if (!runAppleLoad) filter.excludeTestsMatching("*AppLoadTest")
}

kotlin {
    compilerOptions { optIn.add("us.tractat.kuilt.core.CoreInternalApi") }

    sourceSets {
        commonMain.dependencies {
            api(project(":kuilt-core"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.atomicfu)
            implementation(libs.kotlin.logging)
        }
        commonTest.dependencies {
            implementation(project(":kuilt-test"))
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
