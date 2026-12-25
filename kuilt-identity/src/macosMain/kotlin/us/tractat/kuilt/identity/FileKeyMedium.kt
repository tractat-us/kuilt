@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package us.tractat.kuilt.identity

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.Foundation.NSError
import platform.Foundation.NSFileManager
import platform.posix.EINTR
import platform.posix.ENOENT
import platform.posix.F_FULLFSYNC
import platform.posix.LOCK_EX
import platform.posix.O_CLOEXEC
import platform.posix.O_CREAT
import platform.posix.O_RDONLY
import platform.posix.O_RDWR
import platform.posix.S_IRUSR
import platform.posix.S_IWUSR
import platform.posix.close
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.flock
import platform.posix.free
import platform.posix.fsync
import platform.posix.lstat
import platform.posix.mkstemps
import platform.posix.open
import platform.posix.read
import platform.posix.realpath
import platform.posix.rename
import platform.posix.stat
import platform.posix.strerror_r
import platform.posix.unlink
import platform.posix.write

/**
 * The key as a file, `device-key.jwk`, in [directory]: what the macOS store keeps instead of a Keychain
 * item (Decided 28).
 *
 * ## Writing
 *
 * A key is written to a fresh temporary file `device-key.jwk.<random>.tmp` (mode `0600`, from
 * `mkstemps`), flushed with `F_FULLFSYNC`, renamed over `device-key.jwk`, and then the directory is
 * flushed, so the key file always holds a whole key: none until the rename, the new one after. A
 * crash leaves at most a temporary file, which nothing reads and the next key write deletes.
 *
 * ## Reading
 *
 * Only `ENOENT` from opening the key file means "no key yet". Any other failure to open or read it —
 * no permission, a symbolic-link loop, an I/O error — throws [IllegalStateException] naming the
 * `errno`, and nothing is written.
 *
 * A refused key file is not overwritten: it is renamed to the first free `device-key.jwk.refused-<n>`,
 * so a key judged wrongly can still be put back by hand.
 *
 * ## Across processes
 *
 * [exclusively] holds an exclusive `flock` on `device-key.lock` in the directory, so two processes
 * over one directory take turns, as two stores in one process do through the store's mutex. Waiting
 * for that lock blocks the calling thread, as the desktop JVM store's does.
 *
 * ## Persona keys
 *
 * Each persona key is its own file in the same directory, `persona-<handle>.jwk`, written the same way
 * ([commitPersona]), with its own lock file, `persona-<handle>.lock` ([exclusivelyFor]). What the file
 * holds is [FilePersonaKeys]' business; this class only reads, writes, lists and erases the bytes.
 *
 * A failure of the store rather than of one file throws [PersonaKeyStoreUnavailableException] naming the
 * `errno`: a persona lock file that cannot be opened or locked, or a directory that cannot be listed,
 * cannot be searched, or has gone since this medium was built. Building one creates a missing directory,
 * so a new store over one that is gone starts empty instead of failing. The device key's own calls keep
 * [IllegalStateException] for theirs.
 */
internal class FileKeyMedium(directory: String) : KeyMedium {
    /** The directory, created with any missing ancestors, and resolved through any symbolic links. */
    val directory: String = createdAndResolved(directory.trimEnd('/'))

    private val keyFile = "${this.directory}/$KEY_FILE"
    private val lockFile = "${this.directory}/$LOCK_FILE"

    override val description: String = "the file $keyFile"

    override suspend fun <T> exclusively(block: suspend () -> T): T = holdingFlock(lockFile, ::posixFailed, block)

    override fun read(): ByteArray? = readIfThere(keyFile, ::unreadable)

    override fun write(jwk: ByteArray) {
        removeLeftovers(keyFile)
        writeThenRename(keyFile, jwk, beforeRename = {})
        flushDirectory()
    }

    override fun replaceRefused(jwk: ByteArray): String {
        val aside = generateSequence(1) { it + 1 }.map { "$keyFile.refused-$it" }.first { !exists(it) }
        if (rename(keyFile, aside) != 0) throw posixFailed("rename", aside, errno)
        write(jwk)
        return "kept as $aside"
    }

