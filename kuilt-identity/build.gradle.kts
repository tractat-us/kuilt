import java.lang.reflect.Modifier
import java.net.URLClassLoader
import java.time.Duration
import javax.xml.parsers.DocumentBuilderFactory
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType
import org.jetbrains.kotlin.gradle.targets.js.testing.KotlinJsTest
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeSimulatorTest
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.w3c.dom.Element

plugins {
    id("kuilt.kmp-library")
    alias(libs.plugins.kotlinSerialization)
}

// The wasmJs tests again, in Playwright's WebKit (#3246). Safari and WebKit refuse a compressed
// P-256 `importKey("raw")` (#3232), and every other target accepts it — the JDK, CryptoKit and
// ChromeHeadless — so if `decodeOnCurve` went back to importing the compressed form, only a WebKit
// run would notice. The task exists only under -Pidentity.webkit.tests=true: no WebKit build is
// installed on the Linux runners, and an absent task cannot report a green it never earned.
// Without the flag `:kuilt-identity:wasmJsBrowserWebkitTest` is "task not found", not a skip.
// apple-nightly.yml runs it on macOS after installing the WebKit build the pinned playwright-core
// names.
val runWebkitTests = providers.gradleProperty("identity.webkit.tests").orNull == "true"

// The convention plugin's timeout, orphan-guard and line-reporter files, plus the one that swaps
// the browser. Without the line reporter this run writes no result count, and the plugin's count
// check, which covers every Karma task, fails it (#3605).
val assembleKarmaWebkitConfig = tasks.register<Sync>("assembleKarmaWebkitConfig") {
    from(
        tasks.named("generateKarmaTimeouts"),
        tasks.named("generateKarmaOrphanGuard"),
        tasks.named("generateKarmaLineReporter"),
    )
    from(layout.projectDirectory.dir("karma-webkit.d"))
    into(layout.buildDirectory.dir("karma-webkit.d"))
}

// BrowserPasskeys against a real navigator.credentials (#3958): Chrome with a CDP virtual
// authenticator, which karma-passkey.d/passkey.js adds before the page loads. The test it runs makes
// a passkey and has it sign, and its first assertion is that the browser reports the authenticator,
// so a run without one is red, not green. Without an authenticator `navigator.credentials.create`
// waits for a person, so the test is left out of every other browser run. The task exists only under
// -Pidentity.webauthn.tests=true; without the flag `:kuilt-identity:wasmJsBrowserPasskeyTest` is
// "task not found", never a green skip. It drives the system's Google Chrome.
val runWebAuthnTests = providers.gradleProperty("identity.webauthn.tests").orNull == "true"
val virtualAuthenticatorSuite = "us.tractat.kuilt.identity.BrowserPasskeysVirtualAuthenticatorTest"

val assembleKarmaPasskeyConfig = tasks.register<Sync>("assembleKarmaPasskeyConfig") {
    from(
        tasks.named("generateKarmaTimeouts"),
        tasks.named("generateKarmaOrphanGuard"),
        tasks.named("generateKarmaLineReporter"),
    )
    from(layout.projectDirectory.dir("karma-passkey.d"))
    into(layout.buildDirectory.dir("karma-passkey.d"))
}

// The iOS Keychain store's TCK against the REAL Keychain (#3310), where the PR build runs it over
// FakeKeychain. Two things the default `iosSimulatorArm64Test` cannot give it, both measured on
// #3225: KGP's default `simctl spawn --standalone` has no Keychain at all (errSecNotAvailable,
// -25291), and a booted simulator answers a binary without `keychain-access-groups`
// errSecMissingEntitlement (-34018). So the run is a second test binary, linked with the
// entitlements the way Xcode embeds them for a simulator build, spawned into a device the caller
// has already booted. The binary, its test run and the task exist only under
// -Pidentity.keychain.tests=true, with -Pidentity.keychain.device=<booted UDID>; without the flag
// `:kuilt-identity:iosSimulatorArm64RealKeychainTest` is "task not found", never a green skip.
// apple-nightly.yml boots the simulator and runs it.
val runRealKeychainTests = providers.gradleProperty("identity.keychain.tests").orNull == "true"
// The device key store's TCK over the real Keychain, the persona keys' properties (#3933) included.
val realKeychainSuites = listOf(
    "us.tractat.kuilt.identity.RealKeychainDeviceKeyStoreConformanceTest",
)

