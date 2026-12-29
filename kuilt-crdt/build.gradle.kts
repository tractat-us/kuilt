plugins {
    id("kuilt.kmp-library")
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.kover)
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(libs.kotlinx.serialization.core)
            // Overflow-checked counting (#3318). Not `api`: no `:kuilt-math` type is on this
            // module's public surface. `:kuilt-math` itself depends on nothing.
            implementation(project(":kuilt-math"))
        }
        commonTest.dependencies {
            implementation(project(":kuilt-test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.serialization.cbor)
        }
        jvmTest.dependencies {
            // Prints the module's log lines for whoever reads the test output. Without it they go to
            // SLF4J's no-op logger, and the tests run the same (#3765).
            runtimeOnly(libs.logback)
        }
        androidUnitTest.dependencies {
            // As in jvmTest, for testDebugUnitTest (release runs none, #4132).
            runtimeOnly(libs.logback)
        }
    }
}

// Writes the vectors of `MergeVectorTest` anew, on purpose. Nothing runs it by itself.
kotlin.jvm().compilations.named("test") {
    val classes = output.allOutputs
    val dependencies = runtimeDependencyFiles
    tasks.register<JavaExec>("updateMergeVectors") {
        group = "verification"
        description = "Writes what two states of each Quilted type merge to into MergeVectorBytes.kt."
        classpath(classes, dependencies)
        mainClass.set("us.tractat.kuilt.crdt.UpdateMergeVectorsKt")
        args(file("src/commonTest/kotlin/us/tractat/kuilt/crdt/MergeVectorBytes.kt").path)
    }
}

// koverVerify is NOT bound to the check lifecycle — coverage verification is
// opt-in via: ./gradlew koverVerify koverHtmlReport
// onCheck = false keeps the threshold rules available for explicit invocation
// without paying the kover instrumentation cost on every CI build.
kover {
    reports {
        total {
            verify {
                onCheck = false
                rule("Minimum 90% line coverage in commonMain") {
                    // Initial threshold: actual was 90.7% at landing. Raise via follow-up issues.
                    minBound(90)
                }
            }
        }
    }
}
