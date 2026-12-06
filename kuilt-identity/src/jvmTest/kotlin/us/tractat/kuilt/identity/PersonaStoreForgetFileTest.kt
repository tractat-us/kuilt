package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.store.FileChannelDurableStore
import us.tractat.kuilt.test.assertAll
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [PersonaStore.forget] and [PersonaStore.forgetAll] over the desktop JVM's real stores, a
 * [FileDeviceKeyStore] and a [FileChannelDurableStore] in one directory, on P-256: what is left on
 * disk afterwards.
 */
class PersonaStoreForgetFileTest {
    private val directory: Path = createTempDirectory("kuilt-persona-forget")
    private val durable = FileChannelDurableStore(directory.resolve("store").toFile().also { it.mkdirs() })

    private fun keys(): DeviceKeyStore = FileDeviceKeyStore(directory.resolve("keys"))

    private suspend fun open(): PersonaStore = PersonaStore.open(durable, keys(), KeyScheme.P256)

    /** A temporary file a crash left for the persona's key, beside its key file. */
    private fun leftoverFor(handle: PersonaKeyHandle): Path {
        val leftover = directory.resolve("keys").resolve("${FilePersonaKeys.PREFIX}${handle.value}${FilePersonaKeys.SUFFIX}.123.tmp")
        Files.write(leftover, byteArrayOf(1, 2, 3))
        return leftover
    }

    @Test
    fun forgetSweepsPersonaTmpLeftovers() = runTest {
        val store = open()
        val p = store.mint(Random(1))
        val other = store.mint(Random(2))
        val leftover = leftoverFor(p.key.handle)
        val othersLeftover = leftoverFor(other.key.handle)

        store.forget(p.id)

        val left = keys().personaKeyHandles()
        assertAll(
            { assertTrue(Files.notExists(leftover), "the forgotten persona's leftover is gone") },
            { assertTrue(Files.exists(othersLeftover), "control: the other persona's leftover is not this forget's to sweep") },
            { assertEquals(listOf(other.key.handle), left) },
        )
    }

    /**
     * After [PersonaStore.forgetAll] no file in the directory holds a persona's statement, its local
     * device id or its handle, and no file name carries a handle but the empty lock files a key store
     * keeps so two processes never lock one handle twice.
     */
    @Test
    fun forgetAllLeavesNoFileNamingAnyPersona() = runTest {
        val store = open()
        val recovery = DeviceKey.generate().id
        val a = store.mint(Random(1), listOf(RecoveryKeySource { RecordedRecovery.P256(recovery) }))
        val b = store.mint(Random(2))
        leftoverFor(a.key.handle)
        val needles = listOf(a, b).flatMap { p ->
            val graph = store.graph(p.id) ?: error("no graph")
            listOf(
                graph.statements.single { it is Inception }.hash.bytes,
                p.localDeviceId.encodeToByteArray(),
                p.key.handle.value.encodeToByteArray(),
                p.id.value.encodeToByteArray(),
            )
        }
        val namedBefore = filesHolding(needles)

        store.forgetAll()

        val files = Files.walk(directory).use { walk -> walk.filter { it.isRegularFile() }.toList() }
        val reopened = open().personas()
        assertAll(
            { assertTrue(namedBefore.isNotEmpty(), "rig: the files named the personas before") },
            { assertEquals(emptyList(), filesHolding(needles), "no file holds a persona's bytes") },
            {
                val handles = listOf(a, b).map { it.key.handle.value }
                val named = files.filter { f -> handles.any { it in f.name } }
                assertTrue(named.all { it.name.endsWith(".lock") && it.readBytes().isEmpty() }, "only empty lock files carry a handle: $named")
            },
            { assertEquals(emptyList(), reopened) },
        )
    }

    private fun filesHolding(needles: List<ByteArray>): List<Path> = Files.walk(directory).use { walk ->
        walk.filter { it.isRegularFile() }.toList().filter { file ->
            val bytes = file.readBytes()
            needles.any { needle -> (0..bytes.size - needle.size).any { at -> needle.indices.all { bytes[at + it] == needle[it] } } }
        }
    }
}
