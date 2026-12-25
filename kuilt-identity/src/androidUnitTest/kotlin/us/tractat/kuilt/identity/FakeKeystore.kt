package us.tractat.kuilt.identity

import java.security.InvalidKeyException
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.UnrecoverableKeyException
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.KeyAgreement

/**
 * A [KeystoreBackend] over JCA's software EC keys that answers the way AOSP's `AndroidKeyStore` does,
 * including where it hides a failure, so a test can leave every state a real Keystore can be found in.
 *
 * Holds each alias's two halves apart, as the Keystore does: a private key and a certificate's public
 * key, either of which may be absent. Faults follow AOSP (read from source, measured on no device):
 *
 * - **[loadFault]** is thrown by [getKey], and while it is set [getCertificatePublicKey] answers `null`
 *   — keystore2's `getCertificate` catches its error and returns `null`, it never throws.
 * - **[certificateLost]** makes [getCertificatePublicKey] alone answer `null` while [getKey] succeeds:
 *   a certificate read that failed after the key read did not.
 * - **[signFault]** is thrown by every signature, as a Keystore failing mid-operation; [damage] makes one
 *   alias's signatures throw for good, as a damaged key does.
 * - **[generateFault]** is thrown once by the next [generate] or [generateSealing], before anything is
 *   stored: a key that was never made, as a crash or a failure mid-generation leaves.
 *
 * - **[deleteFault]** is thrown by [delete], which AOSP's `deleteEntry` throws for any code but a missing key.
 * - **[shortList]** is what [aliases] answers of the aliases held: a list keystore2 failed to give ends where
 *   it failed, with nothing thrown.
 * - **[down]** is thrown by every call, as a stopped keystore2 throws from each: measured on Android 14, a
 *   bare `NullPointerException`.
 *
 * A key holds to its purpose as a Keystore key does: one made by [generate] signs and does not agree,
 * and one made by [generateSealing] agrees and does not sign; the wrong use throws. [agreesWith] answers
 * the faults as [getKey] does, and [signFault] and [damage] fail an agreement as they fail a signature.
 *
 * What it cannot be: the Keystore. It signs in the JVM's own provider, it makes keys the JVM's way rather
 * than from a [android.security.keystore.KeyGenParameterSpec], and the exception each fault carries is
 * AOSP's code as read, not as observed.
 */
internal class FakeKeystore : KeystoreBackend {
    /**
     * One alias's entry. [agreement] is a key made by [generateSealing]: it agrees and does not sign, and
     * a key made by [generate] signs and does not agree, as the Keystore holds a key to its purposes.
     */
    private class Held(
        val publicKey: PublicKey?,
        val privateKey: PrivateKey?,
        val damage: (() -> Exception)? = null,
        val agreement: Boolean = false,
    )

    private val held = ConcurrentHashMap<String, Held>()

    @Volatile
    var loadFault: (() -> Exception)? = null

    @Volatile
    var certificateLost: Boolean = false

    @Volatile
    var signFault: (() -> Exception)? = null

    @Volatile
    var generateFault: (() -> Exception)? = null

    @Volatile
    var deleteFault: (() -> Exception)? = null

    @Volatile
    var shortList: (List<String>) -> List<String> = { it }

    @Volatile
    var down: (() -> Exception)? = null

    /** Every alias [generate] or [generateSealing] made a key under, in order. */
    val generatedAliases: MutableList<String> = CopyOnWriteArrayList()

    /** How many times [generate] ran. */
    @Volatile
    var generated: Int = 0
        private set

    /** How many key agreements [agreesWith] was asked for, whatever came of them: each begins one Keystore operation. */
    @Volatile
    var agreementsAsked: Int = 0
        private set

    override fun getKey(alias: String): KeystoreSigner? {
        down?.let { throw it() }
        loadFault?.let { throw it() }
        val entry = held[alias] ?: return null
        val key = entry.privateKey ?: return null
        return KeystoreSigner { message ->
            down?.let { throw it() }
            signFault?.let { throw it() }
            entry.damage?.let { throw it() }
            if (entry.agreement) throw InvalidKeyException("Keystore operation failed: incompatible purpose")
            Signature.getInstance(SIGNATURE_ALGORITHM).run {
                initSign(key)
                update(message)
                sign()
            }
        }
    }

    override fun getCertificatePublicKey(alias: String): PublicKey? {
        down?.let { throw it() }
        return if (loadFault != null || certificateLost) null else held[alias]?.publicKey
    }

    override fun generate(alias: String) {
        down?.let { throw it() }
        generateFault?.let { fault ->
            generateFault = null
            throw fault()
        }
        generated++
        val pair = newPair()
        generatedAliases += alias
        held[alias] = Held(pair.public, pair.private)
        onChange()
    }

    override fun generateSealing(alias: String) {
        down?.let { throw it() }
        generateFault?.let { fault ->
            generateFault = null
            throw fault()
        }
        generated++
        val pair = newPair()
        generatedAliases += alias
        held[alias] = Held(pair.public, pair.private, agreement = true)
        onChange()
    }

    override fun agreesWith(alias: String, peer: PublicKey, expected: ByteArray): Boolean? {
        agreementsAsked++
        down?.let { throw it() }
        loadFault?.let { throw it() }
        val entry = held[alias] ?: return null
        val key = entry.privateKey ?: return null
        signFault?.let { throw it() }
        entry.damage?.let { throw it() }
        if (!entry.agreement) throw InvalidKeyException("Keystore operation failed: incompatible purpose")
        val secret = KeyAgreement.getInstance(AGREEMENT_ALGORITHM).run {
            init(key)
            doPhase(peer, true)
            generateSecret()
        }
        return MessageDigest.isEqual(secret, expected)
    }

