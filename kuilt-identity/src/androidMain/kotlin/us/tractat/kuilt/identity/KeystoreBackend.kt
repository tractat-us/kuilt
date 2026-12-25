package us.tractat.kuilt.identity

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.UnrecoverableKeyException
import java.security.spec.ECGenParameterSpec
import javax.crypto.KeyAgreement

/**
 * The Android Keystore, one member per JCA call the store makes and nothing more, so every decision
 * about what a Keystore answer *means* lives in the store, where the tests reach it. A JVM unit test
 * has no `AndroidKeyStore` provider, so this is the seam a fake stands in at.
 *
 * Each member answers exactly as its JCA call does, including where that call hides a failure. The
 * store's correctness rests on knowing which those are. They were read from AOSP and then measured on
 * emulators running Android 11, 14 and 16, by `androidInstrumentedTest` (#3226); emulators keep keys in
 * software, so a phone's TEE or StrongBox may answer differently where KeyMint itself answers:
 *
 * - [getKey] is `KeyStore.getKey(alias, null)`. On Android 12 and later (keystore2) it returns `null`
 *   when the Keystore answered `KEY_NOT_FOUND` (measured: also when the key's blob row alone is gone),
 *   and throws `UnrecoverableKeyException` for the other failures it sees, with the
 *   `android.security.KeyStoreException` as its cause — except a key the Keystore calls permanently
 *   invalidated, rethrown with no cause, and an EC key with no certificate, also no cause. **A stopped
 *   keystore2 is none of these**: measured on Android 14, `getKey` throws a bare `NullPointerException`
 *   (the service lookup returned `null`), with no `KeyStoreException` anywhere in it. A key blob it
 *   cannot decrypt is not seen here at all; it loads, and fails only when it signs. So `null` means no
 *   key, and the store makes one at once. That holds from Android 12, kuilt's `minSdk`: on Android 11
 *   and earlier `getKey` first asked a yes/no "is it there?" that answers "no" on an error (measured: a
 *   stopped daemon answered `null`), so no JCA call there told an absent key from a Keystore that did
 *   not answer.
 * - [getCertificatePublicKey] is `KeyStore.getCertificate(alias)?.publicKey`, which returns `null` both
 *   when there is no certificate and when the Keystore fails: keystore2 catches every
 *   `android.security.KeyStoreException` and returns `null`. So a `null` here never proves the
 *   certificate is gone. Anything else it throws escapes — measured on Android 14, a stopped keystore2
 *   throws the same `NullPointerException` here — which the store reads as a failure and so keeps the key.
 * - [aliases] is `KeyStore.aliases()`, which hides a failure too: when keystore2 answers a listing with an
 *   error the list ends there, empty if that was its first answer, and nothing is thrown. Measured on Android
 *   12, and read from AOSP for 15 to 17. So an alias that is not in it may still be held. A stopped keystore2
 *   throws the same `NullPointerException` here.
 *
 * Deliberately without any member that returns a private key or its bytes: the store reaches the key
 * only as a [KeystoreSigner], so nothing it holds can export the key.
 */
internal interface KeystoreBackend {
    /** `KeyStore.getKey(alias, null)`, as a signer over it; see [KeystoreBackend] for what `null` means. */
    fun getKey(alias: String): KeystoreSigner?

    /** `KeyStore.getCertificate(alias)?.publicKey`: `null` when absent *or* when the Keystore failed. */
    fun getCertificatePublicKey(alias: String): PublicKey?

    /** Makes a new key under [alias] from [keyGenSpec], replacing anything held there. */
    fun generate(alias: String)

    /**
     * Makes a new key under [alias] from [sealingKeyGenSpec], for key agreement alone, replacing
     * anything held there: a persona's sealing key.
     */
    fun generateSealing(alias: String)

    /**
     * Whether the ECDH secret the key under [alias] agrees with [peer] is [expected]: `KeyAgreement`
     * "ECDH" in the Keystore over `KeyStore.getKey(alias, null)`, compared in constant time. `null`
     * where [getKey] would answer `null`, with the meaning it gives that answer; throws where the
     * Keystore refuses, a key not made for agreement included.
     *
     * It answers a yes or no, never the secret, so that no member of this seam returns bytes a key
     * produced other than a signature.
     *
     * On Android 12 and 12L each call can cost the phone a Keystore operation slot for good, whatever it
     * answers; see [agreementMayKeepASlot].
     */
    fun agreesWith(alias: String, peer: PublicKey, expected: ByteArray): Boolean?

