package us.tractat.kuilt.identity

import kotlinx.coroutines.CompletableDeferred
// ALLOW-realDispatcher: twoStoresOnOneDirectorySerialiseSignNext races signNext on real threads, which no test dispatcher can do.
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import us.tractat.kuilt.conformance.PersonaKeyStoreBackup
import us.tractat.kuilt.conformance.PersonaKeyStoreFixture
import us.tractat.kuilt.conformance.PersonaKeyStoreRepair
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The persona half of [FileDeviceKeyStoreConformanceTest]'s fixture, over a fresh temp directory:
 * - **reopen:** a brand-new [FileDeviceKeyStore] over the directory, sharing no memory with the last;
 * - **backup:** every file in the directory but the lock files, copied, and put back by deleting the
 *   rest and writing the copies;
 * - **failed write:** the store's own hook throws once, after the new file is written and forced and
 *   before it is renamed into place, which is where a full disk or a refused rename fails;
 * - **damaged key:** the key file truncated to half its length, so it no longer parses;
 * - **unreadable key:** the key file's mode set to `000`, so opening it is refused (`EACCES`);
 * - **broken lock:** a directory where the handle's lock file was, so opening it is refused, to a
 *   superuser too;
 * - **broken listing:** the store's directory moved away, and moved back by the repair;
 * - **changes refused:** the store's directory without its write permission.
 */
internal fun filePersonaKeyFixture(): PersonaKeyStoreFixture {
    val directory = createTempDirectory("kuilt-persona-key")
    val failNext = AtomicBoolean(false)
    fun open() = FileDeviceKeyStore(directory, beforeKeyIsMade = {}, beforePersonaKeyRename = {
        if (failNext.getAndSet(false)) throw IOException("rig: the disk is full")
    })
    return object : PersonaKeyStoreFixture {
        override suspend fun newStore(): DeviceKeyStore = open()

        override suspend fun reopen(): DeviceKeyStore = open()

        override suspend fun snapshot(): PersonaKeyStoreBackup {
            val files = backedUp(directory).associate { it.fileName.toString() to it.readBytes() }
            return PersonaKeyStoreBackup {
                backedUp(directory).forEach(Files::delete)
                files.forEach { (name, bytes) -> directory.resolve(name).writeBytes(bytes) }
            }
        }

        override fun failNextWrite() = failNext.set(true)

        /** The key file truncated to half its length, so it is no longer JSON: a crash mid-copy, say. */
        override suspend fun damageKey(handle: PersonaKeyHandle) {
            val file = keyFile(directory, handle)
            check(Files.exists(file, NOFOLLOW_LINKS)) { "rig: no key file under $handle to damage" }
            file.writeBytes(file.readBytes().let { it.copyOf(it.size / 2) })
        }

        override suspend fun makeUnreadable(handle: PersonaKeyHandle) = denyReads(keyFile(directory, handle))

        override suspend fun breakLock(handle: PersonaKeyHandle): PersonaKeyStoreRepair {
            val lock = lockFile(directory, handle)
            Files.deleteIfExists(lock)
            Files.createDirectory(lock)
            return PersonaKeyStoreRepair { Files.delete(lock) }
        }

        override suspend fun breakListing(): PersonaKeyStoreRepair {
            val away = directory.resolveSibling("${directory.fileName}-away")
            Files.move(directory, away)
            return PersonaKeyStoreRepair { Files.move(away, directory) }
        }

        /** A directory with a file in it where the key file was, which a superuser cannot delete as a file either. */
        override suspend fun breakErase(handle: PersonaKeyHandle): PersonaKeyStoreRepair {
            val file = keyFile(directory, handle)
            val away = directory.resolveSibling("${directory.fileName}-${file.fileName}")
            Files.move(file, away)
            val inTheWay = Files.createFile(Files.createDirectory(file).resolve("in-the-way"))
            return PersonaKeyStoreRepair {
                Files.delete(inTheWay)
                Files.delete(file)
                Files.move(away, file)
            }
        }

        override suspend fun refuseChanges(): PersonaKeyStoreRepair {
            val mode = Files.getPosixFilePermissions(directory)
            Files.setPosixFilePermissions(directory, mode.filterNot { it.name.endsWith("_WRITE") }.toSet())
            val refused = try {
                Files.delete(Files.createFile(directory.resolve("rig")))
                false
            } catch (_: AccessDeniedException) {
                true
            }
            check(refused) { "rig: $directory still takes a new file, as it does from a superuser; this test cannot run as root" }
            return PersonaKeyStoreRepair { Files.setPosixFilePermissions(directory, mode) }
        }

        /** Each key is a file of its own, and nothing between them and this store can refuse them all. */
        override suspend fun refuseEveryKey(): PersonaKeyStoreRepair? = null
    }
}

