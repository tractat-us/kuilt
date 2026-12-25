package us.tractat.kuilt.identity

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.KeyAgreement

private val logger = KotlinLogging.logger("us.tractat.kuilt.identity.AndroidKeystoreDeviceKeyStore")

/**
 * The persona keys an [AndroidKeystoreDeviceKeyStore] keeps. [AndroidKeystoreDeviceKeyStore] says what
 * a reader of the store needs to know; this class is how it is done.
 *
 * Each [PersonaKeyHandle] names two Keystore keys and one file:
 *
 * - the signing key, an EC P-256 key for signing alone, under [signingAlias];
 * - the sealing key, an EC P-256 key for key agreement alone (`PURPOSE_AGREE_KEY`), under
 *   [sealingAlias];
 * - the head file, [headFile], in the store's no-backup directory: the key's chain head once it has
 *   signed, and nothing before. Its presence is what makes the handle a key of this store.
 *
 * Both keys are made first, when the key is, and never rewritten; only the head file changes after.
 * The head file is written whole to a temporary file, forced, and renamed over the old one, so a
 * crash leaves the head before or the head after. It carries its own SHA-256, so a file that was cut
 * short or changed is refused rather than read as a different head.
 *
 * **The head is not in the keys' write, so the store relies on the keys never being rewritten.** Only
 * the head file moves, and neither the Keystore nor the no-backup directory is copied by Auto Backup or
 * a device-to-device transfer, so Android's own restore brings back neither half. One path is left
 * open: a backup tool running as root that restores the app's files alone rewinds the head while the
 * Keystore keys survive. The next [PersonaDeviceKey.signNext] then reuses a seq the persona has already
 * seen (plan scenario B6), which the persona's fork alert (Decided 28) surfaces; nothing here prevents
 * it.
 *
 * A crash between making the keys and writing the first head file, or between deleting the head file
 * and deleting the keys in a forget, leaves Keystore keys that no head file names: [personaKeyHandles]
 * does not list them and the store never reads them. The first [personaKeyHandles] call on each store
 * sweeps them ([sweepOrphans]): it lists the Keystore's aliases under `<storeAlias>-persona-`, and
 * deletes a handle's keys only when, under that handle's lock, its head file is certainly absent. The
 * lock keeps a key being made, here or in another process, from being swept. A sweep that fails is
 * logged and tried again on the next listing.
 *
 * **The rename is the commit point.** A failure up to and including it leaves the old head, and
 * [PersonaDeviceKey.signNext] throws with nothing kept. Once the new file is renamed into place the
 * head has moved, so a failure after it (forcing the directory) is logged and the statement is
 * returned: a throw there would tell the caller nothing was kept while the next statement named it
 * as `prev`.
 *
 * **Every call on a handle holds its lock**: a mutex per handle and directory shared by every store in
 * this process, then a [FileChannel.lock] on `persona-<handle>.lock` across processes, as the device
 * key's calls do on theirs. Two stores, or two processes of one app, on one key therefore take turns,
 * and each composes the seq after the other's. The lock files are created owner-only, hold nothing,
 * and stay after their key is forgotten: deleting a file another process may be waiting to lock would
 * let two processes hold two locks on one handle. The lock is not re-entrant, so a `compose` that
 * calls [personaKey] or [PersonaDeviceKey.signNext] on its own handle waits forever, and a
 * [personaKey] read waits behind another process's whole `signNext` on that handle.
 *
 * @param storeAlias the device key's alias, which every persona key alias starts with, so two apps'
 *   ids in one process never share a key.
 * @param directory the store's no-backup directory, which must exist.
 * @param beforeRename called after a new head file is written and forced and before it is renamed
 *   into place: the conformance suite's failed write. A throw from it leaves the old head.
 * @param beforeDirectoryForce called after the rename, before the directory is forced: a test's
 *   failing force. A throw from it is logged like the force's own.
 * @param afterHeadRead called by [personaKey] after it reads the head file and before it reads the
 *   Keystore, under the handle's lock: a test's place to park a read while a forget is attempted.
 */