    /** `KeyStore.deleteEntry(alias)`. */
    fun delete(alias: String)

    /** `KeyStore.aliases()`: the aliases the Keystore holds an entry under for this app, or fewer when it failed; see [KeystoreBackend]. */
    fun aliases(): List<String>
}

/** Signs with a key the Keystore holds: ECDSA over SHA-256, as the DER `ECDSA-Sig-Value` JCA returns. */
internal fun interface KeystoreSigner {
    fun signDer(message: ByteArray): ByteArray
}

/** The JCA provider name of the Android Keystore. */
internal const val ANDROID_KEYSTORE: String = "AndroidKeyStore"

/** The JCA signature the Keystore key signs with. */
internal const val SIGNATURE_ALGORITHM: String = "SHA256withECDSA"

private const val P256_CURVE_NAME = "secp256r1"

/**
 * What a device key is made from: EC P-256, for signing alone, with SHA-256. Nothing here asks for
 * user authentication, an unlocked screen or StrongBox: a key that could not sign while the phone is
 * locked could not prove a device that reconnects in the background, and StrongBox is absent on many
 * phones.
 */
internal fun keyGenSpec(alias: String): KeyGenParameterSpec =
    KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
        .setAlgorithmParameterSpec(ECGenParameterSpec(P256_CURVE_NAME))
        .setDigests(KeyProperties.DIGEST_SHA256)
        .build()

/**
 * What a persona's sealing key is made from: EC P-256, for key agreement alone (`PURPOSE_AGREE_KEY`,
 * which the Keystore has from Android 12, API 31, kuilt's `minSdk`). As with [keyGenSpec], nothing
 * asks for user authentication, an unlocked screen or StrongBox.
 */
internal fun sealingKeyGenSpec(alias: String): KeyGenParameterSpec =
    KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_AGREE_KEY)
        .setAlgorithmParameterSpec(ECGenParameterSpec(P256_CURVE_NAME))
        .build()

/** The JCA key agreement a sealing key runs. */
internal const val AGREEMENT_ALGORITHM: String = "ECDH"

/** The real Android Keystore. Loaded on first use, so opening a store touches nothing. */
internal object AndroidKeystoreBackend : KeystoreBackend {
    // A failed load is not cached: `lazy` runs its initializer again on the next access.
    private val keyStore: KeyStore by lazy { KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) } }

    override fun getKey(alias: String): KeystoreSigner? {
        val key = keyStore.getKey(alias, null) ?: return null
        // Not reachable through this store, which makes only EC private keys under its alias; a key of
        // another kind there is the alias's contents, so it is reported the way the Keystore reports
        // a key it cannot use as one: an UnrecoverableKeyException with no Keystore cause.
        val privateKey = key as? PrivateKey ?: throw UnrecoverableKeyException("not a private key (${key.algorithm})")
        return KeystoreSigner { message ->
            Signature.getInstance(SIGNATURE_ALGORITHM).run {
                initSign(privateKey)
                update(message)
                sign()
            }
        }
    }

    override fun getCertificatePublicKey(alias: String): PublicKey? = keyStore.getCertificate(alias)?.publicKey

    override fun generate(alias: String) {
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE).run {
            initialize(keyGenSpec(alias))
            generateKeyPair()
        }
    }

    override fun generateSealing(alias: String) {
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE).run {
            initialize(sealingKeyGenSpec(alias))
            generateKeyPair()
        }
    }

    override fun agreesWith(alias: String, peer: PublicKey, expected: ByteArray): Boolean? {
        val key = keyStore.getKey(alias, null) ?: return null
        val privateKey = key as? PrivateKey ?: throw UnrecoverableKeyException("not a private key (${key.algorithm})")
        val secret = KeyAgreement.getInstance(AGREEMENT_ALGORITHM, ANDROID_KEYSTORE).run {
            init(privateKey)
            doPhase(peer, true)
            generateSecret()
        }
        return MessageDigest.isEqual(secret, expected).also { secret.fill(0) }
    }

    override fun delete(alias: String) {
        keyStore.deleteEntry(alias)
    }

    override fun aliases(): List<String> = keyStore.aliases().toList()
}
