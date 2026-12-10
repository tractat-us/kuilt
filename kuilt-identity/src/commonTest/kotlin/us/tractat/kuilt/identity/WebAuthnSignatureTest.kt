package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.WebAuthnVectors.ANDROID_EXTENDED_ORIGIN_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.ANDROID_EXTENDED_ORIGIN_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.ANDROID_EXTENDED_ORIGIN_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.ANDROID_ORIGIN_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.ANDROID_ORIGIN_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.ANDROID_ORIGIN_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.ANDROID_RELEASE_CERT_SHA256
import us.tractat.kuilt.identity.WebAuthnVectors.ANDROID_RELEASE_ORIGIN
import us.tractat.kuilt.identity.WebAuthnVectors.ARRAY_ORIGIN_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.ARRAY_ORIGIN_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.ARRAY_ORIGIN_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.DEFAULT_PORT_ORIGIN_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.DEFAULT_PORT_ORIGIN_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.DEFAULT_PORT_ORIGIN_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.EDDSA_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.EDDSA_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.EDDSA_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.ES384_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.ES384_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.ES384_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.EVIL_ORIGIN_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.EVIL_ORIGIN_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.EVIL_ORIGIN_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.FOREIGN_ORIGIN_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.FOREIGN_ORIGIN_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.FOREIGN_ORIGIN_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.HTTP_ORIGIN_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.HTTP_ORIGIN_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.HTTP_ORIGIN_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.LAYOUT_HASH
import us.tractat.kuilt.identity.WebAuthnVectors.LOCALHOST_ORIGIN_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.LOCALHOST_ORIGIN_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.LOCALHOST_ORIGIN_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.LOCALHOST_RP_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.LOCALHOST_RP_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.LOCALHOST_RP_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.NO_ORIGIN_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.NO_ORIGIN_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.NO_ORIGIN_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.NO_PRESENCE_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.NO_PRESENCE_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.NO_PRESENCE_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.OTHER_ANDROID_ORIGIN
import us.tractat.kuilt.identity.WebAuthnVectors.OTHER_ANDROID_ORIGIN_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.OTHER_ANDROID_ORIGIN_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.OTHER_ANDROID_ORIGIN_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.OTHER_RP_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.OTHER_RP_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.OTHER_RP_OWN_ORIGIN_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.OTHER_RP_OWN_ORIGIN_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.OTHER_RP_OWN_ORIGIN_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.OTHER_RP_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.P256_SHA512_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.P256_SHA512_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.P256_SHA512_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.PADDED_CHALLENGE_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.PADDED_CHALLENGE_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.PADDED_CHALLENGE_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.PASSKEY_POINT
import us.tractat.kuilt.identity.WebAuthnVectors.PORT_ORIGIN_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.PORT_ORIGIN_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.PORT_ORIGIN_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.PRESENCE_ONLY_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.PRESENCE_ONLY_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.PRESENCE_ONLY_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.RP_ID
import us.tractat.kuilt.identity.WebAuthnVectors.RS256_SHAPED_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.RS256_SHAPED_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.RS256_SHAPED_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.SHORT_AUTH_DATA_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.SHORT_AUTH_DATA_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.SHORT_AUTH_DATA_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.STANDARD_BASE64_CHALLENGE_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.STANDARD_BASE64_CHALLENGE_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.STANDARD_BASE64_CHALLENGE_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.STATEMENT_COMMITMENT
import us.tractat.kuilt.identity.WebAuthnVectors.STATEMENT_LAYOUT_HASH
import us.tractat.kuilt.identity.WebAuthnVectors.STATEMENT_OTHER_RP_VALUE
import us.tractat.kuilt.identity.WebAuthnVectors.STATEMENT_PROPOSER_POINT
import us.tractat.kuilt.identity.WebAuthnVectors.STATEMENT_PROPOSER_WEBAUTHN_VALUE
import us.tractat.kuilt.identity.WebAuthnVectors.STATEMENT_WEBAUTHN_VALUE
import us.tractat.kuilt.identity.WebAuthnVectors.STATEMENT_WIRE
import us.tractat.kuilt.identity.WebAuthnVectors.SUBDOMAIN_ORIGIN_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.SUBDOMAIN_ORIGIN_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.SUBDOMAIN_ORIGIN_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.TRAILING_SLASH_ORIGIN_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.TRAILING_SLASH_ORIGIN_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.TRAILING_SLASH_ORIGIN_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.UPPER_CASE_ORIGIN_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.UPPER_CASE_ORIGIN_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.UPPER_CASE_ORIGIN_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.VALID_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.VALID_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.VALID_SIGNATURE
import us.tractat.kuilt.identity.WebAuthnVectors.WRONG_TYPE_AUTH_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.WRONG_TYPE_CLIENT_DATA
import us.tractat.kuilt.identity.WebAuthnVectors.WRONG_TYPE_SIGNATURE
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A passkey's signature on a persona statement, over assertions made in Python ([WebAuthnVectors]),
 * never by this module's encoder. Every refusal has a control of the same shape that verifies, so a
 * verifier that refuses everything fails here, and every refused assertion other than the
 * deliberately mangled ones is a real, correctly signed one: what refuses it is the rule under test,
 * not a broken signature.
 */
