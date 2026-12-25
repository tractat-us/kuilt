@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package us.tractat.kuilt.identity

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.posix.stat
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CompletableDeferred
// ALLOW-realDispatcher: the serialisation and flock tests race signNext on real threads, which no test dispatcher can do.
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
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
import platform.Foundation.NSFileManager
import platform.posix.EACCES
import platform.posix.EIO
import platform.posix.LOCK_EX
import platform.posix.LOCK_NB
import platform.posix.O_CLOEXEC
import platform.posix.O_CREAT
import platform.posix.O_RDONLY
import platform.posix.O_RDWR
import platform.posix.chmod
import platform.posix.close
import platform.posix.S_IRUSR
import platform.posix.S_IXUSR
import platform.posix.S_IRWXU
import platform.posix.errno
import platform.posix.flock
import platform.posix.mkdir
import platform.posix.open
import platform.posix.rename
import platform.posix.rmdir
import platform.posix.unlink
import us.tractat.kuilt.conformance.PersonaKeyStoreBackup
import us.tractat.kuilt.conformance.PersonaKeyStoreFixture
import us.tractat.kuilt.conformance.PersonaKeyStoreRepair
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The persona half of [MacosFileDeviceKeyStoreConformanceTest]'s fixture, over a fresh temporary
 * directory on the real file system:
 * - **reopen:** a brand-new store over the directory, sharing no memory with the last but the
 *   process-wide per-handle mutex every store over the directory shares;
 * - **backup:** every regular file in the directory but the lock files, copied, and put back by
 *   deleting the rest and writing the copies;
 * - **failed write:** the store's own hook throws once, after the new file is written and flushed and
 *   before it is renamed into place, which is where a full disk or a refused rename fails;
 * - **damaged key:** the key file cut to half its length, so it no longer parses;
 * - **unreadable key:** the key file's mode set to `000`, so opening it is refused (`EACCES`);
 * - **broken lock:** a directory where the handle's lock file was, so opening it is refused (`EISDIR`);
 * - **broken listing:** the store's directory moved away, and moved back by the repair;
 * - **changes refused:** the store's directory without its write permission.
 */
