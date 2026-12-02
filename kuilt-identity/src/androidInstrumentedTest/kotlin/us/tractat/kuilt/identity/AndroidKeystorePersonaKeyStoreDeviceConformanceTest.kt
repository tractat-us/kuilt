package us.tractat.kuilt.identity

import android.os.Build
import us.tractat.kuilt.conformance.PersonaKeyStoreBackup
import us.tractat.kuilt.conformance.PersonaKeyStoreConformanceSuite
import us.tractat.kuilt.conformance.PersonaKeyStoreFixture
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.PublicKey
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.AfterTest

/**
 * [AndroidKeystoreDeviceKeyStore]'s persona keys over the device's **real** `AndroidKeyStore` against
 * the whole [PersonaKeyStoreConformanceSuite], at the device's own Android version. The unit-test
 * subclass runs the same suite over `FakeKeystore`; this one is where both halves are real Keystore
 * keys: a signing key and a `PURPOSE_AGREE_KEY` sealing key, self-tested through the Keystore's own
 * signature and key agreement.
 *
 * The fixture's hooks:
 * - **reopen:** a new store over the same alias and directory, as a new launch;
 * - **backup:** the directory's files, and the Keystore through [RestorableKeystore]. A real Keystore
 *   key never travels with a backup, and one deleted cannot come back, so the backend the store sees
 *   hides a key it is told to delete rather than deleting it, and a restore shows it again and deletes,
 *   for real, every key made after the backup. Everything else, signing and agreeing included, is the
 *   real Keystore's. Because those deletes are hidden, a device run never checks that a real
 *   `deleteEntry` removes both keys on forget; only the `FakeKeystore` unit test covers that;
 * - **failed write:** the store's own hook throws once, before the new head file is renamed into place;
 * - **damaged key:** the handle's signing key deleted from the real Keystore while its head file stays;
 * - **device key store:** a new store over the same alias and directory on every call.
 *
 * Runs only on a device or an emulator (`:kuilt-identity:connectedDebugAndroidTest`); no PR build does.
 */
class AndroidKeystorePersonaKeyStoreDeviceConformanceTest : PersonaKeyStoreConformanceSuite() {
    private val keystores = mutableListOf<RestorableKeystore>()
    private val directories = mutableListOf<File>()

    @AfterTest
    fun cleanUp() {
        keystores.forEach(RestorableKeystore::deleteEverything)
        directories.forEach { it.deleteRecursively() }
    }

    override suspend fun newFixture(): PersonaKeyStoreFixture {
        val keystore = RestorableKeystore(AndroidKeystoreBackend).also(keystores::add)
        val alias = "kuilt-identity-persona-device-test-${UUID.randomUUID()}"
        val directory = Files.createTempDirectory("kuilt-keystore-persona-device").toFile().also(directories::add)
        val failWrite = AtomicBoolean(false)
        fun open() = AndroidKeystoreDeviceKeyStore(
            alias,
            directory,
            keystore,
            Build.VERSION.SDK_INT,
            { NOW },
            beforePersonaHeadRename = { if (failWrite.getAndSet(false)) throw IOException("rig: the disk is full") },
            beforeKeyIsMade = {},
        )
        fun backedUp(): List<File> =
            directory.listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(AndroidKeystorePersonaKeys.LOCK_SUFFIX) }

        return object : PersonaKeyStoreFixture {
            override suspend fun newStore(): PersonaKeyStore = open()

            override suspend fun reopen(): PersonaKeyStore = open()

            override suspend fun snapshot(): PersonaKeyStoreBackup {
                val files = backedUp().associate { it.name to it.readBytes() }
                val keys = keystore.snapshot()
                return PersonaKeyStoreBackup {
                    backedUp().forEach { check(it.delete()) { "rig: could not delete $it" } }
                    files.forEach { (name, bytes) -> File(directory, name).writeBytes(bytes) }
                    keys()
                }
            }

            override fun failNextWrite() = failWrite.set(true)

            /** The signing key deleted from the real Keystore while its head file stays. */
            override suspend fun damageKey(handle: PersonaKeyHandle) {
                val signing = AndroidKeystorePersonaKeys.signingAlias(alias, handle)
                check(AndroidKeystoreBackend.getCertificatePublicKey(signing) != null) { "rig: no signing key under $handle to damage" }
                check(AndroidKeystorePersonaKeys.headFile(directory, handle).exists()) { "rig: no head file under $handle" }
                AndroidKeystoreBackend.delete(signing)
                check(AndroidKeystoreBackend.getKey(signing) == null) { "rig: the signing key under $handle is still there" }
            }

            override suspend fun deviceKeyStore(): DeviceKeyStore = open()
        }
    }

    private companion object {
        /** No property here reads the clock; the device key's failure rule never runs. */
        const val NOW = 1_700_000_000_000L
    }
}

/**
 * The real Keystore, except that a key made through it and then deleted is only hidden, so a backup
 * can be restored. [snapshot] records which keys are visible; restoring shows those again and deletes,
 * for real, every key made after it. [deleteEverything] deletes every key made through it, for real.
 */
private class RestorableKeystore(private val real: KeystoreBackend) : KeystoreBackend {
    private val made: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val hidden: MutableSet<String> = ConcurrentHashMap.newKeySet()

    override fun getKey(alias: String): KeystoreSigner? = if (alias in hidden) null else real.getKey(alias)

    override fun getCertificatePublicKey(alias: String): PublicKey? = if (alias in hidden) null else real.getCertificatePublicKey(alias)

    override fun generate(alias: String) {
        real.generate(alias)
        hidden -= alias
        made += alias
    }

    override fun generateSealing(alias: String) {
        real.generateSealing(alias)
        hidden -= alias
        made += alias
    }

    override fun agreesWith(alias: String, peer: PublicKey, expected: ByteArray): Boolean? =
        if (alias in hidden) null else real.agreesWith(alias, peer, expected)

    override fun delete(alias: String) {
        if (alias in made) hidden += alias else real.delete(alias)
    }

    fun snapshot(): () -> Unit {
        val visible = made - hidden
        return {
            made.toList().forEach { alias ->
                if (alias in visible) {
                    hidden -= alias
                } else {
                    KeystoreFaults.deleteTolerantly(alias)
                    made -= alias
                    hidden -= alias
                }
            }
        }
    }

    fun deleteEverything() {
        made.forEach(KeystoreFaults::deleteTolerantly)
    }
}