class WebAuthnSignatureTest {
    private val passkey = DidKey.ofCompressedPoint(PASSKEY_POINT.hexToByteArray())
    private val layoutHash = StatementHash(LAYOUT_HASH.hexToByteArray())

    @Test
    fun assertionOverLayoutHashVerifies() = runTest {
        val valid = assertion(VALID_AUTH_DATA, VALID_CLIENT_DATA, VALID_SIGNATURE)
        val presenceOnly = assertion(PRESENCE_ONLY_AUTH_DATA, PRESENCE_ONLY_CLIENT_DATA, PRESENCE_ONLY_SIGNATURE)
        val challenge = WebAuthnSignature.challenge(layoutHash)
        val validVerifies = valid.verifies()
        val presenceOnlyVerifies = presenceOnly.verifies()
        assertAll(
            { assertTrue(validVerifies, "a synced passkey's assertion over the layout hash") },
            // User verification is not required: present alone is enough.
            { assertTrue(presenceOnlyVerifies, "present but not verified") },
            // The challenge is the unpadded base64url of the hash, and this hash's spelling uses both URL-safe characters.
            { assertEquals("N6n_1bowt7rqP9XbPYijgb1xKRSs3lDFDiwwc3Hz-nY", challenge) },
            { assertTrue("\"challenge\":\"$challenge\"" in VALID_CLIENT_DATA.hexToByteArray().decodeToString()) },
        )
    }

    @Test
    fun challengeForAnotherLayoutFails() = runTest {
        val valid = assertion(VALID_AUTH_DATA, VALID_CLIENT_DATA, VALID_SIGNATURE)
        val another = StatementHash(STATEMENT_LAYOUT_HASH.hexToByteArray())
        val oneBitOff = StatementHash(LAYOUT_HASH.hexToByteArray().withLowBitFlipped(31))
        val control = valid.verifies(layoutHash)
        val forAnother = valid.verifies(another)
        val forOneBitOff = valid.verifies(oneBitOff)
        assertAll(
            { assertTrue(control, "control: the layout it was made for") },
            { assertFalse(forAnother, "another statement's layout") },
            { assertFalse(forOneBitOff, "a hash one bit away") },
        )
    }

    @Test
    fun paddedChallengeIsRefused() = runTest {
        val padded = assertion(PADDED_CHALLENGE_AUTH_DATA, PADDED_CHALLENGE_CLIENT_DATA, PADDED_CHALLENGE_SIGNATURE)
        val standard = assertion(STANDARD_BASE64_CHALLENGE_AUTH_DATA, STANDARD_BASE64_CHALLENGE_CLIENT_DATA, STANDARD_BASE64_CHALLENGE_SIGNATURE)
        val control = validVerifies()
        val paddedVerifies = padded.verifies()
        val standardVerifies = standard.verifies()
        assertAll(
            { assertTrue(control) },
            { assertFalse(paddedVerifies, "the same hash with its = padding") },
            { assertFalse(standardVerifies, "the same hash in the standard alphabet") },
        )
    }

    @Test
    fun wrongTypeIsRefused() = runTest {
        val create = assertion(WRONG_TYPE_AUTH_DATA, WRONG_TYPE_CLIENT_DATA, WRONG_TYPE_SIGNATURE)
        val control = validVerifies()
        val createVerifies = create.verifies()
        assertAll(
            { assertTrue(control) },
            { assertFalse(createVerifies, "a webauthn.create ceremony's client data") },
        )
    }

    @Test
    fun missingUserPresenceIsRefused() = runTest {
        val absent = assertion(NO_PRESENCE_AUTH_DATA, NO_PRESENCE_CLIENT_DATA, NO_PRESENCE_SIGNATURE)
        val control = validVerifies()
        val absentVerifies = absent.verifies()
        assertAll(
            { assertTrue(control) },
            { assertEquals(0x1c, absent.authenticatorData[32].toInt(), "precondition: every flag but presence") },
            { assertFalse(absentVerifies, "verified, backed up, but nobody present") },
        )
    }

