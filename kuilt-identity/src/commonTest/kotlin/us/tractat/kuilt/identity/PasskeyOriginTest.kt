package us.tractat.kuilt.identity

import us.tractat.kuilt.identity.WebAuthnVectors.ANDROID_RELEASE_CERT_SHA256
import us.tractat.kuilt.identity.WebAuthnVectors.ANDROID_RELEASE_ORIGIN
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

/** A [PasskeyOrigin] holds one Android certificate hash, spelled the one way Android spells it, or nothing. */
class PasskeyOriginTest {
    @Test
    fun anAndroidAppsOriginIsTheUnpaddedBase64urlOfItsCertificateHash() {
        val fromHash = PasskeyOrigin.androidApp(ANDROID_RELEASE_CERT_SHA256.hexToByteArray())
        val fromValue = PasskeyOrigin(ANDROID_RELEASE_ORIGIN)
        val other = PasskeyOrigin.androidApp(ByteArray(32))
        assertAll(
            { assertEquals(ANDROID_RELEASE_ORIGIN, fromHash.value) },
            { assertEquals(fromValue, fromHash) },
            { assertEquals("android:apk-key-hash:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", other.value) },
            { assertNotEquals(fromValue, other) },
        )
    }

    @Test
    fun aMalformedOriginIsRefused() {
        val hash = ANDROID_RELEASE_ORIGIN.removePrefix(PasskeyOrigin.ANDROID_APK_KEY_HASH)
        // The release hash ends in `g`, 100000 in binary, whose low two bits are padding; `h` sets one of them.
        val strayBits = ANDROID_RELEASE_ORIGIN.dropLast(1) + "h"
        val malformed = mapOf(
            "empty" to "",
            "the web origin" to "https://personas.example",
            "the prefix alone" to PasskeyOrigin.ANDROID_APK_KEY_HASH,
            "the hash alone" to hash,
            "an upper-case prefix" to PasskeyOrigin.ANDROID_APK_KEY_HASH.uppercase() + hash,
            "a character short" to ANDROID_RELEASE_ORIGIN.dropLast(1),
            "a character over" to ANDROID_RELEASE_ORIGIN + "A",
            "padded" to "$ANDROID_RELEASE_ORIGIN=",
            "the standard alphabet" to PasskeyOrigin.ANDROID_APK_KEY_HASH + "+".repeat(43),
            "stray low bits" to strayBits,
            "a space before" to " $ANDROID_RELEASE_ORIGIN",
        )
        assertAll(
            { assertEquals(PasskeyOrigin(ANDROID_RELEASE_ORIGIN).value, ANDROID_RELEASE_ORIGIN, "control: the release origin") },
            *malformed.map { (what, value) -> { assertFailsWith<IllegalArgumentException>(what) { PasskeyOrigin(value) }; Unit } }.toTypedArray(),
        )
    }

    @Test
    fun aCertificateHashIsThirtyTwoBytes() {
        assertAll(
            { assertFailsWith<IllegalArgumentException> { PasskeyOrigin.androidApp(ByteArray(31)) } },
            { assertFailsWith<IllegalArgumentException> { PasskeyOrigin.androidApp(ByteArray(33)) } },
            { assertFailsWith<IllegalArgumentException> { PasskeyOrigin.androidApp(ByteArray(0)) } },
        )
    }
}
