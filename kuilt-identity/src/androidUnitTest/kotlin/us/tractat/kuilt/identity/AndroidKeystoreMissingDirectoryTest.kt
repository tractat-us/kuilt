package us.tractat.kuilt.identity

import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.tractat.kuilt.identity.AndroidKeystorePersonaKeyStoreTest.Rig
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What happens to a persona's Keystore keys when the files beside them go missing (#4461). The keys
 * cannot be made again, so files that come back must find them: every launch in between leaves them
 * alone. A key a crash left behind is still deleted.
 *
 * Each launch is a [PersonaStore.open] over a new key store, as an app does it: it asks for every key
 * its personas name before it lists the handles, and the listing is what sweeps. The persona store's
 * own bytes live elsewhere and survive.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AndroidKeystoreMissingDirectoryTest {
    private val durable = InMemoryDurableStore()

    /** The directory is moved away for one launch, which makes a new empty one, and then put back. */
    @Test
    fun aMissingDirectoryDoesNotCostThePersona(): TestResult = losing(launches = 1) { it.emptied() }

    /** By the second launch the directory is there and empty, so nothing in memory says it was made. */
    @Test
    fun aSecondLaunchOverTheNewDirectoryDoesNotCostThePersona(): TestResult = losing(launches = 2) { it.emptied() }

    /** The directory stays, with nothing in it. */
    @Test
    fun anEmptiedDirectoryDoesNotCostThePersona(): TestResult = losing(launches = 2) { directory ->
        directory.files().forEach { check(it.delete()) }
    }

    /** One persona's files are gone and the other's are there, so the directory does not look new. */
    @Test
    fun aDirectoryMissingOnePersonasFilesDoesNotCostThatPersona(): TestResult = losing(launches = 2) { directory ->
        val lost = directory.heads().first().name.removeSuffix(AndroidKeystorePersonaKeys.SUFFIX)
        directory.files().filter { it.name.startsWith(lost) }.forEach { check(it.delete()) }
    }

    /** The head files are gone and the lock files are there, as a delete or a restore cut short leaves. */
    @Test
    fun aDirectoryMissingOnlyItsHeadFilesDoesNotCostThePersona(): TestResult = losing(launches = 2) { directory ->
        directory.heads().forEach { check(it.delete()) }
    }

    /** A store opened before the directory went still holds its keys, and uses one over the new directory. */
    @Test
    fun aStoreHoldingAKeyOverTheNewDirectoryDoesNotCostThePersona(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Rig()
        val key = rig.open().newPersonaKey()
        val files = rig.directory.contents()
        rig.directory.emptied()
        rig.open().personaKeyHandles()
        val signed = try {
            key.signNext({ _, _ -> ByteArray(1) }, { layout, _ -> layout })
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: IllegalStateException) {
            false
        }
        rig.open().personaKeyHandles()
        rig.directory.putBack(files)
        val listed = rig.open().personaKeyHandles()

        assertAll(
            { assertFalse(signed, "a key with no head file does not sign") },
            { assertEquals(listOf(key.handle), listed, "the files are back") },
            { assertTrue(rig.holdsBoth(key.handle), "its Keystore keys are still there") },
        )
    }

    /** A crash after the Keystore keys are made and before the head file is in place leaves an orphan. */
    @Test
    fun aKeyACrashLeftHalfMadeIsSwept(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        lateinit var rig: Rig
        var crash: Crash? = null
        rig = Rig(beforeHeadRename = { crash = rig.crash() })
        val made = rig.open().newPersonaKey().handle
        checkNotNull(crash).happened()

        assertSwept(rig, made)
    }

    /** A crash after a forget deletes the head file and before it deletes the Keystore keys leaves one too. */
    @Test
    fun aKeyACrashLeftHalfForgottenIsSwept(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        lateinit var rig: Rig
        var crash: Crash? = null
        rig = Rig(beforeDirectoryForce = { crash = rig.crash() })
        val made = rig.open().newPersonaKey().handle
        rig.open().forgetPersonaKey(made)
        checkNotNull(crash).happened()

        assertSwept(rig, made)
    }

    private suspend fun assertSwept(rig: Rig, handle: PersonaKeyHandle) {
        val orphaned = rig.holdsBoth(handle) && !rig.headFile(handle).exists()
        val listed = rig.open().personaKeyHandles()
        assertAll(
            { assertTrue(orphaned, "precondition: both Keystore keys and no head file") },
            { assertEquals(emptyList(), listed, "it names no persona") },
            { assertFalse(rig.keystore.holds(rig.signingAlias(handle)), "its signing key is deleted") },
            { assertFalse(rig.keystore.holds(rig.sealingAlias(handle)), "its sealing key is deleted") },
        )
    }

    /** Two personas and a device key; [lose] some files; [launches] of the app; the files back; one more. */
    private fun losing(launches: Int, lose: (File) -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Rig()
        val device = rig.open().deviceKey().id
        val minted = PersonaStore.open(durable, rig.open()).let { store -> List(2) { store.mint(Random(it)) } }
        val files = rig.directory.contents()
        lose(rig.directory)
        val hidden = minted.count { !rig.headFile(it.key.handle).exists() }
        repeat(launches) { PersonaStore.open(durable, rig.open()) }
        val deviceMeanwhile = rig.open().deviceKey().id
        val kept = minted.map { rig.holdsBoth(it.key.handle) }
        rig.directory.putBack(files)
        val after = PersonaStore.open(durable, rig.open()).personas().map { it.id }.toSet()

        assertAll(
            { assertTrue(hidden > 0, "precondition: a head file was missing") },
            { assertEquals(listOf(true, true), kept, "each persona's Keystore keys are kept") },
            { assertEquals(minted.map { it.id }.toSet(), after, "with the files back both personas open") },
            { assertEquals(device, deviceMeanwhile, "the device key never needed the files") },
        )
    }

    private fun Rig.holdsBoth(handle: PersonaKeyHandle) = keystore.holds(signingAlias(handle)) && keystore.holds(sealingAlias(handle))

    /** The Keystore and the files as they are now, for a crash here to leave. */
    private fun Rig.crash(): Crash {
        val files = directory.contents()
        val keys = keystore.snapshot()
        return Crash {
            directory.files().forEach { check(it.delete()) }
            directory.putBack(files)
            keys()
        }
    }

    private fun interface Crash {
        fun happened()
    }

    private fun File.files(): List<File> = checkNotNull(listFiles()) { "rig: could not list $this" }.toList()

    private fun File.heads(): List<File> = files().filter { it.name.endsWith(AndroidKeystorePersonaKeys.SUFFIX) }.sorted()

    private fun File.contents(): Map<String, ByteArray> = files().associate { it.name to it.readBytes() }

    /** Deletes the directory itself, so the next store makes it. */
    private fun File.emptied() = check(deleteRecursively()) { "rig: could not delete $this" }

    private fun File.putBack(files: Map<String, ByteArray>) {
        mkdirs()
        files.forEach { (name, bytes) -> File(this, name).writeBytes(bytes) }
    }
}