internal class AndroidKeystorePersonaKeys(
    private val storeAlias: String,
    directory: File,
    private val backend: KeystoreBackend,
    private val selfTestVerifier: SelfTestVerifier,
    private val beforeRename: () -> Unit,
    private val beforeDirectoryForce: () -> Unit,
    private val afterHeadRead: suspend () -> Unit = {},
) : PersonaKeyRecords {
    private val directory: File = directory.absoluteFile

    /** Tells a failure of the directory from a failure of one file in it. */
    private val keyDirectory = KeyDirectory(this.directory.toPath())

    /** Keys [HANDLE_MUTEXES], so two stores over one directory by two spellings share a mutex. */
    private val realDirectory: String = this.directory.canonicalPath

    /** Whether this store has swept the keys no head file names; set once a sweep finishes. */
    private val swept = AtomicBoolean(false)

    override suspend fun newPersonaKey(): PersonaDeviceKey {
        while (true) {
            val handle = PersonaKeyHandle.random()
            val made = exclusively(handle) { if (headFile(directory, handle).exists()) null else make(handle) }
            if (made != null) return made
        }
    }

    /**
     * The key kept under [handle], read back from the Keystore: the signing key signs for the name its
     * certificate gives, and the sealing key agrees the same secret with a fresh key as its
     * certificate's public half does.
     *
     * @throws IllegalStateException when the head file is there and the record fails its read-back:
     *   a head file that is not one, a key missing from the Keystore, or a key that fails its self-test.
     *   Nothing is replaced or deleted, since a new key would not be the persona's. Also when the
     *   Keystore or the file cannot be read.
     * @throws PersonaKeyStoreUnavailableException when the handle's lock file cannot be opened or locked, as
     *   on storage remounted read-only, or the directory cannot be searched.
     *
     * Under the handle's lock, so a forget in this process or another lands wholly before the read,
     * which then answers `null`, or wholly after it, never between the head file and the Keystore,
     * where it would look like a damaged record.
     */
    override suspend fun personaKey(handle: PersonaKeyHandle): PersonaDeviceKey? = exclusively(handle) {
        if (readHead(handle) == null) {
            null
        } else {
            afterHeadRead()
            read(handle)
        }
    }

    /**
     * Every handle with a head file; the first call on each store also sweeps keys no head file names. A
     * sweep that fails, on a lock file included, is logged: it concerns only keys that name no persona.
     *
     * @throws PersonaKeyStoreUnavailableException when the directory cannot be listed.
     */
    override suspend fun personaKeyHandles(): List<PersonaKeyHandle> {
        if (!swept.get()) {
            try {
                sweepOrphans()
                swept.set(true)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                logger.warn { "kuilt-identity: could not sweep persona keys no head file names (${e::class.simpleName}); the next listing tries again" }
            }
        }
        return keyDirectory.names("$PREFIX*$SUFFIX")
            .mapNotNull { HANDLE_FILE.matchEntire(it)?.groupValues?.get(1) }
            .sorted().map(::PersonaKeyHandle)
    }

    /**
     * Deletes the Keystore keys of every handle whose head file is certainly absent, each under the
     * handle's lock, so a key being made, here or in another process, is not swept: its maker holds the
     * lock from before the keys exist until the head file is committed. `Files.notExists` answers `true`
     * only when the file is known to be absent, so a head file that cannot be checked keeps its keys.
     *
     * A handle whose head file is there is passed over before its lock is taken, so a `compose` that
     * lists the handles never waits on the lock its own `signNext` holds.
     */
    internal suspend fun sweepOrphans() {
        val headless = orphanCandidates().map(::PersonaKeyHandle).filter { Files.notExists(headFile(directory, it).toPath()) }
        headless.forEach { handle ->
            exclusively(handle) {
                if (Files.notExists(headFile(directory, handle).toPath())) {
                    deleteLeftovers(handle)
                    keystore("delete the keys of persona key $handle, which no head file names") { deleteKeys(handle) }
                    logger.warn { "kuilt-identity: deleted the keys of persona key $handle, which a crash left with no head file" }
                }
            }
        }
    }

    /**
     * Deletes every head file not under [keep], each with the temporary files a crash left for it, and
     * then every Keystore key made for a persona under this store's alias but those under [keep], each
     * under its handle's lock: what a forget of the whole device erases. Neither step reads a record, and the second reaches the keys no head file
     * names. A directory or a Keystore that cannot be listed throws.
     */
    override suspend fun forgetEveryPersonaKey(keep: Set<PersonaKeyHandle>) {
        val heads = keyDirectory.names("$PREFIX*").mapNotNull { ANY_HEAD_FILE.matchEntire(it)?.groupValues?.get(1) }
        (heads.toSet() + orphanCandidates()).sorted().map(::PersonaKeyHandle).filter { it !in keep }.forEach { handle ->
            exclusively(handle) {
                deleteLeftovers(handle)
                Files.deleteIfExists(headFile(directory, handle).toPath())
                keystore("delete persona key $handle") { deleteKeys(handle) }
            }
        }
        settle()
    }

    /** Every handle the Keystore holds a persona key alias for under this store's alias. */
    private suspend fun orphanCandidates(): List<String> {
        val pattern = Regex("${Regex.escape(storeAlias)}-persona-([0-9a-f]{32})-(?:signing|sealing)")
        val aliases = keystore("list the Keystore's aliases") { backend.aliases() }
        return aliases.mapNotNull { pattern.matchEntire(it)?.groupValues?.get(1) }.distinct()
    }

    private fun deleteKeys(handle: PersonaKeyHandle) {
        backend.delete(signingAlias(storeAlias, handle))
        backend.delete(sealingAlias(storeAlias, handle))
    }

    /**
     * Deletes, under the handle's lock, any temporary file a crash left, then the head file, which is
     * the commit: from then on the handle names nothing. Then deletes both Keystore keys, whether or not
     * there was a head file, so a forget that failed there finishes on the next call.
     *
     * @throws IllegalStateException when the Keystore refuses to delete a key; the handle already names
     *   nothing, and forgetting it again deletes what is left.
     */
    override suspend fun forgetPersonaKey(handle: PersonaKeyHandle): Unit = exclusively(handle) {
        deleteLeftovers(handle)
        Files.deleteIfExists(headFile(directory, handle).toPath())
        settle()
        keystore("delete persona key $handle") {
            backend.delete(signingAlias(storeAlias, handle))
            backend.delete(sealingAlias(storeAlias, handle))
        }
    }

    /**
     * Makes both keys under [handle], reads them back, and writes a head file with no head, which is
     * the commit. Anything that fails before the commit deletes both keys again and throws.
     */
    private suspend fun make(handle: PersonaKeyHandle): PersonaDeviceKey {
        var kept = false
        try {
            keystore("make persona key $handle") {
                backend.generate(signingAlias(storeAlias, handle))
                backend.generateSealing(sealingAlias(storeAlias, handle))
            }
            val key = read(handle)
            commitOrThrow(handle, HeadRecord(head = null))
            kept = true
            settle()
            return key
        } finally {
            if (!kept) discard(handle)
        }
    }

    /** Both of [handle]'s keys as a [PersonaDeviceKey], self-tested. */
    private suspend fun read(handle: PersonaKeyHandle): PersonaDeviceKey {
        val signing = signingAlias(storeAlias, handle)
        val signer = keystore("load persona key $handle's signing key") { backend.getKey(signing) }
            ?: refuse(handle, "its signing key is not in the Keystore")
        val signingPublic = keystore("read persona key $handle's signing certificate") { backend.getCertificatePublicKey(signing) }
            ?: refuse(handle, "its signing key has no certificate in the Keystore")
        val key = when (val read = readBack(signingPublic, signer, selfTestVerifier)) {
            is KeystoreRead.Usable -> read.key
            is KeystoreRead.Refused -> refuse(handle, "its signing key cannot be used: ${read.reason}")
            is KeystoreRead.Failed -> throw IllegalStateException(
                "kuilt-identity: the Android Keystore could not read persona key $handle's signing key: ${read.failure.description}",
                read.failure.cause,
            )
        }
        val sealing = sealingAlias(storeAlias, handle)
        val sealingPublic = keystore("read persona key $handle's sealing certificate") { backend.getCertificatePublicKey(sealing) }
            ?: refuse(handle, "its sealing key is not in the Keystore")
        val sealingName = nameOf(sealingPublic) ?: refuse(handle, "its sealing key is not a P-256 key (${sealingPublic.algorithm})")
        val probe = keystore("make a probe key for persona key $handle's sealing self-test") { newProbe() }
        val throughCertificate = keystore("agree a secret with persona key $handle's sealing certificate") {
            agreeInSoftware(probe.private, sealingPublic)
        }
        val agrees = try {
            keystore("agree a secret with persona key $handle's sealing key") { backend.agreesWith(sealing, probe.public, throughCertificate) }
        } finally {
            throughCertificate.fill(0)
        } ?: refuse(handle, "its sealing key is not in the Keystore")
        if (!agrees) refuse(handle, "its sealing key's private half does not belong to its certificate")
        return KeystorePersonaKey(handle, key, PersonaSealingKey(sealingName.compressedPoint()))
    }

    /**
     * One handle's key as this store hands it out. It holds the signing key it was read with; the head
     * is always read from the file, so every object for one handle, in any store over the directory,
     * agrees.
     */
    private inner class KeystorePersonaKey(
        override val handle: PersonaKeyHandle,
        private val key: DeviceKey,
        override val sealingKey: PersonaSealingKey,
    ) : PersonaDeviceKey {
        override val id: DidKey get() = key.id

        @IdentityInternalApi
        override suspend fun sign(message: ByteArray): ByteArray = key.sign(message)

        override suspend fun lastSigned(): ByteArray? = readHead(handle)?.head?.wire()

        override suspend fun signNext(
            compose: suspend (seq: Long, prev: StatementHash?) -> ByteArray,
            wire: (layout: ByteArray, signature: StatementSignature) -> ByteArray,
        ): SignedNext = exclusively(handle) {
            val stored = readHead(handle) ?: throw IllegalStateException("kuilt-identity: persona key $handle has been forgotten")
            val held = keystore("read persona key $handle's signing certificate") {
                backend.getCertificatePublicKey(signingAlias(storeAlias, handle))
            }?.let(::nameOf)
            check(held == key.id) { "kuilt-identity: persona key $handle is no longer the key under its alias in the Android Keystore" }
            val head = stored.head
            val seq = (head?.seq ?: 0L) + 1
            check(seq > 0) { "kuilt-identity: persona key $handle has signed its last seq" }
            val layout = compose(seq, head?.hash).copyOf()
            val signature = key.asStatementSigner().sign(layout)
            val next = Head(seq, StatementHash.of(layout), wire(layout.copyOf(), signature))
            // Blocking, with no suspension point, so a cancellation cannot land inside the write.
            commitOrThrow(handle, HeadRecord(next))
            // The head is kept from here on, so a failure after the rename must not throw.
            settle()
            SignedNext(layout, signature)
        }

        override fun toString(): String = "AndroidKeystoreDeviceKeyStore.PersonaKey(${handle.value}, ${key.id.value})"
    }

    /**
     * The head record under [handle], or `null` when there is no head file.
     *
     * @throws IllegalStateException when the file is not a head record, or is there and cannot be read
     *   (its owner or mode, a bad block), with the [IOException] as its cause: `IOException` is not
     *   what [personaKey] promises, and a persona store that catches the promised type to hide one
     *   persona would let it stop every persona opening instead.
     * @throws PersonaKeyStoreUnavailableException when the directory is what cannot be read
     *   ([KeyDirectory.readIfThere]).
     */
    private fun readHead(handle: PersonaKeyHandle): HeadRecord? {
        val bytes = keyDirectory.readIfThere(headFile(directory, handle).toPath(), "persona key $handle") ?: return null
        return HeadRecord.decode(bytes) ?: refuse(handle, "its head file is not a persona key head record")
    }

    /**
     * Runs [block] holding [handle]'s lock: a mutex shared by every store over this directory in this
     * process, then a [FileChannel.lock] on [lockFile] across processes. The mutex comes first because
     * a JVM holds file locks for the whole process: a second channel locking the same file in one
     * process throws rather than waits.
     *
     * Releasing the lock and closing its channel never throw: by then [block] has done its work or
     * thrown its own failure, and either is what the caller must see. A failure there is logged.
     *
     * @throws PersonaKeyStoreUnavailableException when the lock file cannot be opened or locked, with
     *   [block] not run.
     */
    private suspend fun <T> exclusively(handle: PersonaKeyHandle, block: suspend () -> T): T {
        val path = lockFile(directory, handle).toPath()
        return HANDLE_MUTEXES.computeIfAbsent("$realDirectory/${handle.value}") { Mutex() }.withLock {
            val channel = takingLock(handle) { FileChannel.open(path, setOf(CREATE, WRITE), OWNER_ONLY) }
            try {
                val lock = takingLock(handle) { channel.lock() }
                try {
                    block()
                } finally {
                    quietly("release the lock on $path") { lock.release() }
                }
            } finally {
                quietly("close $path") { channel.close() }
            }
        }
    }

    /** Runs [action], logging a failure as a warning instead of throwing it. */
    private inline fun quietly(what: String, action: () -> Unit) {
        try {
            action()
        } catch (e: IOException) {
            logger.warn { "kuilt-identity: could not $what (${e::class.simpleName}); the persona key call it follows stands" }
        }
    }

    /** [commit], with a failure before the rename reported as the interface's word for it. */
    private fun commitOrThrow(handle: PersonaKeyHandle, record: HeadRecord) {
        try {
            commit(handle, record)
        } catch (e: IOException) {
            // `commit` throws only up to and including the rename, so the file still holds the old head
            // and nothing was kept.
            throw IllegalStateException("kuilt-identity: persona key $handle could not keep its head; nothing was kept", e)
        }
    }

    /**
     * Clears [handle]'s crash leftovers, writes [record] to a fresh temporary file, forces it, and
     * renames it over the head file: the commit. Under [handle]'s lock, so no other writer's temporary
     * file for it is live in this process.
     *
     * @throws IOException only when the rename has not happened, so the old file is what is kept.
     */
    private fun commit(handle: PersonaKeyHandle, record: HeadRecord) {
        deleteLeftovers(handle)
        val target = headFile(directory, handle).toPath()
        val temp = Files.createTempFile(directory.toPath(), "${target.fileName}.", TEMP_SUFFIX)
        var renamed = false
        try {
            FileChannel.open(temp, WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(record.encode())
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            beforeRename()
            Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING)
            renamed = true
        } finally {
            if (!renamed) Files.deleteIfExists(temp)
        }
    }

    /**
     * Forces the directory after a rename or a delete, so the change survives a power cut. Never throws:
     * the change has already happened, and a file system that cannot force a directory still holds it.
     */
    private fun settle() {
        try {
            beforeDirectoryForce()
            FileChannel.open(directory.toPath(), READ).use { it.force(true) }
        } catch (e: Exception) {
            logger.warn { "kuilt-identity: could not force $directory after a persona key change (${e::class.simpleName}); the change stands" }
        }
    }

    private fun deleteLeftovers(handle: PersonaKeyHandle) {
        keyDirectory.names("${headFile(directory, handle).name}.*$TEMP_SUFFIX").forEach { Files.deleteIfExists(File(directory, it).toPath()) }
    }

    /** Deletes both of [handle]'s keys after a make that failed; a failure here is logged, not thrown. */
    private fun discard(handle: PersonaKeyHandle) {
        try {
            backend.delete(signingAlias(storeAlias, handle))
            backend.delete(sealingAlias(storeAlias, handle))
        } catch (e: Exception) {
            logger.warn {
                "kuilt-identity: could not delete the keys of persona key $handle, which failed as it was made " +
                    "(${e::class.simpleName}); no head file names them, so the store never reads them"
            }
        }
    }

    /** A key's chain head: its last seq, that statement's layout hash, and its wire form. */
    internal class Head(val seq: Long, val hash: StatementHash, wire: ByteArray) {
        private val wireBytes: ByteArray = wire.copyOf()

        fun wire(): ByteArray = wireBytes.copyOf()
    }

    /**
     * One head file's contents: `version (1) ‖ has head (0 or 1) ‖ [seq (8, big-endian) ‖ layout hash
     * (32) ‖ wire length (4, big-endian) ‖ wire]`, then the SHA-256 of everything before it.
     */
    internal class HeadRecord(val head: Head?) {
        fun encode(): ByteArray {
            val body = ByteBuffer.allocate(bodySize(head?.wire()?.size)).apply {
                put(VERSION)
                if (head == null) {
                    put(0.toByte())
                } else {
                    val wire = head.wire()
                    put(1.toByte())
                    putLong(head.seq)
                    put(head.hash.bytesUnsafe())
                    putInt(wire.size)
                    put(wire)
                }
            }.array()
            return body + Sha256.digest(body)
        }

        companion object {
            private const val VERSION: Byte = 1
            private const val DIGEST_SIZE = 32
            private const val HASH_SIZE = 32
            private const val HEADER = 2
            private const val HEAD_FIXED = Long.SIZE_BYTES + HASH_SIZE + Int.SIZE_BYTES

            private fun bodySize(wireSize: Int?): Int = HEADER + if (wireSize == null) 0 else HEAD_FIXED + wireSize

            /** The record in [bytes], or `null` when they are not exactly one head record. */
            fun decode(bytes: ByteArray): HeadRecord? {
                if (bytes.size < HEADER + DIGEST_SIZE) return null
                val body = bytes.copyOfRange(0, bytes.size - DIGEST_SIZE)
                if (!MessageDigest.isEqual(Sha256.digest(body), bytes.copyOfRange(body.size, bytes.size))) return null
                val buffer = ByteBuffer.wrap(body)
                if (buffer.get() != VERSION) return null
                return when (buffer.get().toInt()) {
                    0 -> if (body.size == HEADER) HeadRecord(head = null) else null
                    1 -> {
                        if (body.size < HEADER + HEAD_FIXED) return null
                        val seq = buffer.long
                        val hash = ByteArray(HASH_SIZE).also(buffer::get)
                        val wireSize = buffer.int
                        if (seq <= 0 || wireSize < 0 || body.size != bodySize(wireSize)) return null
                        HeadRecord(Head(seq, StatementHash(hash), ByteArray(wireSize).also(buffer::get)))
                    }
                    else -> null
                }
            }
        }
    }

    internal companion object {
        /** A head file's name is this, the handle, and [SUFFIX]. */
        const val PREFIX: String = "persona-"

        /** The end of a head file's name. */
        const val SUFFIX: String = ".head"

        private const val TEMP_SUFFIX = ".tmp"

        private val HANDLE_FILE = Regex("${Regex.escape(PREFIX)}([0-9a-f]{32})${Regex.escape(SUFFIX)}")

        /** A head file or a temporary file left for one, never a lock file. */
        private val ANY_HEAD_FILE = Regex("${Regex.escape(PREFIX)}([0-9a-f]{32})${Regex.escape(SUFFIX)}(?:\\..*${Regex.escape(TEMP_SUFFIX)})?")

        /** The Keystore alias of [handle]'s signing key, under the store whose device key is [storeAlias]. */
        fun signingAlias(storeAlias: String, handle: PersonaKeyHandle): String = "$storeAlias-persona-${handle.value}-signing"

        /** The Keystore alias of [handle]'s sealing key, under the store whose device key is [storeAlias]. */
        fun sealingAlias(storeAlias: String, handle: PersonaKeyHandle): String = "$storeAlias-persona-${handle.value}-sealing"

        /** [handle]'s head file in [directory]. */
        fun headFile(directory: File, handle: PersonaKeyHandle): File = File(directory, "$PREFIX${handle.value}$SUFFIX")

        /** The end of a persona key's lock file's name, after [PREFIX] and the handle. */
        const val LOCK_SUFFIX: String = ".lock"

        /** [handle]'s lock file in [directory]: empty, owner-only, kept after the key is forgotten. */
        fun lockFile(directory: File, handle: PersonaKeyHandle): File = File(directory, "$PREFIX${handle.value}$LOCK_SUFFIX")

        /** A new lock file's mode: `0600`. */
        private val OWNER_ONLY = PosixFilePermissions.asFileAttribute(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))

        /**
         * One mutex per handle and directory for the life of the process: one entry per persona key this
         * process has touched, a handful.
         */
        private val HANDLE_MUTEXES = ConcurrentHashMap<String, Mutex>()
    }
}

/** Runs the Keystore or provider [call], reporting any failure as [IllegalStateException]: the store cannot read. */
private suspend inline fun <T> keystore(what: String, call: () -> T): T = try {
    call()
} catch (e: Exception) {
    currentCoroutineContext().ensureActive()
    throw IllegalStateException("kuilt-identity: could not $what (${e::class.simpleName})", e)
}

private fun refuse(handle: PersonaKeyHandle, reason: String): Nothing = throw IllegalStateException(
    "kuilt-identity: persona key $handle cannot be used: $reason. It is left as it is, and nothing replaces it: " +
        "a new key would not be this persona's.",
)

/** A software P-256 key pair for the sealing self-test, from the platform's default provider. */
private fun newProbe() = KeyPairGenerator.getInstance(EC_ALGORITHM).run {
    initialize(ECGenParameterSpec(P256_CURVE))
    generateKeyPair()
}

private fun agreeInSoftware(privateKey: java.security.PrivateKey, peer: PublicKey): ByteArray =
    KeyAgreement.getInstance(AGREEMENT_ALGORITHM).run {
        init(privateKey)
        doPhase(peer, true)
        generateSecret()
    }

private const val EC_ALGORITHM = "EC"
private const val P256_CURVE = "secp256r1"