    /**
     * Deletes every refused key set aside and every temporary key file a crash left, then the key file,
     * and flushes the directory, so the deletions are committed as a key write's rename is. A refused key
     * is a key too, and would tie the device to its past if anyone put it back. The lock file stays: it
     * holds nothing and is the lock the caller holds. Runs under the lock.
     */
    override fun erase() {
        // A listing that failed must throw, not read as empty: that would leave a refused key behind.
        val names = memScoped {
            val error = alloc<ObjCObjectVar<NSError?>>()
            NSFileManager.defaultManager.contentsOfDirectoryAtPath(directory, error = error.ptr)
                ?: throw IllegalStateException(
                    "kuilt-identity: could not list $directory to erase the device key (${error.value?.localizedDescription})",
                )
        }
        names.filterIsInstance<String>().filter { it.startsWith("$KEY_FILE.") }.forEach { unlinkIfThere("$directory/$it") }
        unlinkIfThere(keyFile)
        flushDirectory()
    }

    private fun unlinkIfThere(path: String) {
        if (unlink(path) != 0) {
            val code = errno
            if (code != ENOENT) throw posixFailed("unlink", path, code)
        }
    }

    // ── Persona keys ─────────────────────────────────────────────────────────

    /**
     * Runs [block] holding [handle]'s lock: a mutex shared by every store over this directory in this
     * process, then an exclusive `flock` on `persona-<handle>.lock` across processes.
     *
     * The mutex comes first because a `flock` belongs to an open file description: two stores in one
     * process, each with its own descriptor, would block each other's **threads** in `flock`, and on a
     * single-threaded dispatcher the second would wait on a holder that can never run again. With the
     * mutex held, only another process can keep this one waiting in `flock`, and that wait blocks the
     * calling thread.
     *
     * @throws PersonaKeyStoreUnavailableException when the lock file cannot be opened or locked, with
     *   [block] not run.
     */
    suspend fun <T> exclusivelyFor(handle: PersonaKeyHandle, block: suspend () -> T): T {
        val lock = personaPath(handle, PERSONA_LOCK_SUFFIX)
        return personaMutex(lock).withLock { holdingFlock(lock, ::personaStoreFailed, block) }
    }

    /**
     * The bytes of [handle]'s key file, or `null` only when there is none. Any other failure to open or
     * read it throws [IllegalStateException] naming the `errno`.
     *
     * @throws PersonaKeyStoreUnavailableException when the directory cannot be searched or is not there: that
     *   makes every key file unreadable or missing alike, and says nothing about this one.
     */
    fun readPersona(handle: PersonaKeyHandle): ByteArray? {
        val bytes = readIfThere(personaPath(handle, PERSONA_SUFFIX)) { step, code ->
            unsearchable() ?: unreadablePersona(handle, step, code)
        }
        if (bytes == null) unsearchable()?.let { throw it }
        return bytes
    }

    /**
     * Why the directory cannot be searched, or `null` when it can: `.` is looked up in it, which needs
     * the search permission a file in it needs, and no file's own.
     */
    private fun unsearchable(): PersonaKeyStoreUnavailableException? = memScoped {
        if (stat("$directory/.", alloc<stat>().ptr) == 0) null else personaStoreFailed("stat", directory, errno)
    }

    /** Whether anything, a dangling symbolic link included, is at [handle]'s key file. */
    fun personaExists(handle: PersonaKeyHandle): Boolean = exists(personaPath(handle, PERSONA_SUFFIX))

    /**
     * Writes [record] as [handle]'s key file in one step: a fresh owner-only temporary file, flushed with
     * `F_FULLFSYNC`, renamed over the key file, then the directory flushed. Under [handle]'s lock.
     *
     * **The rename is the commit point.** Up to and including it, a failure leaves the old file and
     * throws [IllegalStateException], or [PersonaKeyStoreUnavailableException] when the directory cannot be
     * listed for a crash's leftovers before anything is written. After it the write has happened, so a directory flush that fails
     * (`EINVAL` on some network and FUSE mounts) is logged and does not throw: a throw would tell the
     * caller nothing was kept while the head on disk had already moved.
     *
     * @param beforeRename called after the temporary file is written and flushed, before the rename: a
     *   test's failed write. A throw from it leaves the old file.
     * @param directoryFlushFault a test's failing directory flush: an `errno` to fail it with, or `null`.
     */
    fun commitPersona(
        handle: PersonaKeyHandle,
        record: ByteArray,
        beforeRename: () -> Unit,
        directoryFlushFault: () -> Int?,
    ) {
        removePersonaLeftovers(handle)
        writeThenRename(personaPath(handle, PERSONA_SUFFIX), record, beforeRename)
        settle("a persona key write", directoryFlushFault)
    }

