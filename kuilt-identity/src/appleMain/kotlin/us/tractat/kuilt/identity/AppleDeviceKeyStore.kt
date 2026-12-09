package us.tractat.kuilt.identity

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.StoreKey
import platform.posix.ENOENT
import platform.posix.F_FULLFSYNC
import platform.posix.O_CLOEXEC
import platform.posix.O_RDONLY
import platform.posix.close
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.fsync
import platform.posix.open
import platform.posix.unlink
import kotlin.concurrent.Volatile
import kotlin.time.Clock

private val logger = KotlinLogging.logger("us.tractat.kuilt.identity.AppleDeviceKeyStore")

/**
 * The device-key store both Apple platforms share: the key kept as a self-tested JWK in a [KeyMedium],
 * and the grants in a [DurableStore] beside it. What differs between iOS and macOS is only the medium
 * — a Keychain item on iOS, a file on macOS (Decided 28) — so the decisions live here once and both
 * platforms' conformance runs test them.
 *
 * ## Damage is replaced; a medium that cannot answer is not
 *
 * A key that was read and is not a P-256 JWK, or fails its sign-then-verify self-test, is replaced
 * with a new key, with one warning in the log and no throw: the app carries on as a new device. The
 * medium says what became of the refused key ([KeyMedium.replaceRefused]). Only a medium that reports
 * the key **absent** means "no key yet"; a medium that cannot read the key right now throws from
 * [KeyMedium.read], and that throw reaches the caller with nothing made or written. A grants record
 * that cannot be decoded is dropped with one warning; a lost grant costs only an ordinary admission.
 *
 * The grants get the same rule from the store beneath them. `NSFileManagerDurableStore.read` answers
 * `null` only when there is no record, and throws when the record is there but cannot be read (no
 * permission, a file its protection class keeps closed — an iPhone's grants file after a restart,
 * until the first unlock — or an I/O error). That throw reaches the caller of [grants] or [keepGrant]
 * with nothing written, so a record that could not be read is never rewritten with only the new
 * grant. Until #3327 the store answered `null` for both, so a [keepGrant] made while the record could
 * not be read would write a record holding only the new grant over it. The device-key conformance
 * suite pins it on both platforms (`unreadableGrantsAreRefusedNotRewritten`), over a grants record
 * the process may not open.
 *
 * A signing or verifying fault during the self-test is the provider failing, not the key:
 * [SoftwareDeviceKey.readBack] throws [IllegalStateException] for it, and so does this store, keeping
 * the key, with nothing written to the medium.
 *
 * ## Several stores over one medium
 *
 * Every call holds a mutex shared by every store over the same [mediumId] in this process, and then
 * whatever cross-process exclusion the medium offers ([KeyMedium.exclusively]), and reads the medium
 * afresh inside both. So two stores over one medium are one device: the first to make a key makes the
 * only key, and neither loses the grants the other kept. A store remembers the key it read, so a key
 * replaced by another store afterwards is seen at the next launch.
 *
 * Safe under a multi-threaded dispatcher. Medium and file I/O run on the caller's dispatcher.
 *
 * @param grantsDirectory the directory [grantStore] writes in, where a crash can leave its temporary copy.
 * @param mediumId names the medium for the in-process mutex: two stores with one id take turns.
 * @param beforeKeyIsMade called each time this store is about to make a key, and at no other time:
 *   the conformance suite's gate.
 * @param selfTestVerifier the self-test's verify: the provider's, or a test's that fails where
 *   CryptoKit will not.
 * @param personaKeys the persona keys, kept beside the device key in the medium's own place: answers
 *   every [PersonaKeyStore] member, and [forget] erases them.
 * @param clock what a kept grant's [Grant.notAfter] is judged by ([DeviceKeyStore.keepGrant]): the
 *   system clock, or a test's.
 */
