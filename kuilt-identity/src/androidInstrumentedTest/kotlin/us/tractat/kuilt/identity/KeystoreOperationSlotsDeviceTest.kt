package us.tractat.kuilt.identity

import android.os.Build
import android.security.keystore.KeyProperties
import android.util.Log
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import us.tractat.kuilt.test.assertAll
import java.io.File
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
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
 * On Android 12 and 12L over a Keymaster 4 HAL the platform takes a slot for each agreement and never gives
 * it back, finished or not. So the store asks for none there ([agreementMayKeepASlot]), and the row that asks
 * the Keystore directly runs only on other versions, where the store does. Measured on the Android 12 emulator
 * before the store stopped asking: 15 agreements ended, or 14 opens of one persona key, and then no operation
 * started, in that process or the next, until keystore2 restarted.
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

    /** The signatures before the agreements are the control: they show the count can reach [ROUNDS]. */
    @Test
    fun finishedAgreementsLeaveTheKeystoreFree() {
        assumeTrue("the platform keeps each agreement's slot here, so the store asks for none", !agreementMayKeepASlot(Build.VERSION.SDK_INT))
        AndroidKeystoreBackend.generate(signing)
        AndroidKeystoreBackend.generateSealing(sealing)
        val signer = checkNotNull(AndroidKeystoreBackend.getKey(signing)) { "rig: no signing key" }
        val peer = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC).run {
            initialize(ECGenParameterSpec("secp256r1"))
            generateKeyPair().public
        }
        val control = ended("signatures before any agreement") { signer.signDer(byteArrayOf(1)) }
        val agreements = ended("agreements finished") { AndroidKeystoreBackend.agreesWith(sealing, peer, ByteArray(32)) }
        val signatures = ended("signatures after them") { signer.signDer(byteArrayOf(1)) }
        assertAll(
            { assertEquals(ROUNDS, control, "signatures that ended before any agreement") },
            { assertEquals(ROUNDS, agreements, "agreements that ended") },
            { assertEquals(ROUNDS, signatures, "signatures that ended after them, with a key that agrees nothing") },
        )
    }

    /** The same through the store, which opens a persona's key with whatever self-test this version gets. */
    @Test
    fun openingAPersonasKeyLeavesTheKeystoreFree() {
        val handle = runBlocking { store().newPersonaKey().handle }
        assertEquals(ROUNDS, ended("persona keys opened") { runBlocking { checkNotNull(store().personaKey(handle)) } })
    }

    /** And the throwaway key: a persona key the Keystore fails to load, saying nothing of why, makes one each time it is opened. */
    @Test
    fun aThrowawayKeyLeavesTheKeystoreFree() {
        val handle = runBlocking { store().newPersonaKey().handle }
        val unread = AndroidKeystorePersonaKeys.signingAlias(prefix, handle)
        val made = AtomicInteger()
        val failing = object : KeystoreBackend by AndroidKeystoreBackend {
            override fun getKey(alias: String): KeystoreSigner? =
                if (alias == unread) throw NullPointerException("rig") else AndroidKeystoreBackend.getKey(alias)

            override fun generateSealing(alias: String) {
                made.incrementAndGet()
                AndroidKeystoreBackend.generateSealing(alias)
            }
        }
        val blamed = ended("throwaway keys made and used") {
            val thrown = thrownBy { store(failing).personaKey(handle) }
            check(thrown is IllegalStateException) { "the throwaway key works, so the key is to blame: $thrown" }
        }
        assertAll(
            { assertEquals(ROUNDS, blamed, "opens that ended by blaming the key") },
            { assertEquals(ROUNDS, made.get(), "each on a throwaway key of its own") },
        )
    }

    private fun store(backend: KeystoreBackend = AndroidKeystoreBackend) =
        AndroidKeystoreDeviceKeyStore(prefix, directory, backend, Build.VERSION.SDK_INT, { 1_700_000_000_000L }) {}

    /** What [block] threw, or `null`. Nothing here cancels it. */
    private fun thrownBy(block: suspend () -> Unit): Exception? = try {
        runBlocking { block() }
        null
    } catch (e: Exception) {
        e
    }

    /**
     * How many of [ROUNDS] runs of [step] ended before one took longer than [STUCK_MS]. A stuck thread
     * wakes when the Keystore restarts, so it is told to stop there rather than use up the next row's slots.
     */
    private fun ended(what: String, step: () -> Unit): Int {
        val done = AtomicInteger()
        val givenUp = AtomicBoolean(false)
        val threw = AtomicReference<Throwable>()
        val worker = thread(isDaemon = true, name = "slots") {
            try {
                while (done.get() < ROUNDS && !givenUp.get()) {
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
        givenUp.set(true)
        val count = done.get()
        Log.i(TAG, "sdk=${Build.VERSION.SDK_INT} $what: $count of $ROUNDS, stuck=${worker.isAlive}, threw=${threw.get()?.describeChain()}")
        if (worker.isAlive) Log.i(TAG, "$what is stuck at ${worker.stackTrace.take(12).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}" }}")
        return count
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