/**
 * Sets [file]'s mode to `000`, as a file with the wrong owner or mode is to the process, and checks
 * that a read is now refused: a superuser reads straight through the mode, and a rig that left the
 * file readable would pass whatever it was meant to check.
 */
internal fun denyReads(file: Path) {
    check(Files.exists(file, NOFOLLOW_LINKS)) { "rig: no file at $file to make unreadable" }
    Files.setPosixFilePermissions(file, emptySet())
    val refused = try {
        Files.readAllBytes(file)
        false
    } catch (_: AccessDeniedException) {
        true
    }
    check(refused) { "rig: $file is still readable at mode 000, as it is to a superuser; this test cannot run as root" }
}

/**
 * [FileDeviceKeyStore]'s persona keys: what only a file store has, beyond the persona half of the
 * conformance suite that [FileDeviceKeyStoreConformanceTest] runs over [filePersonaKeyFixture]. A key
 * file read back with a self-test, a lock that holds across stores and across processes, a directory
 * force that fails after the commit, and a forget that sweeps what a crash left.
 */
class FilePersonaKeyStoreTest {
    /** A write that fails is reported with the file system's own exception as its cause, which says why (#4486). */
    @Test
    fun aFailedWriteCarriesItsIOException(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = filePersonaKeyFixture()
        val store = fixture.newStore()
        val key = store.newPersonaKey()
        fixture.failNextWrite()
        val made = thrownBy { store.newPersonaKey() }
        fixture.failNextWrite()
        val signed = thrownBy { key.signNext({ seq, prev -> layoutAt(seq, prev) }, ::wireOf) }

        assertAll(
            { assertIs<IOException>(assertIs<IllegalStateException>(made, "newPersonaKey: $made").cause, "newPersonaKey's cause") },
            { assertIs<IOException>(assertIs<IllegalStateException>(signed, "signNext: $signed").cause, "signNext's cause") },
        )
    }

    /** A temporary file a crash left that cannot be deleted is that key's failure, and the key file stays (#4463). */
    @Test
    fun aForgetThatCannotDeleteATemporaryFileDeletesNothing(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val directory = createTempDirectory("kuilt-persona-leftover")
        val store = FileDeviceKeyStore(directory)
        val key = store.newPersonaKey()
        val temp = Files.createDirectory(directory.resolve("${keyFile(directory, key.handle).fileName}.1.tmp"))
        Files.createFile(temp.resolve("in-the-way"))
        val failed = thrownBy { store.forgetPersonaKey(key.handle) }

        assertAll(
            { assertIs<IllegalStateException>(failed, "forgetPersonaKey: $failed") },
            { assertTrue(Files.exists(keyFile(directory, key.handle)), "the key file stays") },
        )
    }

