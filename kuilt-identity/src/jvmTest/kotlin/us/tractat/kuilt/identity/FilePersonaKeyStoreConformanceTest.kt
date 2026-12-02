package us.tractat.kuilt.identity

import kotlinx.coroutines.CompletableDeferred
// ALLOW-realDispatcher: twoStoresOnOneDirectorySerialiseSignNext races signNext on real threads, which no test dispatcher can do.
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
import us.tractat.kuilt.conformance.PersonaKeyStoreBackup
import us.tractat.kuilt.conformance.PersonaKeyStoreConformanceSuite
import us.tractat.kuilt.conformance.PersonaKeyStoreFixture
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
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
 * [FileDeviceKeyStore]'s persona keys against the whole [PersonaKeyStoreConformanceSuite], over a
 * fresh temp directory per fixture, plus what only a file store has: a key file read back with a
 * self-test, and a lock that holds across stores and across processes.
 *
 * The fixture's hooks:
 * - **reopen:** a brand-new [FileDeviceKeyStore] over the directory, sharing no memory with the last;
 * - **backup:** every file in the directory but the lock files, copied, and put back by deleting the
 *   rest and writing the copies;
 * - **failed write:** the store's own hook throws once, after the new file is written and forced and
 *   before it is renamed into place, which is where a full disk or a refused rename fails;
 * - **device key store:** a new [FileDeviceKeyStore] over the same directory on every call, since a
 *   store caches the device key it read and would hide damage to it.
 */
class FilePersonaKeyStoreConformanceTest : PersonaKeyStoreConformanceSuite() {
    override suspend fun newFixture(): PersonaKeyStoreFixture {
        val directory = createTempDirectory("kuilt-persona-key")
        val failNext = AtomicBoolean(false)
        fun open() = FileDeviceKeyStore(directory, beforeKeyIsMade = {}, beforePersonaKeyRename = {
            if (failNext.getAndSet(false)) throw IOException("rig: the disk is full")
        })
        return object : PersonaKeyStoreFixture {
            override suspend fun newStore(): PersonaKeyStore = open()

            override suspend fun reopen(): PersonaKeyStore = open()

            override suspend fun snapshot(): PersonaKeyStoreBackup {
                val files = backedUp(directory).associate { it.fileName.toString() to it.readBytes() }
                return PersonaKeyStoreBackup {
                    backedUp(directory).forEach(Files::delete)
                    files.forEach { (name, bytes) -> directory.resolve(name).writeBytes(bytes) }
                }
            }

            override fun failNextWrite() = failNext.set(true)

            override suspend fun deviceKeyStore(): DeviceKeyStore = open()
        }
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
        // ALLOW-selfSkipGate: the JVM this test runs on, to start the other process on it.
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
            val composing = lines.poll(CHILD_WAIT_SECONDS, TimeUnit.SECONDS)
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
            val childDone = lines.poll(CHILD_WAIT_SECONDS, TimeUnit.SECONDS)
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

    // ── Helpers ──────────────────────────────────────────────────────────────

    private class Composed(val seq: Long, val prev: StatementHash?, val layout: ByteArray)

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
 * The other process in [FilePersonaKeyStoreConformanceTest.twoProcessesOnOneKeySerialiseSignNext]:
 * opens a [FileDeviceKeyStore] over `args[0]`, signs the next statement of the key under handle
 * `args[1]`, and stops inside `compose` (printing `COMPOSING <seq> <layout hex>`) until a line arrives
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
                    println("COMPOSING $seq ${it.toHexString()}")
                    System.out.flush()
                    readlnOrNull()
                }
            },
            ::wireOf,
        )
        println("SIGNED")
        System.out.flush()
    }
}

/** Every regular file in [directory] but the lock files: what a backup of the store holds. */
private fun backedUp(directory: Path): List<Path> = Files.newDirectoryStream(directory).use { files ->
    files.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) && !it.fileName.toString().endsWith(".lock") }
}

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