internal fun macosFilePersonaKeyFixture(): PersonaKeyStoreFixture {
    val directory = FileKeyMedium(freshDirectory("kuilt-persona-key")).directory
    val rig = reentrantLock()
    var failNext = false
    fun open() = macosFileKeyStore(
        directory,
        beforePersonaKeyRename = {
            val fail = rig.withLock { failNext.also { failNext = false } }
            if (fail) throw IllegalStateException("rig: the disk is full")
        },
    )
    return object : PersonaKeyStoreFixture {
        override suspend fun newStore(): DeviceKeyStore = open()

        override suspend fun reopen(): DeviceKeyStore = open()

        override suspend fun snapshot(): PersonaKeyStoreBackup {
            val files = backedUp(directory).associateWith { checkNotNull(readFile("$directory/$it")) { "rig: could not read $it" } }
            return PersonaKeyStoreBackup {
                backedUp(directory).forEach { check(unlink("$directory/$it") == 0) { "rig: could not delete $it (errno=$errno)" } }
                files.forEach { (name, bytes) -> writeFile("$directory/$name", bytes) }
            }
        }

        override fun failNextWrite() = rig.withLock { failNext = true }

        /** The key file cut to half its length, so it is no longer JSON: a crash mid-copy, say. */
        override suspend fun damageKey(handle: PersonaKeyHandle) {
            val file = keyFile(directory, handle)
            val held = checkNotNull(readFile(file)) { "rig: no key file under $handle to damage" }
            writeFile(file, held.copyOf(held.size / 2))
        }

        /**
         * The key file's mode set to `000`, so opening it is refused with `EACCES`, and checked: a
         * superuser opens it anyway, and a readable file would pass the property.
         */
        override suspend fun makeUnreadable(handle: PersonaKeyHandle) {
            val file = keyFile(directory, handle)
            check(chmod(file, 0u) == 0) { "rig: could not chmod $file (errno=$errno)" }
            val fd = open(file, O_RDONLY or O_CLOEXEC)
            val code = errno
            if (fd >= 0) close(fd)
            check(fd < 0 && code == EACCES) { "rig: $file still opens at mode 000, as it does to a superuser; this test cannot run as root" }
        }

        override suspend fun breakLock(handle: PersonaKeyHandle): PersonaKeyStoreRepair {
            val lock = "$directory/${FileKeyMedium.PERSONA_PREFIX}${handle.value}${FileKeyMedium.PERSONA_LOCK_SUFFIX}"
            unlink(lock)
            check(mkdir(lock, OWNER_ALL) == 0) { "rig: could not put a directory at $lock (errno=$errno)" }
            return PersonaKeyStoreRepair { check(rmdir(lock) == 0) { "rig: could not remove $lock (errno=$errno)" } }
        }

        override suspend fun breakListing(): PersonaKeyStoreRepair {
            check(rename(directory, "$directory-away") == 0) { "rig: could not move $directory away (errno=$errno)" }
            return PersonaKeyStoreRepair { check(rename("$directory-away", directory) == 0) { "rig: could not move $directory back (errno=$errno)" } }
        }

        /** A directory where the key file was, which `unlink` refuses, to a superuser too on APFS. */
        override suspend fun breakErase(handle: PersonaKeyHandle): PersonaKeyStoreRepair {
            val file = keyFile(directory, handle)
            val away = "$directory-${handle.value}"
            check(rename(file, away) == 0) { "rig: could not move $file away (errno=$errno)" }
            check(mkdir(file, OWNER_ALL) == 0) { "rig: could not put a directory at $file (errno=$errno)" }
            return PersonaKeyStoreRepair {
                check(rmdir(file) == 0) { "rig: could not remove $file (errno=$errno)" }
                check(rename(away, file) == 0) { "rig: could not move $file back (errno=$errno)" }
            }
        }

        override suspend fun refuseChanges(): PersonaKeyStoreRepair {
            check(chmod(directory, (S_IRUSR or S_IXUSR).convert()) == 0) { "rig: could not chmod $directory (errno=$errno)" }
            val made = mkdir("$directory/rig", OWNER_ALL) == 0
            val code = errno
            check(!made && code == EACCES) { "rig: $directory still takes a new entry, as it does from a superuser; this test cannot run as root" }
            return PersonaKeyStoreRepair { check(chmod(directory, OWNER_ALL) == 0) { "rig: could not chmod $directory back (errno=$errno)" } }
        }

        /** Each key is a file of its own, and nothing between them and this store can refuse them all. */
        override suspend fun refuseEveryKey(): PersonaKeyStoreRepair? = null
    }
}

/**
 * The macOS file store's persona keys: what only a file store has, beyond the persona half of the
 * conformance suite that [MacosFileDeviceKeyStoreConformanceTest] runs over
 * [macosFilePersonaKeyFixture]. A key file read back with a self-test, a lock that holds across stores
 * and across descriptors, a rename that is the commit point, and a forget that sweeps what a crash left.
 */
class MacosFilePersonaKeyStoreTest {
    /**
     * A key directory that cannot be searched (mode `400`) refuses every key file with the same `EACCES`
     * one bad file gives. It is the directory's failure, so neither [PersonaKeyStore.personaKey]
     * nor [PersonaDeviceKey.lastSigned] blames the record. Foundation will not list such a directory
     * either, where the JVM still does, so [PersonaStore.open] would have failed at its listing.
     */
    @Test
    fun aDirectoryThatCannotBeSearchedIsTheStoresFailure(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val directory = FileKeyMedium(freshDirectory("kuilt-persona-key")).directory
        val store = fileDeviceKeyStore(directory, {})
        val key = store.newPersonaKey()
        check(chmod(directory, S_IRUSR.convert()) == 0) { "rig: could not chmod $directory (errno=$errno)" }
        val list = thrownBy { store.personaKeyHandles() }
        val read = thrownBy { store.personaKey(key.handle) }
        val head = thrownBy { key.lastSigned() }
        chmod(directory, OWNER_ALL)
        val back = store.personaKey(key.handle)?.id

        assertAll(
            { assertIs<PersonaKeyStoreUnavailableException>(list, "personaKeyHandles: $list") },
            { assertIs<PersonaKeyStoreUnavailableException>(read, "personaKey: $read") },
            { assertIs<PersonaKeyStoreUnavailableException>(head, "lastSigned: $head") },
            { assertEquals(key.id, back, "the key is as it was") },
        )
    }