    @Test
    fun foreignOriginIsRefused() = runTest {
        val valid = assertion(VALID_AUTH_DATA, VALID_CLIENT_DATA, VALID_SIGNATURE)
        // Each differs from VALID in its origin alone, and each is the passkey's good ES256 signature.
        val refused = mapOf(
            "https://elsewhere.example:8443" to assertion(FOREIGN_ORIGIN_AUTH_DATA, FOREIGN_ORIGIN_CLIENT_DATA, FOREIGN_ORIGIN_SIGNATURE),
            "http://personas.example" to assertion(HTTP_ORIGIN_AUTH_DATA, HTTP_ORIGIN_CLIENT_DATA, HTTP_ORIGIN_SIGNATURE),
            "https://personas.example:8443" to assertion(PORT_ORIGIN_AUTH_DATA, PORT_ORIGIN_CLIENT_DATA, PORT_ORIGIN_SIGNATURE),
            "https://personas.example:443" to
                assertion(DEFAULT_PORT_ORIGIN_AUTH_DATA, DEFAULT_PORT_ORIGIN_CLIENT_DATA, DEFAULT_PORT_ORIGIN_SIGNATURE),
            "https://sub.personas.example" to assertion(SUBDOMAIN_ORIGIN_AUTH_DATA, SUBDOMAIN_ORIGIN_CLIENT_DATA, SUBDOMAIN_ORIGIN_SIGNATURE),
            "https://evil.example" to assertion(EVIL_ORIGIN_AUTH_DATA, EVIL_ORIGIN_CLIENT_DATA, EVIL_ORIGIN_SIGNATURE),
            "http://localhost" to assertion(LOCALHOST_ORIGIN_AUTH_DATA, LOCALHOST_ORIGIN_CLIENT_DATA, LOCALHOST_ORIGIN_SIGNATURE),
            "https://personas.example/" to
                assertion(TRAILING_SLASH_ORIGIN_AUTH_DATA, TRAILING_SLASH_ORIGIN_CLIENT_DATA, TRAILING_SLASH_ORIGIN_SIGNATURE),
            "https://PERSONAS.EXAMPLE" to assertion(UPPER_CASE_ORIGIN_AUTH_DATA, UPPER_CASE_ORIGIN_CLIENT_DATA, UPPER_CASE_ORIGIN_SIGNATURE),
        )
        val shapes = mapOf(
            "no origin member" to assertion(NO_ORIGIN_AUTH_DATA, NO_ORIGIN_CLIENT_DATA, NO_ORIGIN_SIGNATURE),
            "the right origin inside an array" to assertion(ARRAY_ORIGIN_AUTH_DATA, ARRAY_ORIGIN_CLIENT_DATA, ARRAY_ORIGIN_SIGNATURE),
        )
        val all = refused + shapes
        val signedByThePasskey = all.mapValues { (_, it) -> it.isThePasskeysEs256Signature() }
        val verdicts = all.mapValues { (_, it) -> it.verifies() }
        val control = valid.verifies()
        assertAll(
            { assertTrue("\"origin\":\"https://personas.example\"" in valid.clientDataJson.decodeToString(), "precondition: the control's origin") },
            { assertTrue(control, "control: https:// and the rpId, exactly") },
            *refused.map { (origin, it) ->
                { assertTrue("\"origin\":\"$origin\"" in it.clientDataJson.decodeToString(), "precondition: origin $origin") }
            }.toTypedArray(),
            { assertFalse("\"origin\"" in shapes.getValue("no origin member").clientDataJson.decodeToString(), "precondition: no origin") },
            *signedByThePasskey.map { (what, good) -> { assertTrue(good, "precondition: $what is a good signature") } }.toTypedArray(),
            *verdicts.map { (what, verdict) -> { assertFalse(verdict, what) } }.toTypedArray(),
        )
    }

    @Test
    fun originIsHttpsOfTheCarriedRpId() = runTest {
        // other.example's assertion with other.example's origin: the origin follows the rpId, it is not one fixed site.
        val otherRp = assertion(OTHER_RP_OWN_ORIGIN_AUTH_DATA, OTHER_RP_OWN_ORIGIN_CLIENT_DATA, OTHER_RP_OWN_ORIGIN_SIGNATURE, rpId = "other.example")
        // A board served from http://localhost, its passkey under rpId localhost: no https origin, so never a signature.
        val localhost = assertion(LOCALHOST_RP_AUTH_DATA, LOCALHOST_RP_CLIENT_DATA, LOCALHOST_RP_SIGNATURE, rpId = "localhost")
        val otherRpVerifies = otherRp.verifies()
        val localhostGood = localhost.isThePasskeysEs256Signature()
        val localhostVerifies = localhost.verifies()
        assertAll(
            { assertTrue(otherRpVerifies, "https://other.example under rpId other.example") },
            { assertContentEquals(Sha256.digest("localhost".encodeToByteArray()), localhost.authenticatorData.copyOf(32), "precondition: localhost's rpId hash") },
            { assertTrue(localhostGood, "precondition: a good signature") },
            { assertFalse(localhostVerifies, "http://localhost under rpId localhost") },
        )
    }

    @Test
    fun androidOriginIsRefusedByDefault() = runTest {
        val android = assertion(ANDROID_ORIGIN_AUTH_DATA, ANDROID_ORIGIN_CLIENT_DATA, ANDROID_ORIGIN_SIGNATURE)
        val good = android.isThePasskeysEs256Signature()
        val verdict = android.verifies()
        assertAll(
            { assertTrue("\"origin\":\"$ANDROID_RELEASE_ORIGIN\"" in android.clientDataJson.decodeToString(), "precondition: the app's origin") },
            { assertTrue(good, "precondition: a good signature") },
            { assertFalse(verdict, "no origin listed: https://<rpId> alone counts") },
        )
    }

