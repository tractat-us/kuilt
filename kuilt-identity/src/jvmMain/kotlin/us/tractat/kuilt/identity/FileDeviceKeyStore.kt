package us.tractat.kuilt.identity

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import us.tractat.kuilt.store.FileChannelDurableStore
import us.tractat.kuilt.store.StoreKey
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermission.OWNER_READ
import java.nio.file.attribute.PosixFilePermission.OWNER_WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock

private val logger = KotlinLogging.logger("us.tractat.kuilt.identity.FileDeviceKeyStore")

/**
 * A [DeviceKeyStore] for the desktop JVM: the device key in a file only this user can read, and the
 * grants beside it, in one directory that outlives the process.
 *
 * Open it over the same directory after a restart and it is the same device. The key lives in
 * `device-key.jwk`, a JWK carrying `x`, `y` and `d`, created with POSIX mode `0600`. It is read back
 * with a self-test — sign, then verify under the name the file's own `x` and `y` give — so a file
 * whose two halves do not belong together is refused, not trusted. The grants live in a
 * [FileChannelDurableStore] over the same directory, since a grant is not a secret.
 *
 * ## Damage is replaced; a file that cannot be read is not
 *
 * A key file that was read and is not a P-256 JWK, or fails its self-test, is **replaced** with a new
 * key: the device carries on as a new device, with one warning in the log and no throw, which is what
 * someone whose file was truncated or edited expects. The refused file is not overwritten: it is
 * moved aside to `device-key.jwk.refused-<n>`, so a key judged wrongly can still be put back by hand.
 * A grants record that cannot be decoded is dropped; a lost grant costs only an ordinary admission.
 * [forget] is the deliberate way to start again as a new device: it erases the key, the refused keys
 * and the grants.
 *
 * Anything else that stops the key file being read — no permission, a symbolic-link loop, an I/O or
 * network file-system error — throws [java.io.IOException], and nothing is written. Only an absent
 * file means "no key yet". Replacing a key the store could not even look at would turn a passing
 * fault into a new identity, silently. For the same reason a cryptographic provider that fails while
 * signing or verifying the self-test throws [IllegalStateException] and leaves the file as it is.
 *
 * ## Crash safety
 *
 * A key is written to a fresh, owner-only temporary file `device-key.jwk.<random>.tmp`, forced to the
 * device, renamed over `device-key.jwk`, and then the directory is forced, so the key file always
 * holds a whole key: the old one until the rename, the new one after. A crash leaves at most a
 * temporary file, which nothing reads and the next key write deletes. On Windows the directory cannot
 * be forced and the rename rests on NTFS's journal, as [FileChannelDurableStore] describes; and there
 * the key file has no POSIX mode, so it takes the directory's access-control list.
 *
 * ## Several stores over one directory
 *
 * Every call takes an exclusive lock on `device-key.lock` in the directory, through a mutex shared by
 * every store over that directory in this process and a [FileChannel.lock] across processes, and
 * reads the files afresh inside it. So two stores over one directory — two `platform` calls, or two
 * processes — are one device: the first to make a key makes the only key, and neither loses the
 * grants the other kept. A store remembers the key it read, so a key replaced by another store
 * afterwards is seen at the next launch, not at once.
 *
 * Safe under a multi-threaded dispatcher. File I/O, and waiting for another process's lock, runs on
 * the caller's dispatcher, as [FileChannelDurableStore]'s does; it is three small files.
 *
 * ## Persona keys
 *
 * Each persona key is one owner-only file in the same directory,
 * `persona-<handle>.jwk`: a JSON object holding the signing key and the sealing key, each as a JWK
 * carrying `x`, `y` and `d`, and the key's chain head (the last seq, the hash of its layout and its
 * wire form) once it has signed. [PersonaDeviceKey.signNext] writes the whole file again, head
 * included, to a temporary file that is forced and renamed over the old one, so the key and its head
 * are one write and a crash leaves the file before or the file after. The rename is the commit: a
 * failure before it throws and keeps the old head, and a failure after it (forcing the directory,
 * releasing the lock) is logged and the statement is returned, since its head is already kept.
 *
 * [personaKey] reads a file back with a self-test of both halves: the signing key signs for the name
 * its `x` and `y` give, as the device key does, and the sealing key agrees the same secret with a
 * fresh key through its `d` as through its `x` and `y`. A file that fails either is refused with
 * [IllegalStateException] and left where it is. Unlike the device key it is never replaced or moved
 * aside, because a new key would not be the persona's, and the persona store decides what a handle
 * it cannot read means.
 *
 * A failure of the store rather than of one file throws [PersonaKeyStoreUnavailableException], with the
 * `IOException` as its cause: a handle's lock file that cannot be opened or locked (storage remounted
 * read-only, a wrong owner), or a directory that cannot be listed, cannot be searched, or has gone
 * since this store was built. Building a store creates a missing directory, so a new store over one
 * that is gone starts empty instead of failing.
 *
 * `signNext` holds the handle's lock: a mutex shared by every store over this directory in this
 * process, then a [FileChannel.lock] on `persona-<handle>.lock` across processes. Two stores, or two
 * processes, on one key therefore take turns, and each composes the seq after the other's. The lock
 * files hold nothing and stay after their key is forgotten.
 *
 * **A copied key file is a second replica of the key.** A backup restored beside the original, or the
 * directory copied to another machine, gives two holders of one key that this lock cannot see. Each
 * signs its own next seq, the two statements share a dot, and the persona sees a fork and raises an
 * alert; it keeps the key and loses nothing. So keep the directory where [DeviceKeyStore.platform]'s
 * advice keeps the device key: it should not travel.
 *
 * @param directory the directory that holds this device's files. Created, with any missing ancestors,
 *   if it does not exist.
 */
