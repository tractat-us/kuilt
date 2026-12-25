package us.tractat.kuilt.identity

import android.os.Build
import android.security.keystore.KeyProperties
import android.util.Log
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import us.tractat.kuilt.test.assertAll
import java.io.File
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Whether the device's Keystore gets its operation slots back (#4494). A Keystore runs only a few
 * operations at once. When none is free, the platform retries for ever, on a thread that cannot be
 * interrupted, so a slot lost for good ends in every Keystore call on the phone hanging.
 *
 * Each row runs one operation [ROUNDS] times, far past the slots there are, on a thread of its own, and
 * logs how many ended under [TAG]. It needs root, to give each row a Keystore with every slot free and
 * to leave one behind.
 *
 * **On Android 12 and 12L over a Keymaster 4 HAL, the rows that agree a secret fail**, at 15: there the
 * platform takes a slot for each agreement and never gives it back, finished or not. Measured on the
 * Android 12 emulator.
 */
class KeystoreOperationSlotsDeviceTest {
    private val prefix = "kuilt-identity-slots-device-test-${UUID.randomUUID()}"
    private val signing = "$prefix-signing"
    private val sealing = "$prefix-sealing"
    private val directory: File = deviceFixtureDirectory("kuilt-keystore-slots-device")

    @BeforeTest
    fun everySlotFree() {
        assumeTrue("needs root to restart keystore2", DeviceShell.hasRoot)
        restartKeystore()
    }

    @AfterTest
    fun cleanUp() {
        if (DeviceShell.hasRoot) {
            restartKeystore()
            AndroidKeystoreBackend.aliases().filter { it.startsWith(prefix) }.forEach(KeystoreFaults::deleteTolerantly)
        }
        directory.deleteRecursively()
    }

    /** The control: the platform takes back the slot of a signature begun and dropped, so this count can reach [ROUNDS]. */
    @Test
    fun signaturesBegunAndDroppedLeaveTheKeystoreFree() {
        AndroidKeystoreBackend.generate(signing)
        val key = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }.getKey(signing, null) as PrivateKey
        val held = mutableListOf<Signature>()
        assertEquals(ROUNDS, ended("signatures begun and dropped") { held += Signature.getInstance(SIGNATURE_ALGORITHM).apply { initSign(key) } })
    }

    @Test
    fun finishedAgreementsLeaveTheKeystoreFree() {
        AndroidKeystoreBackend.generate(signing)
        AndroidKeystoreBackend.generateSealing(sealing)
        val signer = checkNotNull(AndroidKeystoreBackend.getKey(signing)) { "rig: no signing key" }
        val peer = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC).run {
            initialize(ECGenParameterSpec("secp256r1"))
            generateKeyPair().public
        }
        val agreements = ended("agreements finished") { AndroidKeystoreBackend.agreesWith(sealing, peer, ByteArray(32)) }
        val signatures = ended("signatures after them") { signer.signDer(byteArrayOf(1)) }
        assertAll(
            { assertEquals(ROUNDS, agreements, "agreements that ended") },
            { assertEquals(ROUNDS, signatures, "signatures that ended after them, with a key that agrees nothing") },
        )
    }

    /** The same through the store: opening a persona's key agrees one secret, to self-test its sealing half. */
    @Test
    fun openingAPersonasKeyLeavesTheKeystoreFree() {
        fun store() = AndroidKeystoreDeviceKeyStore(prefix, directory, AndroidKeystoreBackend, Build.VERSION.SDK_INT, { 1_700_000_000_000L }) {}
        val handle = runBlocking { store().newPersonaKey().handle }
        assertEquals(ROUNDS, ended("persona keys opened") { runBlocking { checkNotNull(store().personaKey(handle)) } })
    }

    /** How many of [ROUNDS] runs of [step] ended before one took longer than [STUCK_MS]. */
    private fun ended(what: String, step: () -> Unit): Int {
        val done = AtomicInteger()
        val threw = AtomicReference<Throwable>()
        val worker = thread(isDaemon = true, name = "slots") {
            try {
                repeat(ROUNDS) {
                    step()
                    done.incrementAndGet()
                }
            } catch (e: Exception) {
                threw.set(e)
            }
        }
        var before: Int
        do {
            before = done.get()
            worker.join(STUCK_MS)
        } while (worker.isAlive && done.get() > before)
        Log.i(TAG, "sdk=${Build.VERSION.SDK_INT} $what: ${done.get()} of $ROUNDS, stuck=${worker.isAlive}, threw=${threw.get()?.describeChain()}")
        return done.get()
    }

    private fun restartKeystore() {
        KeystoreFaults.stopKeystore()
        KeystoreFaults.startKeystore()
    }

    private companion object {
        const val TAG = "kuilt-identity-device"
        const val ROUNDS = 40
        const val STUCK_MS = 4_000L
    }
}