    /**
     * Deletes any temporary file a crash left for [handle], then its key file, and flushes the directory,
     * logging a flush that fails, since the deletion has happened. Under [handle]'s lock. The lock file
     * stays: it holds nothing, and deleting a file another process may be waiting to lock would let two
     * processes hold two locks on one handle.
     */
    fun erasePersona(handle: PersonaKeyHandle, directoryFlushFault: () -> Int?) {
        val file = personaPath(handle, PERSONA_SUFFIX)
        removePersonaLeftovers(handle)
        unlinkIfThere(file)
        settle("a persona key erase", directoryFlushFault)
    }

    /**
     * Every handle with a key file in the directory, sorted. A listing that fails throws rather than
     * answering empty, which would read as "no keys here".
     */
    fun personaHandles(): List<PersonaKeyHandle> = listPersona(PERSONA_FILE)

    /**
     * Every handle with a key file or a temporary file a crash left for one, sorted: what a forget of
     * every key erases. A listing that fails throws.
     */
    fun personaHandlesWithLeftovers(): List<PersonaKeyHandle> = listPersona(PERSONA_FILE_OR_LEFTOVER)

    private fun listPersona(pattern: Regex): List<PersonaKeyHandle> = personaNames()
        .mapNotNull { pattern.matchEntire(it)?.groupValues?.get(1) }
        .distinct()
        .sorted()
        .map(::PersonaKeyHandle)

    /** Every name in the directory, or [PersonaKeyStoreUnavailableException] when it cannot be listed. */
    private fun personaNames(): List<String> = memScoped {
        val error = alloc<ObjCObjectVar<NSError?>>()
        val names = NSFileManager.defaultManager.contentsOfDirectoryAtPath(directory, error = error.ptr)
            ?: throw PersonaKeyStoreUnavailableException(
                "kuilt-identity: could not list $directory for its persona keys (${error.value?.localizedDescription})",
            )
        names.filterIsInstance<String>()
    }

    /** Deletes the temporary files a crash left for [handle], as [removeLeftovers] does, but a listing that fails throws. */
    private fun removePersonaLeftovers(handle: PersonaKeyHandle) = removeLeftovers(personaPath(handle, PERSONA_SUFFIX), personaNames())

    private fun personaPath(handle: PersonaKeyHandle, suffix: String): String = "$directory/$PERSONA_PREFIX${handle.value}$suffix"

    private fun unreadablePersona(handle: PersonaKeyHandle, step: String, code: Int) = IllegalStateException(
        "kuilt-identity: the persona key file for $handle in $directory is there but cannot be read " +
            "($step: errno=$code, ${describeErrno(code)})",
    )

    /** Flushes the directory after a change that has already happened, logging a failure rather than throwing it. */
    private fun settle(change: String, fault: () -> Int?) {
        val failed = fault()?.let { "fsync" to it } ?: flushDirectoryOrFailure()
        if (failed != null) {
            logger.warn {
                "kuilt-identity: could not flush $directory after $change (${failed.first}: errno=${failed.second}, " +
                    "${describeErrno(failed.second)}); the change stands"
            }
        }
    }

    // ── Shared by the device key and the persona keys ────────────────────────

    /**
     * Runs [block] holding an exclusive `flock` on [lock], created owner-only if it is not there. A lock
     * that cannot be taken throws what [failed] makes of the step and its `errno`.
     */
    private suspend fun <T> holdingFlock(
        lock: String,
        failed: (step: String, path: String, code: Int) -> Throwable,
        block: suspend () -> T,
    ): T {
        val fd = open(lock, O_CREAT or O_RDWR or O_CLOEXEC, OWNER_ONLY)
        if (fd < 0) throw failed("open", lock, errno)
        try {
            while (flock(fd, LOCK_EX) != 0) {
                val code = errno
                if (code != EINTR) throw failed("flock", lock, code)
            }
            return block() // closing the descriptor releases the lock
        } finally {
            close(fd)
        }
    }