    @Test
    fun listedAndroidOriginVerifies() = runTest {
        val android = assertion(ANDROID_ORIGIN_AUTH_DATA, ANDROID_ORIGIN_CLIENT_DATA, ANDROID_ORIGIN_SIGNATURE)
        val release = PasskeyOrigin.androidApp(ANDROID_RELEASE_CERT_SHA256.hexToByteArray())
        val listedAlone = android.verifies(scheme = p256Listing(setOf(release)))
        val listedBesideAnother = android.verifies(scheme = p256Listing(setOf(PasskeyOrigin(OTHER_ANDROID_ORIGIN), release)))
        // Listing an app's origin keeps the web origin: the rpId's own page still signs.
        val webBesideIt = assertion(VALID_AUTH_DATA, VALID_CLIENT_DATA, VALID_SIGNATURE).verifies(scheme = p256Listing(setOf(release)))
        assertAll(
            { assertEquals(ANDROID_RELEASE_ORIGIN, release.value, "precondition: the origin Android writes for that certificate") },
            { assertTrue(listedAlone, "the release certificate's origin, listed") },
            { assertTrue(listedBesideAnother, "listed beside another app's") },
            { assertTrue(webBesideIt, "https://<rpId> with an app's origin listed") },
        )
    }

    @Test
    fun onlyAListedOriginVerifiesExactly() = runTest {
        val release = PasskeyOrigin(ANDROID_RELEASE_ORIGIN)
        val android = assertion(ANDROID_ORIGIN_AUTH_DATA, ANDROID_ORIGIN_CLIENT_DATA, ANDROID_ORIGIN_SIGNATURE)
        // Each the passkey's good signature, each refused with only the release certificate's origin listed.
        val refused = mapOf(
            "another app's certificate" to assertion(OTHER_ANDROID_ORIGIN_AUTH_DATA, OTHER_ANDROID_ORIGIN_CLIENT_DATA, OTHER_ANDROID_ORIGIN_SIGNATURE),
            "the listed origin with a character after it" to
                assertion(ANDROID_EXTENDED_ORIGIN_AUTH_DATA, ANDROID_EXTENDED_ORIGIN_CLIENT_DATA, ANDROID_EXTENDED_ORIGIN_SIGNATURE),
            "a web origin that is not the rpId's" to assertion(EVIL_ORIGIN_AUTH_DATA, EVIL_ORIGIN_CLIENT_DATA, EVIL_ORIGIN_SIGNATURE),
            "the listed app's assertion under another rpId" to
                assertion(ANDROID_ORIGIN_AUTH_DATA, ANDROID_ORIGIN_CLIENT_DATA, ANDROID_ORIGIN_SIGNATURE, rpId = "other.example"),
        )
        val signedByThePasskey = refused.mapValues { (_, it) -> it.isThePasskeysEs256Signature() }
        val verdicts = refused.mapValues { (_, it) -> it.verifies(scheme = p256Listing(setOf(release))) }
        val control = android.verifies(scheme = p256Listing(setOf(release)))
        val onlyAnotherListed = android.verifies(scheme = p256Listing(setOf(PasskeyOrigin(OTHER_ANDROID_ORIGIN))))
        assertAll(
            { assertTrue(control, "control: the listed origin") },
            {
                val extended = refused.getValue("the listed origin with a character after it").clientDataJson.decodeToString()
                assertTrue("\"origin\":\"${ANDROID_RELEASE_ORIGIN}A\"" in extended, "precondition: the listed origin is a prefix of this one")
            },
            *signedByThePasskey.map { (what, good) -> { assertTrue(good, "precondition: $what is a good signature") } }.toTypedArray(),
            *verdicts.map { (what, verdict) -> { assertFalse(verdict, what) } }.toTypedArray(),
            { assertFalse(onlyAnotherListed, "the release app's assertion with only another app listed") },
        )
    }

    @Test
    fun rpIdHashMustBeTheCommittedRpIds() = runTest {
        val valid = assertion(VALID_AUTH_DATA, VALID_CLIENT_DATA, VALID_SIGNATURE)
        // Signed under other.example's rpId hash with personas.example's origin, presented as personas.example's:
        // the origin passes, so only the rpId hash refuses it.
        val otherRp = assertion(OTHER_RP_AUTH_DATA, OTHER_RP_CLIENT_DATA, OTHER_RP_SIGNATURE)
        // An assertion made for other.example, origin and all, presented under that rpId: every check passes.
        val otherRpHonest =
            assertion(OTHER_RP_OWN_ORIGIN_AUTH_DATA, OTHER_RP_OWN_ORIGIN_CLIENT_DATA, OTHER_RP_OWN_ORIGIN_SIGNATURE, rpId = "other.example")
        // A personas.example assertion presented as other.example's: its rpId hash and its origin both refuse it.
        val relabelled = assertion(VALID_AUTH_DATA, VALID_CLIENT_DATA, VALID_SIGNATURE, rpId = "other.example")
        val verdicts = listOf(valid, otherRpHonest, otherRp, relabelled).map { it.verifies() }
        assertAll(
            { assertTrue(verdicts[0]) },
            { assertTrue(verdicts[1], "control: the other site's assertion under its own rpId") },
            { assertFalse(verdicts[2], "another site's assertion under the committed rpId") },
            { assertFalse(verdicts[3], "the committed site's assertion under another rpId") },
        )
    }

