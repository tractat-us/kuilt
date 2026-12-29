package us.tractat.kuilt.identity

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Where an iPhone keeps its key and its passes, and a persona key's record in the Keychain (#4572).
 *
 * ## Changing a vector
 *
 * Don't, once a release holds it. An updated app looks for its key under the new name, finds none, and is another device.
 */
class KeychainNamesGoldenVectorTest {

    // wire vectors: the names of a device key on an iPhone
    @Test
    fun theNames() = assertAll(
        { assertEquals("us.tractat.kuilt.identity.", KEYCHAIN_SERVICE_PREFIX) },
        { assertEquals("device-key", KEYCHAIN_ACCOUNT) },
        { assertEquals("/support/my-app/kuilt-identity", identityDirectory("/support", "my-app")) },
        { assertEquals("grants", AppleDeviceKeyStore.GRANTS.name) },
    )
    // end of wire vectors

    @Test
    fun aPersonaKeysRecord() {
        val head = PersonaKeyRecord.Head(7, StatementHash("11".repeat(32).hexToByteArray()), "aabb".hexToByteArray())
        val record = PersonaKeyRecord(
            signing = buildJsonObject { put("kty", "EC") },
            sealing = buildJsonObject { put("crv", "P-256") },
            head = head,
        )
        assertAll(
            { assertEquals(RECORD, record.encode().decodeToString()) },
            { assertEquals(RECORD, PersonaKeyRecord.decode(RECORD.encodeToByteArray()).encode().decodeToString(), "read and written again") },
        )
    }

    private companion object {
        // wire vectors: a persona key's record on an iPhone
        const val RECORD =
            """{"v":1,"signing":{"kty":"EC"},"sealing":{"crv":"P-256"},"head":{"seq":7,"hash":"ERERERERERERERERERERERERERERERERERERERERERE","wire":"qrs"}}"""
        // end of wire vectors
    }
}
