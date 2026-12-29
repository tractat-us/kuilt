import org.gradle.accessors.dm.LibrariesForLibs
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation
import org.jetbrains.kotlin.gradle.targets.js.testing.KotlinJsTest
import org.jetbrains.kotlin.gradle.targets.js.testing.karma.KotlinKarma
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeSimulatorTest
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest

plugins {
    id("kuilt.publish")
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.library")
    id("org.jetbrains.kotlinx.kover")
    id("org.jetbrains.dokka")
}

val libs = the<LibrariesForLibs>()

kotlin {
    explicitApi()

    // ABI gate (#2684). Every module that applies this plugin is published, so every one gets a
    // reference dump under `api/`: `<module>.api` per JVM-kind target and one `<module>.klib.api`
    // for the native + wasm targets. `check` depends on `checkKotlinAbi` (KGP wires it once
    // validation is on), so `build` in ci.yml's build-jvm gates every PR. Refresh after a
    // deliberate API change with `./gradlew updateKotlinAbi` and commit the diff.
    //
    // A module whose Apple klibs cannot be built off macOS is checked on macOS only: see
    // "ABI gate off macOS" at the end of this file. Every other module's Apple klibs
    // cross-compile on Linux and ARE checked there. apple-nightly.yml's `abi` job runs the same
    // check on macOS for every module.
    @OptIn(ExperimentalAbiValidation::class)
    abiValidation()

    androidTarget {
        publishLibraryVariants("release")
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        compilerOptions { jvmTarget.set(JvmTarget.JVM_11) }
    }
    jvm {
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        compilerOptions { jvmTarget.set(JvmTarget.JVM_11) }
    }
    // JVM/Android-only modules (e.g. a logback appender — the SLF4J/logback world
    // has no iOS/macOS/wasm variant) opt out of the native + wasm targets by setting
    // `kuilt.jvmAndroidOnly=true` in their own gradle.properties. This is not a
    // convenience: declaring a native or wasm target whose compilation has NO source
    // produces no `.klib`, which makes `generateMetadataFileFor<Target>Publication`
    // fail the whole publish with a FileNotFoundException (see #1014). A module with
    // no source for a target must not declare that target at all.
    if (project.findProperty("kuilt.jvmAndroidOnly") != "true") {
        iosArm64()
        iosSimulatorArm64()
        macosArm64()

        @OptIn(ExperimentalWasmDsl::class)
        wasmJs {
            browser()
            // KGP lands a wasm compilation in the npm package `<root>-<project>`, plus `-test` for a
            // test compilation. A test-support module `:x-test` would then share a package with
            // `:x`'s own tests. Whichever package.json is written last wins, so one side's npm
            // dependencies can drop out of the yarn lock, with an error that names only the lock
            // task (#3304). So `:x-test` lands in `x-testsupport`. In what is published, only the
            // klib manifest's `jsOutputName` follows this name. The Maven coordinates, file names
            // and the klib's unique name come from the project's name.
            val supported = project.name.removeSuffix("-test")
            if (supported != project.name && rootProject.findProject(":$supported") != null) {
                outputModuleName.set("$supported-testsupport")
            }
        }

        // Symbolize Kotlin/Native stack traces in-process rather than through Apple's
        // CoreSymbolication service (the Apple-target default for debug binaries).
        //
        // The first stack trace materialized in a test process — `Throwable.stackTrace`,
        // `stackTraceToString()`, or any `logger.warn(e) { … }` — pays a ONE-TIME
        // CoreSymbolication init that measured **~6 seconds** on macosArm64, almost
        // entirely blocked (0.04 s CPU over 5.6 s wall). Every later trace costs ~8 ms.
        //
        // That one-time cost lands inside whichever test first logs a throwable, and a
        // `runTest(timeout = 5.seconds)` body cannot survive it: the test dies with
        // `UncompletedCoroutinesError: After waiting for 5s, the test body did not run to
        // completion` — a "hang" with no hot loop and no leaked coroutine. Which test pays
        // depends on execution order, so it reads as a load-dependent flake (#1586).
        //
        // `libbacktrace` symbolizes in-process: ~39 ms for the first trace, ~10 ms after,
        // with file:line information fully preserved. Strictly better here, so it is not a
        // debuggability trade-off. Applied to test binaries only — published artifacts are
        // klibs, whose final binary options belong to the consuming application.
        targets.withType<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>().configureEach {
            binaries.withType<org.jetbrains.kotlin.gradle.plugin.mpp.TestExecutable>().configureEach {
                binaryOptions["sourceInfoType"] = "libbacktrace"
            }
        }
    }

    sourceSets {
        commonTest.dependencies { implementation(libs.kotlin.test) }
        // Compile any src/commonSamples/kotlin sources as part of commonTest.
        // This means @sample functions referenced in KDoc are compiled and
        // verified on every test run — they cannot silently rot.
        val samplesDir = project.file("src/commonSamples/kotlin")
        if (samplesDir.exists()) {
            commonTest { kotlin.srcDir(samplesDir) }
        }
    }
}