    @Test
    fun nonEs256IsRefused() = runTest {
        val refused = mapOf(
            "ES384, P-384 over SHA-384" to assertion(ES384_AUTH_DATA, ES384_CLIENT_DATA, ES384_SIGNATURE),
            "the passkey's key over SHA-512" to assertion(P256_SHA512_AUTH_DATA, P256_SHA512_CLIENT_DATA, P256_SHA512_SIGNATURE),
            "EdDSA" to assertion(EDDSA_AUTH_DATA, EDDSA_CLIENT_DATA, EDDSA_SIGNATURE),
            "an RS256-sized signature" to assertion(RS256_SHAPED_AUTH_DATA, RS256_SHAPED_CLIENT_DATA, RS256_SHAPED_SIGNATURE),
        )
        val verdicts = refused.mapValues { (_, signature) -> signature.verifies() }
        val control = validVerifies()
        assertAll(
            { assertTrue(control) },
            *verdicts.map { (what, verdict) -> { assertFalse(verdict, what) } }.toTypedArray(),
        )
    }

    @Test
    fun truncatedAuthenticatorDataIsRefused() = runTest {
        val full = VALID_AUTH_DATA.hexToByteArray()
        // Cut to 36 bytes and THEN signed: the signature is good, so only the length refuses it.
        val shortButSigned = assertion(SHORT_AUTH_DATA_AUTH_DATA, SHORT_AUTH_DATA_CLIENT_DATA, SHORT_AUTH_DATA_SIGNATURE)
        val cut = listOf(36, 33, 32, 1, 0).associateWith { size ->
            WebAuthnSignature(RP_ID, full.copyOf(size), VALID_CLIENT_DATA.hexToByteArray(), VALID_SIGNATURE.hexToByteArray()).verifies()
        }
        val control = validVerifies()
        val shortVerifies = shortButSigned.verifies()
        assertAll(
            { assertTrue(control) },
            { assertEquals(36, shortButSigned.authenticatorData.size) },
            { assertFalse(shortVerifies, "36 bytes, correctly signed") },
            *cut.map { (size, verdict) -> { assertFalse(verdict, "cut to $size bytes") } }.toTypedArray(),
        )
    }

    @Test
    fun malformedDerIsRefused() = runTest {
        // VALID_SIGNATURE is 30 45 | 02 20 r(32, top bit clear) | 02 21 00 s(32, top bit set).
        val der = VALID_SIGNATURE.hexToByteArray()
        val r = der.copyOfRange(4, 36)
        val s = der.copyOfRange(39, 71)
        check(der.size == 71 && der[3].toInt() == 0x20 && der[37].toInt() == 0x21 && s[0].toInt() and 0x80 != 0) {
            "precondition: the vector's shape changed"
        }

        fun seq(vararg parts: ByteArray): ByteArray {
            val body = parts.fold(ByteArray(0)) { acc, part -> acc + part }
            return byteArrayOf(0x30, body.size.toByte()) + body
        }
        fun int(bytes: ByteArray): ByteArray = byteArrayOf(0x02, bytes.size.toByte()) + bytes

        // Each would still read as the same r and s to a lenient decoder, so only strictness refuses it.
        val malformed = mapOf(
            "rebuilt the strict way (control)" to seq(int(r), int(byteArrayOf(0) + s)),
            "a trailing byte" to der + byteArrayOf(0),
            "a long-form sequence length" to byteArrayOf(0x30, 0x81.toByte(), 0x45) + der.copyOfRange(2, der.size),
            "r padded with a zero it does not need" to seq(int(byteArrayOf(0) + r), int(byteArrayOf(0) + s)),
            "s without the zero its top bit needs (negative)" to seq(int(r), int(s)),
            "r as zero" to seq(int(byteArrayOf(0)), int(byteArrayOf(0) + s)),
            "an empty r" to seq(int(ByteArray(0)), int(byteArrayOf(0) + s)),
            "cut one byte short" to der.copyOf(der.size - 1),
            "a sequence length one too long" to der.copyOf().also { it[1] = 0x46 },
            "a wrong outer tag" to der.copyOf().also { it[0] = 0x31 },
            "a wrong inner tag" to der.copyOf().also { it[2] = 0x03 },
            "the raw r ‖ s form" to r + s,
            "a third integer" to seq(int(r), int(byteArrayOf(0) + s), int(byteArrayOf(1))),
            "empty" to ByteArray(0),
            "just a sequence header" to byteArrayOf(0x30, 0x00),
        )
        val verdicts = malformed.mapValues { (_, signature) ->
            WebAuthnSignature(RP_ID, VALID_AUTH_DATA.hexToByteArray(), VALID_CLIENT_DATA.hexToByteArray(), signature).verifies()
        }
        assertAll(
            { assertContentEquals(der, malformed.getValue("rebuilt the strict way (control)"), "the rebuild is byte-for-byte") },
            { assertTrue(verdicts.getValue("rebuilt the strict way (control)"), "control") },
            *verdicts.filterKeys { "control" !in it }.map { (what, verdict) -> { assertFalse(verdict, what) } }.toTypedArray(),
        )
    }

