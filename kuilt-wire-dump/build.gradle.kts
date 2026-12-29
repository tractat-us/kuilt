// :kuilt-wire-dump — reads the wire formats out of a module's compiled serializers (#4572).
//
// NOT published: a plain kotlinJvm program that `kuilt.kmp-library` runs over each kuilt module, for
// `checkWireFormats` and `updateWireFormats`, and that the root's `verifyWireFormats` runs over all of
// them. It depends on no kuilt module, since every one of them runs it.

plugins {
    alias(libs.plugins.kotlinJvm)
    // The tests dump types of their own.
    alias(libs.plugins.kotlinSerialization)
}

dependencies {
    implementation(libs.kotlinx.serialization.core)
    testImplementation(libs.kotlinx.serialization.cbor)
    testImplementation(libs.kotlin.test)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test { useJUnitPlatform() }
