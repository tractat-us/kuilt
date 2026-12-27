@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package us.tractat.kuilt.store

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.MemScope
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.atomicfu.locks.ReentrantLock
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import platform.Foundation.NSError
import platform.Foundation.NSFileManager
import platform.posix.EFBIG
import platform.posix.EINTR
import platform.posix.ENOENT
import platform.posix.F_FULLFSYNC
import platform.posix.O_CLOEXEC
import platform.posix.O_CREAT
import platform.posix.O_RDONLY
import platform.posix.O_TRUNC
import platform.posix.O_WRONLY
import platform.posix.S_IRUSR
import platform.posix.S_IWUSR
import platform.posix.close
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.fstat
import platform.posix.fsync
import platform.posix.open
import platform.posix.read
import platform.posix.rename
import platform.posix.stat
import platform.posix.strerror_r
import platform.posix.unlink

/**
 * A file-backed [DurableStore] for iOS and macOS backed by `NSFileManager`.
 *
 * Each [StoreKey] maps to a single file under [directory]. Writes use an atomic
 * write-temp-then-rename strategy:
 *
 * 1. Write the bytes to a sibling `.tmp` file through a POSIX descriptor —
 *    `open(O_WRONLY | O_CREAT | O_TRUNC, 0600)`, then `write(2)` until every byte
 *    is down (retrying a partial write and an `EINTR`).
 * 2. Flush that file with `fcntl(fd, F_FULLFSYNC)`, then `close` it.
 * 3. Replace the destination with the temp file using POSIX `rename(2)`, which
 *    swaps the two directory entries atomically.
 *
 * The destination path therefore always names *some* complete record: the previous
 * one until the rename commits, the new one after. A crash before step 3 leaves
 * only the `.tmp` file, which nothing reads; a write or rename that fails unlinks it, and
 * so does a [delete] of the key.
 *
 * ## What survives what
 *
 * **Process** termination (crash, jetsam, force-quit) cannot lose a committed
 * record: the kernel's buffer cache outlives the process.
 *
 * **Power loss** cannot leave the destination empty or torn. Step 2 is what buys
 * that (#2141): without it, `rename(2)` could reach the disk before the new file's
 * data did, so a power cut left a destination that was present, named the new
 * record, and held nothing — with the previous record already gone. `F_FULLFSYNC`
 * rather than `fsync(2)` because on Apple platforms `fsync` hands the data to the
 * drive but does not make the drive flush its own write cache; `F_FULLFSYNC` is
 * Apple's documented way to ask for that. Where the file system refuses it (some
 * network volumes do) the store falls back to `fsync`, the strongest flush such a
 * volume offers.
 *
 * What power loss **can** still do is undo the *rename*: the parent directory is
 * not flushed after step 3, so a power cut just after [write] returns may come back
 * to the **previous** complete record rather than the new one. Old or new, never
 * torn. The two file backends do **not** promise the same thing here:
 * `FileChannelDurableStore` forces the directory after its rename on Linux, macOS
 * and Android, so there a returned write cannot be undone. Only on Windows, where
 * the JVM cannot open a directory to force it, does it make this store's trade.
 *
 * A [delete] is not flushed either, so a power cut just after it returns may bring the entry back.
 *
 * The flush has a cost on every write, which matters because this store sits on a
 * telemetry exporter's per-export path (#1860, #2126). Measured on a Mac's internal
 * SSD (`NSFileManagerDurableStoreFlushCostProbe`, opt-in): about 5 ms median and
 * 7 ms p95 per write, for a 1 KB record and a 123 KB one alike, against well under
 * 1 ms unflushed. The flush cost is per call, not per byte. Not measured on a device.
 *
 * `rename(2)` rather than `NSFileManager.moveItemAtPath:toPath:error:` because
 * the latter refuses to replace an existing destination, which forced an
 * `removeItemAtPath(dest)` first — and *that* unlink was unconditional, so a
 * rename which then failed (or a crash between the two) destroyed every committed
 * record rather than leaving it stale (#2120). `replaceItemAtURL:…` is not an
 * option either: against a *directory* destination it silently succeeds and
 * deletes the tree — the same unconditional destroy this fix removes — where
 * `rename(2)` refuses with `EISDIR`.
 *
 * ## Failures carry their cause
 *
 * Every failure path here reports the underlying cause, and a thrown write failure
 * names it alongside the path, the byte count and whether the parent directory
 * exists. This is not incidental: these calls previously all passed `error = null`,
 * so a device whose writes began failing threw `"atomic rename failed"` with **no
 * cause at all** — no errno, no domain, no code — which is why a field occurrence
 * of the silent-death bug could not be diagnosed from the device's own logs
 * (#1860). Keep the causes wired. Every write step reports `errno`, its
 * `strerror` text and the system call that set it (`open`, `write`, `fsync`,
 * `close`, `rename`); directory creation still goes through `NSFileManager` and
 * reports its `NSError`. `errno` is a *strictly better* cause than the `NSError`s
 * it replaced: Foundation reported an `NSCocoaErrorDomain` code and carried the
 * POSIX errno only nested inside `NSUnderlyingError`, which [describe] does not
 * unwrap — so the actual reason a write failed never reached the message at all.
 *
 * Reads and deletes follow the same rule, and for them it is about more than
 * diagnosis (#3327). [read] answers `null` only for `ENOENT` and [delete] treats only
 * `ENOENT` as its no-op; every other `errno` throws [IllegalStateException]. A read
 * error reported as absence invites the caller to write a fresh value over the one
 * it could not read.
 *
 * ## Directory
 *
 * Pass the path to a directory that your application owns (e.g. a subdirectory
 * of `NSApplicationSupportDirectory` or a temporary directory in tests). The
 * directory is created automatically on first write if it does not already exist.
 *
 * ## Key encoding
 *
 * The filename is [encodeStoreKeyName] of [StoreKey.name] — a lossless, path-safe
 * percent-encoding shared with `FileChannelDurableStore`. **Distinct keys are
 * always distinct files**, so a caller owes this store nothing about its key names:
 * a key may contain dots, spaces, a `/`, a `%`, non-ASCII text, or differ from
 * another key only in case, and it still addresses its own entry.
 *
 * That is a repair, not a long-standing promise. This class used to fold every
 * character outside `[a-zA-Z0-9_-]` onto `_` and document the resulting collision
 * as the *caller's* problem to avoid — under which `a.b`, `a/b`, `a b` and `a:b`
 * all shared one file and a write under one destroyed the value under another,
 * silently (#2506). The two file backends did not even agree with each other:
 * `Char.isLetterOrDigit()` is true for Cyrillic and `[^a-zA-Z0-9_-]` is not, so a
 * key that survived here collided on JVM. Hence one shared encoder rather than two
 * that must agree by inspection.
 *
 * Files written under the old scheme are **orphaned, not migrated**. The encoding's
 * safe set is deliberately narrow (`[a-z0-9-]`) so that an orphan can never be
 * misread as some other key's entry; [encodeStoreKeyName] carries that argument,
 * and states what is *not* promised — filename length.
 *
 * ## Thread safety
 *
 * `NSFileManager.defaultManager` operations are documented thread-safe on Apple
 * platforms, each read and write opens its own descriptor, and `errno` is
 * per-thread. A key's temp file is the one thing two calls share, so [write] and
 * [delete] hold a lock on the entry's path for the whole call: a [delete] that took
 * the temp file between a write's flush and its rename would fail that write
 * (#3873). [read] needs no lock, since the rename is atomic.
 *
 * The lock is shared by every store in this process that names the directory by the
 * same path. A store in another process, or one that reaches the directory through a
 * symbolic link, is not held by it, so a [delete] there can make a [write] here
 * throw.
 *
 * Every method **throws [IllegalArgumentException] if the key's name is not
 * well-formed text** — an unpaired surrogate has no UTF-8 encoding and so no
 * filename. Note this is a property of the *file-backed* stores only:
 * `InMemoryDurableStore` and `IndexedDbDurableStore` accept such a key happily,
 * so a key that passes against an in-memory fake can throw in production. Keys
 * are normally fixed literals, where the question does not arise; it arises when
 * they are built from data.
 *
 * @param directory Absolute path to the directory where files are stored.
 *   A trailing slash is accepted; the implementation normalises it.
 * @param beforeRename called by each [write] once its temp file is flushed and before it is renamed,
 *   under the entry's lock: a test's way into that window.
 */