    @Test
    fun malformedClientDataIsRefusedWithoutThrowing() = runTest {
        val challenge = WebAuthnSignature.challenge(layoutHash)
        // None of these is signed, so each would fail the signature anyway; what is checked is that
        // reading them never throws, and that the one well-formed control gets past every field check.
        val clientData = listOf(
            "not json",
            "[]",
            "\"webauthn.get\"",
            "{\"type\":\"webauthn.get\"}",
            "{\"type\":\"webauthn.get\",\"challenge\":12}",
            "{\"type\":[\"webauthn.get\"],\"challenge\":\"$challenge\"}",
            "{\"type\":\"webauthn.get\",\"challenge\":\"$challenge\"",
            "{".repeat(10_000),
        ).map { it.encodeToByteArray() } + listOf(byteArrayOf(0xC0.toByte(), 0x80.toByte()))
        val verdicts = clientData.map { bytes ->
            WebAuthnSignature(RP_ID, VALID_AUTH_DATA.hexToByteArray(), bytes, VALID_SIGNATURE.hexToByteArray()).verifies()
        }
        val control = validVerifies()
        assertAll(
            { assertTrue(control) },
            { assertEquals(List(clientData.size) { false }, verdicts) },
        )
    }

    @Test
    fun encodingFramesFourPartsAndDecodeIsStrict() {
        val value = STATEMENT_WEBAUTHN_VALUE.hexToByteArray()
        val decoded = assertNotNull(WebAuthnSignature.decodeOrNull(value))
        val truncations = (0 until value.size).map { WebAuthnSignature.decodeOrNull(value.copyOf(it)) }
        val emptyRpId = Layout.u16(0) + value.copyOfRange(Layout.U16_SIZE + RP_ID.length, value.size)
        val badUtf8RpId = value.copyOf().also { it[Layout.U16_SIZE] = 0xC0.toByte() }
        assertAll(
            { assertEquals(RP_ID, decoded.rpId) },
            // The Python framing reads back, and this module writes the same bytes.
            { assertContentEquals(value, decoded.encode()) },
            { assertContentEquals(value, decoded.toStatementSignature(passkey).value) },
            { assertEquals(SignatureKind.WebAuthn, decoded.toStatementSignature(passkey).kind) },
            { assertTrue(truncations.all { it == null }, "every truncation") },
            { assertNull(WebAuthnSignature.decodeOrNull(value + byteArrayOf(0)), "a trailing byte") },
            { assertNull(WebAuthnSignature.decodeOrNull(emptyRpId), "an empty rpId") },
            { assertNull(WebAuthnSignature.decodeOrNull(badUtf8RpId), "an rpId that is not UTF-8") },
        )
    }

    @Test
    fun constructorRefusesAnRpIdNoCommitmentCouldHold() {
        val parts = Triple(VALID_AUTH_DATA.hexToByteArray(), VALID_CLIENT_DATA.hexToByteArray(), VALID_SIGNATURE.hexToByteArray())
        fun build(rpId: String) = WebAuthnSignature(rpId, parts.first, parts.second, parts.third)
        assertAll(
            { assertEquals("a".repeat(CommittedKey.MAX_RP_ID_SIZE), build("a".repeat(CommittedKey.MAX_RP_ID_SIZE)).rpId) },
            { assertFailsWith<IllegalArgumentException> { build("") } },
            { assertFailsWith<IllegalArgumentException> { build("a".repeat(CommittedKey.MAX_RP_ID_SIZE + 1)) } },
            { assertFailsWith<IllegalArgumentException> { build("\uD800.example") } },
            {
                assertFailsWith<IllegalArgumentException> {
                    WebAuthnSignature(RP_ID, ByteArray(Layout.MAX_FIELD_SIZE), parts.second, parts.third)
                }
            },
        )
    }

    @Test
    fun statementSignatureOfWebAuthnKindHoldsADecodableAssertion() {
        val value = STATEMENT_WEBAUTHN_VALUE.hexToByteArray()
        val proposer = DidKey.ofCompressedPoint(STATEMENT_PROPOSER_POINT.hexToByteArray())
        val wire = STATEMENT_WIRE.hexToByteArray()
        val valueAt = wire.size - value.size
        // The same statement with the WebAuthn value's last byte dropped and its u16 length shortened to match.
        val garbled = wire.copyOf(wire.size - 1).also {
            val length = value.size - 1
            it[valueAt - 2] = (length ushr 8).toByte()
            it[valueAt - 1] = length.toByte()
        }
        assertAll(
            { assertContentEquals(value, wire.copyOfRange(valueAt, wire.size), "precondition: the value closes the wire") },
            { assertNotNull(PersonaStatement.decode(wire), "control") },
            { assertNull(PersonaStatement.decode(garbled), "a WebAuthn value that is not four framed parts") },
            { assertFailsWith<IllegalArgumentException> { StatementSignature(passkey, SignatureKind.WebAuthn, value.copyOf(value.size - 1)) } },
            { assertEquals(CommittedKey(passkey, SignatureKind.WebAuthn, RP_ID), StatementSignature(passkey, SignatureKind.WebAuthn, value).committedKey()) },
            { assertEquals(CommittedKey(proposer, SignatureKind.P256, ""), StatementSignature(proposer, SignatureKind.P256, PLACEHOLDER_SIGNATURE).committedKey()) },
        )
    }

