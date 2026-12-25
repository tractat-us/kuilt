package us.tractat.kuilt.identity

import android.os.Build
import us.tractat.kuilt.conformance.PersonaKeyStoreBackup
import us.tractat.kuilt.conformance.PersonaKeyStoreFixture
import us.tractat.kuilt.conformance.PersonaKeyStoreRepair
import java.io.File
import java.io.IOException
import java.security.PublicKey
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The persona half of [AndroidKeystoreDeviceKeyStoreDeviceConformanceTest]'s fixture: the store's
 * persona keys over the device's **real** `AndroidKeyStore`, at the device's own Android version. The
 * unit test runs the same properties over `FakeKeystore`; this is where both halves are real Keystore
 * keys: a signing key and a `PURPOSE_AGREE_KEY` sealing key, self-tested through the Keystore's own
 * signature and key agreement. Every Keystore and directory it makes is added to [keystores] and
 * [directories], for the test class to delete after each row.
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
 * - **damaged key:** the handle's signing key deleted from the real Keystore while its head file stays.
 * - **unreadable key:** the head file's read permission taken away;
 * - **broken lock:** a directory where the handle's lock file was;
 * - **broken listing:** the store's directory moved away, and moved back by the repair;
 * - **changes refused:** the store's directory without its write permission;
 * - **every key refused:** [RestorableKeystore] throws from every call.
 *
 * Runs only on a device or an emulator (`:kuilt-identity:connectedDebugAndroidTest`); no PR build does.
 */
internal fun androidKeystorePersonaKeyFixture(
    keystores: MutableList<RestorableKeystore>,
    directories: MutableList<File>,
): PersonaKeyStoreFixture {
    val keystore = RestorableKeystore(AndroidKeystoreBackend).also(keystores::add)
    val alias = "kuilt-identity-persona-device-test-${UUID.randomUUID()}"
    val directory = deviceFixtureDirectory("kuilt-keystore-persona-device").also(directories::add)
    val failWrite = AtomicBoolean(false)
    fun open() = AndroidKeystoreDeviceKeyStore(
        alias,
        directory,
        keystore,
        Build.VERSION.SDK_INT,
        { PERSONA_FIXTURE_NOW },
        beforePersonaHeadRename = { if (failWrite.getAndSet(false)) throw IOException("rig: the disk is full") },
        beforeKeyIsMade = {},
    )
    fun backedUp(): List<File> =
        directory.listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(AndroidKeystorePersonaKeys.LOCK_SUFFIX) }

    return object : PersonaKeyStoreFixture {
        override suspend fun newStore(): DeviceKeyStore = open()

        override suspend fun reopen(): DeviceKeyStore = open()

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

        /** The head file's read permission taken from the app, as a file with the wrong owner or mode would be, and checked. */
        override suspend fun makeUnreadable(handle: PersonaKeyHandle) {
            val head = AndroidKeystorePersonaKeys.headFile(directory, handle)
            check(head.exists()) { "rig: no head file under $handle to make unreadable" }
            check(head.setReadable(false, false)) { "rig: could not take read permission from $head" }
            val refused = try {
                head.readBytes()
                false
            } catch (_: IOException) {
                true
            }
            check(refused) { "rig: $head is still readable without read permission" }
        }

        override suspend fun breakLock(handle: PersonaKeyHandle): PersonaKeyStoreRepair {
            val lock = AndroidKeystorePersonaKeys.lockFile(directory, handle)
            lock.delete()
            check(lock.mkdir()) { "rig: could not put a directory at $lock" }
            return PersonaKeyStoreRepair { check(lock.delete()) { "rig: could not remove $lock" } }
        }

        override suspend fun breakListing(): PersonaKeyStoreRepair {
            val away = File(directory.parentFile, "${directory.name}-away")
            check(directory.renameTo(away)) { "rig: could not move $directory away" }
            return PersonaKeyStoreRepair { check(away.renameTo(directory)) { "rig: could not move $directory back" } }
        }

        override suspend fun breakErase(handle: PersonaKeyHandle): PersonaKeyStoreRepair = blockErase(AndroidKeystorePersonaKeys.headFile(directory, handle))

        override suspend fun refuseChanges(): PersonaKeyStoreRepair = refuseChangesTo(directory)

        /** The wrapper throws from every call, as a stopped keystore2 does, which needs root to stop for real. */
        override suspend fun refuseEveryKey(): PersonaKeyStoreRepair {
            keystore.stopped = true
            return PersonaKeyStoreRepair { keystore.stopped = false }
        }
    }
}

/** Takes the write permission from [directory], which still lists and reads, and checks that it took. */
internal fun refuseChangesTo(directory: File): PersonaKeyStoreRepair {
    check(directory.setWritable(false)) { "rig: could not take write permission from $directory" }
    val refused = try {
        !File(directory, "rig").createNewFile()
    } catch (_: IOException) {
        true
    }
    check(refused) { "rig: $directory still takes a new file, as it does from a superuser; this test cannot run as root" }
    return PersonaKeyStoreRepair { check(directory.setWritable(true)) { "rig: could not give $directory its write permission back" } }
}

/** A directory with a file in it where the head file [head] was, which cannot be deleted as a file. */
internal fun blockErase(head: File): PersonaKeyStoreRepair {
    val away = File(head.parentFile.parentFile, "${head.parentFile.name}-${head.name}")
    val inTheWay = File(head, "in-the-way")
    check(head.renameTo(away) && head.mkdir() && inTheWay.createNewFile()) { "rig: could not block $head" }
    return PersonaKeyStoreRepair {
        check(inTheWay.delete() && head.delete() && away.renameTo(head)) { "rig: could not put $head back" }
    }
}

/** No persona property reads the clock; the device key's failure rule never runs. */
private const val PERSONA_FIXTURE_NOW = 1_700_000_000_000L

/**
 * The real Keystore, except that a key made through it and then deleted is only hidden, so a backup
 * can be restored. [snapshot] records which keys are visible; restoring shows those again and deletes,
 * for real, every key made after it. [deleteEverything] deletes every key made through it, for real.
 */
internal class RestorableKeystore(private val backend: KeystoreBackend) : KeystoreBackend {
    /** While set, every call throws a bare `NullPointerException`, as measured of a stopped keystore2. */
    @Volatile
    var stopped: Boolean = false

    private val real: KeystoreBackend get() = if (stopped) throw NullPointerException() else backend

    private val made: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val hidden: MutableSet<String> = ConcurrentHashMap.newKeySet()

    override fun getKey(alias: String): KeystoreSigner? = real.let { if (alias in hidden) null else it.getKey(alias) }

    override fun getCertificatePublicKey(alias: String): PublicKey? = real.let { if (alias in hidden) null else it.getCertificatePublicKey(alias) }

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
        real.let { if (alias in hidden) null else it.agreesWith(alias, peer, expected) }

    override fun delete(alias: String) {
        real.let { if (alias in made) hidden += alias else it.delete(alias) }
    }

    override fun aliases(): List<String> = real.aliases().filterNot { it in hidden }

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
