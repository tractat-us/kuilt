package us.tractat.kuilt.identity

import us.tractat.kuilt.test.assertAll
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What an Android phone calls its keys and the files beside them, and the record of a persona key's head (#4572).
 * `AndroidKeystoreDeviceKeyStoreTest` has the name of the device key and of the directory, `kuilt-identity-<appId>`.
 *
 * ## Changing a vector
 *
 * Don't, once a release holds it. An updated app looks for its key under the new name, finds none, and is another device.
 */
class AndroidKeyNamesGoldenVectorTest {
    private val handle = PersonaKeyHandle("ab".repeat(16))
    private val directory = File("directory")

    // wire vectors: the names of a device key on Android
    @Test
    fun theNames() = assertAll(
        { assertEquals("grants", AndroidKeystoreDeviceKeyStore.GRANTS.name) },
        { assertEquals("keystore-failing-since", AndroidKeystoreDeviceKeyStore.FAILING_SINCE.name) },
        { assertEquals("device-key.lock", AndroidKeystoreDeviceKeyStore.LOCK_FILE) },
        { assertEquals("a-persona-abababababababababababababababab-signing", AndroidKeystorePersonaKeys.signingAlias("a", handle)) },
        { assertEquals("a-persona-abababababababababababababababab-sealing", AndroidKeystorePersonaKeys.sealingAlias("a", handle)) },
        { assertEquals("persona-abababababababababababababababab.head", AndroidKeystorePersonaKeys.headFile(directory, handle).name) },
        { assertEquals("persona-abababababababababababababababab.lock", AndroidKeystorePersonaKeys.lockFile(directory, handle).name) },
        { assertEquals("persona-abababababababababababababababab.unfinished", AndroidKeystorePersonaKeys.markerFile(directory, handle).name) },
    )
    // end of wire vectors

    @Test
    fun aHeadsRecord() {
        val head = AndroidKeystorePersonaKeys.Head(7, StatementHash("11".repeat(32).hexToByteArray()), "aabb".hexToByteArray())
        assertAll(
            { assertEquals(RECORD, AndroidKeystorePersonaKeys.HeadRecord(head).encode().toHexString()) },
            { assertEquals(NO_HEAD, AndroidKeystorePersonaKeys.HeadRecord(null).encode().toHexString()) },
            { assertEquals(RECORD, AndroidKeystorePersonaKeys.HeadRecord.decode(RECORD.hexToByteArray())?.encode()?.toHexString()) },
        )
    }

    private companion object {
        // wire vectors: a persona key's head on Android
        const val RECORD =
            "0101" + "0000000000000007" + "1111111111111111111111111111111111111111111111111111111111111111" + "00000002" + "aabb" +
                "915d069b78af18176971a6770227498acbe4df5480934692af0ef1b7b22ec4e4"
        const val NO_HEAD = "0100" + "47dc540c94ceb704a23875c11273e16bb0b8a87aed84de911f2133568115f254"
        // end of wire vectors
    }
}
