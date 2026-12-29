package us.tractat.kuilt.identity

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The records that a browser keeps in the database `kuilt-identity-<appId>` (#4572). `WebCryptoDeviceKeyStoreTest` has the
 * database's name.
 *
 * ## Changing a vector
 *
 * Don't, once a release holds it. An updated app looks for its key under the new name, finds none, and is another device.
 */
class WebKeyNamesGoldenVectorTest {

    // wire vectors: the records of a device key in a browser
    @Test
    fun theRecords() = assertAll(
        { assertEquals("device-key", WebCryptoDeviceKeyStore.DEVICE_KEY) },
        { assertEquals("persona-key/", WebCryptoDeviceKeyStore.PERSONA_KEY_PREFIX) },
        { assertEquals("grants", WebCryptoDeviceKeyStore.GRANTS.name) },
    )
    // end of wire vectors
}