    /**
     * A key directory that is gone for two launches, as an unmounted volume is, opens empty and makes the
     * directory again (#4461). The keys are in its files, so putting it back brings back every persona and
     * the device key: nothing the launches between did reaches them.
     */
    @Test
    fun aKeyDirectoryThatComesBackBringsBackEveryKey(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val directory = FileKeyMedium(freshDirectory("kuilt-persona-key")).directory
        val durable = InMemoryDurableStore()
        val store = fileDeviceKeyStore(directory, {})
        val minted = PersonaStore.open(durable, store).let { listOf(it.mint(Random(1)).id, it.mint(Random(2)).id) }.toSet()
        val device = store.deviceKey().id
        check(rename(directory, "$directory-away") == 0) { "rig: could not move $directory away (errno=$errno)" }
        val between = List(2) { fileDeviceKeyStore(directory, {}).let { it.deviceKey().id to PersonaStore.open(durable, it).personas().size } }
        check(rename(directory, "$directory-between") == 0) { "rig: could not move the new directory aside (errno=$errno)" }
        check(rename("$directory-away", directory) == 0) { "rig: could not move $directory back (errno=$errno)" }
        val back = fileDeviceKeyStore(directory, {})
        val deviceAfter = back.deviceKey().id
        val after = PersonaStore.open(durable, back).personas().map { it.id }.toSet()

        assertAll(
            { assertEquals(listOf(0, 0), between.map { it.second }, "with the directory gone no persona opens") },
            { assertEquals(false, device in between.map { it.first }, "and the device is a new one meanwhile") },
            { assertEquals(minted, after, "every persona is back") },
            { assertEquals(device, deviceAfter, "so is the device key") },
        )
    }

    /**
     * A forget erases every key file and every temporary file a crash left for a key, one whose key
     * file was never renamed into place included. Only lock files are left, which hold nothing.
     */
    @Test
    fun forgetSweepsTheTemporaryFilesACrashLeft(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val directory = FileKeyMedium(freshDirectory("kuilt-persona-key")).directory
        val store = macosFileKeyStore(directory)
        val kept = store.newPersonaKey()
        val leftover = "$directory/${FileKeyMedium.PERSONA_PREFIX}${"ab".repeat(16)}${FileKeyMedium.PERSONA_SUFFIX}.Ab12Cd.tmp"
        writeFile(leftover, byteArrayOf(1, 2, 3))
        val before = readFile(leftover) != null && readFile(keyFile(directory, kept.handle)) != null

        store.forget()
        val left = NSFileManager.defaultManager.contentsOfDirectoryAtPath(directory, error = null).orEmpty()
            .filterIsInstance<String>().filter { it.startsWith(FileKeyMedium.PERSONA_PREFIX) }

        assertAll(
            { assertTrue(before, "precondition: a key file and a crash's temporary file were there") },
            { assertTrue(left.all { it.endsWith(FileKeyMedium.PERSONA_LOCK_SUFFIX) }, "only lock files are left: $left") },
            { assertTrue(left.isNotEmpty(), "precondition: the listing saw the directory") },
        )
    }

    /** A persona key file is created `rw-------`: only this user can read the key. */
    @Test
    fun personaKeyFileIsOwnerOnly(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val directory = FileKeyMedium(freshDirectory("kuilt-persona-key")).directory
        val key = fileDeviceKeyStore(directory, {}).newPersonaKey()
        val modeMade = modeOf(keyFile(directory, key.handle))
        key.signNext({ seq, prev -> layoutAt(seq, prev) }, ::wireOf)
        val modeAfterHead = modeOf(keyFile(directory, key.handle))

        assertAll(
            { assertEquals("600", modeMade.toString(8), "the new key file's permission bits") },
            { assertEquals("600", modeAfterHead.toString(8), "and after a head write replaced it") },
        )
    }