internal class AppleDeviceKeyStore(
    private val medium: KeyMedium,
    private val grantStore: DurableStore,
    private val grantsDirectory: String,
    mediumId: String,
    private val beforeKeyIsMade: suspend () -> Unit,
    private val selfTestVerifier: SelfTestVerifier,
    private val personaKeys: PersonaKeyRecords,
    private val clock: Clock,
) : DeviceKeyStore, PersonaKeyStore by personaKeys {
    private val inProcess: Mutex = mutexFor(mediumId)

    @Volatile
    private var key: DeviceKey? = null

    /** Guarded by [inProcess]: one warning per store for an unreadable grants record. */
    private var warnedAboutGrants = false

    override suspend fun deviceKey(): DeviceKey = key ?: exclusively { key ?: readOrMake().also { key = it } }

    override suspend fun grants(): List<Grant> = exclusively { readGrants().grants }

    /**
     * Rewrites the grants record to the passes [keep] keeps, or deletes it when none is kept, deletes the
     * temporary copy a crash in its write can leave, flushes the grants directory, erases every persona
     * key not kept ([PersonaKeyRecords.forgetEveryPersonaKey], each under its handle's lock), then erases
     * the key and whatever the medium set aside ([KeyMedium.erase]); then drops the key this store read.
     * Which passes name the device key is read from the medium afresh: a key that fails its read-back
     * keeps no pass. It holds this process's mutex for the medium throughout. On macOS it
     * also holds the `flock` on `device-key.lock`, which orders processes; the iOS Keychain medium takes
     * no lock across processes.
     *
     * The flush comes before the key is erased because the two can live on different media: on iOS the
     * key is a Keychain item and the grants a file. Without it a power cut could bring the grants file
     * back while the key stayed gone, the one order the grants-before-key rule exists to rule out.
     */
    override suspend fun forget(keep: Set<KeptPersona>): Unit = exclusively {
        val kept = if (keep.isEmpty()) StoredGrants.EMPTY else readGrants().keptThrough(keep, erasedKey())
        if (kept.isEmpty) grantStore.delete(GRANTS) else grantStore.write(GRANTS, kept.encode())
        val temp = "$grantsDirectory/$GRANTS_TEMP_FILE"
        if (unlink(temp) != 0) {
            val code = errno
            check(code == ENOENT) { "kuilt-identity: could not delete $temp (errno=$code)" }
        }
        flushDirectory(grantsDirectory)
        personaKeys.forgetEveryPersonaKey(keep.flatMap { it.handles }.toSet())
        medium.erase()
        key = null
    }

    override suspend fun keepGrant(grant: Grant): Unit = keep(grant, fresh = false)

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

    private suspend fun <T> exclusively(block: suspend () -> T): T = inProcess.withLock { medium.exclusively(block) }

    /** The key the medium holds, as a forget keeping personas judges its passes by. Under the lock. */
    private suspend fun erasedKey(): ErasedDeviceKey {
        val stored = medium.read() ?: return ErasedDeviceKey.None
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
        val stored = medium.read() ?: return make(medium::write)
        val read = try {
            SoftwareDeviceKey.readBack(stored, selfTestVerifier)
        } finally {
            stored.fill(0)
        }
        return when (read) {
            is StoredKey.Usable -> read.key
            is StoredKey.Refused -> make { jwk ->
                val fate = medium.replaceRefused(jwk)
                logger.warn {
                    "kuilt-identity: the device key in ${medium.description} cannot be used: ${read.reason}. " +
                        "It is $fate, and replaced with a new key, so this device is a new device to every " +
                        "room it returns to."
                }
            }
        }
    }

    private suspend fun make(write: (ByteArray) -> Unit): DeviceKey {
        beforeKeyIsMade()
        val made = SoftwareDeviceKey.generate()
        val jwk = made.encodeJwk()
        try {
            write(jwk)
        } finally {
            jwk.fill(0)
        }
        return made
    }

    private suspend fun readGrants(): StoredGrants.Record {
        val record = grantStore.read(GRANTS) ?: return StoredGrants.EMPTY
        return StoredGrants.decode(record) ?: StoredGrants.EMPTY.also {
            if (!warnedAboutGrants) {
                warnedAboutGrants = true
                logger.warn {
                    "kuilt-identity: the grants kept beside ${medium.description} cannot be read and are " +
                        "dropped; this device returns to each room as an ordinary admission until it is " +
                        "granted again."
                }
            }
        }
    }

    internal companion object {
        /** The [StoreKey] the grants record is kept under. */
        val GRANTS: StoreKey = StoreKey("grants")

        /**
         * Where the grants store writes the grants record before renaming it into place: a crash between
         * the two leaves grants here, so a forget deletes it too.
         */
        const val GRANTS_TEMP_FILE: String = "grants.tmp"

        private val registryLock = reentrantLock()

        /** One mutex per medium for the life of the process; a handful of entries. */
        private val mutexes = HashMap<String, Mutex>()

        private fun mutexFor(mediumId: String): Mutex = registryLock.withLock { mutexes.getOrPut(mediumId) { Mutex() } }
    }
}

/**
 * Where an [AppleDeviceKeyStore] keeps the key's JWK bytes. Each member is called inside
 * [exclusively], under the store's in-process mutex.
 */
internal interface KeyMedium {
    /** Where the key lives, for a log line: a path, or a Keychain service. Never key material. */
    val description: String

    /** Runs [block] holding whatever lock this medium offers across processes, or none. */
    suspend fun <T> exclusively(block: suspend () -> T): T

    /** The stored key's bytes, or `null` only when no key is stored. Throws when it cannot be read now. */
    fun read(): ByteArray?

    /** Stores [jwk] as the key where none is stored. */
    fun write(jwk: ByteArray)

    /**
     * Stores [jwk] in place of a key that was read and refused, and says what became of the refused
     * one, as the rest of a sentence beginning "It is": "kept as …", "overwritten".
     */
    fun replaceRefused(jwk: ByteArray): String

    /**
     * Erases the key and anything this medium set aside or left behind, committed before it returns,
     * so the next [read] answers `null`. Nothing to erase is not a failure; a medium that refuses the
     * erase throws.
     */
    fun erase()
}

/**
 * Commits the entries of [directory] — a deletion or a rename in it — with `F_FULLFSYNC`, falling back to
 * `fsync(2)` where the file system refuses it, as the key file's own writes do. Throws naming the
 * `errno` when the directory cannot be opened or flushed.
 */
internal fun flushDirectory(directory: String) {
    val fd = open(directory, O_RDONLY or O_CLOEXEC)
    if (fd < 0) throw IllegalStateException("kuilt-identity: could not open $directory to flush it (errno=$errno)")
    try {
        if (fcntl(fd, F_FULLFSYNC) != 0 && fsync(fd) != 0) {
            throw IllegalStateException("kuilt-identity: could not flush $directory (errno=$errno)")
        }
    } finally {
        close(fd)
    }
}

/** Letters, digits, `.`, `_` and `-`, and neither `.` nor `..`: one path segment, one Keychain service suffix. */
internal fun requireAppId(appId: String) {
    require(APP_ID.matches(appId) && appId != "." && appId != "..") {
        "appId must be one path segment of letters, digits, '.', '_' and '-', and not '.' or '..': \"$appId\""
    }
}

private val APP_ID = Regex("[A-Za-z0-9._-]+")
