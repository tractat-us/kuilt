package us.tractat.kuilt.identity

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.nio.channels.OverlappingFileLockException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * The directory a file-backed persona key store keeps its files in, and the one place that decides
 * whether a failure is one file's or the directory's.
 *
 * A directory that lists its files and will not open them (no search permission) refuses each file as
 * one bad file is refused. A store that blamed each record would hide every persona at once.
 */
internal class KeyDirectory(private val path: Path) {
    /**
     * The names in the directory that match [glob].
     *
     * @throws PersonaKeyStoreUnavailableException when it cannot be listed, all of it: a listing that
     *   fails part way throws rather than answer the names it had.
     */
    fun names(glob: String): List<String> = try {
        Files.newDirectoryStream(path, glob).use { files -> files.map { it.fileName.toString() } }
    } catch (e: DirectoryIteratorException) {
        // What a stream throws for an IOException met while iterating: not an IOException itself.
        throw unlistable(e.cause ?: e)
    } catch (e: IOException) {
        throw unlistable(e)
    }

    /**
     * Every byte of [file], which holds [what], or `null` when the directory can be searched and has no
     * such file.
     *
     * @throws IllegalStateException when [file] itself cannot be read: its owner or mode, a bad block, or
     *   a directory in its place. It carries the [IOException].
     * @throws PersonaKeyStoreUnavailableException when the directory cannot be searched or is not there,
     *   which makes every file in it unreadable or missing alike and says nothing about this one.
     */
    fun readIfThere(file: Path, what: String): ByteArray? = try {
        Files.readAllBytes(file)
    } catch (e: IOException) {
        requireSearchable(e)
        if (e is NoSuchFileException) {
            null
        } else {
            throw IllegalStateException("kuilt-identity: the record of $what in $path cannot be read (${e::class.simpleName}); it is left as it is", e)
        }
    }

    /**
     * Deletes [file], which holds [what], if it is there.
     *
     * @throws IllegalStateException when it is there and cannot be deleted: a file another program holds
     *   open, or a directory in its place. It carries the [IOException].
     * @throws PersonaKeyStoreUnavailableException when the directory cannot be searched or is not there.
     */
    fun deleteIfThere(file: Path, what: String) {
        try {
            Files.deleteIfExists(file)
        } catch (e: IOException) {
            requireSearchable(e)
            throw IllegalStateException("kuilt-identity: $what in $path cannot be deleted (${e::class.simpleName}); forget it again to finish", e)
        }
    }

    /**
     * Looks up `.` in the directory, which needs the search permission a file in it needs, and no
     * file's own. [met] is the failure that asked, and the cause when the directory is to blame.
     *
     * @throws PersonaKeyStoreUnavailableException when the directory cannot be searched or is not there.
     */
    fun requireSearchable(met: IOException) {
        try {
            Files.readAttributes(path.resolve("."), BasicFileAttributes::class.java)
        } catch (probe: IOException) {
            throw PersonaKeyStoreUnavailableException(
                "kuilt-identity: the persona key directory $path cannot be searched (${probe::class.simpleName}), so no key in it can be read",
                met,
            )
        }
    }

    private fun unlistable(cause: Exception) = PersonaKeyStoreUnavailableException(
        "kuilt-identity: the persona key directory $path cannot be listed (${cause::class.simpleName})",
        cause,
    )
}

/**
 * Runs [take], one step of taking [handle]'s lock file. A failure is the store's, not the record's,
 * unless this caller was cancelled: a cancellation can interrupt the thread inside the step, and
 * reaches the caller as the cancellation it is.
 *
 * `OverlappingFileLockException` is an [IllegalStateException], so left alone it would hide a persona:
 * the JVM throws it when something else in this process, another class loader's kuilt say, holds the lock.
 */
internal suspend fun <T> takingLock(handle: PersonaKeyHandle, take: () -> T): T = takingLock("persona key $handle", take)

/** [takingLock] for the lock file of [what], as its failure names it. */
internal suspend fun <T> takingLock(what: String, take: () -> T): T = try {
    take()
} catch (e: IOException) {
    currentCoroutineContext().ensureActive()
    throw lockFailed(what, e)
} catch (e: OverlappingFileLockException) {
    throw lockFailed(what, e)
}

private fun lockFailed(what: String, cause: Exception) = PersonaKeyStoreUnavailableException(
    "kuilt-identity: the lock file of $what cannot be locked (${cause::class.simpleName})",
    cause,
)