    /**
     * A key file whose signing half, sealing half or whole record is damaged is refused on read, and
     * left as it is: not replaced, not moved, still listed, and forgettable.
     */
    @Test
    fun personaKeyFileIsSelfTestedOnRead(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val directory = FileKeyMedium(freshDirectory("kuilt-persona-key")).directory
        val store = fileDeviceKeyStore(directory, {})
        val intact = store.newPersonaKey()
        val badSigning = store.newPersonaKey()
        val badSealing = store.newPersonaKey()
        val badRecord = store.newPersonaKey()
        val damagedKeys = listOf(badSigning, badSealing, badRecord)
        val donor = recordOf(directory, intact.handle)
        // Each splice takes `d` from the intact key's file, so each damaged file is well-formed JSON whose
        // halves no longer belong together, and only a self-test can tell.
        spliceD(directory, badSigning.handle, "signing", from = donor)
        spliceD(directory, badSealing.handle, "sealing", from = donor)
        keyFile(directory, badRecord.handle).let { file -> writeFile(file, readBytes(file).let { it.copyOf(it.size / 2) }) }
        val damaged = damagedKeys.map { readBytes(keyFile(directory, it.handle)) }

        val reopened = fileDeviceKeyStore(directory, {})
        val intactBack = reopened.personaKey(intact.handle)
        val signingRead = thrownBy { reopened.personaKey(badSigning.handle) }
        val sealingRead = thrownBy { reopened.personaKey(badSealing.handle) }
        val recordRead = thrownBy { reopened.personaKey(badRecord.handle) }
        val after = damagedKeys.map { readBytes(keyFile(directory, it.handle)) }
        val listed = reopened.personaKeyHandles().toSet()
        // Forgetting never reads the file, so a key that cannot be read can still be erased.
        damagedKeys.forEach { reopened.forgetPersonaKey(it.handle) }
        val damagedLeft = damagedKeys.filter { readFile(keyFile(directory, it.handle)) != null }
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
            { assertEquals((damagedKeys + intact).map { it.handle }.toSet(), listed, "and still listed") },
            { assertEquals(emptyList(), damagedLeft.map { it.handle }, "forgetting a damaged key removes its file") },
            { assertEquals(listOf(intact.handle), listedAfterForget, "and only the intact key is listed after") },
        )
    }

    /**
     * Two stores over one directory in one process, racing `signNext` on one key from real threads, take
     * every seq once, in one chain. They share the handle's process-wide mutex and then its `flock`.
     */
    @Test
    fun twoStoresOnOneDirectorySerialiseSignNext(): Unit = runBlocking {
        val directory = FileKeyMedium(freshDirectory("kuilt-persona-key")).directory
        val first = fileDeviceKeyStore(directory, {})
        val second = fileDeviceKeyStore(directory, {})
        val made = first.newPersonaKey()
        val views = listOf(made, assertNotNull(second.personaKey(made.handle)))
        val guard = reentrantLock()
        var inCompose = 0
        var overlaps = 0
        var completed = 0
        val calls = mutableListOf<Composed>()

        val results = withTimeout(REAL_TIME_BOUND) {
            withContext(Dispatchers.Default) {
                List(CALLERS) { index ->
                    async {
                        views[index % views.size].signNext(
                            { seq, prev ->
                                guard.withLock { if (++inCompose > 1) overlaps++ }
                                delay(1)
                                guard.withLock { inCompose-- }
                                layoutAt(seq, prev).also { layout -> guard.withLock { calls += Composed(seq, prev, layout) } }
                            },
                            ::wireOf,
                        ).also { guard.withLock { completed++ } }
                    }
                }.awaitAll()
            }
        }
        val bySeq = guard.withLock { calls.sortedBy { it.seq } }
        val head = fileDeviceKeyStore(directory, {}).personaKey(made.handle)?.lastSigned()
        val highest = results.firstOrNull { it.layout.contentEquals(bySeq.last().layout) }

        assertAll(
            { assertEquals(CALLERS, guard.withLock { completed }, "every caller's signNext ran to the end") },
            { assertEquals(0, guard.withLock { overlaps }, "no two composes ran at once") },
            { assertEquals((1L..CALLERS).toList(), bySeq.map { it.seq }, "every seq from 1 to $CALLERS once") },
            { assertTrue(bySeq.zipWithNext().all { (a, b) -> b.prev == hashOf(a.layout) }, "one chain, each naming the one before") },
            { assertContentEquals(highest?.let(::wireOf), head, "the head on disk is the highest seq's") },
        )
    }

    /**
     * A `flock` held on a key's lock file through another descriptor keeps `signNext` from composing
     * until it is released; then it composes the next seq. `flock` locks belong to an open file
     * description, so a descriptor this test opens is, to the lock, what another process's would be:
     * the store's process-wide mutex is free throughout, and only the `flock` holds it.
     *
     * The control arm starts the same call with nothing held and sees it compose inside the same
     * window, so the window is long enough for a `signNext` that is not held.
     */
    @Test
    fun signNextWaitsForAFlockHeldThroughAnotherDescriptor(): Unit = runBlocking {
        val directory = FileKeyMedium(freshDirectory("kuilt-persona-key")).directory
        val key = fileDeviceKeyStore(directory, {}).newPersonaKey()
        val first = key.signNext({ seq, prev -> layoutAt(seq, prev) }, ::wireOf)

        val controlComposed = CompletableDeferred<Long>()
        val control = async(Dispatchers.Default) {
            key.signNext({ seq, prev -> layoutAt(seq, prev).also { controlComposed.complete(seq) } }, ::wireOf)
        }
        delay(HOLD)
        val controlComposedInWindow = controlComposed.isCompleted
        val second = withTimeout(REAL_TIME_BOUND) { control.await() }

        // O_CREAT: the rig must not lean on the store having made the lock file.
        val fd = open(lockFile(directory, key.handle), O_CREAT or O_RDWR or O_CLOEXEC, OWNER_READ_WRITE)
        val held = fd >= 0 && flock(fd, LOCK_EX or LOCK_NB) == 0
        val composed = CompletableDeferred<Long>()
        val call = async(Dispatchers.Default) {
            key.signNext({ seq, prev -> layoutAt(seq, prev).also { composed.complete(seq) } }, ::wireOf)
        }
        delay(HOLD)
        val composedWhileHeld = composed.isCompleted
        if (fd >= 0) close(fd)
        val third = withTimeout(REAL_TIME_BOUND) { call.await() }
        val head = fileDeviceKeyStore(directory, {}).personaKey(key.handle)?.lastSigned()
        val composedSeq = composed.await()

        assertAll(
            { assertTrue(controlComposedInWindow, "control: with nothing held, signNext composes inside the window") },
            { assertTrue(held, "rig: this test held the key's flock through its own descriptor") },
            { assertFalse(composedWhileHeld, "signNext did not compose while the flock was held") },
            { assertEquals(3L, composedSeq, "once released it composed the seq after the last kept one") },
            { assertEquals(listOf(1L, 2L), listOf(first, second).map { seqOf(it.layout) }, "precondition: two statements before it") },
            { assertContentEquals(wireOf(third), head, "and its statement is the head on disk") },
        )
    }

    /**
     * The rename is the commit point. When flushing the directory fails after the new file is renamed
     * into place (`EINVAL` on some network and FUSE mounts), the head on disk has already moved, so
     * `signNext` returns the statement rather than throwing, and the next one names it as `prev`.
     */
    @Test
    fun directoryFlushFailingAfterTheRenameStillReturnsTheKeptStatement(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val directory = FileKeyMedium(freshDirectory("kuilt-persona-key")).directory
        val rig = reentrantLock()
        var failNextFlush = false
        var flushesFailed = 0
        val store = macosFileKeyStore(
            directory,
            personaDirectoryFlushFault = {
                rig.withLock { if (failNextFlush) EIO.also { failNextFlush = false; flushesFailed++ } else null }
            },
        )
        val key = store.newPersonaKey()
        val calls = mutableListOf<Composed>()
        fun composer(): suspend (Long, StatementHash?) -> ByteArray = { seq, prev -> layoutAt(seq, prev).also { calls += Composed(seq, prev, it) } }
        key.signNext(composer(), ::wireOf)

        rig.withLock { failNextFlush = true }
        val outcome = try {
            Result.success(key.signNext(composer(), ::wireOf))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
        val head = key.lastSigned()
        val headAfterRestart = fileDeviceKeyStore(directory, {}).personaKey(key.handle)?.lastSigned()
        key.signNext(composer(), ::wireOf)
        val returned = outcome.getOrNull()

        assertAll(
            { assertEquals(1, rig.withLock { flushesFailed }, "rig: the directory flush failed once, after the rename") },
            { assertNull(outcome.exceptionOrNull(), "signNext returns the statement its head already holds") },
            { assertContentEquals(returned?.let(::wireOf), head, "lastSigned is what signNext returned") },
            { assertContentEquals(returned?.let(::wireOf), headAfterRestart, "and so after a restart") },
            { assertEquals(listOf(1L, 2L, 3L), calls.map { it.seq }, "the next statement takes the seq after it") },
            { assertEquals(returned?.layout?.let(::hashOf), calls.last().prev, "and names it as prev") },
        )
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private class Composed(val seq: Long, val prev: StatementHash?, val layout: ByteArray)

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
        val HOLD = 300.milliseconds
        val REAL_TIME_BOUND = 60.seconds
    }
}

