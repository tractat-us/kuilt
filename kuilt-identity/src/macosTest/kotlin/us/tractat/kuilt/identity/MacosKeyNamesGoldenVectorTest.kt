package us.tractat.kuilt.identity

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The files that a Mac's key store keeps in its directory, and a persona key's record in one (#4572).
 *
 * ## Changing a vector
 *
 * Don't, once a release holds it. An updated app looks for its key under the new name, finds none, and is another device.
 */
class MacosKeyNamesGoldenVectorTest {

    // wire vectors: the files of a device key on a Mac
    @Test
    fun theFiles() = assertAll(
        { assertEquals("/support/my-app/kuilt-identity", identityDirectory("/support", "my-app")) },
        { assertEquals("device-key.jwk", FileKeyMedium.KEY_FILE) },
        { assertEquals("device-key.lock", FileKeyMedium.LOCK_FILE) },
        { assertEquals("grants", AppleDeviceKeyStore.GRANTS.name) },
        { assertEquals("persona-<handle>.jwk", "${FileKeyMedium.PERSONA_PREFIX}<handle>${FileKeyMedium.PERSONA_SUFFIX}") },
        { assertEquals("persona-<handle>.lock", "${FileKeyMedium.PERSONA_PREFIX}<handle>${FileKeyMedium.PERSONA_LOCK_SUFFIX}") },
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
        // wire vectors: a persona key's record on a Mac
        const val RECORD =
            """{"v":1,"signing":{"kty":"EC"},"sealing":{"crv":"P-256"},"head":{"seq":7,"hash":"ERERERERERERERERERERERERERERERERERERERERERE","wire":"qrs"}}"""
        // end of wire vectors
    }
}
