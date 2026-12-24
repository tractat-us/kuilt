plugins {
    id("kuilt.kmp-library")
    alias(libs.plugins.kotlinSerialization)
}

// The lattice-law TCK (`LatticeLawSuite`, `LatticeLawHarness`, `CompactableLatticeLawSuite`) and the
// smaller `QuiltedConformanceSuite`: every `Quilted` type, in kuilt or a consumer, binds them from its
// own `commonTest`. They lived in `:kuilt-conformance` until #4132 and #4158, which put
// `:kuilt-identity`, `:kuilt-session`, `:kuilt-raft` and `:kuilt-store` on the test classpath of
// every module that only wanted to check a lattice — so an identity edit re-ran `:kuilt-heddle-core`'s
// whole suite, and every CRDT binding in `:kuilt-conformance`. Its main dependencies are
// `:kuilt-crdt` and kotlin-test, and they must stay that narrow: a project edge added here reaches
// the test classpath of every binding.
//
// `*Probe` — the measuring instruments, gated by -Plattice.vacuity.breakdown=true
// (`VacuityBreakdownProbe`). A probe asserts nothing about any binding, so it is off by default and
// costs a normal run nothing; every number it produces is target-independent (the pool builder is
// seeded), which is why it lives on the JVM alone.
//
// ⚠ EXCLUDED at the task level, not skipped from inside the test (#2621). The probe used to read
// `System.getProperty("lattice.vacuity.breakdown")` and `return` when it was absent, and a `@Test`
// that returns early reports **passed**, not `skipped` — so the results XML said the same thing
// whether the probe had cross-checked all 152 arms against the shipped harness or had done
// nothing — measured: `time="0.011"` self-skipping against `time="1.481"` doing the work, and the
// XML row is identical. The JVM alternative that reports honestly is a JUnit assumption; task-level
// exclusion is preferred here because it is the mechanism every other gated probe in this repo now
// uses, needs no test-framework dependency, and makes an un-run probe *absent* from the XML rather
// than present.
val runVacuityBreakdown = providers.gradleProperty("lattice.vacuity.breakdown").orNull == "true"
tasks.withType<Test>().configureEach {
    // With the flag ON the exclusion is absent, so a command-line `--tests "*VacuityBreakdownProbe*"`
    // include filter runs it (a build-defined exclude would otherwise win over the include and match
    // nothing).
    if (!runVacuityBreakdown) {
        filter { excludeTestsMatching("*Probe") }
    }
}

// Shareable harness: it lives in commonMain so any module's commonTest can subclass it, and it
// therefore exposes kotlin-test as `api`.
kotlin {
    sourceSets {
        commonMain.dependencies {
            api(project(":kuilt-crdt"))
            // The harness asserts byte-level canonicality of encoded CRDT states (#1957), so it needs
            // a concrete BinaryFormat. CBOR matches Quilter's default wire format. `implementation`,
            // not `api`: Cbor appears only inside LatticeLawHarness's private members, so no
            // consumer needs it on their compile classpath (KSerializer itself comes from
            // serialization-core, already api-transitive via :kuilt-crdt).
            implementation(libs.kotlinx.serialization.cbor)
            // This module ships a kotlin-test-based suite in MAIN (not commonTest) so other modules'
            // tests can subclass it. Each platform's main compilation therefore needs the kotlin.test
            // framework backing that is normally auto-wired only for test source sets.
            api(kotlin("test"))
        }
        // JVM & Android resolve kotlin.test.Test via a JUnit typealias — supply it.
        jvmMain.dependencies { api(kotlin("test-junit")) }
        androidMain.dependencies { api(kotlin("test-junit")) }
        commonTest.dependencies {
            // `assertAll`. Test-only, so it never reaches a binding's classpath.
            implementation(project(":kuilt-test"))
        }
    }
}