/** Every regular file in [directory] but the lock files: what a backup of the store holds. */
private fun backedUp(directory: String): List<String> =
    NSFileManager.defaultManager.contentsOfDirectoryAtPath(directory, error = null).orEmpty()
        .filterIsInstance<String>()
        .filter { !it.endsWith(".lock") }

private fun keyFile(directory: String, handle: PersonaKeyHandle): String =
    "$directory/${FileKeyMedium.PERSONA_PREFIX}${handle.value}${FileKeyMedium.PERSONA_SUFFIX}"

private fun lockFile(directory: String, handle: PersonaKeyHandle): String =
    "$directory/${FileKeyMedium.PERSONA_PREFIX}${handle.value}${FileKeyMedium.PERSONA_LOCK_SUFFIX}"

private fun readBytes(path: String): ByteArray = checkNotNull(readFile(path)) { "precondition: $path exists" }

private fun recordOf(directory: String, handle: PersonaKeyHandle): JsonObject =
    Json.parseToJsonElement(readBytes(keyFile(directory, handle)).decodeToString()).jsonObject

/** [handle]'s file with its [half]'s `d` replaced by the same half's `d` in [from]. */
private fun spliceD(directory: String, handle: PersonaKeyHandle, half: String, from: JsonObject) {
    val record = recordOf(directory, handle)
    val donorD = from.getValue(half).jsonObject.getValue("d").jsonPrimitive
    val own = record.getValue(half).jsonObject
    check(own.getValue("d").jsonPrimitive != donorD) { "precondition: two different keys" }
    val spliced = JsonObject(record + (half to JsonObject(own + ("d" to JsonPrimitive(donorD.content)))))
    writeFile(keyFile(directory, handle), spliced.toString().encodeToByteArray())
}