android {
    namespace = "us.tractat.kuilt." + project.name.replace('-', '.')
    compileSdk = libs.versions.android.compileSdk.get().toInt()
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    defaultConfig { minSdk = libs.versions.android.minSdk.get().toInt() }
}

// Android unit tests run for the debug variant only (#4132). Debug and release compile the same
// sources against the same dependencies: no module declares a build type, no source set is
// build-type specific, and a library's release variant is not minified. So testReleaseUnitTest ran
// every Android unit test a second time on identical bytecode, ~580 s of a cold build-jvm run, with
// its own compile per module. Debug is the one kept because lint analyses the debug variant, so
// its compile is paid either way; release is still compiled, published and ABI-checked.
androidComponents {
    beforeVariants(selector().withBuildType("release")) { variant ->
        variant.enableUnitTest = false
    }
}

// Every JVM test task's `java.io.tmpdir` is its own folder, emptied before each run (#4347). Tests
// make `kuilt-*` folders with `createTempDirectory` and never delete them: one Mac collected about
// 41,000 in three weeks. Pointing the property here, in one place, means no test needs cleanup code,
// and a crashed run's leftovers last only until the next run. `Test` covers `jvmTest` and AGP's
// `testDebugUnitTest`. The Kotlin/Native test tasks are not `Test` tasks and get the next block; the
// wasm ones are left alone.
//
// The folder is an absolute path, so it travels through an argument provider whose only property is
// `@Internal`: as a `systemProperty` or `jvmArgs` entry it would be an `@Input`, and two checkouts
// would stop sharing the test task's build cache entry. It is a subfolder of `temporaryDir` so the
// emptying cannot touch anything Gradle itself puts there. CI deletes these folders before it uploads
// test reports, because a test leaves a symlink loop in its temp folder that a `**` glob cannot walk.
class TestTmpDirArgument(@get:Internal val dir: File) : CommandLineArgumentProvider {
    override fun asArguments(): Iterable<String> = listOf("-Djava.io.tmpdir=${dir.absolutePath}")
}

tasks.withType<Test>().configureEach {
    val testTmpDir = File(temporaryDir, "java.io.tmpdir")
    jvmArgumentProviders.add(TestTmpDirArgument(testTmpDir))
    doFirst("empty java.io.tmpdir (#4347)") {
        testTmpDir.deleteRecursively()
        testTmpDir.mkdirs()
    }
}

// The Apple half of the same arrangement (#4347). `NSTemporaryDirectory()` ignores `TMPDIR`, so no
// variable can move it; instead each Kotlin/Native test task names its own folder in
// `KUILT_TEST_TMPDIR`, and `testTemporaryDirectory()` in `:kuilt-test`'s appleMain reads it before
// falling back to `NSTemporaryDirectory()`. A test binary on the iOS simulator sees only the variables
// `simctl spawn` passes through, which are the ones prefixed `SIMCTL_CHILD_`, with the prefix removed.
//
// `tracked = false` keeps the absolute path out of the task's inputs, as the `@Internal` provider does
// for the JVM. KGP marks these tasks `@DisableCachingByDefault`, so it costs no cache hit today; it
// keeps two checkouts' tasks from differing in an input that names the checkout. CI deletes the
// folder before it uploads test reports, matching it by name with the JVM one.
tasks.withType<KotlinNativeTest>().configureEach {
    val testTmpDir = File(temporaryDir, "native.tmpdir")
    val variable = if (this is KotlinNativeSimulatorTest) "SIMCTL_CHILD_KUILT_TEST_TMPDIR" else "KUILT_TEST_TMPDIR"
    environment(variable, testTmpDir.absolutePath, tracked = false)
    doFirst("empty native.tmpdir (#4347)") {
        testTmpDir.deleteRecursively()
        testTmpDir.mkdirs()
    }
}