    @Test
    fun webAuthnCoSignatureCountsAndRevealsItsCommitment() = runTest {
        val wire = STATEMENT_WIRE.hexToByteArray()
        val proposer = DidKey.ofCompressedPoint(STATEMENT_PROPOSER_POINT.hexToByteArray())
        val inception = assertIs<Inception>(PersonaStatement.decode(wire))
        val signers = inception.verifiedSigners(KeyScheme.P256)
        val passkeySignature = inception.signatures[1]
        val revealed = Commitment.of(passkeySignature.committedKey(), inception.salt)

        // The same assertion carried under another rpId: the passkey's co-signature drops alone, and
        // the key it would reveal is not one the persona committed to.
        val assertionParts = assertNotNull(WebAuthnSignature.decodeOrNull(passkeySignature.value))
        val relabelled = WebAuthnSignature("other.example", assertionParts.authenticatorData, assertionParts.clientDataJson, assertionParts.signature)
            .toStatementSignature(passkey)
        val relabelledCopy = assertNotNull(PersonaStatement.decode(PersonaStatementCodec.wire(inception.layout, listOf(inception.signatures[0], relabelled))))
        val relabelledSigners = relabelledCopy.verifiedSigners(KeyScheme.P256)

        assertAll(
            // The Python layout is the one this module reads, signs and re-encodes.
            { assertEquals(STATEMENT_LAYOUT_HASH, inception.hash.bytes.toHexString()) },
            { assertContentEquals(wire, inception.wire) },
            { assertEquals(proposer, inception.proposer) },
            { assertEquals(listOf(SignatureKind.P256, SignatureKind.WebAuthn), inception.signatures.map { it.kind }) },
            { assertEquals(setOf(proposer, passkey), signers) },
            { assertEquals(listOf(Commitment(STATEMENT_COMMITMENT.hexToByteArray())), inception.recoveryCommitments) },
            { assertTrue(revealed in inception.recoveryCommitments, "the signature names the committed passkey and rpId") },
            { assertEquals(setOf(proposer), relabelledSigners) },
            { assertFalse(Commitment.of(relabelled.committedKey(), inception.salt) in inception.recoveryCommitments) },
        )
    }

    @Test
    fun aRevealComesOnlyFromAnEntryThatVerified() = runTest {
        val inception = assertIs<Inception>(PersonaStatement.decode(STATEMENT_WIRE.hexToByteArray()))
        val proposer = DidKey.ofCompressedPoint(STATEMENT_PROPOSER_POINT.hexToByteArray())
        val salt = inception.salt
        // The passkey's good assertion over this layout under other.example, which the persona never committed to.
        val otherRp = StatementSignature(passkey, SignatureKind.WebAuthn, STATEMENT_OTHER_RP_VALUE.hexToByteArray())
        // An entry naming the committed rpId that does not verify here: an assertion over another layout.
        val unverified = assertion(VALID_AUTH_DATA, VALID_CLIENT_DATA, VALID_SIGNATURE).toStatementSignature(passkey)
        val otherRpVerifies = assertNotNull(WebAuthnSignature.decodeOrNull(otherRp.value)).verify(passkey, inception.hash, KeyScheme.P256)
        val honestKeys = inception.verifiedCommittedKeys(KeyScheme.P256)
        val copies = listOf(
            listOf(inception.signatures[0], otherRp, unverified),
            listOf(inception.signatures[0], unverified, otherRp),
        ).map { assertNotNull(PersonaStatement.decode(PersonaStatementCodec.wire(inception.layout, it))) }
        val signers = copies.map { it.verifiedSigners(KeyScheme.P256) }
        val keys = copies.map { it.verifiedCommittedKeys(KeyScheme.P256) }
        val expected = setOf(CommittedKey(proposer, SignatureKind.P256, ""), CommittedKey(passkey, SignatureKind.WebAuthn, "other.example"))
        assertAll(
            { assertTrue(otherRpVerifies, "precondition: the other.example assertion is good") },
            {
                assertTrue(
                    Commitment.of(unverified.committedKey(), salt) in inception.recoveryCommitments,
                    "precondition: the bad entry names the committed key",
                )
            },
            // The control: the honest copy reveals the committed passkey.
            {
                assertEquals(
                    setOf(CommittedKey(proposer, SignatureKind.P256, ""), CommittedKey(passkey, SignatureKind.WebAuthn, RP_ID)),
                    honestKeys,
                )
            },
            { assertTrue(honestKeys.any { Commitment.of(it, salt) in inception.recoveryCommitments }) },
            // The passkey did sign, so it is a verified signer, but only under the rpId that verified.
            *signers.map { { assertEquals(setOf(proposer, passkey), it) } }.toTypedArray(),
            *keys.map { { assertEquals(expected, it) } }.toTypedArray(),
            *keys.map { verified ->
                { assertTrue(verified.none { Commitment.of(it, salt) in inception.recoveryCommitments }, "nothing committed is revealed") }
            }.toTypedArray(),
        )
    }