public class NSFileManagerDurableStore internal constructor(
    private val directory: String,
    private val beforeRename: () -> Unit,
) : DurableStore {

    public constructor(directory: String) : this(directory, beforeRename = {})

    /**
     * The bytes under [key], or `null` when **its file does not exist** — `open(2)` failing with
     * `ENOENT`, and nothing else.
     *
     * Any other failure throws [IllegalStateException] naming the `errno`: a file this process may
     * not open, a directory it may not search, an I/O error. This used to be
     * `NSData.create(contentsOfFile:) ?: return null`, which answers `nil` for every one of those, so
     * a file under Data Protection read while the phone was locked came back as "nothing stored" and
     * a caller wrote over it (#3327).
     *
     * One `open(2)` decides absence, so there is no window between asking and reading. Checking
     * `fileExistsAtPath` first would not only race a concurrent write; it is wrong on its own,
     * because it too answers `false` for a file it is not allowed to see.
     */
    override suspend fun read(key: StoreKey): ByteArray? {
        val path = filePath(key)
        return when (val outcome = readFile(path)) {
            is FileRead.Bytes -> outcome.bytes
            FileRead.Absent -> null
            is FileRead.Failed -> memScoped {
                error(
                    "NSFileManagerDurableStore: read failed for key=${key.name} path=$path " +
                        "cause=errno=${outcome.failure.errno} (${describeErrno(outcome.failure.errno)}) " +
                        "step=${outcome.failure.step}",
                )
            }
        }
    }

    override suspend fun write(key: StoreKey, bytes: ByteArray) {
        val dest = filePath(key)
        lockFor(dest).withLock { writeAtomically(key, dest, bytes) }
    }

    private fun writeAtomically(key: StoreKey, dest: String, bytes: ByteArray) {
        val directoryError = ensureDirectoryExists()
        val tmp = tempPath(dest)
        memScoped {
            // Steps 1 and 2: write the temp file through a POSIX descriptor and flush it to
            // stable storage BEFORE the rename can publish it (#2141). Nothing here suspends,
            // so there is no cancellation point between the open and the close to guard.
            writeFlushed(tmp, bytes)?.let { failure ->
                unlink(tmp)
                error(
                    "NSFileManagerDurableStore: write to temp file failed for key=${key.name} " +
                        "path=$tmp bytes=${bytes.size} " +
                        "cause=errno=${failure.errno} (${describeErrno(failure.errno)}) step=${failure.step} " +
                        "directory=${directoryError.describe()} " +
                        "directoryExists=${directoryExists()}",
                )
            }
            // Step 3: atomically replace dest with tmp. `rename(2)` swaps the two
            // directory entries in one step, so the destination is never absent —
            // it names the previous record until the instant it names the new one.
            // Deliberately NOT moveItemAtPath: that refuses an existing destination,
            // which is what forced an unconditional removeItemAtPath(dest) before
            // it, and that unlink lost every committed record whenever the move
            // then failed (#2120). On failure the destination is untouched and the
            // temp file is unlinked.
            beforeRename()
            if (rename(tmp, dest) != 0) {
                val code = errno
                unlink(tmp)
                error(
                    "NSFileManagerDurableStore: atomic rename failed for key=${key.name} " +
                        "from=$tmp to=$dest bytes=${bytes.size} " +
                        "cause=errno=$code (${describeErrno(code)}) " +
                        "directory=${directoryError.describe()} " +
                        "directoryExists=${directoryExists()}",
                )
            }
        }
    }

    /**
     * Unlink [key]'s file, and the temp file a crash may have left beside it. A file that is not there (`ENOENT`) is the contract's no-op; any other
     * failure throws [IllegalStateException] naming the `errno`.
     *
     * This used to be `removeItemAtPath(…, error = null)`, which threw nothing away but the reason:
     * a delete the file system refused returned exactly as an absent key's does, the caller believed
     * the entry gone, and it came back with the medium. `unlink(2)` rather than `removeItemAtPath`
     * also stops a delete from removing a whole directory tree squatting on the entry's name — the
     * store never puts one there, so it is not the store's to remove.
     */
    override suspend fun delete(key: StoreKey) {
        val path = filePath(key)
        lockFor(path).withLock {
            unlinkIfThere(key, path)
            unlinkIfThere(key, tempPath(path))
        }
    }

    private fun unlinkIfThere(key: StoreKey, path: String) {
        if (unlink(path) == 0) return
        val code = errno
        if (code == ENOENT) return
        memScoped {
            error(
                "NSFileManagerDurableStore: delete failed for key=${key.name} path=$path " +
                    "cause=errno=$code (${describeErrno(code)})",
            )
        }
    }

    // ---- helpers ----

    private fun filePath(key: StoreKey): String =
        normalizedDirectory() + key.filename

    /** The file a [write] of the entry at [path] stages its bytes in, beside it. */
    private fun tempPath(path: String): String = "$path.tmp"

    private fun normalizedDirectory(): String =
        if (directory.endsWith("/")) directory else "$directory/"

    /**
     * Create [directory] if absent, returning the `NSError` if that failed.
     *
     * The error is returned rather than thrown because a failure here is not
     * necessarily fatal — the directory may already exist in a form the call
     * rejects — but it is very often the *reason* the subsequent write fails, so
     * it is carried into that failure's message instead of being discarded.
     */
    private fun ensureDirectoryExists(): NSError? = memScoped {
        val err = alloc<ObjCObjectVar<NSError?>>()
        val created = NSFileManager.defaultManager.createDirectoryAtPath(
            path = normalizedDirectory().trimEnd('/'),
            withIntermediateDirectories = true,
            attributes = null,
            error = err.ptr,
        )
        if (created) null else err.value
    }

    private fun directoryExists(): Boolean =
        NSFileManager.defaultManager.fileExistsAtPath(normalizedDirectory().trimEnd('/'))
}