    /**
     * A failure of the lock file or of the key directory is [PersonaKeyStoreUnavailableException] with
     * the `IOException` that says why as its cause, from every call that meets it. The conformance suite
     * checks the type.
     */
    @Test
    fun aStoreFailureCarriesTheIOExceptionAsItsCause(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val directory = createTempDirectory("kuilt-persona-key")
        val store = FileDeviceKeyStore(directory)
        val key = store.newPersonaKey()
        val lock = lockFile(directory, key.handle)
        Files.delete(lock)
        Files.createDirectory(lock)
        val sign = thrownBy { key.signNext({ seq, prev -> layoutAt(seq, prev) }, ::wireOf) }
        val forget = thrownBy { store.forgetPersonaKey(key.handle) }
        val away = Files.move(directory, directory.resolveSibling("${directory.fileName}-away"))
        val list = thrownBy { store.personaKeyHandles() }
        val read = thrownBy { store.personaKey(key.handle) }
        val head = thrownBy { key.lastSigned() }
        val make = thrownBy { store.newPersonaKey() }
        Files.move(away, directory)

        assertAll(
            *listOf("signNext" to sign, "forgetPersonaKey" to forget, "personaKeyHandles" to list, "personaKey" to read, "lastSigned" to head, "newPersonaKey" to make)
                .map { (call, thrown) ->
                    {
                        assertIs<PersonaKeyStoreUnavailableException>(thrown, "$call: $thrown")
                        assertIs<IOException>(thrown.cause, "$call's cause: ${thrown.cause}")
                        Unit
                    }
                }.toTypedArray(),
        )
    }

    /**
     * A lock file something else in this process holds, as a second class loader's kuilt would, is the
     * store's failure. The JVM reports it as `OverlappingFileLockException`, an [IllegalStateException],
     * so left alone it would read as one damaged record.
     */
    @Test
    fun aLockHeldElsewhereInThisProcessIsTheStoresFailure(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val directory = createTempDirectory("kuilt-persona-key")
        val store = FileDeviceKeyStore(directory)
        val key = store.newPersonaKey()
        val (sign, forget) = FileChannel.open(lockFile(directory, key.handle), WRITE).use { held ->
            held.lock()
            thrownBy { key.signNext({ seq, prev -> layoutAt(seq, prev) }, ::wireOf) } to thrownBy { store.forgetPersonaKey(key.handle) }
        }
        val after = store.personaKey(key.handle)?.id

        assertAll(
            { assertIs<PersonaKeyStoreUnavailableException>(sign, "signNext: $sign") },
            { assertIs<OverlappingFileLockException>(sign?.cause, "signNext's cause: ${sign?.cause}") },
            { assertIs<PersonaKeyStoreUnavailableException>(forget, "forgetPersonaKey: $forget") },
            { assertIs<OverlappingFileLockException>(forget?.cause, "forgetPersonaKey's cause: ${forget?.cause}") },
            { assertEquals(key.id, after, "and the key is kept") },
        )
    }

    /** A caller cancelled before its lock fails is cancelled, not told the store is broken. */
    @Test
    fun aCancelledCallerIsNotToldTheStoreFailed(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val directory = createTempDirectory("kuilt-persona-key")
        val store = FileDeviceKeyStore(directory)
        val key = store.newPersonaKey()
        Files.delete(lockFile(directory, key.handle))
        Files.createDirectory(lockFile(directory, key.handle))
        val live = thrownBy { store.forgetPersonaKey(key.handle) }
        var thrown: Throwable? = null
        launch {
            coroutineContext.job.cancel()
            try {
                store.forgetPersonaKey(key.handle)
            } catch (e: Throwable) {
                thrown = e
            }
        }.join()

        assertAll(
            { assertIs<PersonaKeyStoreUnavailableException>(live, "rig: a live caller meets the broken lock: $live") },
            { assertIs<CancellationException>(thrown, "the cancelled one is cancelled: $thrown") },
        )
    }

