package us.tractat.kuilt.identity

import org.kotlincrypto.hash.sha2.SHA256

/**
 * SHA-256 as a plain function, the same on every target.
 *
 * The platform providers' digests are not usable here: WebCrypto's `digest` is a promise, so
 * cryptography-kotlin's hasher suspends on wasmJs, and a statement hashed inside a plain function
 * running on virtual time would leave it. KotlinCrypto's implementation is pure Kotlin and
 * synchronous everywhere, as `:kuilt-deal` already uses it.
 */
internal object Sha256 {
    /** The 32-byte digest of [bytes]. A fresh hasher per call: KotlinCrypto's are not thread-safe. */
    fun digest(bytes: ByteArray): ByteArray = SHA256().digest(bytes)
}