private fun modeOf(path: String): Int = memScoped {
    val info = alloc<stat>()
    check(stat(path, info.ptr) == 0) { "precondition: $path exists" }
    info.st_mode.toInt() and 0x1FF
}

/**
 * A persona-tagged layout carrying [seq] and [prev], in the header every persona statement opens with:
 * `u16 tag length ‖ tag ‖ version ‖ (u16 length ‖ field)…`. Its tag is one no real statement uses.
 */
private fun layoutAt(seq: Long, prev: StatementHash?): ByteArray {
    val fields = listOf(ByteArray(Long.SIZE_BYTES) { (seq ushr (8 * (Long.SIZE_BYTES - 1 - it))).toByte() }, prev?.bytes ?: ByteArray(0))
    val out = mutableListOf<Byte>()
    fun u16(value: Int) {
        out += (value ushr 8).toByte()
        out += value.toByte()
    }
    u16(TEST_TAG.length)
    TEST_TAG.forEach { out += it.code.toByte() }
    out += 1
    fields.forEach { field ->
        u16(field.size)
        field.forEach { out += it }
    }
    return out.toByteArray()
}

/** The seq [layoutAt] put in [layout]. */
private fun seqOf(layout: ByteArray): Long {
    val start = 2 + TEST_TAG.length + 1 + 2
    return (0 until Long.SIZE_BYTES).fold(0L) { acc, i -> (acc shl 8) or (layout[start + i].toLong() and 0xFF) }
}

private const val TEST_TAG = "kuilt/persona-file-test"

/** `rw-------`, for a lock file the flock test makes itself. */
private const val OWNER_READ_WRITE = 0x180

private fun wireOf(layout: ByteArray, signature: StatementSignature): ByteArray =
    layout + signature.signer.compressedPoint() + signature.value

private fun wireOf(signed: SignedNext): ByteArray = wireOf(signed.layout, signed.signature)

private fun hashOf(layout: ByteArray): StatementHash = StatementHash.of(layout)

/** `rwx------`, for a directory a rig makes or puts back. */
private val OWNER_ALL: UShort = S_IRWXU.convert()