// Kover (applied above) measures the JVM variant of each module — KMP common
// code plus JVM-specific code. Android's generated BuildConfig carries no
// meaningful logic, so it's filtered out of the report.
kover {
    reports {
        filters {
            excludes { classes("*.BuildConfig") }
        }
    }
}

// Dokka per-module source set wiring.
//
// Dokka's KotlinAdapter auto-discovers KMP source sets by looking up
// KotlinBasePlugin via Class.forName in the *project* classloader. When KMP is
// applied through a precompiled convention plugin (build-logic), the Kotlin
// plugin classes live in the build-logic classloader — the project classloader
// cannot find them, so KotlinAdapter silently produces sourceSets=[]. This is a
// known limitation of Gradle precompiled script plugins + Dokka 2.x.
//
// Workaround: capture the KMP extension reference inside the convention plugin
// body (where `kotlin` is the typed accessor from the same classloader) and
// register Dokka source sets in afterEvaluate once all source sets exist.
val kmpExtension = kotlin
afterEvaluate {
    configure<org.jetbrains.dokka.gradle.DokkaExtension> {
        val samplesDir = project.file("src/commonSamples/kotlin")
        val moduleMd = project.file("module.md")
        kmpExtension.sourceSets
            .filter { it.name.endsWith("Main") }
            .forEach { kmpSs ->
                // Use maybeCreate so this is idempotent: when the root build script
                // declares kotlin plugins with `apply false`, Dokka's KotlinAdapter
                // can now find KotlinBasePlugin in the shared classloader and
                // auto-registers the source sets — a second register() call would
                // throw "already exists". Named().configure() handles both cases.
                val existing = dokkaSourceSets.findByName(kmpSs.name)
                val sourceSetProvider = if (existing != null) {
                    dokkaSourceSets.named(kmpSs.name)
                } else {
                    dokkaSourceSets.register(kmpSs.name)
                }
                sourceSetProvider.configure {
                    sourceRoots.from(kmpSs.kotlin.srcDirs)
                    if (samplesDir.exists()) samples.from(samplesDir)
                    if (moduleMd.exists()) includes.from(moduleMd)
                    suppress.set(!kmpSs.name.startsWith("common"))
                }
            }
    }
}

// An SLF4J API wherever kotlin-logging runs on the JVM or Android (#3744). kotlin-logging's
// Android and JVM artifacts log through SLF4J unless a system property says otherwise, and declare
// no dependency on it, so in an app that ships no SLF4J the first kuilt class that logs throws
// `NoClassDefFoundError: org/slf4j/LoggerFactory` from its class initializer. Robolectric and JVM
// tests never show it: their Logback brings slf4j-api along.
//
// So a module whose `androidMain` or `jvmMain` sees kotlin-logging, declared in that source set or
// in one it depends on, gets slf4j-api beside it as `implementation`, and its published POM carries
// it. With no SLF4J provider on the classpath, slf4j-api 2.x prints one warning to stderr and falls
// back to a no-operation logger. An app that ships a provider gets kuilt's lines through it, and
// Gradle settles on the higher slf4j-api. kotlin-logging 8 calls SLF4J 2's fluent API
// (`Logger.atLevel`), so a 1.7 binding never worked with it.
//
// The edge is derived from the kotlin-logging declaration rather than listed per module, so a new
// module that logs is covered the day it lands, and a module that does not log (`:kuilt-math`,
// `:kuilt-base`) stays free of it. The hierarchy is read once every project is evaluated: at
// afterEvaluate the default hierarchy template has not yet joined `androidMain` to `commonMain`
// (measured on Kotlin 2.4.21). The `commonMain` check fails the build if a Kotlin Gradle plugin ever
// finalizes it later still, rather than letting the edge quietly select nothing. The selector reads
// kotlin-logging's coordinates from the catalog entry, so moving that entry moves the selector too.
// `verifySlf4jBesideKotlinLogging`, in `check`, then reads the resolved runtime graphs and reds a
// module whose edge selected nothing, whatever the cause.
val slf4jModule = project
val kotlinLoggingModule = libs.kotlin.logging.get().module
val slf4jApiModule = libs.slf4j.api.get().module
gradle.projectsEvaluated {
    val configurations = slf4jModule.configurations
    val isKotlinLogging = { dependency: Dependency ->
        dependency.group == kotlinLoggingModule.group && dependency.name.startsWith(kotlinLoggingModule.name)
    }
    listOf("androidMain", "jvmMain").forEach { leafName ->
        val leaf = kmpExtension.sourceSets.getByName(leafName)
        val feeding = generateSequence(setOf(leaf)) { layer ->
            layer.flatMap { it.dependsOn }.toSet().takeIf { it.isNotEmpty() }
        }.flatten().toSet()
        check(feeding.any { it.name == "commonMain" }) {
            "${slf4jModule.path}: $leafName does not reach commonMain once projects are evaluated, so " +
                "the slf4j-api edge (#3744) cannot see what it runs. Read the hierarchy later."
        }
        val runsKotlinLogging = feeding.any { sourceSet ->
            listOf(
                sourceSet.apiConfigurationName,
                sourceSet.implementationConfigurationName,
                sourceSet.runtimeOnlyConfigurationName,
            ).any { configurations.getByName(it).dependencies.any(isKotlinLogging) }
        }
        if (runsKotlinLogging) leaf.dependencies { implementation(libs.slf4j.api) }
    }
}