/**
 * Render an `NSError` for a failure message: domain, code and localized text.
 *
 * Every Foundation call in this store used to pass `error = null`, so an
 * on-device write failure produced a message with no cause whatsoever — no
 * errno, no domain, no code. That is the single reason a device that silently
 * stopped accepting writes could not be diagnosed from its own logs (#1860).
 */
private fun NSError?.describe(): String =
    if (this == null) {
        "none"
    } else {
        "NSError(domain=$domain, code=$code, desc=${localizedDescription})"
    }

/**
 * The lock [NSFileManagerDurableStore] holds while it writes or deletes the entry at [path], the same
 * one for every store in this process. A fixed set shared out by hash rather than one per path, so a
 * caller with ever-new keys grows nothing; two paths that share a lock only wait for each other.
 */
private fun lockFor(path: String): ReentrantLock = ENTRY_LOCKS[path.hashCode().mod(ENTRY_LOCKS.size)]

private val ENTRY_LOCKS: List<ReentrantLock> = List(64) { reentrantLock() }

/** The system call that failed while writing a temp file, and the `errno` it left. */
private class PosixFailure(val step: String, val errno: Int)

/** `rw-------`: the temp file — and so, after the rename, the record — is the owner's alone. */
private val TEMP_FILE_MODE = S_IRUSR or S_IWUSR

