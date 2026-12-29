@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.io.encoding.Base64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

// not wire vectors: made up for a test, or broken on purpose

/**
 * [BrowserPasskeys] and [BrowserPasskey] over a fake `navigator.credentials` ([FakeAuthenticator]),
 * which builds what a browser returns from the WebAuthn shapes and signs with a real P-256 key from
 * WebCrypto, so every signature is checked as a passkey's is. The real browser's own WebAuthn is the
 * virtual-authenticator run's.
 */
class BrowserPasskeysTest {
    private val scheme = KeyScheme.P256
    private val rpId = "board.example"

    private suspend fun authenticator(page: PasskeyAvailability = PasskeyAvailability.Available) = FakeAuthenticator(scheme.generate(), page)

    @Test
    fun createReturnsTheCredentialsKey() = runTest {
        val fake = authenticator()
        val passkey = createIn(fake, rpId, "Ada", Random(1))
        assertAll(
            { assertEquals(fake.device.id, passkey.key, "the key the authenticator attested") },
            { assertContentEquals(fake.credentialId, passkey.credentialId) },
            { assertEquals(rpId, passkey.rpId) },
            { assertEquals(RecordedRecovery.Passkey(fake.device.id, rpId, fake.credentialId), passkey.recorded) },
            { assertEquals(listOf(rpId), fake.createdUnder, "asked once, under the rpId") },
        )
    }

    /**
     * The page and the rpId are checked before the browser is asked, so no passkey is made that could
     * never sign: an rpId the verifier refuses (an IP, `localhost`) wins over a page that says yes, and
     * a page that says no is passed on.
     */
    @Test
    fun noPasskeyIsMadeWhereItCouldNeverSign() = runTest {
        val wrongPage = authenticator(page = PasskeyAvailability.PageOriginIsNotTheRpId("https://other.example"))
        val yes = authenticator()
        val refusals = listOf(
            assertFailsWith<IllegalStateException> { createIn(wrongPage, rpId, "Ada", Random(1)) },
            assertFailsWith<IllegalStateException> { createIn(yes, "192.168.1.20", "Ada", Random(1)) },
            assertFailsWith<IllegalStateException> { createIn(yes, "localhost", "Ada", Random(1)) },
        )
        assertAll(
            { assertEquals(PasskeyAvailability.RpIdIsAnIpAddress, availabilityIn(yes, "192.168.1.20")) },
            { assertEquals(PasskeyAvailability.RpIdIsLocalhost, availabilityIn(yes, "localhost")) },
            { assertIs<PasskeyAvailability.PageOriginIsNotTheRpId>(availabilityIn(wrongPage, rpId)) },
            { assertEquals(PasskeyAvailability.Available, availabilityIn(yes, rpId), "control") },
            { assertEquals(3, refusals.size) },
            { assertEquals(emptyList(), wrongPage.createdUnder + yes.createdUnder, "the browser was never asked") },
        )
    }

    @Test
    fun signProducesAWebAuthnSignatureThatVerifies() = runTest {
        val fake = authenticator()
        val passkey = createIn(fake, rpId, "Ada", Random(1))
        val layout = Inception.layout(scheme.generate().id, sealingKey(), emptyList(), ByteArray(Inception.SALT_SIZE))
        val signature = passkey.sign(layout)
        val webAuthn = requireNotNull(WebAuthnSignature.decodeOrNull(signature.value))
        val verifies = webAuthn.verify(passkey.key, StatementHash.of(layout), scheme)
        val notPersona = assertFailsWith<IllegalArgumentException> { passkey.sign(byteArrayOf(0, 11) + "kuilt/grant".encodeToByteArray() + byteArrayOf(1)) }
        assertAll(
            { assertEquals(SignatureKind.WebAuthn, signature.kind) },
            { assertEquals(passkey.key, signature.signer) },
            { assertTrue(verifies, "it verifies, origin pin included") },
            { assertEquals(listOf(WebAuthnSignature.challenge(StatementHash.of(layout))), fake.challenges, "the challenge is the layout's hash") },
            { assertTrue(notPersona.message.orEmpty().contains("kuilt/persona"), "a non-persona layout is refused before the browser is asked") },
        )
    }

