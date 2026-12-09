package us.tractat.kuilt.identity

import kotlin.io.encoding.Base64
import kotlin.jvm.JvmInline

/**
 * An origin a passkey's assertion may name beyond `https://<rpId>`, which a verifier accepts only when
 * its configuration lists it: today only an Android app's, `android:apk-key-hash:` followed by the
 * unpadded base64url of the SHA-256 of the app's signing certificate.
 *
 * An Android app's Credential Manager writes that origin into the client data itself, for every
 * assertion the app asks for, and never `https://<rpId>`; the app cannot set it. So the passkey's own
 * origin rule ([WebAuthnSignature]) refuses every native Android assertion, and a consumer whose
 * Android app signs statements lists one value per signing certificate it ships with, debug and
 * release.
 *
 * [value] is exactly `android:apk-key-hash:` and 43 characters of the URL-safe alphabet that decode to
 * 32 bytes and encode back to the same characters: no padding, no standard-alphabet `+` or `/`, and no
 * stray bits in the last character. So a value here is one certificate hash, spelled the one way
 * Android spells it, and an assertion's origin is compared with it as a string, exactly: a prefix,
 * a suffix or a change of case never matches.
 */
@JvmInline
internal value class PasskeyOrigin(val value: String) {
    init {
        require(value.startsWith(ANDROID_APK_KEY_HASH)) {
            "a passkey origin beyond https://<rpId> is an Android app's, \"$ANDROID_APK_KEY_HASH<hash>\", not \"$value\""
        }
        val hash = value.substring(ANDROID_APK_KEY_HASH.length)
        require(certificateHashOrNull(hash) != null) {
            "an Android app's origin names its signing certificate's SHA-256 as $HASH_CHARS characters of unpadded " +
                "base64url, not \"$hash\""
        }
    }

    override fun toString(): String = value

    companion object {
        /** What every Android app's origin starts with. */
        const val ANDROID_APK_KEY_HASH: String = "android:apk-key-hash:"

        /** The SHA-256 of a certificate, in bytes. */
        const val CERTIFICATE_HASH_SIZE: Int = 32

        /** 32 bytes in unpadded base64: 256 bits in 6-bit characters, rounded up. */
        private const val HASH_CHARS = 43

        private val HASH_BASE64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

        /**
         * The origin an Android app signed with the certificate whose SHA-256 is [certificateSha256]
         * writes into its passkey assertions.
         *
         * @throws IllegalArgumentException when [certificateSha256] is not 32 bytes.
         */
        fun androidApp(certificateSha256: ByteArray): PasskeyOrigin {
            require(certificateSha256.size == CERTIFICATE_HASH_SIZE) {
                "a signing certificate's SHA-256 is $CERTIFICATE_HASH_SIZE bytes, not ${certificateSha256.size}"
            }
            return PasskeyOrigin(ANDROID_APK_KEY_HASH + HASH_BASE64.encode(certificateSha256))
        }

        /** The 32 bytes [hash] spells, or `null` unless it is their one unpadded base64url spelling. */
        private fun certificateHashOrNull(hash: String): ByteArray? {
            if (hash.length != HASH_CHARS) return null
            val bytes = try {
                HASH_BASE64.decode(hash)
            } catch (_: IllegalArgumentException) {
                return null
            }
            // The decoder already refuses stray low bits in the last character; re-encoding keeps one spelling per hash without leaning on it.
            return bytes.takeIf { it.size == CERTIFICATE_HASH_SIZE && HASH_BASE64.encode(it) == hash }
        }
    }
}