/**
 * Write [bytes] to a fresh file at [path] and flush it to stable storage, returning
 * `null` on success or the step that failed.
 *
 * The descriptor is closed on every path, a failed write or flush included; the
 * caller unlinks [path] on failure. Each `errno` is read straight after the call
 * that set it, before `close` can overwrite it.
 */
private fun writeFlushed(path: String, bytes: ByteArray): PosixFailure? {
    val fd = open(path, O_WRONLY or O_CREAT or O_TRUNC, TEMP_FILE_MODE)
    if (fd < 0) return PosixFailure("open", errno)
    val failure = writeFully(fd, bytes) ?: flush(fd)
    val closeFailure = if (close(fd) == 0) null else PosixFailure("close", errno)
    return failure ?: closeFailure
}

/** `write(2)` until every byte is down, retrying a partial write and an `EINTR`. */
private fun writeFully(fd: Int, bytes: ByteArray): PosixFailure? {
    if (bytes.isEmpty()) return null
    return bytes.usePinned { pinned ->
        var offset = 0
        var failure: PosixFailure? = null
        while (offset < bytes.size && failure == null) {
            val written = platform.posix.write(fd, pinned.addressOf(offset), (bytes.size - offset).convert())
            if (written >= 0) {
                offset += written.toInt()
            } else {
                val code = errno
                if (code != EINTR) failure = PosixFailure("write", code)
            }
        }
        failure
    }
}

