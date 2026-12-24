package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.store.FileChannelDurableStore
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * [PersonaStore.open] over the desktop JVM's real stores, a [FileDeviceKeyStore] and a
 * [FileChannelDurableStore], when one persona's key file is there and cannot be read: a file with the
 * wrong owner or mode. That persona is hidden and the others open, as for a damaged record.
 */
class PersonaStoreUnreadableKeyFileTest {
    private val directory: Path = createTempDirectory("kuilt-persona-unreadable")
    private val durable = FileChannelDurableStore(directory.resolve("store").toFile().also { it.mkdirs() })

    private fun keys(): DeviceKeyStore = FileDeviceKeyStore(directory.resolve("keys"))

    private suspend fun open(): PersonaStore = PersonaStore.open(durable, keys(), KeyScheme.P256)

    @Test
    fun oneUnreadableKeyFileDoesNotHideTheOtherPersonas() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val store = open()
        val a = store.mint(Random(1))
        val b = store.mint(Random(2))
        val before = open().personas().map { it.id }.toSet()
        denyReads(directory.resolve("keys").resolve("${FilePersonaKeys.PREFIX}${a.key.handle.value}${FilePersonaKeys.SUFFIX}"))

        val rig = try {
            keys().personaKey(a.key.handle)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            e
        }
        // Before #4348 this threw the file's AccessDeniedException, and no persona opened.
        val reopened = open()

        assertAll(
            { assertEquals(setOf(a.id, b.id), before, "precondition: both personas opened before the rig") },
            { assertNotNull(rig, "precondition: the rig took, and a's key is refused") },
            { assertEquals(listOf(b.id), reopened.personas().map { it.id }, "b is listed, a is hidden") },
            { assertNotNull(reopened.graph(a.id), "a's graph is still held") },
        )
    }
}