public class FileDeviceKeyStore internal constructor(
    directory: Path,
    /** Called each time this store is about to make a key, and at no other time: the TCK's gate. */
    private val beforeKeyIsMade: suspend () -> Unit,
    /** The self-test's verify: the provider's, or a test's that fails where the provider will not. */
    private val selfTestVerifier: SelfTestVerifier = SelfTestVerifier.Provider,
    /** Called before each persona key file is renamed into place: the persona key suite's failed write. */
    beforePersonaKeyRename: () -> Unit = {},
    /** Called after a persona key file is renamed into place, before the directory is forced: a test's failing force. */
    beforePersonaKeyDirectoryForce: () -> Unit = {},
    /** What a kept grant's [Grant.notAfter] is judged by ([DeviceKeyStore.keepGrant]): the system clock, or a test's. */
    private val clock: Clock = Clock.System,
) : DeviceKeyStore {
    /** A store over [directory], reading the system clock. */
    public constructor(directory: Path) : this(directory, {})

    private val directory: Path = directory.toAbsolutePath()

    // Constructed first: it creates the directory, forcing each new ancestor's entry.
    private val grantStore = FileChannelDurableStore(this.directory.toFile())
    private val keyFile: Path = this.directory.resolve(KEY_FILE)
    private val lockFile: Path = this.directory.resolve(LOCK_FILE)

    /** Shared by every store over this directory in this process; [FileChannel.lock] orders processes. */
    private val inProcess: Mutex = DIRECTORY_MUTEXES.computeIfAbsent(this.directory.toRealPath()) { Mutex() }

    private val personaKeys = FilePersonaKeys(this.directory, ::ownerOnly, beforePersonaKeyRename, beforePersonaKeyDirectoryForce)

    @Volatile
    private var key: DeviceKey? = null

    /** Guarded by [inProcess]: one warning per store for an unreadable grants record. */
    private var warnedAboutGrants = false

    override suspend fun deviceKey(): DeviceKey = key ?: exclusively { key ?: readOrMake().also { key = it } }

    override suspend fun grants(): List<Grant> = exclusively { readGrants().grants }

    /**
     * Under the lock: rewrites the grants record to the passes [keep] keeps, or deletes it when none is
     * kept, and deletes the temporary copy a crash in its write can leave; then deletes every persona key
     * file not kept with any temporary file a crash left for one, each under its handle's lock, then
     * every refused key set aside and every temporary key file a crash left, then `device-key.jwk`, and
     * forces the directory; then drops the key this store read. A refused key is a key too, and would tie
     * the device to its past if anyone put it back. The lock files stay: they hold nothing, and one is
     * the lock this call is holding.
     *
     * Which passes name the device key is read from `device-key.jwk` itself, afresh: a file that fails
     * its read-back keeps no pass.
     */
    override suspend fun forget(keep: Set<KeptPersona>): Unit = forgettingDevice {
        exclusively {
            val kept = if (keep.isEmpty()) StoredGrants.EMPTY else readGrants().keptThrough(keep, erasedKey())
            if (kept.isEmpty) grantStore.delete(GRANTS) else grantStore.write(GRANTS, kept.encode())
            Files.deleteIfExists(directory.resolve(GRANTS_TEMP_FILE))
            personaKeys.forgetEveryPersonaKey(keep.flatMap { it.handles }.toSet())
            Files.newDirectoryStream(directory, "$KEY_FILE.*").use { leftovers -> leftovers.forEach(Files::deleteIfExists) }
            Files.deleteIfExists(keyFile)
            if (!ON_WINDOWS) FileChannel.open(directory, READ).use { it.force(true) }
            key = null
        }
    }

    override suspend fun keepGrant(grant: Grant): Unit = keep(grant, fresh = false)

    override suspend fun newPersonaKey(): PersonaDeviceKey = personaKeys.newPersonaKey()

    /**
     * The key kept under [handle], self-tested as the device key is.
     *
     * @throws IllegalStateException when its file is there and fails the self-test. Unlike the device
     *   key, it is not replaced or moved: a new key would not be the persona's. Also when its file
     *   cannot be read for any reason but its absence, with the [java.io.IOException] as its cause,
     *   where the device key throws the `IOException` itself.
     * @throws PersonaKeyStoreUnavailableException when the directory, not the file, is what cannot be read.
     */
    override suspend fun personaKey(handle: PersonaKeyHandle): PersonaDeviceKey? = personaKeys.personaKey(handle)

    override suspend fun personaKeyHandles(): List<PersonaKeyHandle> = personaKeys.personaKeyHandles()

    override suspend fun forgetPersonaKey(handle: PersonaKeyHandle): Unit = personaKeys.forgetPersonaKey(handle)

    @IdentityInternalApi
    override suspend fun keepFreshGrant(grant: Grant): Unit = keep(grant, fresh = true)

    private suspend fun keep(grant: Grant, fresh: Boolean): Unit = exclusively {
        val current = readGrants()
        val next = current.keeping(grant, clock.now().toEpochMilliseconds(), fresh)
        if (next !== current) grantStore.write(GRANTS, next.encode())
    }

    override suspend fun forgetGrants(persona: PersonaId, keys: Set<DidKey>): Unit = exclusively {
        val current = readGrants()
        val next = current.forgetting(persona, keys)
        if (next !== current) grantStore.write(GRANTS, next.encode())
    }

    private suspend fun <T> exclusively(block: suspend () -> T): T = inProcess.withLock {
        FileChannel.open(lockFile, setOf(CREATE, WRITE), *ownerOnly()).use { channel ->
            channel.lock().use { block() }
        }
    }

    /** The key `device-key.jwk` holds, as a forget keeping personas judges its passes by. Under the lock. */
    private suspend fun erasedKey(): ErasedDeviceKey {
        val stored = try {
            Files.readAllBytes(keyFile)
        } catch (_: NoSuchFileException) {
            return ErasedDeviceKey.None
        }
        val read = try {
            SoftwareDeviceKey.readBack(stored, selfTestVerifier)
        } finally {
            stored.fill(0)
        }
        return when (read) {
            is StoredKey.Usable -> ErasedDeviceKey.Known(read.key.id)
            is StoredKey.Refused -> ErasedDeviceKey.Unreadable
        }
    }

    private suspend fun readOrMake(): DeviceKey {
        val stored = try {
            Files.readAllBytes(keyFile)
        } catch (_: NoSuchFileException) {
            return make()
        }
        val read = try {
            SoftwareDeviceKey.readBack(stored, selfTestVerifier)
        } finally {
            stored.fill(0)
        }
        return when (read) {
            is StoredKey.Usable -> read.key
            is StoredKey.Refused -> {
                val aside = setAside()
                logger.warn {
                    "kuilt-identity: the device key in $keyFile cannot be used: ${read.reason}. It is kept as " +
                        "$aside and replaced with a new key, so this device is a new device to every room it " +
                        "returns to."
                }
                make()
            }
        }
    }

    /** Moves the refused key file to the first free `device-key.jwk.refused-<n>`. */
    private fun setAside(): Path {
        val target = generateSequence(1) { it + 1 }
            .map { directory.resolve("$KEY_FILE.refused-$it") }
            .first { !Files.exists(it, NOFOLLOW_LINKS) }
        Files.move(keyFile, target, ATOMIC_MOVE)
        return target
    }

    private suspend fun make(): DeviceKey {
        beforeKeyIsMade()
        val made = SoftwareDeviceKey.generate()
        val jwk = made.encodeJwk()
        try {
            writeKeyFile(jwk)
        } finally {
            jwk.fill(0)
        }
        return made
    }

    /**
     * Clear any crash's leftovers, write a fresh owner-only temporary file, force it, rename it over
     * the key, force the directory. Runs under the lock, so no other writer's temporary file is live.
     */
    private fun writeKeyFile(jwk: ByteArray) {
        Files.newDirectoryStream(directory, "$KEY_FILE*.tmp").use { leftovers -> leftovers.forEach(Files::deleteIfExists) }
        val temp = Files.createTempFile(directory, "$KEY_FILE.", ".tmp", *ownerOnly())
        var renamed = false
        try {
            FileChannel.open(temp, setOf(WRITE)).use { channel ->
                val buffer = ByteBuffer.wrap(jwk)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            Files.move(temp, keyFile, ATOMIC_MOVE, REPLACE_EXISTING)
            renamed = true
        } finally {
            if (!renamed) Files.deleteIfExists(temp)
        }
        if (!ON_WINDOWS) FileChannel.open(directory, READ).use { it.force(true) }
    }

    private fun ownerOnly(): Array<FileAttribute<*>> =
        if ("posix" in directory.fileSystem.supportedFileAttributeViews()) {
            arrayOf(PosixFilePermissions.asFileAttribute(setOf(OWNER_READ, OWNER_WRITE)))
        } else {
            emptyArray()
        }

    private suspend fun readGrants(): StoredGrants.Record {
        val record = grantStore.read(GRANTS) ?: return StoredGrants.EMPTY
        return StoredGrants.decode(record) ?: StoredGrants.EMPTY.also {
            if (!warnedAboutGrants) {
                warnedAboutGrants = true
                logger.warn {
                    "kuilt-identity: the grants kept in $directory cannot be read and are dropped; this device " +
                        "returns to each room as an ordinary admission until it is granted again."
                }
            }
        }
    }

    internal companion object {
        /** The key file's name in the store's directory. */
        const val KEY_FILE: String = "device-key.jwk"

        /** The file every call locks, so stores over one directory take turns. */
        const val LOCK_FILE: String = "device-key.lock"

        /** The [StoreKey] the grants record is kept under. */
        val GRANTS: StoreKey = StoreKey("grants")

        /**
         * Where [FileChannelDurableStore] writes the grants record before renaming it into place: a crash
         * between the two leaves grants here, so a forget deletes it too.
         */
        const val GRANTS_TEMP_FILE: String = "grants.tmp"

        private val ON_WINDOWS = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

        /** One mutex per directory (by real path) for the life of the process; a handful of entries. */
        private val DIRECTORY_MUTEXES = ConcurrentHashMap<Path, Mutex>()
    }
}

/**
 * This device's key store on the desktop JVM: a [FileDeviceKeyStore] over `directory/appId`, so apps
 * sharing one parent directory are different devices to each other. Calling it twice with the same
 * arguments gives two stores that are one device.
 *
 * Pass a directory that outlives the app, that only this user can read, and that **does not travel to
 * another machine** — kuilt does not guess one. A key copied to a second machine makes two devices one
 * device, so avoid what backup, migration and roaming copy across:
 * - **Windows:** under `%LOCALAPPDATA%`, never the roaming `%APPDATA%`, which a domain profile copies to
 *   every machine the user signs in to.
 * - **Linux:** under `$XDG_STATE_HOME` (by default `~/.local/state`), not `$XDG_CONFIG_HOME`, which
 *   people sync between machines.
 * - **macOS:** under `~/Library/Application Support/<app>`, the folder the native macOS store uses.
 *   Time Machine backs it up and Migration Assistant copies it to a new Mac, which is then one device
 *   with the old one until one of them forgets its key ([DeviceKeyStore.forget]). Excluding it from Time Machine
 *   (`tmutil addexclusion`) stops a migration from that backup carrying the key, but also loses the
 *   key when this same Mac is restored, and does not stop a direct Mac-to-Mac migration; which to
 *   prefer is the app's call.
 *
 * Opening it again with the same [appId] and [directory] after a restart is the same device.
 *
 * @param appId one path segment naming the app: letters, digits, `.`, `_` and `-`, and neither `.` nor
 *   `..`. On a case-insensitive filesystem two ids differing only in case name one device.
 * @throws IllegalArgumentException when [appId] is not one such segment.
 * @sample us.tractat.kuilt.identity.sampleDeviceKeyStoreRemembers
 */
public fun DeviceKeyStore.Companion.platform(appId: String, directory: Path): DeviceKeyStore {
    require(APP_ID.matches(appId) && appId != "." && appId != "..") {
        "appId must be one path segment of letters, digits, '.', '_' and '-', and not '.' or '..': \"$appId\""
    }
    return FileDeviceKeyStore(directory.resolve(appId))
}

private val APP_ID = Regex("[A-Za-z0-9._-]+")