    /**
     * A key file that is there and cannot be read is the interface's [IllegalStateException], from
     * [FileDeviceKeyStore.personaKey] and from a held key's [PersonaDeviceKey.lastSigned], carrying the
     * `IOException` that says why. The conformance suite checks the type; this checks the cause, which
     * only a file store has.
     */
    @Test
    fun unreadableKeyFileThrowsIllegalStateWithTheIOExceptionAsItsCause(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val directory = createTempDirectory("kuilt-persona-key")
        val key = FileDeviceKeyStore(directory).newPersonaKey()
        denyReads(keyFile(directory, key.handle))

        val read = thrownBy { FileDeviceKeyStore(directory).personaKey(key.handle) }
        val head = thrownBy { key.lastSigned() }

        assertAll(
            { assertIs<IllegalStateException>(read, "personaKey: $read") },
            { assertIs<AccessDeniedException>(read?.cause, "with the refused open as its cause: ${read?.cause}") },
            { assertIs<IllegalStateException>(head, "lastSigned: $head") },
            { assertIs<AccessDeniedException>(head?.cause, "with the refused open as its cause: ${head?.cause}") },
        )
    }

    /**
     * A forget erases every key file and every temporary file a crash left for a key, one whose key
     * file was never renamed into place included. Only lock files are left, which hold nothing.
     */
    @Test
    fun forgetSweepsTheTemporaryFilesACrashLeft(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val directory = createTempDirectory("kuilt-persona-key")
        val store = FileDeviceKeyStore(directory)
        val kept = store.newPersonaKey()
        val orphan = PersonaKeyHandle("ab".repeat(16))
        val leftover = directory.resolve("${FilePersonaKeys.PREFIX}${orphan.value}${FilePersonaKeys.SUFFIX}.123.tmp")
        leftover.writeBytes(byteArrayOf(1, 2, 3))
        val before = Files.exists(leftover, NOFOLLOW_LINKS) && Files.exists(keyFile(directory, kept.handle), NOFOLLOW_LINKS)

        store.forget()
        val left = Files.newDirectoryStream(directory, "${FilePersonaKeys.PREFIX}*").use { files -> files.map { it.fileName.toString() } }

        assertAll(
            { assertTrue(before, "precondition: a key file and a crash's temporary file were there") },
            { assertTrue(left.all { it.endsWith(FilePersonaKeys.LOCK_SUFFIX) }, "only lock files are left: $left") },
            { assertTrue(left.isNotEmpty(), "precondition: the listing saw the directory") },
        )
    }

