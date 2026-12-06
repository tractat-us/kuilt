@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [NavigatorWebAuthn], the bridge [BrowserPasskeys] stands on, against a real `navigator.credentials`:
 * Chrome with a CDP virtual authenticator. Runs only in `:kuilt-identity:wasmJsBrowserPasskeyTest`
 * (`-Pidentity.webauthn.tests=true`), which adds the authenticator; every other browser run leaves it
 * out.
 *
 * Karma serves the page from `http://localhost:<port>`, so the passkey is made under the rpId
 * `localhost`. Its statements could never count there (Iain's ruling on #3958 pins the origin to
 * `https://<rpId>`), and this test checks exactly that: the browser's assertion is a good ES256
 * signature by the key the attestation's COSE_Key names, and [WebAuthnSignature] still refuses it for
 * its origin.
 */
class BrowserPasskeysVirtualAuthenticatorTest {
    @Test
    fun aRealAuthenticatorsPasskeySignsUnderItsAttestedKey() = runTest {
        // The rig: without the virtual authenticator, nothing below measures anything, and the create
        // would wait for a person. The launcher marks every frame with the id of the one it added.
        assertTrue(virtualAuthenticatorId().orEmpty().isNotEmpty(), "the launcher added a virtual authenticator")

        val rpId = "localhost"
        val created = NavigatorWebAuthn.create(rpId, "Ada", Random(1).nextBytes(16), Random(2).nextBytes(32))
        val attested = assertNotNull(attestedCredentialOrNull(created.authenticatorData, rpId), "a P-256 key, attested for localhost")
        val layoutHash = StatementHash.of("kuilt/persona virtual authenticator".encodeToByteArray())
        val asserted = NavigatorWebAuthn.get(rpId, attested.credentialId, layoutHash.bytesUnsafe())
        val clientData = Json.parseToJsonElement(asserted.clientDataJson.decodeToString()).jsonObject
        val raw = assertNotNull(derSignatureToRawOrNull(asserted.signature), "a strict DER ES256 signature")
        val signed = asserted.authenticatorData + Sha256.digest(asserted.clientDataJson)
        val ecdsa = KeyScheme.P256.verify(attested.key, signed, raw)
        val tampered = KeyScheme.P256.verify(attested.key, signed + byteArrayOf(0), raw)
        val pinned = WebAuthnSignature(rpId, asserted.authenticatorData, asserted.clientDataJson, asserted.signature)
            .verify(attested.key, layoutHash, KeyScheme.P256)
        println("kuilt-identity: virtual authenticator attested ${created.authenticatorData.toHexString()}")
        assertAll(
            { assertContentEquals(created.rawId, attested.credentialId, "the credential id the browser gave is the one attested") },
            { assertEquals("webauthn.get", clientData["type"]?.jsonPrimitive?.content) },
            { assertEquals(WebAuthnSignature.challenge(layoutHash), clientData["challenge"]?.jsonPrimitive?.content, "the challenge is the hash's unpadded base64url") },
            { assertTrue(clientData["origin"]?.jsonPrimitive?.content.orEmpty().startsWith("http://localhost"), "the page's own origin") },
            { assertTrue(ecdsa, "the assertion is ES256 by the COSE key over authenticatorData ‖ SHA-256(clientDataJSON)") },
            { assertFalse(tampered, "control: not over other bytes") },
            // These two, with the type, the challenge and the ES256 check above, are every other rule
            // WebAuthnSignature reads, so the origin is the only reason the pin below refuses.
            { assertContentEquals(Sha256.digest(rpId.encodeToByteArray()), asserted.authenticatorData.copyOfRange(0, 32), "the rpId hash is localhost's") },
            { assertTrue(asserted.authenticatorData[32].toInt() and 0x01 != 0, "user presence is set") },
            { assertFalse(pinned, "and from http://localhost it signs no statement: the origin pin") },
        )
    }
}

@JsFun("() => (typeof globalThis.kuiltVirtualAuthenticator === 'string' ? globalThis.kuiltVirtualAuthenticator : null)")
private external fun virtualAuthenticatorId(): String?