    /**
     * The whole path: a mint over the source commits the passkey and records it with the inception,
     * a retried ask makes no second passkey, and the recorded passkey, rebuilt from the store's record,
     * retires the persona as its recovery method.
     */
    @Test
    fun inceptWithABrowserPasskeyCommitsItAndARecoverySignedRetireCounts() = runTest {
        val fake = authenticator()
        val source = OncePasskeySource { createIn(fake, rpId, "Ada", Random(1)) }
        val store = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore.over(InMemoryDeviceKeyStore.Medium()), scheme)
        val again = source.methodFor(ByteArray(Inception.SALT_SIZE))
        val p = store.mint(Random(2), listOf(source))
        val recorded = assertIs<RecordedRecovery.Passkey>(store.recoveryMethods(p.id).single())
        val passkey = BrowserPasskey(requireNotNull(recorded.credentialId), recorded.method, recorded.rpId, fake)
        val retired = store.retireAsRecovery(p.id, passkey)
        assertAll(
            { assertEquals(1, fake.createdUnder.size, "one passkey, however often the source is asked") },
            { assertEquals(again, recorded, "the record is the passkey the source made") },
            { assertTrue(requireNotNull(store.graph(p.id)).committedAsPasskey(fake.device.id, setOf(rpId)), "the inception commits it under its rpId") },
            { assertIs<RetirementOutcome.Retired>(retired, "the passkey retired the persona") },
            { assertTrue(requireNotNull(store.graph(p.id)).isRetired) },
        )
    }

    /** The real bridge in the test browser, served from `http://localhost:<port>`: never `https://<rpId>`. */
    @Test
    fun theTestPageIsNotAnRpIdsOrigin() {
        val answer = BrowserPasskeys.availability(rpId)
        assertTrue(
            answer is PasskeyAvailability.PageOriginIsNotTheRpId && answer.pageOrigin.startsWith("http://localhost"),
            "the Karma page's origin is reported: $answer",
        )
    }

    /**
     * A page whose origin is not `https://<rpId>` is refused before the browser is asked, so the person
     * is never prompted for a signature that cannot count: from `https://www.board.example` a `get`
     * under `board.example` succeeds, and its client data names the subdomain.
     */
    @Test
    fun aPageOnAnotherOriginIsRefusedBeforeTheBrowserIsAsked() = runTest {
        val fake = authenticator()
        val passkey = createIn(fake, rpId, "Ada", Random(1))
        val page = FakeAuthenticator(fake.device, PasskeyAvailability.PageOriginIsNotTheRpId("https://www.$rpId")) { "https://www.$it" }
        val onSubdomain = BrowserPasskey(passkey.credentialId, passkey.key, rpId, page)
        val refused = assertFailsWith<IllegalStateException> { onSubdomain.sign(personaLayout()) }
        assertAll(
            { assertTrue("https://www.$rpId" in refused.message.orEmpty(), "the refusal names the page: ${refused.message}") },
            { assertEquals(emptyList(), page.challenges, "the browser was never asked") },
        )
    }

    /**
     * A browser whose assertion would not count, here one that writes a subdomain's origin while the
     * page reports itself available, is refused after it answers: [BrowserPasskey.sign] never returns
     * a signature the persona's rules would drop. The control is the same passkey on the rpId's origin.
     */
    @Test
    fun anAssertionThatWouldNotCountIsRefused() = runTest {
        val fake = authenticator()
        val passkey = createIn(fake, rpId, "Ada", Random(1))
        val lying = FakeAuthenticator(fake.device, PasskeyAvailability.Available) { "https://www.$it" }
        val onSubdomain = BrowserPasskey(passkey.credentialId, passkey.key, rpId, lying)
        val refused = assertFailsWith<IllegalStateException> { onSubdomain.sign(personaLayout()) }
        val control = passkey.sign(personaLayout())
        assertAll(
            { assertEquals(1, lying.challenges.size, "the rig: the browser was asked and answered") },
            { assertTrue("does not verify" in refused.message.orEmpty(), refused.message) },
            { assertEquals(SignatureKind.WebAuthn, control.kind, "control: the rpId's own origin signs") },
        )
    }

    private suspend fun personaLayout(): ByteArray = Inception.layout(scheme.generate().id, sealingKey(), emptyList(), ByteArray(Inception.SALT_SIZE))

    private suspend fun sealingKey(): PersonaSealingKey = PersonaSealingKey(scheme.generate().id.compressedPoint())
}

/**
 * A fake `navigator.credentials` over [device]'s key: authenticator data, client data and DER
 * signatures in the WebAuthn shapes, with the origin a browser on the rpId's own site writes unless
 * [origin] says otherwise.
 */
internal class FakeAuthenticator(
    val device: DeviceKey,
    private val page: PasskeyAvailability,
    private val origin: (rpId: String) -> String = { "https://$it" },
) : WebAuthnClient {
    val credentialId: ByteArray = byteArrayOf(0x0c, 0x0d, 0x1d)
    val createdUnder = ArrayList<String>()
    val challenges = ArrayList<String>()

    override fun pageAvailability(rpId: String): PasskeyAvailability = page

    override suspend fun create(rpId: String, userName: String, userHandle: ByteArray, challenge: ByteArray): WebAuthnClient.Creation {
        createdUnder += rpId
        val point = requireNotNull(decompress(device.id.compressedPoint()))
        val cose = "a50102032620012158".hexToByteArray() + byteArrayOf(0x20) + point.copyOfRange(1, 33) +
            "225820".hexToByteArray() + point.copyOfRange(33, 65)
        val authenticatorData = Sha256.digest(rpId.encodeToByteArray()) + byteArrayOf(0x45, 0, 0, 0, 0) + ByteArray(16) +
            byteArrayOf(0, credentialId.size.toByte()) + credentialId + cose
        return WebAuthnClient.Creation(credentialId.copyOf(), authenticatorData)
    }

    override suspend fun get(rpId: String, credentialId: ByteArray, challenge: ByteArray): WebAuthnClient.Assertion {
        require(credentialId.contentEquals(this.credentialId)) { "asked for another credential" }
        val encoded = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(challenge)
        challenges += encoded
        val authenticatorData = Sha256.digest(rpId.encodeToByteArray()) + byteArrayOf(0x05, 0, 0, 0, 1)
        val clientData = """{"type":"webauthn.get","challenge":"$encoded","origin":"${origin(rpId)}","crossOrigin":false}""".encodeToByteArray()
        val raw = device.sign(authenticatorData + Sha256.digest(clientData))
        return WebAuthnClient.Assertion(authenticatorData, clientData, der(raw))
    }

    private fun der(raw: ByteArray): ByteArray {
        fun integer(scalar: ByteArray): ByteArray {
            var magnitude = scalar.dropWhile { it == 0.toByte() }.toByteArray()
            if (magnitude.isEmpty()) magnitude = byteArrayOf(0)
            if (magnitude[0].toInt() and 0x80 != 0) magnitude = byteArrayOf(0) + magnitude
            return byteArrayOf(0x02, magnitude.size.toByte()) + magnitude
        }
        val body = integer(raw.copyOfRange(0, 32)) + integer(raw.copyOfRange(32, 64))
        return byteArrayOf(0x30, body.size.toByte()) + body
    }
}