    override fun delete(alias: String) {
        down?.let { throw it() }
        deleteFault?.let { throw it() }
        held.remove(alias)
        onChange()
    }

    override fun aliases(): List<String> {
        down?.let { throw it() }
        loadFault?.let { throw it() }
        return shortList(held.keys.sorted())
    }

    /** Called on the caller's thread each time a key has been made or deleted, before the call returns. */
    @Volatile
    var onChange: () -> Unit = {}

    fun holds(alias: String): Boolean = held.containsKey(alias)

    /** How many aliases hold an entry now. */
    fun heldCount(): Int = held.size

    /** Every alias held now, and a way to put exactly those entries back: a test's backup and restore. */
    fun snapshot(): () -> Unit {
        val copy = HashMap(held)
        return {
            held.clear()
            held.putAll(copy)
        }
    }

    /** Holds [privateKey] for agreement under [alias] beside [publicKey], whatever they are. */
    fun plantSealing(alias: String, publicKey: PublicKey?, privateKey: PrivateKey?) {
        held[alias] = Held(publicKey, privateKey, agreement = true)
    }

    /** Holds [publicKey] and [privateKey] under [alias], either possibly `null`, whatever they are. */
    fun plant(alias: String, publicKey: PublicKey?, privateKey: PrivateKey?) {
        held[alias] = Held(publicKey, privateKey)
    }

    /** The key under [alias] now answers every signature by throwing [fault]'s exception. */
    fun damage(alias: String, fault: () -> Exception) {
        val entry = checkNotNull(held[alias]) { "precondition: a key under $alias to damage" }
        held[alias] = Held(entry.publicKey, entry.privateKey, fault, entry.agreement)
    }

    companion object {
        fun newPair(curve: String = "secp256r1"): KeyPair =
            KeyPairGenerator.getInstance("EC").run {
                initialize(ECGenParameterSpec(curve))
                generateKeyPair()
            }
    }
}

/**
 * AOSP's own Keystore exceptions, built the way the framework builds them, for tests under Robolectric
 * (whose framework classes are real). `android.security.KeyStoreException`'s constructor is hidden, so
 * it is reached by reflection; the codes are read from the framework's own constants by name, never
 * typed in, so a renumbered constant fails here rather than silently testing another code.
 */
internal object AospKeystore {
    /**
     * `ResponseCode.SYSTEM_ERROR`: what a Keystore that is merely failing right now answers, and what
     * keystore2 answers for a corrupted blob-metadata row as well, so it is of unknown cause.
     */
    val SYSTEM_ERROR: Int get() = constant(RESPONSE_CODE, "SYSTEM_ERROR")

    /** `ResponseCode.LOCKED`: the Keystore waits for the user. */
    val LOCKED: Int get() = constant(RESPONSE_CODE, "LOCKED")

    /** `ResponseCode.KEY_NOT_FOUND`: public code 6. */
    val KEY_NOT_FOUND: Int get() = constant(RESPONSE_CODE, "KEY_NOT_FOUND")

    /** `ResponseCode.KEY_PERMANENTLY_INVALIDATED`: public code 6. */
    val KEY_PERMANENTLY_INVALIDATED: Int get() = constant(RESPONSE_CODE, "KEY_PERMANENTLY_INVALIDATED")

    /** `ResponseCode.VALUE_CORRUPTED`: public code 7, the one that blames a corrupted key. */
    val VALUE_CORRUPTED: Int get() = constant(RESPONSE_CODE, "VALUE_CORRUPTED")

    /** `KM_ERROR_INVALID_KEY_BLOB`: the key's stored blob cannot be used. */
    val INVALID_KEY_BLOB: Int get() = constant("android.security.keymaster.KeymasterDefs", "KM_ERROR_INVALID_KEY_BLOB")

    /** `KM_ERROR_UNKNOWN_ERROR`: the same public code as a bad blob, flagged a system error. */
    val UNKNOWN_ERROR: Int get() = constant("android.security.keymaster.KeymasterDefs", "KM_ERROR_UNKNOWN_ERROR")

    /** `KM_ERROR_SECURE_HW_BUSY`: one of the nine codes the platform calls transient, and a system error too. */
    val SECURE_HW_BUSY: Int get() = constant("android.security.keymaster.KeymasterDefs", "KM_ERROR_SECURE_HW_BUSY")

    /** `KM_ERROR_DEVICE_LOCKED`: a wait for the user that AOSP flags a system error as well. */
    val DEVICE_LOCKED: Int get() = constant("android.security.keymaster.KeymasterDefs", "KM_ERROR_DEVICE_LOCKED")

    fun keystoreException(code: Int): android.security.KeyStoreException =
        android.security.KeyStoreException::class.java
            .getDeclaredConstructor(Int::class.javaPrimitiveType, String::class.java)
            .apply { isAccessible = true }
            .newInstance(code, "test: Keystore code $code")

    /** What keystore2's `getKey` throws for any failure but `KEY_NOT_FOUND`. */
    fun loadFailure(code: Int): UnrecoverableKeyException =
        UnrecoverableKeyException("Failed to obtain information about key").apply { initCause(keystoreException(code)) }

    /** What keystore2 throws from `initSign` for any code without a mapping of its own. */
    fun signFailure(code: Int): InvalidKeyException = InvalidKeyException("Keystore operation failed", keystoreException(code))

    private const val RESPONSE_CODE = "android.system.keystore2.ResponseCode"

    private fun constant(className: String, field: String): Int = Class.forName(className).getField(field).getInt(null)
}
