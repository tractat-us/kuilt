package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.store.FileChannelDurableStore
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission.OWNER_READ
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * [PersonaStore.open] over the desktop JVM's real stores when the key **directory** is what fails
 * (#4411). At mode `400` the directory still lists every key file and opens none, so each read is
 * refused exactly as one bad file is: the store that blamed each record would open with every persona
 * hidden, and an app that mints anew after a few such launches would do so.
 */
class PersonaStoreUnavailableKeyDirectoryTest {
    private val directory: Path = createTempDirectory("kuilt-persona-unavailable")
    private val keyDirectory: Path = directory.resolve("keys")
    private val durable = FileChannelDurableStore(directory.resolve("store").toFile().also { it.mkdirs() })
    private val keys: DeviceKeyStore = FileDeviceKeyStore(keyDirectory)

    private suspend fun open(): PersonaStore = PersonaStore.open(durable, keys, KeyScheme.P256)

    @Test
    fun aKeyDirectoryThatCannotBeSearchedFailsTheOpenAndHidesNoPersona() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val minted = open().let { store -> listOf(store.mint(Random(1)).id, store.mint(Random(2)).id) }.toSet()
        val modes = Files.getPosixFilePermissions(keyDirectory)
        Files.setPosixFilePermissions(keyDirectory, setOf(OWNER_READ))
        var opened: PersonaStore? = null
        val listed = keys.personaKeyHandles().size
        val refused = try {
            opened = open()
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            e
        } finally {
            Files.setPosixFilePermissions(keyDirectory, modes)
        }
        val after = open().personas().map { it.id }.toSet()

        assertAll(
            { assertEquals(2, listed, "rig: the directory still lists both keys") },
            { assertIs<PersonaKeyStoreUnavailableException>(refused, "open: $refused, or it opened with ${opened?.personas()}") },
            { assertIs<AccessDeniedException>(refused?.cause, "with the refused read as its cause") },
            { assertEquals(minted, after, "once the directory can be searched both personas open") },
        )
    }

    /**
     * A key directory that is gone for two launches, as an unmounted volume is, opens empty and makes the
     * directory again (#4461). The keys are in its files, so putting it back brings back every persona and
     * the device key: nothing the launches between did reaches them.
     */
    @Test
    fun aKeyDirectoryThatComesBackBringsBackEveryKey() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val minted = open().let { store -> listOf(store.mint(Random(1)).id, store.mint(Random(2)).id) }.toSet()
        val device = keys.deviceKey().id
        val away = Files.move(keyDirectory, directory.resolve("away"))
        val between = List(2) { FileDeviceKeyStore(keyDirectory).let { it.deviceKey().id to PersonaStore.open(durable, it).personas().size } }
        Files.move(keyDirectory, directory.resolve("made-between"))
        Files.move(away, keyDirectory)
        val back = FileDeviceKeyStore(keyDirectory)
        val deviceAfter = back.deviceKey().id
        val after = PersonaStore.open(durable, back).personas().map { it.id }.toSet()

        assertAll(
            { assertEquals(listOf(0, 0), between.map { it.second }, "with the directory gone no persona opens") },
            { assertEquals(false, device in between.map { it.first }, "and the device is a new one meanwhile") },
            { assertEquals(minted, after, "every persona is back") },
            { assertEquals(device, deviceAfter, "so is the device key") },
        )
    }
}