    /**
     * A key file whose signing half, sealing half or whole record is damaged is refused on read, and
     * left as it is: not replaced, not moved, still listed.
     */
    @Test
    fun personaKeyFileIsSelfTestedOnRead(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val directory = createTempDirectory("kuilt-persona-key")
        val store = FileDeviceKeyStore(directory)
        val intact = store.newPersonaKey()
        val badSigning = store.newPersonaKey()
        val badSealing = store.newPersonaKey()
        val badRecord = store.newPersonaKey()
        val donor = recordOf(directory, intact.handle)
        // Each splice takes `d` from the intact key's file, so each damaged file is well-formed JSON whose
        // halves no longer belong together, and only a self-test can tell.
        spliceD(directory, badSigning.handle, "signing", from = donor)
        spliceD(directory, badSealing.handle, "sealing", from = donor)
        keyFile(directory, badRecord.handle).let { it.writeBytes(it.readBytes().let { bytes -> bytes.copyOf(bytes.size / 2) }) }
        val damaged = listOf(badSigning, badSealing, badRecord).map { keyFile(directory, it.handle).readBytes() }

        val reopened = FileDeviceKeyStore(directory)
        val intactBack = reopened.personaKey(intact.handle)
        val signingRead = thrownBy { reopened.personaKey(badSigning.handle) }
        val sealingRead = thrownBy { reopened.personaKey(badSealing.handle) }
        val recordRead = thrownBy { reopened.personaKey(badRecord.handle) }
        val after = listOf(badSigning, badSealing, badRecord).map { keyFile(directory, it.handle).readBytes() }
        val listed = reopened.personaKeyHandles().toSet()
        // Forgetting never reads the file, so a key that cannot be read can still be erased.
        listOf(badSigning, badSealing, badRecord).forEach { reopened.forgetPersonaKey(it.handle) }
        val damagedLeft = listOf(badSigning, badSealing, badRecord).filter { Files.exists(keyFile(directory, it.handle), NOFOLLOW_LINKS) }
        val listedAfterForget = reopened.personaKeyHandles()

        assertAll(
            { assertEquals(intact.id, intactBack?.id, "precondition: an undamaged file reads back as its key") },
            { assertEquals(intact.sealingKey, intactBack?.sealingKey, "with its sealing key") },
            { assertIs<IllegalStateException>(signingRead, "a signing half that does not sign for its name is refused") },
            { assertTrue(signingRead?.message.orEmpty().contains("signing key"), "by the signing self-test: ${signingRead?.message}") },
            { assertIs<IllegalStateException>(sealingRead, "a sealing half whose d is another key's is refused") },
            { assertTrue(sealingRead?.message.orEmpty().contains("sealing key"), "by the sealing self-test: ${sealingRead?.message}") },
            { assertIs<IllegalStateException>(recordRead, "a truncated record is refused") },
            { assertTrue(recordRead?.message.orEmpty().contains("not a persona key record"), "as no record: ${recordRead?.message}") },
            { assertTrue(damaged.indices.all { damaged[it].contentEquals(after[it]) }, "every damaged file is left as it was") },
            { assertEquals(setOf(intact, badSigning, badSealing, badRecord).map { it.handle }.toSet(), listed, "and still listed") },
            { assertEquals(emptyList(), damagedLeft.map { it.handle }, "forgetting a damaged key removes its file") },
            { assertEquals(listOf(intact.handle), listedAfterForget, "and only the intact key is listed after") },
        )
    }

    /**
     * Two stores over one directory in one process, racing `signNext` on one key from real threads, take
     * every seq once, in one chain. They share the handle's in-process mutex; without it the second
     * store's `FileChannel.lock` would throw `OverlappingFileLockException`, since a JVM holds file
     * locks for the whole process.
     */
    @Test
    fun twoStoresOnOneDirectorySerialiseSignNext(): Unit = runBlocking {
        val directory = createTempDirectory("kuilt-persona-key")
        val first = FileDeviceKeyStore(directory)
        val second = FileDeviceKeyStore(directory)
        val made = first.newPersonaKey()
        val views = listOf(made, assertNotNull(second.personaKey(made.handle)))
        val inCompose = AtomicInteger()
        val overlaps = AtomicInteger()
        val completed = AtomicInteger()
        val calls = ConcurrentLinkedQueue<Composed>()

        val results = withTimeout(REAL_TIME_BOUND) {
            withContext(Dispatchers.Default) {
                List(CALLERS) { index ->
                    async {
                        views[index % views.size].signNext(
                            { seq, prev ->
                                if (inCompose.incrementAndGet() > 1) overlaps.incrementAndGet()
                                delay(1)
                                inCompose.decrementAndGet()
                                layoutAt(seq, prev).also { calls += Composed(seq, prev, it) }
                            },
                            ::wireOf,
                        ).also { completed.incrementAndGet() }
                    }
                }.awaitAll()
            }
        }
        val bySeq = calls.sortedBy { it.seq }
        val head = FileDeviceKeyStore(directory).personaKey(made.handle)?.lastSigned()
        val highest = results.first { it.layout.contentEquals(bySeq.last().layout) }

        assertAll(
            { assertEquals(CALLERS, completed.get(), "every caller's signNext ran to the end") },
            { assertEquals(0, overlaps.get(), "no two composes ran at once") },
            { assertEquals((1L..CALLERS).toList(), bySeq.map { it.seq }, "every seq from 1 to $CALLERS once") },
            { assertTrue(bySeq.zipWithNext().all { (a, b) -> b.prev == hashOf(a.layout) }, "one chain, each naming the one before") },
            { assertContentEquals(wireOf(highest), head, "the head on disk is the highest seq's") },
        )
    }