kotlin {
    if (runRealKeychainTests) {
        iosSimulatorArm64 {
            binaries.test("realKeychain", listOf(NativeBuildType.DEBUG)) {
                linkerOpts(
                    "-sectcreate", "__TEXT", "__entitlements",
                    layout.projectDirectory.file("real-keychain.entitlements").asFile.absolutePath,
                )
            }
            testRuns.create("realKeychain") {
                setExecutionSourceFrom(binaries.getTest("realKeychain", NativeBuildType.DEBUG))
            }
        }
    }
    if (runWebkitTests) {
        @OptIn(ExperimentalWasmDsl::class)
        wasmJs { browser { testRuns.create("webkit") } }
    }
    if (runWebAuthnTests) {
        @OptIn(ExperimentalWasmDsl::class)
        wasmJs { browser { testRuns.create("passkey") } }
    }
    // The module that declares @IdentityInternalApi is the one place it is not a warning sign.
    compilerOptions { optIn.add("us.tractat.kuilt.identity.IdentityInternalApi") }
    sourceSets {
        // MANUAL appleMain, as in :kuilt-seal, :kuilt-otel-tap and :kuilt-store. The default
        // hierarchy template's appleMain compiles, but Dokka's source-set discovery never registers
        // it once it holds real files, and dokkaGenerateModuleHtml fails with "Cannot find source
        // set with id :kuilt-identity/appleMain". Creating it by hand disables the template, so
        // every Apple intermediate is wired here, and the one jvm and android share; wasmJs needs none.
        val appleMain by creating { dependsOn(commonMain.get()) }
        // iOS keeps the device key in the Keychain and macOS in a file (Decided 28), so each has its
        // own intermediate for its `DeviceKeyStore.platform(appId)`; the store they share is appleMain's.
        val iosMain by creating { dependsOn(appleMain) }
        val macosMain by creating { dependsOn(appleMain) }
        val iosArm64Main by getting { dependsOn(iosMain) }
        val iosSimulatorArm64Main by getting { dependsOn(iosMain) }
        val macosArm64Main by getting { dependsOn(macosMain) }
        // KeyDirectory: java.nio, which both have, so the two file-backed persona key stores judge a
        // failing key directory by one rule.
        val jvmAndAndroidMain by creating { dependsOn(commonMain.get()) }
        jvmMain.get().dependsOn(jvmAndAndroidMain)
        androidMain.get().dependsOn(jvmAndAndroidMain)
        val appleTest by creating { dependsOn(commonTest.get()) }
        val iosTest by creating { dependsOn(appleTest) }
        val macosTest by creating { dependsOn(appleTest) }
        val iosArm64Test by getting { dependsOn(iosTest) }
        val iosSimulatorArm64Test by getting { dependsOn(iosTest) }
        val macosArm64Test by getting { dependsOn(macosTest) }

        commonMain.dependencies {
            // PersonaStore's one warning: a forget open could not finish, kept for the next try.
            implementation(libs.kotlin.logging)
            // `api`: `RevocationList.open` takes a `DurableStore` and a `StoreKey`, so a caller names
            // both. Every platform key store also keeps its grants in one (FileDeviceKeyStore in a
            // FileChannelDurableStore). It brings only coroutines and atomicfu, which this module
            // already uses.
            api(project(":kuilt-store"))
            // `api`: a persona statement's causal fields name `ReplicaId` and `Dot` in the public
            // surface (CausalFields.Device.dot, ContextEntry.replica, DidKey.replica). :kuilt-crdt
            // depends only on kotlinx-serialization and :kuilt-math, so no cycle forms.
            api(project(":kuilt-crdt"))
            // The primitives are cryptography-kotlin's, except SHA-256, which is KotlinCrypto's
            // (below); this module composes them and owns no cryptographic math beyond
            // decompressing a point (ionspin, below).
            // `implementation`, not `api`: no cryptography-kotlin type appears in the public surface.
            implementation(libs.cryptography.core)
            // `api`: the device's `DidKey` name is `@Serializable` in the public surface.
            api(libs.kotlinx.serialization.core)
            // For `currentCoroutineContext().ensureActive()`, telling this coroutine's own cancellation
            // from one a provider minted (providerCall), per kuilt's exception rule; and for the
            // `Mutex` InMemoryDeviceKeyStore holds across first-key generation.
            implementation(libs.kotlinx.coroutines.core)
            // For `RevocationList`'s `reentrantLock`: a revocation is a read-modify-write that never
            // suspends, so a plain lock guards it and a `Mutex` would buy nothing.
            implementation(libs.kotlinx.atomicfu)
            // Only for `decompress`: checking that a did:key's x has a point on P-256 and computing
            // its y, so every provider imports the 65-byte uncompressed point. Safari's WebCrypto
            // refuses compressed import (#3232) and JDK's compressed decoder never checks the curve
            // (#3201), so it runs here, in common code, and every provider gets the same answer.
            // Pure Kotlin on every target, as in :kuilt-deal.
            implementation(libs.ionspin.bignum)
            // `Sha256`: a synchronous SHA-256 on every target, for hashing statements in plain
            // functions. WebCrypto's digest is a promise, so cryptography-kotlin's hasher suspends
            // on wasmJs. Pure Kotlin, as in :kuilt-deal; no type of it is in the public surface.
            implementation(libs.kotlincrypto.hash.sha2)
            // Reading a stored JWK's own x and y (SoftwareDeviceKey.readBack): the providers disagree
            // about a private JWK's public half, so the name is read here. Already on every runtime
            // classpath through cryptography-kotlin's JWK codec.
            implementation(libs.kotlinx.serialization.json)
        }
        // One provider per platform, each a thin wrapper over the platform's own implementation.
        // Chosen explicitly in `platformProvider()` rather than via `CryptographyProvider.Default`,
        // which a consumer can replace process-wide with `CryptographySystem.setDefaultProvider`.
        jvmMain.dependencies {
            implementation(libs.cryptography.provider.jdk)
            // FileDeviceKeyStore's one warning: a key it could not read back, replaced.
            implementation(libs.kotlin.logging)
        }
        androidMain.dependencies {
            implementation(libs.cryptography.provider.jdk)
            // The Keystore signs in DER; DeviceKey.sign returns raw r ‖ s. The library's DER codec
            // reads the ECDSA-Sig-Value (derSignatureToRaw), so the conversion is encoding work only.
            implementation(libs.cryptography.serialization.asn1)
            implementation(libs.cryptography.serialization.asn1.modules)
            // AndroidKeystoreDeviceKeyStore's one warning: a Keystore key it could not use, replaced.
            implementation(libs.kotlin.logging)
        }
        appleMain.dependencies {
            implementation(libs.cryptography.provider.cryptokit)
            // The Apple stores' one warning: a stored key they could not read back, replaced.
            implementation(libs.kotlin.logging)
        }
        wasmJsMain.dependencies {
            implementation(libs.cryptography.provider.webcrypto)
            // WebCryptoDeviceKeyStore's one warning: a stored key pair it could not use, replaced.
            implementation(libs.kotlin.logging)
        }

        commonTest.dependencies {
            implementation(project(":kuilt-test"))
            // DeviceKeyStoreConformanceSuite. `:kuilt-conformance` api's THIS module in its main
            // source set; this is a test-only edge back, so the graph stays acyclic, as in :kuilt-store.
            implementation(project(":kuilt-conformance"))
            // fakeKeyStore, for DeviceProofGateTest: a gate on it checks signatures without waiting
            // on WebCrypto, so it runs on virtual time on wasmJs. Another test-only edge back, as above.
            implementation(project(":kuilt-identity-test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.kotlinx.serialization.cbor)
        }
        androidUnitTest.dependencies {
            // AndroidKeystoreDeviceKeyStore's tests build a real KeyGenParameterSpec and throw a real
            // KeyPermanentlyInvalidatedException; android.jar's stubs throw "Stub!" for both.
            implementation(libs.robolectric)
            // Compile scope: kotlin-logging needs an SLF4J backend on the Android unit-test variant, as in
            // :kuilt-session, and AndroidKeystoreDeviceKeyStoreTest reads the replacement warning off a
            // Logback ListAppender, as FileDeviceKeyStoreTest does.
            implementation(libs.logback)
        }
        // The Android Keystore store against a REAL `AndroidKeyStore` provider, on a device or an emulator
        // (#3226): the androidUnitTest suites above run over FakeKeystore, which reads AOSP but measures
        // nothing. Its own tree, not commonTest's, so a device run is these classes alone. Run it with
        // `:kuilt-identity:connectedDebugAndroidTest`; nothing in `build` or `check` does, since a PR
        // runner has no device. `check` compiles it, through the wiring further down.
        getByName("androidInstrumentedTest").dependencies {
            implementation(project(":kuilt-conformance"))
            implementation(project(":kuilt-test"))
            implementation(libs.kotlin.testJunit)
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.androidx.test.runner)
        }
        jvmTest.dependencies {
            // Compile scope: FileDeviceKeyStoreTest reads the replacement warning off a Logback
            // ListAppender, the line an operator would actually see.
            implementation(libs.logback)
            // DeviceProofGateConstructionTest reads the gate's builders through Kotlin reflection,
            // which sees a defaulted parameter and a suspend factory where Java reflection does not.
            implementation(kotlin("reflect"))
            // PersonaStoreLincheckTest: Lincheck model-checks the store's interleavings on the JVM (#4072).
            implementation(libs.lincheck)
        }
        // For the WebKit run above, declared whatever the flag so the shared yarn.lock does not
        // change with it. playwright-core downloads no browser on install; its version fixes which
        // WebKit build `playwright-core install webkit` fetches and karma-webkit.d/webkit.js runs.
        wasmJsTest.dependencies {
            implementation(devNpm("playwright-core", "1.65.0"))
        }
    }
}

dependencies {
    constraints {
        // cryptography-core 0.6.0 asks for kotlinx-io 0.9.0, whose wasmJs Node interop contains
        // `import.meta`; a browser bundle (Karma's webpack here, and a consumer's) then fails with
        // "Cannot use 'import.meta' outside a module" before any test runs. The version the rest of
        // kuilt pins has none. A constraint rather than a dependency: this module never touches
        // kotlinx-io itself, and the constraint is published, so consumers get the fixed one too.
        add("commonMainImplementation", libs.kotlinx.io.core) {
            because("kotlinx-io 0.9.0's wasmJs import.meta breaks browser bundles")
        }
    }
}

if (runWebkitTests) {
    tasks.named<KotlinJsTest>("wasmJsBrowserWebkitTest") {
        dependsOn(assembleKarmaWebkitConfig)
        // The build-wide browser-test mutex the convention plugin gives wasmJsBrowserTest. Beyond
        // load, both tasks write the same karma.conf.js into the module's npm package directory,
        // so run side by side one reads the other's: measured, ChromeHeadless's task ran in WebKit.
        usesService(gradle.sharedServices.registrations.getByName("browserTestSerializer").service)
        useKarma {
            // A placeholder Karma insists on; karma-webkit.d/webkit.js replaces the browser list.
            useChromeHeadless()
            useConfigDirectory(layout.buildDirectory.dir("karma-webkit.d").get().asFile)
        }
        filter.apply {
            // These arms ask the PROVIDER to import a compressed point directly, to record which
            // engines can. WebKit cannot (#3232): that is the finding the module was rebuilt around,
            // not a regression. This run guards the module's own import path, which the other tests
            // here go through.
            excludeTestsMatching("*CompressedPointProbeTest.compressedImportRoundTripsToTheSamePoint")
            excludeTestsMatching("*CompressedPointProbeTest.importedCompressedKeyVerifies")
            excludeTestsMatching("*CompressedPointProbeTest.knownCompressedPointDecodesOnEveryTarget")
            excludeTestsMatching(virtualAuthenticatorSuite)
        }
    }
}

// Every browser run but the passkey one leaves the virtual-authenticator suite out: with no
// authenticator, its create would wait for a person.
tasks.named<KotlinJsTest>("wasmJsBrowserTest") {
    filter.excludeTestsMatching(virtualAuthenticatorSuite)
}

if (runWebAuthnTests) {
    tasks.named<KotlinJsTest>("wasmJsBrowserPasskeyTest") {
        description = "Runs BrowserPasskeys against Chrome with a CDP virtual authenticator (#3958)."
        dependsOn(assembleKarmaPasskeyConfig)
        // The launcher is what adds the authenticator, so an edit to it must rerun the test.
        inputs.files(assembleKarmaPasskeyConfig).withPropertyName("karmaPasskeyConfig")
        // The build-wide browser-test mutex, as for the WebKit run: each task writes the same karma.conf.js.
        usesService(gradle.sharedServices.registrations.getByName("browserTestSerializer").service)
        useKarma {
            // A placeholder Karma insists on; karma-passkey.d/passkey.js replaces the browser list.
            useChromeHeadless()
            useConfigDirectory(layout.buildDirectory.dir("karma-passkey.d").get().asFile)
        }
        filter.includeTestsMatching(virtualAuthenticatorSuite)
    }
}

// The real-Keychain suites need a booted device and an entitled binary, so the default run, which
// has neither, leaves them out. It still COMPILES there, in every PR build.
tasks.named<KotlinNativeSimulatorTest>("iosSimulatorArm64Test") {
    realKeychainSuites.forEach { filter.excludeTestsMatching(it) }
}

if (runRealKeychainTests) {
    val bootedDevice = providers.gradleProperty("identity.keychain.device").orNull?.takeIf { it.isNotBlank() }
        ?: error("-Pidentity.keychain.tests=true needs -Pidentity.keychain.device=<UDID of a booted iOS simulator>")
    tasks.named<KotlinNativeSimulatorTest>("iosSimulatorArm64RealKeychainTest") {
        description = "Runs the iOS Keychain store's TCK against the real Keychain of a booted simulator (#3310)."
        device.set(bootedDevice)
        // `simctl spawn <udid>` into the booted device, not KGP's default `--standalone`, which has
        // no Keychain.
        standalone.set(false)
        realKeychainSuites.forEach { filter.includeTestsMatching(it) }
        // The Keychain is state outside the build: the same inputs are no evidence that it still
        // answers as it did, so the task never counts as up to date.
        outputs.upToDateWhen { false }
        // The receipt is the XML, not the green: a filter matching nothing, or a suite whose rows
        // all came back skipped, exits 0. Count each suite's rows in this run's results, after
        // clearing the last run's so a stale file cannot answer for this one.
        val results = reports.junitXml.outputLocation.get().asFile
        val suites = realKeychainSuites
        doFirst { results.deleteRecursively() }
        doLast {
            val text = results.listFiles { file -> file.extension == "xml" }.orEmpty().joinToString("") { it.readText() }
            // Each suite must report rows of its own: one suite's rows do not answer for the other's.
            suites.forEach { suite ->
                // KGP prefixes the classname with the test run's task name
                // (`iosSimulatorArm64RealKeychainTest.us.tractat…`), so match the suite as its suffix.
                val rows = Regex(
                    """<testcase\b[^>]*\bclassname="(?:[^"]*\.)?${Regex.escape(suite)}"[^>]*?(?:/>|>.*?</testcase>)""",
                    RegexOption.DOT_MATCHES_ALL,
                ).findAll(text).map { it.value }.toList()
                val skipped = rows.count { "<skipped" in it }
                if (rows.isEmpty() || skipped > 0) {
                    throw GradleException(
                        "real-Keychain run: $suite reported ${rows.size} rows, $skipped of them skipped, in $results. " +
                            "The suite did not run against the Keychain.",
                    )
                }
                logger.lifecycle("real-Keychain run: $suite executed ${rows.size} rows against the Keychain")
            }
        }
    }
}

// The device run (#3226): `./gradlew :kuilt-identity:connectedDebugAndroidTest` with a device or an
// emulator attached. AndroidJUnitRunner runs the androidInstrumentedTest classes against the real
// AndroidKeyStore provider. The plain runner, with no SLF4J provider and no kotlin-logging system
// property, so the run is an app that chose neither: the module's own slf4j-api is what keeps its
// first logger from throwing NoClassDefFoundError (#3744).
android {
    defaultConfig { testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }
}

// The device classes run nowhere a PR builds, so `check` at least compiles them: lint reads their
// source and compiles none of it, so without this they could stop compiling and nothing would say so.
tasks.named("check") { dependsOn("compileDebugAndroidTestKotlinAndroid") }

// Which rows each device's result file must hold, by name (#4174). AGP reports a connected run that
// executed nothing as a success, so without this an un-run class reads as green. The rows are read
// off the compiled device classes, inherited ones included: every `@Test` of every concrete class,
// which is what AndroidJUnitRunner goes looking for in the APK. So a test added here, or to a
// conformance suite a device class extends, is expected from the moment it compiles. This was a
// number typed in by hand, and three times a new conformance row made it wrong and kept the nightly red.
// Names, not a count, so the failure says which rows are missing, and one row cannot stand in for another.
//
// What it cannot see: a device class deleted from the source tree, which is then not expected either.
// A row an assumption skipped still counts as run, and the report names every skipped row, so a
// device that could not reach a rig says so. A run filtered to one class reds here by design.
object DeviceRows {
    /** `class.method` for every test in [classDirs], resolved against [libraries] without initialising a class. */
    fun expected(classDirs: Iterable<File>, libraries: Iterable<File>): Set<String> {
        val urls = (classDirs + libraries).map { it.toURI().toURL() }.toTypedArray()
        return URLClassLoader(urls, ClassLoader.getPlatformClassLoader()).use { loader ->
            // Loaded by name first: the JVM silently drops an annotation whose class it cannot find.
            val test = loader.loadClass("org.junit.Test").asSubclass(Annotation::class.java)
            classDirs.flatMap { dir ->
                dir.walkTopDown().filter { it.extension == "class" }
                    .map { it.relativeTo(dir).invariantSeparatorsPath.removeSuffix(".class").replace('/', '.') }
                    .map { Class.forName(it, false, loader) }
                    .filterNot { Modifier.isAbstract(it.modifiers) }
                    .flatMap { type -> type.methods.filter { it.isAnnotationPresent(test) }.map { "${type.name}.${it.name}" } }
                    .toList()
            }.toSet()
        }.also { check(it.isNotEmpty()) { "device run: no test in the compiled device classes under $classDirs" } }
    }

    /** Fails unless every result file under [dir] was written since [startedAt] and holds exactly [expected]; returns a line per file. */
    fun verify(dir: File, startedAt: Long, expected: Set<String>): List<String> {
        val files = dir.walkTopDown().filter { it.isFile && it.name.startsWith("TEST-") && it.extension == "xml" }.toList()
        check(files.isNotEmpty()) { "device run: no result file under $dir, so nothing ran" }
        return files.map { file ->
            check(file.lastModified() >= startedAt) { "device run: $file predates this run, so it is stale" }
            val cases = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
                .getElementsByTagName("testcase")
            val rows = (0 until cases.length).map { cases.item(it) as Element }
                .associateBy { "${it.getAttribute("classname")}.${it.getAttribute("name")}" }
            val missing = expected - rows.keys
            val unexpected = rows.keys - expected
            check(missing.isEmpty() && unexpected.isEmpty()) {
                "device run: ${file.name} does not hold the ${expected.size} rows the device classes declare." +
                    missing.joinToString("") { "\n  did not run: $it" } +
                    unexpected.joinToString("") { "\n  ran, but is in no compiled device class: $it" }
            }
            val skipped = rows.filterValues { it.getElementsByTagName("skipped").length > 0 }.keys
            "device run: ${file.name}: all ${rows.size} expected rows, ${skipped.size} skipped" +
                if (skipped.isEmpty()) "" else ": " + skipped.joinToString()
        }
    }
}

val deviceTestCompile = provider { tasks.named<KotlinCompile>("compileDebugAndroidTestKotlinAndroid").get() }
val deviceTestClasses = files(deviceTestCompile.flatMap { it.destinationDirectory })
val deviceTestLibraries = files(deviceTestCompile.map { it.libraries })

tasks.matching { it.name == "connectedDebugAndroidTest" }.configureEach {
    val results = layout.buildDirectory.dir("outputs/androidTest-results/connected/debug")
    val classes = deviceTestClasses
    val libraries = deviceTestLibraries
    inputs.files(classes, libraries).withPropertyName("deviceRowSources")
    var startedAt = 0L
    doFirst { startedAt = System.currentTimeMillis() }
    doLast {
        DeviceRows.verify(results.get().asFile, startedAt, DeviceRows.expected(classes, libraries)).forEach(logger::lifecycle)
    }
}

// The POSITIVE CONTROL for the check above (#4174), in `check` because the check itself runs only
// beside a device. It writes the result file of a run that executed every expected row, which must
// pass, then drops one device class at a time, which must red naming that class's rows.
val verifyDeviceRowsControl = tasks.register("verifyDeviceRowsControl") {
    description = "Proves the device run's row check reds when a device class did not run (#4174)."
    group = "verification"
    val classes = deviceTestClasses
    val libraries = deviceTestLibraries
    val scratch = temporaryDir
    inputs.files(classes, libraries).withPropertyName("deviceRowSources")
    doLast {
        val expected = DeviceRows.expected(classes, libraries)
        fun failureOf(ran: Collection<String>?): String? {
            scratch.deleteRecursively()
            scratch.mkdirs()
            if (ran != null) {
                val cases = ran.joinToString("") { """<testcase name="${it.substringAfterLast('.')}" classname="${it.substringBeforeLast('.')}" time="0.1" />""" }
                scratch.resolve("TEST-control.xml").writeText("<testsuite>$cases</testsuite>")
            }
            return try {
                DeviceRows.verify(scratch, startedAt = 0L, expected)
                null
            } catch (e: IllegalStateException) {
                e.message
            }
        }
        failureOf(expected)?.let { error("control: a run of every expected row was refused: $it") }
        check(failureOf(null) != null) { "control: a run with no result file passed" }
        val byClass = expected.groupBy { it.substringBeforeLast('.') }
        check(byClass.size > 1) { "control: dropping one class of $byClass is dropping the whole run" }
        byClass.forEach { (type, rows) ->
            val failure = checkNotNull(failureOf(expected - rows.toSet())) { "control: a run without $type passed" }
            val unnamed = rows.filterNot { "did not run: $it" in failure }
            check(unnamed.isEmpty()) { "control: a run without $type was refused without naming $unnamed: $failure" }
            logger.lifecycle("control: a run without $type reds, naming its ${rows.size} rows")
        }
    }
}
tasks.named("check") { dependsOn(verifyDeviceRowsControl) }

// The persona model checker's heavy runs (#3919). `jvmTest` runs PersonaModelCheckerTest at
// DEFAULT_BOUND and excludes PersonaModelCheckerDeepTest and PersonaModelCheckerNightlyTest, whose
// full runs take minutes each. They run only in personaModelCheckDeep, which exists only under
// -Ppersona.modelcheck.deep=true, so without the flag it is "task not found", never a green skip.
// apple-nightly.yml runs the nightly class through it each night (#4022); the deep class is by hand.
// -Ppersona.modelcheck.bound=keys,statements (default 4,6), -Ppersona.modelcheck.graceWindows=false
// (v1's null-grace space), -Ppersona.modelcheck.heap (default 8g), -Ppersona.modelcheck.tests
// (a test filter, default the whole deep class), -Ppersona.modelcheck.scenarios=false (countTable
// without the scenarios; sixRulesTable also takes a comma-separated list of scenario names),
// -Ppersona.modelcheck.shapes=<Feature,…> and
// -Ppersona.modelcheck.scenarioBound=keys,statements and -Ppersona.modelcheck.sixOnly=true tune it.
val sixRulesClass = "us.tractat.kuilt.identity.SixRulesModelCheckTest"
val proofGateClass = "us.tractat.kuilt.identity.DeviceProofGateConstructionTest"
tasks.named<Test>("jvmTest") {
    filter.excludeTestsMatching("us.tractat.kuilt.identity.PersonaModelCheckerDeepTest")
    filter.excludeTestsMatching("us.tractat.kuilt.identity.PersonaModelCheckerNightlyTest")
    // PersonaStore's Lincheck classes run in no build and no nightly while #4116 refines their model;
    // personaStoreLincheckDeep, below, runs them by hand. At their default budget they guarded no
    // forget race: with the forget check removed, for mints or for every write, both stayed green,
    // and the deterministic PersonaStoreMintRetryTest and PersonaStoreOverlappingForgetsTest red.
    filter.excludeTestsMatching("us.tractat.kuilt.identity.PersonaStoreLincheckTest")
    filter.excludeTestsMatching("us.tractat.kuilt.identity.PersonaStoreWholeDeviceLincheckTest")
    filter.excludeTestsMatching("us.tractat.kuilt.identity.*LincheckDeepTest")
    // Runs in sixRulesModelCheck, below, under its own timeout (#4097).
    filter.excludeTestsMatching(sixRulesClass)
    // Runs in deviceProofGateConstruction, below, the one task that takes the ABI dumps as inputs (#4132).
    filter.excludeTestsMatching(proofGateClass)
}
// SixRulesModelCheckTest, the six rules' gate, in a task of its own (#4097). It was two-thirds of
// jvmTest, and on a slow runner jvmTest crossed the root build's 15-minute timeout: the work is
// the same every run, but runner speed varied 2.9×, and SixRules alone took up to ~610 s. Its own
// task gets its own timeout: 20 minutes, about twice the slowest measured run, still well short of
// build-jvm's 60-minute job limit, so a real hang is still killed with time left to upload results.
// Not gated: it is in `check`, so PR CI's `./gradlew build` runs it, and it always exists.
// Two differences from jvmTest, both checked: Kover does not attach its agent to a hand-registered
// task, which changes nothing for a single-threaded checker but leaves this class out of the
// coverage report; and its results directory holds one class, so the root build's
// verifyTestResultParity lists it as a single-suite run rather than a target.
val sixRulesModelCheck = tasks.register<Test>("sixRulesModelCheck") {
    description = "Runs SixRulesModelCheckTest, the six rules' model-check gate, with its own timeout (#4097)."
    group = "verification"
    val jvmTest = tasks.named<Test>("jvmTest").get()
    testClassesDirs = jvmTest.testClassesDirs
    classpath = jvmTest.classpath
    filter.includeTestsMatching(sixRulesClass)
    // Set here, after the root build's 15 minutes: configureEach actions registered earlier run first.
    timeout.set(Duration.ofMinutes(20))
}
tasks.named("check") { dependsOn(sixRulesModelCheck) }
// DeviceProofGateConstructionTest, in a task of its own (#4132). It reads every module's committed
// ABI dumps for a builder of a device-proof gate, so the dumps must be inputs of whatever task runs
// it: a builder added in another module then re-runs it rather than being served the cached green
// of a classpath that never changed. As inputs of jvmTest they re-ran all of identity's tests,
// about 320 s, on any public-API change anywhere, for a class that takes about a second. Here they
// re-run that class alone. One tree per module's own `api/` directory, never one at the repo root:
// a root tree also fingerprints every top-level directory its leading `*` can enter, so the root
// `.kotlin` or `build` appearing between two runs re-ran this test and redded the stamp-invariance
// check (#4112). Not gated, and in `check`, as sixRulesModelCheck is; its results directory holds
// one class, so verifyTestResultParity lists it as a single-suite run.
val deviceProofGateConstruction = tasks.register<Test>("deviceProofGateConstruction") {
    description = "Runs DeviceProofGateConstructionTest over every module's committed ABI dumps (#4132)."
    group = "verification"
    val jvmTest = tasks.named<Test>("jvmTest").get()
    testClassesDirs = jvmTest.testClassesDirs
    classpath = jvmTest.classpath
    filter.includeTestsMatching(proofGateClass)
    inputs.files(
        rootProject.subprojects.map { module ->
            fileTree(module.projectDir.resolve("api")) { include("jvm/*.api", "*.klib.api") }
        },
    )
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("abiDumps")
}
tasks.named("check") { dependsOn(deviceProofGateConstruction) }
if (providers.gradleProperty("persona.modelcheck.deep").orNull == "true") {
    val deepBound = providers.gradleProperty("persona.modelcheck.bound").orElse("4,6")
    val deepGrace = providers.gradleProperty("persona.modelcheck.graceWindows").orElse("true")
    val deepHeap = providers.gradleProperty("persona.modelcheck.heap").orElse("8g")
    val deepTests = providers.gradleProperty("persona.modelcheck.tests").orElse("us.tractat.kuilt.identity.PersonaModelCheckerDeepTest")
    val jvmTest = tasks.named<Test>("jvmTest")
    tasks.register<Test>("personaModelCheckDeep") {
        description = "Runs the persona model checker's heavy runs at a chosen bound."
        group = "verification"
        testClassesDirs = jvmTest.get().testClassesDirs
        classpath = jvmTest.get().classpath
        filter.includeTestsMatching(deepTests.get())
        systemProperty("persona.modelcheck.bound", deepBound.get())
        systemProperty("persona.modelcheck.graceWindows", deepGrace.get())
        systemProperty("persona.modelcheck.threads", providers.gradleProperty("persona.modelcheck.threads").orElse("4").get())
        systemProperty("persona.modelcheck.scenarios", providers.gradleProperty("persona.modelcheck.scenarios").orElse("true").get())
        // Feature names the deep bound generates, comma-separated ("" for each run's default), and a
        // keys,statements bound every scenario runs at instead of its own ("" for its own).
        systemProperty("persona.modelcheck.shapes", providers.gradleProperty("persona.modelcheck.shapes").orElse("").get())
        systemProperty("persona.modelcheck.scenarioBound", providers.gradleProperty("persona.modelcheck.scenarioBound").orElse("").get())
        systemProperty("persona.modelcheck.sixOnly", providers.gradleProperty("persona.modelcheck.sixOnly").orElse("false").get())
        maxHeapSize = deepHeap.get()
        // The root build's 15-minute hang guard is sized for a module's tests, not for a deep bound.
        timeout.set(Duration.ofMinutes(providers.gradleProperty("persona.modelcheck.minutes").orElse("50").get().toLong()))
        testLogging { showStandardStreams = true }
        outputs.upToDateWhen { false }
    }
    // PersonaStore's Lincheck classes, by hand only (#4116): at PersonaStoreLincheckHarness.DEEP by
    // default, or the classes -Ppersona.lincheck.tests names, such as the DEFAULT-budget
    // us.tractat.kuilt.identity.PersonaStoreLincheckTest. No build and no nightly runs this task. It
    // has no Kover agent, which changes what Lincheck instruments (#4116).
    tasks.register<Test>("personaStoreLincheckDeep") {
        description = "Model-checks PersonaStore with Lincheck, by hand (#4116)."
        group = "verification"
        testClassesDirs = jvmTest.get().testClassesDirs
        classpath = jvmTest.get().classpath
        filter.includeTestsMatching(providers.gradleProperty("persona.lincheck.tests").orElse("us.tractat.kuilt.identity.*LincheckDeepTest").get())
        timeout.set(Duration.ofMinutes(providers.gradleProperty("persona.modelcheck.minutes").orElse("90").get().toLong()))
        testLogging { showStandardStreams = true }
        outputs.upToDateWhen { false }
    }
}
