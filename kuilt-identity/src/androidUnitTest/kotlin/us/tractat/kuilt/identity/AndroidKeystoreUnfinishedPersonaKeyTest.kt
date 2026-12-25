package us.tractat.kuilt.identity

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.tractat.kuilt.identity.AndroidKeystorePersonaKeyStoreTest.Rig
import us.tractat.kuilt.conformance.PersonaKeyStoreRepair
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.store.StoreKey
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import java.io.File
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The marker a persona key carries while it is made or forgotten, and what the next launch does with one
 * a crash left (#4461). A crash is a copy of the files and the Keystore taken at a step, put back after
 * the call has ended, and opened by a new store. The steps are every point where the store calls a test's
 * hook or the Keystore has just changed, so between them every change to either is covered.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AndroidKeystoreUnfinishedPersonaKeyTest {
    /** Whatever step a make stops at, the next launch lists a whole key or has nothing of it left. */
    @Test
    fun aCrashAtEachStepOfAMakeLeavesAWholeKeyOrNothing(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val world = World()
        val made = world.recording { open().newPersonaKey() }.handle
        val markerLeft = world.rig.markerFile(made).exists()
        val after = world.steps.map { step -> step.happened(); world.rig.outcome(made) }

        assertAll(
            { assertEquals(MAKE_STEPS, world.steps.map { it.found }, "precondition: the steps crashed at") },
            { assertFalse(markerLeft, "a make that ends leaves no marker") },
            { assertEquals(List(5) { NOTHING } + WHOLE, after, "nothing until the head file is in place, then the key") },
        )
    }

    /**
     * Whatever step a forget stops at, the next launch lists a whole key or has nothing of it left: whole
     * until the head file is deleted, which is the commit, and gone after it.
     */
    @Test
    fun aCrashAtEachStepOfAForgetLeavesAWholeKeyOrNothing(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val world = World()
        val made = world.rig.open().newPersonaKey().handle
        world.recording { open().forgetPersonaKey(made) }
        val markerLeft = world.rig.markerFile(made).exists()
        val after = world.steps.map { step -> step.happened(); world.rig.outcome(made) }

        assertAll(
            { assertEquals(FORGET_STEPS, world.steps.map { it.found }, "precondition: the steps crashed at") },
            { assertFalse(markerLeft, "a forget that ends leaves no marker") },
            { assertEquals(listOf(WHOLE, WHOLE, NOTHING, NOTHING, NOTHING), after, "the key until the head file goes, then nothing") },
        )
    }

    /**
     * A person who forgot a persona has it gone at the next launch whatever step the erase stopped at, one
     * before the head file went included: the persona store kept its own mark, and finishes the forget.
     */
    @Test
    fun aPersonaForgottenBeforeACrashAtAnyStepIsGoneAtTheNextLaunch(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val world = World()
        val durable = LastWritten()
        val store = PersonaStore.open(durable, world.rig.open())
        val minted = store.mint(Random(1))
        val marks = mutableListOf<Pair<StoreKey, ByteArray>>()
        world.onStep = { marks += checkNotNull(durable.last) }
        world.recording { store.forget(minted.id) }
        world.onStep = {}
        val after = world.steps.zip(marks).map { (step, mark) ->
            step.happened()
            val restarted = InMemoryDurableStore().also { it.write(mark.first, mark.second) }
            PersonaStore.open(restarted, world.rig.open()).personas().size to world.rig.outcome(minted.key.handle)
        }

        assertAll(
            { assertEquals(FORGET_STEPS, world.steps.map { it.found }, "precondition: the steps crashed at") },
            { assertEquals(List(5) { 0 to NOTHING }, after, "no persona, no key, no marker") },
        )
    }

    /** A forget of the whole device that stops half way through a key leaves nothing of that key either. */
    @Test
    fun aDeviceForgetThatACrashStoppedIsFinishedForTheKeyItWasOn(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val world = World()
        val made = world.rig.open().newPersonaKey().handle
        world.recording { open().forget() }
        val after = world.steps.filter { !it.found.contains("head") }.map { step -> step.happened(); world.rig.outcome(made) }

        assertAll(
            { assertTrue(after.size >= 3, "precondition: steps after the head file went") },
            { assertEquals(setOf(NOTHING), after.toSet(), "nothing of the key is left") },
        )
    }

    /**
     * A marker a crash left beside a head file is cleared at the next launch, so losing the head file
     * later costs nothing: with the file back the key is there.
     */
    @Test
    fun aMarkerLeftBesideAHeadFileIsClearedBeforeTheHeadFileCanBeLost(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Rig()
        val key = rig.open().newPersonaKey()
        plantMarker(rig, key.handle)
        rig.open().personaKeyHandles()
        val cleared = !rig.markerFile(key.handle).exists()
        val head = rig.headFile(key.handle).readBytes()
        check(rig.headFile(key.handle).delete())
        rig.open().personaKeyHandles()
        rig.headFile(key.handle).writeBytes(head)
        val back = rig.open().personaKey(key.handle)

        assertAll(
            { assertTrue(cleared, "the marker is gone") },
            { assertEquals(key.id, back?.id, "and the key outlived its head file") },
        )
    }

    /**
     * A second store that opens while the first is about to delete a head file neither clears its marker
     * nor waits. Clearing it would leave the keys for good if the forget then stopped with the head file
     * gone, which is the last thing checked here.
     */
    @Test
    fun aStoreOpeningDuringAForgetLeavesItsMarker(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val world = World()
        val made = world.rig.open().newPersonaKey().handle
        val seen = mutableListOf<String>()
        world.onStep = {
            if (seen.isEmpty() && world.rig.markerFile(made).exists()) {
                val listed = runBlocking { withTimeout(REAL_TIME_BOUND) { world.rig.open().personaKeyHandles() } }
                seen += "listed ${listed.size}, head ${world.rig.headFile(made).exists()}, marker ${world.rig.markerFile(made).exists()}"
            }
        }
        world.recording { open().forgetPersonaKey(made) }
        world.onStep = {}
        world.steps.first { "head" !in it.found }.happened()
        val after = world.rig.outcome(made)

        assertAll(
            { assertEquals(listOf("listed 1, head true, marker true"), seen, "the second store, before the head file went") },
            { assertEquals(NOTHING, after, "a crash after that is still finished") },
        )
    }

    /**
     * A `compose` may list the handles on a new store while its own `signNext` holds the handle's lock,
     * with a marker there. The listing does not wait for that lock, and the same store's next one clears it.
     */
    @Test
    fun aComposeThatListsTheHandlesDoesNotWaitOnItsOwnKeysMarker(): Unit = runBlocking {
        val rig = Rig()
        val key = rig.open().newPersonaKey()
        plantMarker(rig, key.handle)
        val second = rig.open()
        var listed: List<PersonaKeyHandle>? = null
        withTimeout(REAL_TIME_BOUND) {
            key.signNext({ seq, prev -> layoutAt(seq, prev).also { listed = second.personaKeyHandles() } }, { layout, _ -> layout })
        }
        val left = rig.markerFile(key.handle).exists()
        second.personaKeyHandles()

        assertAll(
            { assertEquals(listOf(key.handle), listed, "the compose listed its own key") },
            { assertTrue(left, "the marker waits while the lock is held") },
            { assertFalse(rig.markerFile(key.handle).exists(), "and is cleared once it is free") },
        )
    }

    /** Another process inside a call on the key keeps its marker too; once it lets go the marker is cleared. */
    @Test
    fun anotherProcessHoldingTheLockKeepsTheMarker(): Unit = runBlocking {
        val rig = Rig()
        val key = rig.open().newPersonaKey()
        plantMarker(rig, key.handle)
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        // ALLOW-selfSkipGate: this test's own classpath, which the other process runs the holder from.
        val classpath = System.getProperty("java.class.path")
        val child = ProcessBuilder(java, "-cp", classpath, PersonaLockFileHolder::class.java.name, rig.lockFile(key.handle).path)
            .redirectError(File(rig.directory, "child.err"))
            .start()
        try {
            val lines = child.inputStream.bufferedReader()
            val locked = generateSequence(lines::readLine).firstOrNull { it.startsWith(PROTOCOL) }
            val store = rig.open()
            // A listing that waited would block in the file lock, where no coroutine timeout reaches it.
            val answered = CountDownLatch(1)
            thread(isDaemon = true) { if (!answered.await(REAL_TIME_BOUND.inWholeSeconds, TimeUnit.SECONDS)) child.destroyForcibly() }
            val listed = store.personaKeyHandles()
            answered.countDown()
            val left = rig.markerFile(key.handle).exists()
            if (child.isAlive) child.outputStream.bufferedWriter().apply { write("go\n"); flush() }
            val released = generateSequence(lines::readLine).firstOrNull { it.startsWith(PROTOCOL) }
            store.personaKeyHandles()
            val leftAfter = rig.markerFile(key.handle).exists()

            assertAll(
                { assertEquals("$PROTOCOL LOCKED", locked, "rig: the other process holds the lock") },
                { assertEquals(listOf(key.handle), listed, "the key is listed all the same") },
                { assertTrue(left, "its marker stays while the lock is held") },
                { assertEquals("$PROTOCOL RELEASED", released, "rig: the other process let go") },
                { assertFalse(leftAfter, "then the marker is cleared") },
            )
        } finally {
            child.destroyForcibly()
        }
    }

    /** Storage that turns read-only before the marker of a new key is written: the store's failure, and no key. */
    @Test
    fun aMakeWhoseMarkerCannotBeWrittenMakesNoKey(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        lateinit var rig: Rig
        rig = Rig(beforeMarker = { rig.readOnly(true) })
        val store = rig.open()
        val failed = try {
            thrownBy { store.newPersonaKey() }
        } finally {
            rig.readOnly(false)
        }

        assertAll(
            { assertIs<PersonaKeyStoreUnavailableException>(failed, "newPersonaKey: $failed") },
            { assertIs<IOException>(failed?.cause, "its cause: ${failed?.cause}") },
            { assertEquals(0, rig.keystore.generated, "no Keystore key was made") },
        )
    }

    /** For a forget it is that key's failure (#4486): nothing is deleted, and the persona is whole once the storage is back. */
    @Test
    fun aForgetWhoseMarkerCannotBeWrittenDeletesNothing(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Rig()
        val store = rig.open()
        val made = store.newPersonaKey().handle
        rig.readOnly(true)
        val failed = try {
            thrownBy { store.forgetPersonaKey(made) }
        } finally {
            rig.readOnly(false)
        }

        assertAll(
            { assertIs<IllegalStateException>(failed, "forgetPersonaKey: $failed") },
            { assertIs<IOException>(failed?.cause, "its cause: ${failed?.cause}") },
            { runBlocking { assertEquals(WHOLE, rig.outcome(made), "the key is as it was") } },
        )
    }

    /** A directory that goes away before a forget's marker is written is the store's failure, not that key's. */
    @Test
    fun aForgetWhoseDirectoryGoesAwayBeforeItsMarkerIsTheStoresFailure(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        lateinit var rig: Rig
        var repair: PersonaKeyStoreRepair? = null
        var armed = false
        rig = Rig(beforeMarker = { if (armed) repair = runBlocking { rig.fixture().breakListing() } })
        val store = rig.open()
        val made = store.newPersonaKey().handle
        armed = true
        val failed = thrownBy { store.forgetPersonaKey(made) }
        armed = false
        checkNotNull(repair) { "rig: the directory never went away" }.repair()

        assertAll(
            { assertIs<PersonaKeyStoreUnavailableException>(failed, "forgetPersonaKey: $failed") },
            { runBlocking { assertEquals(WHOLE, rig.outcome(made), "the key is as it was") } },
        )
    }

    /** A make that fails, and then cannot delete its keys, leaves them to the next launch. */
    @Test
    fun aFailedMakeThatCannotDeleteItsKeysIsFinishedAtTheNextLaunch(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Rig()
        rig.keystore.signFault = {
            rig.keystore.onChange = { throw IllegalStateException("rig: the Keystore failed after deleting one key") }
            IllegalStateException("rig: the Keystore failed mid-operation")
        }
        val failed = thrownBy { rig.open().newPersonaKey() }
        val left = rig.keystore.heldCount()
        rig.keystore.signFault = null
        rig.keystore.onChange = {}
        val listed = rig.open().personaKeyHandles()

        assertAll(
            { assertIs<IllegalStateException>(failed, "newPersonaKey: $failed") },
            { assertEquals(1, left, "precondition: one key was left") },
            { assertEquals(emptyList(), listed, "no handle is listed") },
            { assertEquals(0, rig.keystore.heldCount(), "the key it left is gone") },
        )
    }

    /** A forget that cannot delete the head file has ended with nothing deleted, so it leaves no marker. */
    @Test
    fun aForgetThatCannotDeleteTheHeadFileLeavesNoMarker(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Rig()
        val store = rig.open()
        val made = store.newPersonaKey().handle
        val head = rig.headFile(made)
        check(head.delete() && head.mkdir() && File(head, "in-the-way").createNewFile()) { "rig: could not block $head" }
        val failed = thrownBy { store.forgetPersonaKey(made) }

        assertAll(
            { assertIs<IOException>(assertIs<IllegalStateException>(failed, "forgetPersonaKey: $failed").cause, "its cause") },
            { assertFalse(rig.markerFile(made).exists(), "no marker") },
            { assertEquals(2, rig.keystore.heldCount(), "both Keystore keys stay") },
        )
    }

    /** A temporary file a crash left that cannot be deleted is that key's failure too, and nothing is deleted. */
    @Test
    fun aForgetThatCannotDeleteATemporaryFileDeletesNothing(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Rig()
        val store = rig.open()
        val made = store.newPersonaKey().handle
        val temp = File(rig.directory, "${rig.headFile(made).name}.1.tmp")
        check(temp.mkdir() && File(temp, "in-the-way").createNewFile()) { "rig: could not block $temp" }
        val failed = thrownBy { store.forgetPersonaKey(made) }

        assertAll(
            { assertIs<IllegalStateException>(failed, "forgetPersonaKey: $failed") },
            { assertTrue(rig.headFile(made).exists(), "the head file stays") },
            { assertEquals(2, rig.keystore.heldCount(), "and both Keystore keys") },
        )
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /** A rig that takes a [Step] at each of the store's hooks and each change of the Keystore. */
    private class World {
        var onStep: () -> Unit = {}
        val steps = mutableListOf<Step>()
        private var armed = false
        val rig: Rig = Rig(beforeHeadRename = ::step, beforeDirectoryForce = ::step, beforeMarker = ::step)

        init {
            rig.keystore.onChange = ::step
        }

        suspend fun <T> recording(block: suspend Rig.() -> T): T {
            armed = true
            return try {
                rig.block()
            } finally {
                armed = false
            }
        }

        private fun step() {
            if (!armed) return
            val files = rig.directory.files().associate { it.name to it.readBytes() }
            val keys = rig.keystore.snapshot()
            steps += Step(describe(files.keys)) {
                rig.directory.files().forEach { check(it.delete()) }
                files.forEach { (name, bytes) -> File(rig.directory, name).writeBytes(bytes) }
                keys()
            }
            onStep()
        }

        /** What of the persona key is there: `head`, `temp`, `marker`, and how many Keystore keys. */
        private fun describe(names: Set<String>): String = listOfNotNull(
            "marker".takeIf { names.any { it.endsWith(AndroidKeystorePersonaKeys.MARKER_SUFFIX) } },
            "${rig.keystore.aliases().count { "-persona-" in it }} keys",
            "temp".takeIf { names.any { it.startsWith(AndroidKeystorePersonaKeys.PREFIX) && it.endsWith(".tmp") } },
            "head".takeIf { names.any { it.endsWith(AndroidKeystorePersonaKeys.SUFFIX) } },
        ).joinToString()
    }

    /** One place to crash: [found] says what was there, and [happened] puts it back. */
    private class Step(val found: String, private val restore: () -> Unit) {
        fun happened() = restore()
    }

    /** A durable store that remembers the last bytes written: what a crash leaves of it. */
    private class LastWritten(private val inner: DurableStore = InMemoryDurableStore()) : DurableStore by inner {
        var last: Pair<StoreKey, ByteArray>? = null
            private set

        override suspend fun write(key: StoreKey, bytes: ByteArray) {
            inner.write(key, bytes)
            last = key to bytes
        }
    }

    private fun plantMarker(rig: Rig, handle: PersonaKeyHandle) =
        check(rig.markerFile(handle).createNewFile()) { "rig: a marker was already there" }

    /** Takes or gives back the right to change the directory, and checks it took: a superuser keeps it. */
    private fun Rig.readOnly(on: Boolean) {
        check(directory.setWritable(!on)) { "rig: could not change the mode of $directory" }
        if (on) check(!File(directory, "probe").let { runCatchingIo { it.createNewFile() } }) { "rig: $directory is still writable, as to a superuser" }
    }

    private fun runCatchingIo(block: () -> Boolean): Boolean = try {
        block()
    } catch (_: IOException) {
        false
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
        const val WHOLE = "a whole key"
        const val NOTHING = "nothing"
        val REAL_TIME_BOUND = 20.seconds

        val MAKE_STEPS = listOf("0 keys", "marker, 0 keys", "marker, 1 keys", "marker, 2 keys", "marker, 2 keys, temp", "marker, 2 keys, head")
        val FORGET_STEPS = listOf("2 keys, head", "marker, 2 keys, head", "marker, 2 keys", "marker, 1 keys", "marker, 0 keys")

        fun File.files(): List<File> = checkNotNull(listFiles()) { "rig: could not list $this" }.toList()

        /** What a new launch finds of [handle] once it has listed the handles. */
        suspend fun Rig.outcome(handle: PersonaKeyHandle): String {
            val listed = open().personaKeyHandles()
            val keys = listOf(signingAlias(handle), sealingAlias(handle)).count(keystore::holds)
            val marker = markerFile(handle).exists()
            return when {
                listed == listOf(handle) && keys == 2 && !marker && open().personaKey(handle) != null -> WHOLE
                listed.isEmpty() && keys == 0 && !marker -> NOTHING
                else -> "listed ${listed.size}, $keys keys, marker $marker"
            }
        }
    }
}