/**
 * Flush [fd] with `F_FULLFSYNC`, falling back to `fsync(2)` where the file system
 * refuses the full flush — the same fallback SQLite uses on Apple platforms. Only a
 * failure of the fallback is reported; a refused `F_FULLFSYNC` alone is not.
 */
private fun flush(fd: Int): PosixFailure? = when {
    fcntl(fd, F_FULLFSYNC) == 0 -> null
    fsync(fd) == 0 -> null
    else -> PosixFailure("fsync", errno)
}

/** Size of the `strerror_r` buffer; every Darwin errno string fits well inside it. */
private const val STRERROR_BUFFER_BYTES = 256

/**
 * Render an `errno` as its human-readable `strerror` text.
 *
 * `strerror_r`, not `strerror`: the latter may format an unrecognised code into a
 * shared static buffer, and this class documents itself as needing no external
 * locking. A cause that another thread can garble is exactly the kind of
 * untrustworthy diagnostic #1860 is about, so pay the three lines.
 */
private fun MemScope.describeErrno(code: Int): String {
    val buffer = allocArray<ByteVar>(STRERROR_BUFFER_BYTES)
    val filled = strerror_r(code, buffer, STRERROR_BUFFER_BYTES.toULong()) == 0
    return if (filled) buffer.toKString() else "unknown"
}

// ---- POSIX read (apple-only; private to this file) ----

/** What reading one entry's file found. Only [Absent] reads as `null`. */
private sealed interface FileRead {
    class Bytes(val bytes: ByteArray) : FileRead

    /** `open(2)` said `ENOENT`: there is no file, so there is no entry. */
    data object Absent : FileRead

    class Failed(val failure: PosixFailure) : FileRead
}

/**
 * Every byte of the file at [path], [FileRead.Absent] when it does not exist, or the step that
 * failed. The descriptor is closed on every path; a failure to close a descriptor opened read-only
 * is not reported, because the bytes are already in hand.
 */
private fun readFile(path: String): FileRead {
    val fd = open(path, O_RDONLY or O_CLOEXEC)
    if (fd < 0) {
        val code = errno
        return if (code == ENOENT) FileRead.Absent else FileRead.Failed(PosixFailure("open", code))
    }
    try {
        val size = memScoped {
            val info = alloc<stat>()
            if (fstat(fd, info.ptr) != 0) return FileRead.Failed(PosixFailure("fstat", errno))
            info.st_size
        }
        if (size > Int.MAX_VALUE) return FileRead.Failed(PosixFailure("fstat", EFBIG))
        return readToEnd(fd, size.toInt())
    } finally {
        close(fd)
    }
}

/**
 * `read(2)` until end of file, retrying an `EINTR`, into a buffer sized from `fstat`.
 *
 * The size is a hint, not a promise: once the buffer is full a one-byte probe confirms end of file,
 * so a file that grew is still read whole and one that shrank is returned at the length it had. In
 * this store's own protocol neither happens — a write replaces the file by `rename(2)`, and an open
 * descriptor keeps the file it opened — but the file is not only this store's to touch.
 */
private fun readToEnd(fd: Int, sizeHint: Int): FileRead {
    var buffer = ByteArray(sizeHint)
    var filled = 0
    val probe = ByteArray(1)
    while (true) {
        val probing = filled == buffer.size
        val count = if (probing) {
            probe.usePinned { read(fd, it.addressOf(0), 1.convert()) }
        } else {
            buffer.usePinned { read(fd, it.addressOf(filled), (buffer.size - filled).convert()) }
        }
        when {
            count == 0L -> return FileRead.Bytes(if (filled == buffer.size) buffer else buffer.copyOf(filled))
            count > 0 && probing -> {
                buffer = buffer.copyOf(maxOf(buffer.size * 2, GROWTH_FLOOR_BYTES))
                buffer[filled++] = probe[0]
            }
            count > 0 -> filled += count.toInt()
            else -> {
                val code = errno
                if (code != EINTR) return FileRead.Failed(PosixFailure("read", code))
            }
        }
    }
}

/** The smallest buffer [readToEnd] grows to when a file turns out longer than `fstat` said. */
private const val GROWTH_FLOOR_BYTES = 4096