    /**
     * A second process holding a key's lock, inside its own `signNext`, keeps this process's `signNext`
     * waiting on the `FileChannel.lock` until it has written its head; this one then composes the seq
     * after it and names its statement as `prev`.
     *
     * The other process is a child JVM running [PersonaKeyLockHolder] on this test's classpath, which
     * stops inside its `compose` until it is told to go on. The test watches its own signing thread
     * until that thread is parked in `FileChannelImpl.lock`, which is the proof the cross-process lock
     * is what holds it, and only then lets the child go.
     */
    @Test
    fun twoProcessesOnOneKeySerialiseSignNext(): Unit = runBlocking {
        val directory = createTempDirectory("kuilt-persona-key")
        val made = FileDeviceKeyStore(directory).newPersonaKey()
        made.signNext({ seq, prev -> layoutAt(seq, prev) }, ::wireOf)
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        // ALLOW-selfSkipGate: this test's own classpath, which the other process runs the holder from.
        val classpath = System.getProperty("java.class.path")
        val child = ProcessBuilder(
            java,
            "-cp",
            classpath,
            PersonaKeyLockHolder::class.java.name,
            directory.toString(),
            made.handle.value,
        ).redirectError(directory.resolve("child.err").toFile()).start()
        try {
            val lines = LinkedBlockingQueue<String>()
            thread(isDaemon = true) { child.inputStream.bufferedReader().forEachLine { lines.put(it) } }
            val composing = nextProtocolLine(lines)
            val (childSeq, childLayout) = parseComposing(composing, directory)

            val parentComposed = CompletableDeferred<Composed>()
            val parentResult = CompletableDeferred<Result<SignedNext>>()
            val parentThread = AtomicReference<Thread>()
            thread {
                parentThread.set(Thread.currentThread())
                val outcome = runBlocking {
                    try {
                        Result.success(made.signNext({ seq, prev -> layoutAt(seq, prev).also { parentComposed.complete(Composed(seq, prev, it)) } }, ::wireOf))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        Result.failure(e)
                    }
                }
                parentResult.complete(outcome)
            }
            val waitedOnTheFileLock = awaitParkedInFileLock(parentThread)
            val composedWhileHeld = parentComposed.isCompleted
            child.outputStream.bufferedWriter().apply { write("go\n"); flush() }
            val childDone = nextProtocolLine(lines)
            val childExited = child.waitFor(CHILD_WAIT_SECONDS, TimeUnit.SECONDS)
            val parentSigned = withTimeout(REAL_TIME_BOUND) { parentResult.await() }.getOrThrow()
            val parentCall = parentComposed.await()
            val head = FileDeviceKeyStore(directory).personaKey(made.handle)?.lastSigned()

            assertAll(
                { assertEquals(2L, childSeq, "rig: the other process composed the seq after ours, inside its lock") },
                { assertTrue(waitedOnTheFileLock, "rig: this process's signNext waited in FileChannel.lock") },
                { assertFalse(composedWhileHeld, "this process did not compose while the other held the key") },
                { assertEquals("SIGNED", childDone, "the other process kept its statement") },
                { assertTrue(childExited && child.exitValue() == 0, "and exited cleanly") },
                { assertEquals(3L, parentCall.seq, "this process composed the seq after the other's") },
                { assertEquals(hashOf(childLayout), parentCall.prev, "naming the other's statement") },
                { assertContentEquals(wireOf(parentSigned), head, "the head on disk is this process's statement") },
            )
        } finally {
            child.destroyForcibly()
        }
    }