    /** Every byte of [path], or `null` only when it is absent; [unreadable] for any other failure. */
    private fun readIfThere(path: String, unreadable: (step: String, code: Int) -> Throwable): ByteArray? {
        val fd = open(path, O_RDONLY or O_CLOEXEC)
        if (fd < 0) {
            val code = errno
            if (code == ENOENT) return null
            throw unreadable("open", code)
        }
        try {
            return readAll(fd) ?: throw unreadable("read", errno)
        } finally {
            close(fd)
        }
    }

    /**
     * Writes [bytes] to a fresh `rw-------` temporary file beside [target] (from `mkstemps`), flushes it,
     * and renames it over [target]. The caller has deleted any temporary file a crash left for [target].
     * Throws [IllegalStateException] only when the rename has not happened, so [target] holds what it held.
     */
    private fun writeThenRename(target: String, bytes: ByteArray, beforeRename: () -> Unit) {
        val (fd, temp) = memScoped {
            val template = "$target.XXXXXX$TEMP_SUFFIX".cstr.getPointer(this)
            mkstemps(template, TEMP_SUFFIX.length) to template.toKString()
        }
        if (fd < 0) throw posixFailed("mkstemps", temp, errno)
        var renamed = false
        try {
            val failed = writeAll(fd, bytes) ?: flush(fd)
            val closed = close(fd) == 0
            if (failed != null) throw posixFailed(failed.first, temp, failed.second)
            if (!closed) throw posixFailed("close", temp, errno)
            beforeRename()
            if (rename(temp, target) != 0) throw posixFailed("rename", target, errno)
            renamed = true
        } finally {
            if (!renamed) unlink(temp)
        }
    }

    /** Deletes what a crash between a temporary file's write and its rename over [target] left. Runs under the lock. */
    private fun removeLeftovers(
        target: String,
        names: List<String> = NSFileManager.defaultManager.contentsOfDirectoryAtPath(directory, error = null).orEmpty().filterIsInstance<String>(),
    ) {
        val prefix = "${target.substringAfterLast('/')}."
        names.filter { it.startsWith(prefix) && it.endsWith(TEMP_SUFFIX) }
            .forEach { unlink("$directory/$it") }
    }

    private fun flushDirectory() {
        val failed = flushDirectoryOrFailure()
        if (failed != null) throw posixFailed(failed.first, directory, failed.second)
    }

    /** Flushes the directory: the failing step and errno, or `null`. */
    private fun flushDirectoryOrFailure(): Pair<String, Int>? {
        val fd = open(directory, O_RDONLY or O_CLOEXEC)
        if (fd < 0) return "open" to errno
        val failed = flush(fd)
        close(fd)
        return failed
    }

    private fun unreadable(step: String, code: Int) = IllegalStateException(
        "kuilt-identity: the device key file $keyFile is there but cannot be read ($step: errno=$code, " +
            "${describeErrno(code)}), so it is kept and no key is made",
    )

    internal companion object {
        /** The key file's name in the store's directory. */
        const val KEY_FILE: String = "device-key.jwk"

        /** The file every call locks, so processes over one directory take turns. */
        const val LOCK_FILE: String = "device-key.lock"

        /** A persona key file's name is this, the handle, and [PERSONA_SUFFIX]. */
        const val PERSONA_PREFIX: String = "persona-"

        /** The end of a persona key file's name. */
        const val PERSONA_SUFFIX: String = ".jwk"

        /** The end of a persona key's lock file's name, after [PERSONA_PREFIX] and the handle. */
        const val PERSONA_LOCK_SUFFIX: String = ".lock"

        private const val TEMP_SUFFIX = ".tmp"

        private val PERSONA_FILE = Regex("${Regex.escape(PERSONA_PREFIX)}([0-9a-f]{32})${Regex.escape(PERSONA_SUFFIX)}")

        private val PERSONA_FILE_OR_LEFTOVER =
            Regex("${Regex.escape(PERSONA_PREFIX)}([0-9a-f]{32})${Regex.escape(PERSONA_SUFFIX)}(?:\\..*${Regex.escape(TEMP_SUFFIX)})?")

        private val registryLock = reentrantLock()

        /**
         * One mutex per persona lock file, by the directory's resolved path, for the life of the process,
         * so every store over one directory shares it: one entry per persona key this process has
         * touched, a handful.
         */
        private val personaMutexes = HashMap<String, Mutex>()

        private fun personaMutex(lockFile: String): Mutex = registryLock.withLock { personaMutexes.getOrPut(lockFile) { Mutex() } }
    }
}