    @Test
    fun proposerMustSignInTheKindItsLayoutFixes() = runTest {
        val inception = assertIs<Inception>(PersonaStatement.decode(STATEMENT_WIRE.hexToByteArray()))
        val proposer = DidKey.ofCompressedPoint(STATEMENT_PROPOSER_POINT.hexToByteArray())
        val (good, passkeyEntry) = inception.signatures
        // A good assertion by the proposer's own key over this layout: only its kind is wrong, since the
        // inception's dot fixes the first key's signature as P-256.
        val asWebAuthn = StatementSignature(proposer, SignatureKind.WebAuthn, STATEMENT_PROPOSER_WEBAUTHN_VALUE.hexToByteArray())
        val assertionVerifies =
            assertNotNull(WebAuthnSignature.decodeOrNull(asWebAuthn.value)).verify(proposer, inception.hash, KeyScheme.P256)
        val onlyWebAuthn = assertNotNull(PersonaStatement.decode(PersonaStatementCodec.wire(inception.layout, listOf(asWebAuthn, passkeyEntry))))
        val both = assertNotNull(PersonaStatement.decode(PersonaStatementCodec.wire(inception.layout, listOf(asWebAuthn, good, passkeyEntry))))
        val onlySigners = onlyWebAuthn.verifiedSigners(KeyScheme.P256)
        val onlyKeys = onlyWebAuthn.verifiedCommittedKeys(KeyScheme.P256)
        val bothSigners = both.verifiedSigners(KeyScheme.P256)
        val bothKeys = both.verifiedCommittedKeys(KeyScheme.P256)
        assertAll(
            { assertTrue(assertionVerifies, "precondition: the proposer's assertion is good as an assertion") },
            { assertEquals(emptySet(), onlySigners) },
            { assertEquals(emptySet(), onlyKeys) },
            // Beside its P-256 signature, the proposer's WebAuthn entry counts for nothing, not even as a co-signature.
            { assertEquals(setOf(proposer, passkey), bothSigners) },
            {
                assertEquals(
                    setOf(CommittedKey(proposer, SignatureKind.P256, ""), CommittedKey(passkey, SignatureKind.WebAuthn, RP_ID)),
                    bothKeys,
                )
            },
        )
    }

    @Test
    fun decodeRefusesAnOversizedValueWithoutThrowing() {
        fun framed(vararg parts: ByteArray) = parts.fold(ByteArray(0)) { acc, part -> acc + Layout.u16(part.size) + part }
        // Four well-framed parts whose total runs past what one signer-list value can carry.
        val oversized = framed("a".encodeToByteArray(), ByteArray(40_000), ByteArray(30_000), ByteArray(0))
        val atLimit = framed("a".encodeToByteArray(), ByteArray(40_000), ByteArray(Layout.MAX_FIELD_SIZE - 40_000 - 1 - 8), ByteArray(0))
        assertAll(
            { assertTrue(oversized.size > Layout.MAX_FIELD_SIZE, "precondition") },
            { assertEquals(Layout.MAX_FIELD_SIZE, atLimit.size, "precondition") },
            { assertNotNull(WebAuthnSignature.decodeOrNull(atLimit), "control: at the limit") },
            { assertNull(WebAuthnSignature.decodeOrNull(oversized)) },
        )
    }

    private fun assertion(authenticatorData: String, clientData: String, signature: String, rpId: String = RP_ID): WebAuthnSignature =
        WebAuthnSignature(rpId, authenticatorData.hexToByteArray(), clientData.hexToByteArray(), signature.hexToByteArray())

    /** Whether the signature alone is good: the passkey's ES256 over the assertion's bytes, with no field read. */
    private suspend fun WebAuthnSignature.isThePasskeysEs256Signature(): Boolean {
        val raw = derSignatureToRawOrNull(signature) ?: return false
        return KeyScheme.P256.verify(passkey, authenticatorData + Sha256.digest(clientDataJson), raw)
    }

    private suspend fun validVerifies(): Boolean = assertion(VALID_AUTH_DATA, VALID_CLIENT_DATA, VALID_SIGNATURE).verifies()

    private suspend fun WebAuthnSignature.verifies(hash: StatementHash = layoutHash, scheme: KeyScheme = KeyScheme.P256): Boolean =
        verify(passkey, hash, scheme)

    /** P-256 listing exactly [origins]: the only way a passkey origin beyond `https://<rpId>` reaches [WebAuthnSignature.verify]. */
    private fun p256Listing(origins: Set<PasskeyOrigin>): KeyScheme = KeyScheme.P256.listing(origins)
}