    /**
     * The rename is the commit point. When forcing the directory fails after the new file is renamed
     * into place (`EINVAL` on some FUSE, SMB and network mounts), the head on disk has already moved, so
     * `signNext` returns the statement rather than throwing, and the next one names it as `prev`.
     */
    @Test
    fun directoryForceFailingAfterTheRenameStillReturnsTheKeptStatement(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val directory = createTempDirectory("kuilt-persona-key")
        val failNextForce = AtomicBoolean(false)
        val forcesFailed = AtomicInteger()
        val store = FileDeviceKeyStore(directory, beforeKeyIsMade = {}, beforePersonaKeyDirectoryForce = {
            if (failNextForce.getAndSet(false)) {
                forcesFailed.incrementAndGet()
                throw IOException("rig: EINVAL forcing the directory")
            }
        })
        val key = store.newPersonaKey()
        val calls = mutableListOf<Composed>()
        fun composer(): suspend (Long, StatementHash?) -> ByteArray = { seq, prev -> layoutAt(seq, prev).also { calls += Composed(seq, prev, it) } }
        key.signNext(composer(), ::wireOf)

        failNextForce.set(true)
        val outcome = try {
            Result.success(key.signNext(composer(), ::wireOf))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
        val head = key.lastSigned()
        val headAfterRestart = FileDeviceKeyStore(directory).personaKey(key.handle)?.lastSigned()
        key.signNext(composer(), ::wireOf)
        val returned = outcome.getOrNull()

        assertAll(
            { assertEquals(1, forcesFailed.get(), "rig: the directory force failed once, after the rename") },
            { assertNull(outcome.exceptionOrNull(), "signNext returns the statement its head already holds") },
            { assertContentEquals(returned?.let(::wireOf), head, "lastSigned is what signNext returned") },
            { assertContentEquals(returned?.let(::wireOf), headAfterRestart, "and so after a restart") },
            { assertEquals(listOf(1L, 2L, 3L), calls.map { it.seq }, "the next statement takes the seq after it") },
            { assertEquals(returned?.layout?.let(::hashOf), calls.last().prev, "and names it as prev") },
        )
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private class Composed(val seq: Long, val prev: StatementHash?, val layout: ByteArray)

    /**
     * The child's next line of [PROTOCOL], skipping anything else it prints on stdout (a logging
     * library's start-up banner, for one), or `null` when none arrives within [CHILD_WAIT_SECONDS].
     */
    private fun nextProtocolLine(lines: LinkedBlockingQueue<String>): String? {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CHILD_WAIT_SECONDS)
        while (true) {
            val line = lines.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS) ?: return null
            if (line.startsWith("$PROTOCOL ")) return line.removePrefix("$PROTOCOL ")
        }
    }

    private fun parseComposing(line: String?, directory: Path): Pair<Long, ByteArray> {
        val parts = line?.split(' ')
        check(parts != null && parts.size == 3 && parts[0] == "COMPOSING") {
            "the child never reached compose: '$line'; its stderr: ${directory.resolve("child.err").toFile().readText()}"
        }
        return parts[1].toLong() to parts[2].hexToByteArray()
    }

    /** Polls [thread]'s stack until it is inside `FileChannelImpl.lock`, or [REAL_TIME_BOUND] passes. */
    private suspend fun awaitParkedInFileLock(thread: AtomicReference<Thread>): Boolean {
        repeat(LOCK_POLLS) {
            val parked = thread.get()?.stackTrace.orEmpty().any { it.className.endsWith("FileChannelImpl") && it.methodName == "lock" }
            if (parked) return true
            delay(LOCK_POLL_INTERVAL)
        }
        return false
    }

    private suspend fun thrownBy(block: suspend () -> Unit): Throwable? = try {
        block()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        e
    }

    private companion object {
        const val CALLERS = 24
        const val CHILD_WAIT_SECONDS = 60L
        const val LOCK_POLLS = 600
        const val LOCK_POLL_INTERVAL = 50L
        val REAL_TIME_BOUND = 60.seconds
    }
}