val verifySlf4jBesideKotlinLogging = tasks.register<VerifySlf4jBesideKotlinLogging>("verifySlf4jBesideKotlinLogging") {
    group = "verification"
    description = "Fails when a module depends on kotlin-logging on Android or the JVM without slf4j-api (#3744)."
    kotlinLogging.set("${kotlinLoggingModule.group}:${kotlinLoggingModule.name}")
    slf4jApi.set("${slf4jApiModule.group}:${slf4jApiModule.name}")
    androidRuntime.set(configurations.named("releaseRuntimeClasspath").flatMap { it.incoming.resolutionResult.rootComponent })
    jvmRuntime.set(configurations.named("jvmRuntimeClasspath").flatMap { it.incoming.resolutionResult.rootComponent })
    marker.set(layout.buildDirectory.file("verification/verify-slf4j-beside-kotlin-logging.ok"))
}
tasks.named("check") { dependsOn(verifySlf4jBesideKotlinLogging) }

// The committed wire formats (#4572). `:kuilt-wire-dump` reads every serializer in this module's JVM classes and
// compares them with `api/wire/<module>.wire`. A module that gains its first serializer has no such file, and is red
// until somebody writes one. So no list of modules is kept.
//
// `checkKotlinAbi` runs the check, so the local gate has it without a word more. `updateKotlinAbi` does not run the
// update: refreshing the API dump must not change a wire format on the side.
if (path.startsWith(":kuilt-")) {
    val wireDump = configurations.create("wireDump") {
        isCanBeConsumed = false
        attributes { attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME)) }
    }
    dependencies { wireDump(project(":kuilt-wire-dump")) }
    val main = kotlin.jvm().compilations.named("main")
    fun WireFormats.readThisModule() {
        group = "verification"
        module.set(project.name)
        classes.from(main.map { it.output.classesDirs })
        classpath.from(main.map { it.runtimeDependencyFiles }, wireDump)
        dump.set(layout.projectDirectory.file("api/wire/${project.name}.wire"))
    }
    tasks.register<UpdateWireFormats>("updateWireFormats") {
        description = "Writes this module's wire formats to api/wire, on purpose."
        readThisModule()
    }
    val checkWireFormats = tasks.register<CheckWireFormats>("checkWireFormats") {
        description = "Fails when a serializer of this module differs from api/wire."
        readThisModule()
        marker.set(layout.buildDirectory.file("verification/check-wire-formats.ok"))
    }
    tasks.named("check") { dependsOn(checkWireFormats) }
    @OptIn(ExperimentalAbiValidation::class)
    kotlin.abiValidation.checkTaskProvider.configure { dependsOn(checkWireFormats) }
}