private val logger = KotlinLogging.logger("us.tractat.kuilt.identity.FileKeyMedium")

/** `rw-------`. */
private val OWNER_ONLY = S_IRUSR or S_IWUSR

private const val READ_CHUNK = 4096

/** Every byte [fd] holds, or `null` when a read fails (with `errno` set). */
private fun readAll(fd: Int): ByteArray? {
    var bytes = ByteArray(0)
    val chunk = ByteArray(READ_CHUNK)
    while (true) {
        val count = chunk.usePinned { read(fd, it.addressOf(0), READ_CHUNK.convert()) }
        when {
            count > 0 -> bytes += chunk.copyOf(count.toInt())
            count == 0L -> return bytes.also { chunk.fill(0) }
            errno != EINTR -> return null.also { chunk.fill(0) }
        }
    }
}

/** `write(2)` until every byte is down, retrying a partial write and an `EINTR`; the failing step and errno, or `null`. */
private fun writeAll(fd: Int, bytes: ByteArray): Pair<String, Int>? {
    if (bytes.isEmpty()) return null
    return bytes.usePinned { pinned ->
        var offset = 0
        while (offset < bytes.size) {
            val written = write(fd, pinned.addressOf(offset), (bytes.size - offset).convert())
            if (written >= 0) {
                offset += written.toInt()
            } else {
                val code = errno
                if (code != EINTR) return@usePinned "write" to code
            }
        }
        null
    }
}

/** `F_FULLFSYNC`, falling back to `fsync(2)` where the file system refuses it, as `NSFileManagerDurableStore` does. */
private fun flush(fd: Int): Pair<String, Int>? = when {
    fcntl(fd, F_FULLFSYNC) == 0 -> null
    fsync(fd) == 0 -> null
    else -> "fsync" to errno
}

/** Whether anything, a dangling symbolic link included, is at [path]. */
private fun exists(path: String): Boolean = memScoped {
    lstat(path, alloc<stat>().ptr) == 0 || errno != ENOENT
}

/** [path], created with any missing ancestors, then resolved through symbolic links. */
private fun createdAndResolved(path: String): String {
    memScoped {
        val error = alloc<ObjCObjectVar<NSError?>>()
        val created = NSFileManager.defaultManager.createDirectoryAtPath(
            path = path,
            withIntermediateDirectories = true,
            attributes = null,
            error = error.ptr,
        )
        if (!created) {
            throw IllegalStateException(
                "kuilt-identity: could not create the device key directory $path (${error.value?.localizedDescription})",
            )
        }
    }
    val resolved = realpath(path, null) ?: throw posixFailed("realpath", path, errno)
    return try {
        resolved.toKString()
    } finally {
        free(resolved)
    }
}

private fun posixFailed(step: String, path: String, code: Int) =
    IllegalStateException("kuilt-identity: $step failed for $path (errno=$code, ${describeErrno(code)})")

private fun personaStoreFailed(step: String, path: String, code: Int) =
    PersonaKeyStoreUnavailableException("kuilt-identity: $step failed for $path (errno=$code, ${describeErrno(code)})")

private const val STRERROR_BUFFER_BYTES = 256

private fun describeErrno(code: Int): String = memScoped {
    val buffer = allocArray<ByteVar>(STRERROR_BUFFER_BYTES)
    if (strerror_r(code, buffer, STRERROR_BUFFER_BYTES.convert()) == 0) buffer.toKString() else "unknown"
}
