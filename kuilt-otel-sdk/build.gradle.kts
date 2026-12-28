plugins {
    id("kuilt.kmp-library")
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            // The bridge maps OTel LogRecordData into kuilt-otel's LogRecord and
            // exports through WarpLogRecordExporter; the trace-gate provider
            // implements kuilt-otel-logging's TraceContextProvider. Both are part
            // of this module's public surface — hence api.
            api(project(":kuilt-otel"))
            api(project(":kuilt-otel-logging"))
            // runCatchingCancellable — cancellation-safe drain.
            implementation(project(":kuilt-core"))
            implementation(libs.kotlinx.coroutines.core)
            // kotlin-logging: the metric bridge logs a WARN when it drops an unsupported point.
            implementation(libs.kotlin.logging)
            api(libs.kotlinx.io.bytestring)
        }

        // jvmAndAndroidMain: the OpenTelemetry SDK is JVM-world — no native/wasm
        // variant. The whole bridge lives here; commonMain/native/wasm compile
        // empty. OTel artifacts are compileOnly — a consumer already running the
        // OTel SDK brings them at runtime; kuilt never forces the SDK on anyone.
        val jvmAndAndroidMain by creating {
            dependsOn(commonMain.get())
            dependencies {
                compileOnly(libs.opentelemetry.api)
                compileOnly(libs.opentelemetry.sdk.logs)
                compileOnly(libs.opentelemetry.sdk.metrics)
                compileOnly(libs.opentelemetry.sdk.trace)
                compileOnly(libs.opentelemetry.sdk.common)
            }
        }
        jvmMain.get().dependsOn(jvmAndAndroidMain)
        androidMain.get().dependsOn(jvmAndAndroidMain)

        // No native (iOS/macOS) or wasm source sets: this module is JVM/Android-only
        // (`kuilt.jvmAndroidOnly=true` in gradle.properties), so kuilt.kmp-library
        // does not declare those targets — the OpenTelemetry SDK is JVM-world.

        // commonTest holds the `@sample` functions (src/commonSamples), which build a real
        // SdkTracerProvider. Both of this module's targets are JVM-world, so the SDK resolves here.
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.opentelemetry.api)
            implementation(libs.opentelemetry.sdk.trace)
            implementation(libs.opentelemetry.sdk.testing)
        }

        // jvmAndAndroidTest: the span bridge ships on both targets, so its tests run on both.
        val jvmAndAndroidTest by creating { dependsOn(commonTest.get()) }
        jvmTest.get().dependsOn(jvmAndAndroidTest)
        androidUnitTest.get().dependsOn(jvmAndAndroidTest)

        // jvmTest: OTel is a real runtime dep for the tests, plus sdk-testing for
        // TestLogRecordData.
        jvmTest.dependencies {
            implementation(project(":kuilt-test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.opentelemetry.api)
            implementation(libs.opentelemetry.sdk.logs)
            implementation(libs.opentelemetry.sdk.metrics)
            implementation(libs.opentelemetry.sdk.testing)
            // Prints the metric bridge's WARN on dropped points for whoever reads the test output.
            // Without it the line goes to SLF4J's no-op logger (#3765). `implementation`, because
            // KuiltSpanExporterWarningTest reads the lines back through a Logback appender.
            implementation(libs.logback)
        }
    }
}