// Generate the shared wasmJs Mocha/Karma timeout configuration into the build
// directory so that every module gets an adequate per-test and socket budget by
// default. The Gradle `useMocha { timeout }` DSL does NOT reach the wasmJs
// *browser* task (it configures the node task instead) — hence the karma.config.d
// approach. Rather than a per-module source file (which caused three identical
// copies to accumulate), the convention plugin materialises one canonical copy in
// each module's build directory and redirects KotlinKarma.configDirectory there.
//
// Why afterEvaluate: KGP calls `test.useKarma { … }` (which sets testFramework)
// inside its own `project.whenEvaluated` block, registered when `browser()` is
// called above. Gradle processes afterEvaluate/whenEvaluated in FIFO order, so KGP's
// callback fires before this one — testFramework is already a KotlinKarma instance
// by the time we reach this block.
val generateKarmaTimeouts = tasks.register<GenerateKarmaTimeouts>("generateKarmaTimeouts") {
    group = "build setup"
    description = "Writes the shared wasmJs Mocha/Karma timeout config into build/karma-config.d/."
    outputFile.set(layout.buildDirectory.file("karma-config.d/timeouts.js"))
}

// Companion to the timeouts above, into the same config directory: the guard that stops a
// headless browser outliving the build that spawned it (#2461). Kotlin's Karma integration
// concatenates every file in the config directory into karma.conf.js, so this needs no wiring
// beyond being generated alongside — see GenerateKarmaOrphanGuard for the mechanism.
val generateKarmaOrphanGuard = tasks.register<GenerateKarmaOrphanGuard>("generateKarmaOrphanGuard") {
    group = "build setup"
    description = "Writes the wasmJs Karma orphan guard into build/karma-config.d/."
    outputFile.set(layout.buildDirectory.file("karma-config.d/orphan-guard.js"))
}

// Third file in the same directory: Kotlin's Karma reporter writes a whole run as ONE stdout line,
// and KGP drops everything past 1 MB of it while the task exits 0 (#3605). The generated reporter
// ends each message with a newline and counts what it reported; VerifyKarmaResultCount below
// fails every Karma task whose recorded count differs. See GenerateKarmaLineReporter.
val generateKarmaLineReporter = tasks.register<GenerateKarmaLineReporter>("generateKarmaLineReporter") {
    group = "build setup"
    description = "Writes the wasmJs Karma line reporter into build/karma-config.d/."
    outputFile.set(layout.buildDirectory.file("karma-config.d/line-reporter.js"))
}

// Serialize wasmJsBrowserTest across the whole build. `registerIfAbsent` makes
// the shared service idempotent across modules — every module registers, but
// Gradle keeps one instance, so its `maxParallelUsages = 1` becomes a build-wide
// mutex. Required because `workers.max=16` lets too many Karma+Chrome instances
// race their startup otherwise (see BrowserTestSerializer.kt).
val browserTestSerializer =
    gradle.sharedServices.registerIfAbsent(
        "browserTestSerializer",
        BrowserTestSerializer::class.java,
    ) { maxParallelUsages.set(1) }

tasks.matching { it.name == "wasmJsBrowserTest" }.configureEach {
    usesService(browserTestSerializer)
}

afterEvaluate {
    // The default browser run reads the three generated files from karma-config.d. A module's
    // extra Karma run (:kuilt-identity's WebKit run) fills a config directory of its own, and
    // copies the generated files into it.
    (tasks.findByName("wasmJsBrowserTest") as? KotlinJsTest)?.takeIf { it.testFramework is KotlinKarma }
        ?.dependsOn(generateKarmaTimeouts, generateKarmaOrphanGuard, generateKarmaLineReporter)
    // The config directory, for EVERY Karma task: `build/karma-config.d` for wasmJsBrowserTest, and
    // `build/karma-<run>.d` for an extra test run's wasmJsBrowser<Run>Test. KGP does not make it an
    // input, so an edited fragment left the test task UP-TO-DATE and was never exercised (#3608).
    // KotlinKarma keeps the directory private, so a declared input can only be trusted to name the
    // one Karma reads if both are set here, from one value. A run that never fills its directory
    // fails on the missing input. Relative paths, so two checkouts still share a build cache entry.
    // `.github/scripts/karma-config-input-control.sh` is the positive control.
    tasks.withType<KotlinJsTest>().configureEach {
        val karma = testFramework as? KotlinKarma ?: return@configureEach
        val run = name.removePrefix("wasmJsBrowser").removeSuffix("Test").lowercase().ifEmpty { "config" }
        val configDirectory = layout.buildDirectory.dir("karma-$run.d")
        karma.useConfigDirectory(configDirectory.get().asFile)
        inputs.dir(configDirectory).withPropertyName("karmaConfigDirectory").withPathSensitivity(PathSensitivity.RELATIVE)
    }
    // The result count, for EVERY Karma task rather than one by name: a run whose reporter is
    // wrapped but whose count nobody checks is the silent drop #3605 exists to end. A Karma task
    // whose config directory lacks line-reporter.js leaves no count file, so the verify reds it.
    tasks.withType<KotlinJsTest>().configureEach {
        val karma = testFramework as? KotlinKarma ?: return@configureEach
        // Two Karma tasks of one module share its npm project directory, the Karma working
        // directory, so they share karma.conf.js and this count file. The build-wide mutex is held
        // for a task's whole execution, reset and verify included, so neither can read the other's:
        // measured without it, :kuilt-identity's ChromeHeadless task ran in WebKit.
        usesService(browserTestSerializer)
        val countFile = karma.workingDir.get().asFile.resolve(GenerateKarmaLineReporter.COUNT_FILE_NAME)
        doFirst(ResetKarmaResultCount(countFile))
        doLast(VerifyKarmaResultCount(countFile, reports.junitXml.outputLocation.get().asFile))
    }
}