/**
 * The other process in [FilePersonaKeyStoreTest.twoProcessesOnOneKeySerialiseSignNext]:
 * opens a [FileDeviceKeyStore] over `args[0]`, signs the next statement of the key under handle
 * `args[1]`, and stops inside `compose` (printing `COMPOSING <seq> <layout hex>`, after [PROTOCOL]) until a line arrives
 * on stdin; prints `SIGNED` once `signNext` returns.
 */
object PersonaKeyLockHolder {
    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        val store = FileDeviceKeyStore(Path.of(args[0]))
        val key = checkNotNull(store.personaKey(PersonaKeyHandle(args[1]))) { "no key under ${args[1]}" }
        key.signNext(
            { seq, prev ->
                layoutAt(seq, prev).also {
                    println("$PROTOCOL COMPOSING $seq ${it.toHexString()}")
                    System.out.flush()
                    readlnOrNull()
                }
            },
            ::wireOf,
        )
        println("$PROTOCOL SIGNED")
        System.out.flush()
    }
}

/** What starts each line [PersonaKeyLockHolder] prints for the test, so other stdout is ignored. */
private const val PROTOCOL = "kuilt-lock-holder:"

/** Every regular file in [directory] but the lock files: what a backup of the store holds. */
private fun backedUp(directory: Path): List<Path> = Files.newDirectoryStream(directory).use { files ->
    files.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) && !it.fileName.toString().endsWith(".lock") }
}

private fun lockFile(directory: Path, handle: PersonaKeyHandle): Path =
    directory.resolve("${FilePersonaKeys.PREFIX}${handle.value}${FilePersonaKeys.LOCK_SUFFIX}")

private fun keyFile(directory: Path, handle: PersonaKeyHandle): Path =
    directory.resolve("${FilePersonaKeys.PREFIX}${handle.value}${FilePersonaKeys.SUFFIX}")

private fun recordOf(directory: Path, handle: PersonaKeyHandle): JsonObject =
    Json.parseToJsonElement(keyFile(directory, handle).readBytes().decodeToString()).jsonObject

/** [handle]'s file with its [half]'s `d` replaced by the same half's `d` in [from]. */
private fun spliceD(directory: Path, handle: PersonaKeyHandle, half: String, from: JsonObject) {
    val record = recordOf(directory, handle)
    val donorD = from.getValue(half).jsonObject.getValue("d").jsonPrimitive
    val own = record.getValue(half).jsonObject
    check(own.getValue("d").jsonPrimitive != donorD) { "precondition: two different keys" }
    val spliced = JsonObject(record + (half to JsonObject(own + ("d" to JsonPrimitive(donorD.content)))))
    keyFile(directory, handle).writeBytes(spliced.toString().encodeToByteArray())
}

/**
 * A persona-tagged layout carrying [seq] and [prev], in the header every persona statement opens with:
 * `u16 tag length ‖ tag ‖ version ‖ (u16 length ‖ field)…`. Its tag is one no real statement uses.
 */
private fun layoutAt(seq: Long, prev: StatementHash?): ByteArray {
    val tag = "kuilt/persona-file-test"
    val fields = listOf(ByteArray(Long.SIZE_BYTES) { (seq ushr (8 * (Long.SIZE_BYTES - 1 - it))).toByte() }, prev?.bytes ?: ByteArray(0))
    val out = mutableListOf<Byte>()
    fun u16(value: Int) {
        out += (value ushr 8).toByte()
        out += value.toByte()
    }
    u16(tag.length)
    tag.forEach { out += it.code.toByte() }
    out += 1
    fields.forEach { field ->
        u16(field.size)
        field.forEach { out += it }
    }
    return out.toByteArray()
}

private fun wireOf(layout: ByteArray, signature: StatementSignature): ByteArray =
    layout + signature.signer.compressedPoint() + signature.value

private fun wireOf(signed: SignedNext): ByteArray = wireOf(signed.layout, signed.signature)

private fun hashOf(layout: ByteArray): StatementHash = StatementHash.of(layout)
