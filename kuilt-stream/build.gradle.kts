plugins {
    id("kuilt.kmp-library")
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(project(":kuilt-core"))
            api(libs.kotlinx.io.core)
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(project(":kuilt-test"))
            implementation(libs.kotlinx.coroutines.test)
            // Parses the embedded TCP wire golden vectors (TcpWireV1Vectors.kt, TcpWireV1PacedVectors.kt).
            implementation(libs.kotlinx.serialization.json)
        }
    }
}

// TcpWireVectorsFixtureTest compares each checked-in wire fixture with its embedded copy. Declaring the
// directory as an input means an edit to the JSON alone re-runs jvmTest instead of serving a cached pass.
tasks.named<Test>("jvmTest") {
    inputs.dir(layout.projectDirectory.dir("wire"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("tcpWireVectors")
}