// ABI gate off macOS (#2684). A cinterop on ANY compilation of a native target, test included,
// blocks klib cross-compilation for that target (KGP's KotlinNativeTarget
// .crossCompilationOnCurrentHostSupported is `compilations.none { it.cinterops.isNotEmpty() }`),
// so off macOS KGP cannot build this module's Apple klibs. It then INFERS
// their dump from the targets it can build, which for these modules is wasmJs alone: a wasm-only
// declaration (`:kuilt-warp-runtime`'s `BrowserWasmRuntime`) lands in the Apple targets and the
// check goes red with no code change. KGP's own KDoc on keepLocallyUnsupportedTargets calls this
// incorrect inference. So for such a module the ABI tasks run only on macOS: the PR build
// (Linux) skips them, and apple-nightly.yml's `abi` job checks the whole module, JVM and Android
// included. `updateKotlinAbi` is skipped too, with a warning, so a Linux refresh cannot commit
// the inferred dump. The signal is the cinterop itself rather than a list of module paths, so a
// new cinterop module is covered the day it lands. Today it selects :kuilt-nw,
// :kuilt-otel-logging and :kuilt-warp-runtime.
//
// Lazy, because the module's own build script declares its cinterops after this plugin runs: the
// first cinterop to appear installs the gate, once per module. The check and update tasks are
// reached through abiValidation's own providers, which follow KGP's registration, rather than by
// a name match that a KGP rename would leave selecting nothing, letting a Linux `updateKotlinAbi`
// write the inferred dump. KGP exposes no provider for `internalDumpKotlinAbi`, so it is skipped only if
// present by that name: skipping it merely saves the dump work, since the check and update that
// consume it are already skipped. The host is read through a provider inside `onlyIf`, which
// the configuration cache serializes, rather than by an eager System.getProperty. Everything sits
// inside `run` so the `onlyIf` lambdas capture locals, never the script object.
@OptIn(ExperimentalAbiValidation::class)
run {
    val hostIsMac = providers.systemProperty("os.name").map { it.startsWith("Mac") }
    val modulePath = project.path
    val reason = "$modulePath has a cinterop, so its Apple ABI is checked on macOS only"
    val projectTasks = project.tasks
    val abi = kotlin.abiValidation
    var installed = false
    kotlin.targets.withType<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>().configureEach {
        compilations.configureEach {
            cinterops.configureEach {
                if (!installed) {
                    installed = true
                    abi.checkTaskProvider.configure { onlyIf(reason) { hostIsMac.get() } }
                    abi.updateTaskProvider.configure {
                        onlyIf(reason) { task ->
                            val onMac = hostIsMac.get()
                            if (!onMac) {
                                task.logger.warn(
                                    "Skipping $modulePath:updateKotlinAbi off macOS: its Apple dump would be " +
                                        "inferred from wasmJs. Run it on a Mac, or " +
                                        "`gh workflow run apple-nightly.yml --ref <branch> -f update_abi=true`.",
                                )
                            }
                            onMac
                        }
                    }
                    if ("internalDumpKotlinAbi" in projectTasks.names) {
                        projectTasks.named("internalDumpKotlinAbi").configure { onlyIf(reason) { hostIsMac.get() } }
                    }
                }
            }
        }
    }
}
