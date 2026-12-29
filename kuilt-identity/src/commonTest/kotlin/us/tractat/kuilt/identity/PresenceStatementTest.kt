package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// not wire vectors: made up for a test, or broken on purpose

/**
 * The signed presence statement. Its golden vectors were made outside this repository's code: the
 * layouts from the documented bytes, and the signatures by a separate ECDSA implementation with
 * RFC 6979's own P-256 key, first checked against that RFC's published signature. Every refusal arm
 * carries a control that is accepted.
 */
class PresenceStatementTest {
    @Test
    fun layoutIsTheDocumentedBytes() = runTest {
        val rows = GOLDEN.map { vector ->
            val signer = FixedDeviceKey(VECTOR_KEY, vector.signature.hexToByteArray())
            val signed = PresenceStatement.sign(signer, SCOPE, vector.counter, vector.leaseMillis, vector.value.hexToByteArray())
            Triple(vector, signer.signed.single(), signed.wire)
        }
        assertAll(
            { assertEquals(listOf(150, 147), rows.map { it.third.size }, "136 bytes plus the scope and the value") },
            *rows.flatMap<_, () -> Unit> { (vector, handedToSigner, wire) ->
                listOf(
                    { assertEquals(vector.layout, handedToSigner.toHexString(), "${vector.name}: the signer was handed the layout itself") },
                    { assertEquals(vector.layout + vector.signature, wire.toHexString(), "${vector.name}: the wire") },
                )
            }.toTypedArray(),
        )
    }

    @Test
    fun goldenSignaturesVerifyOnEveryTarget() = runTest {
        val rows = GOLDEN.map { vector ->
            val wire = (vector.layout + vector.signature).hexToByteArray()
            val decoded = assertNotNull(PresenceStatement.decode(wire), "${vector.name} decodes")
            val flipped = assertNotNull(PresenceStatement.decode(wire.withLowBitFlipped(wire.size - 1)))
            GoldenRow(vector, decoded, decoded.isSignedByAuthor(KeyScheme.P256), flipped.isSignedByAuthor(KeyScheme.P256))
        }
        assertAll(
            *rows.flatMap<_, () -> Unit> { (vector, decoded, verdict, flipped) ->
                listOf(
                    { assertEquals(SCOPE, decoded.scope, vector.name) },
                    { assertEquals(VECTOR_KEY, decoded.author, vector.name) },
                    { assertEquals(vector.counter, decoded.counter, vector.name) },
                    { assertEquals(vector.leaseMillis, decoded.leaseMillis, vector.name) },
                    { assertEquals(vector.value, decoded.value.toHexString(), vector.name) },
                    { assertTrue(verdict, "${vector.name} verifies") },
                    { assertFalse(flipped, "${vector.name} with one signature bit flipped") },
                )
            }.toTypedArray(),
        )
    }

    /** The other half of the vectors: each platform's own signer, on the same key, over the same bytes. */
    @Test
    fun everyTargetSignsTheGoldenLayouts() = runTest {
        val key = (SoftwareDeviceKey.readBack(VECTOR_JWK.encodeToByteArray()) as StoredKey.Usable).key
        val rows = GOLDEN.map { vector ->
            val signed = PresenceStatement.sign(key, SCOPE, vector.counter, vector.leaseMillis, vector.value.hexToByteArray())
            Triple(vector, assertNotNull(Layout.split(signed.wire)).first, signed.isSignedByAuthor(KeyScheme.P256))
        }
        assertAll(
            { assertEquals(VECTOR_KEY, key.id, "precondition: the vectors' key") },
            *rows.flatMap<_, () -> Unit> { (vector, layout, verdict) ->
                listOf(
                    { assertEquals(vector.layout, layout.toHexString(), "${vector.name}: the bytes this target signs") },
                    { assertTrue(verdict, "${vector.name}: and its signature verifies") },
                )
            }.toTypedArray(),
        )
    }

    @Test
    fun signedDecodesAndVerifies() = runTest {
        val author = DeviceKey.generate()
        // The edges of every range, and a scope and value that need more than one byte per character.
        val inputs = listOf(
            Input("lobby/端末", 1, 15_000, "🂡".encodeToByteArray()),
            Input("", 0, 1, byteArrayOf()),
            Input(SCOPE, Long.MAX_VALUE, Int.MAX_VALUE, ByteArray(Layout.MAX_FIELD_SIZE) { it.toByte() }),
            Input(SCOPE, 7, 0, byteArrayOf()),
        )
        val rows = inputs.map { input ->
            val signed = PresenceStatement.sign(author, input.scope, input.counter, input.leaseMillis, input.value)
            val decoded = assertNotNull(PresenceStatement.decode(signed.wire))
            Triple(input, decoded, decoded.isSignedByAuthor(KeyScheme.P256))
        }
        assertAll(
            *rows.flatMap<_, () -> Unit> { (input, decoded, verdict) ->
                listOf(
                    { assertEquals(input.scope, decoded.scope) },
                    { assertEquals(author.id, decoded.author) },
                    { assertEquals(input.counter, decoded.counter) },
                    { assertEquals(input.leaseMillis, decoded.leaseMillis) },
                    { assertContentEquals(input.value, decoded.value) },
                    { assertTrue(verdict, "the round trip verifies") },
                )
            }.toTypedArray(),
        )
    }

    @Test
    fun everySignedFieldChangedInTurnFailsVerification() = runTest {
        val signed = signedHeartbeat(DeviceKey.generate())
        val (layout, signature) = assertNotNull(Layout.split(signed.wire))
        val fields = fieldsOf(signed)
        val rows = fields.mapIndexed { index, field ->
            val tampered = PresenceStatement.decode(encode(fields.withField(index, field.withLowBitFlipped(0))) + signature)
            Triple(index, tampered, tampered?.isSignedByAuthor(KeyScheme.P256))
        }
        val departure = PresenceStatement.decode(encode(fields.withField(LEASE, ByteArray(4)).withField(VALUE, byteArrayOf())) + signature)
        val departureVerdict = assertNotNull(departure, "rig: a heartbeat rewritten as a departure decodes").isSignedByAuthor(KeyScheme.P256)
        // The tag and the version cannot be changed and still decode, so ask the key itself.
        val otherTag = signed.author.verify(Layout.encode("kuilt/presencf", VERSION, fields), signature)
        val otherVersion = signed.author.verify(Layout.encode(TAG, 2, fields), signature)
        val control = signed.author.verify(layout, signature)
        assertAll(
            { assertEquals(5, fields.size, "precondition: five fields") },
            *rows.flatMap<_, () -> Unit> { (index, tampered, verdict) ->
                listOf(
                    { assertNotNull(tampered, "field $index changed still decodes") },
                    { assertEquals(false, verdict, "field $index changed fails verification") },
                )
            }.toTypedArray(),
            { assertFalse(departureVerdict, "a relay cannot turn a heartbeat into a departure") },
            { assertFalse(otherTag, "another tag") },
            { assertFalse(otherVersion, "another version") },
            { assertTrue(control, "the control: the bytes the author signed") },
        )
    }

    /** Not only the fields: the length prefixes too, one byte at a time across the whole wire. */
    @Test
    fun noByteOfTheWireCanChange() = runTest {
        val wire = signedHeartbeat(DeviceKey.generate()).wire
        val accepted = wire.indices.filter { index ->
            PresenceStatement.decode(wire.withLowBitFlipped(index))?.isSignedByAuthor(KeyScheme.P256) == true
        }
        val control = assertNotNull(PresenceStatement.decode(wire)).isSignedByAuthor(KeyScheme.P256)
        assertAll(
            { assertEquals(emptyList(), accepted, "bytes whose change went unnoticed") },
            { assertTrue(control, "the control: the wire untouched") },
        )
    }

    @Test
    fun truncatedAndTrailingBytesDecodeToNull() = runTest {
        val wire = signedHeartbeat(FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)).wire
        val (layout, signature) = assertNotNull(Layout.split(wire))
        val truncated = (0 until wire.size).filter { PresenceStatement.decode(wire.copyOf(it)) != null }
        assertAll(
            { assertEquals(emptyList(), truncated, "lengths a truncated wire decoded at") },
            { assertNull(PresenceStatement.decode(wire + 0), "a byte after the signature") },
            { assertNull(PresenceStatement.decode(layout + byteArrayOf(0) + signature), "a byte between the layout and the signature") },
            { assertNull(PresenceStatement.decode(encode(fieldsOf(PresenceStatement.decode(wire)!!) + ByteArray(0)) + signature), "a sixth field") },
            { assertNotNull(PresenceStatement.decode(wire), "the control: the whole wire") },
        )
    }

    @Test
    fun decodeRefusesMalformedFieldsWithoutThrowing() = runTest {
        val signed = signedHeartbeat(FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE))
        val fields = fieldsOf(signed)
        fun decodeWith(index: Int, field: ByteArray) = PresenceStatement.decode(encode(fields.withField(index, field)) + PLACEHOLDER_SIGNATURE)
        assertAll(
            { assertNull(decodeWith(SCOPE_FIELD, "c080".hexToByteArray()), "a scope that is not UTF-8") },
            { assertNull(decodeWith(AUTHOR, fields[AUTHOR].copyOf(34)), "a 34-byte author") },
            { assertNull(decodeWith(AUTHOR, fields[AUTHOR].copyOf(32)), "a 32-byte author") },
            { assertNull(decodeWith(AUTHOR, byteArrayOf(4) + fields[AUTHOR].drop(1)), "an author led by 0x04") },
            { assertNull(decodeWith(COUNTER, ByteArray(9)), "a 9-byte counter") },
            { assertNull(decodeWith(COUNTER, ByteArray(7)), "a 7-byte counter") },
            { assertNull(decodeWith(COUNTER, "8000000000000000".hexToByteArray()), "the lowest counter, negative") },
            { assertNull(decodeWith(COUNTER, "ffffffffffffffff".hexToByteArray()), "a counter of -1") },
            { assertNull(decodeWith(LEASE, byteArrayOf(0, 0, 0, 0, 1)), "a 5-byte lease") },
            { assertNull(decodeWith(LEASE, byteArrayOf(0, 0, 1)), "a 3-byte lease") },
            { assertNull(decodeWith(LEASE, "80000000".hexToByteArray()), "the lowest lease, negative") },
            { assertNull(decodeWith(LEASE, "ffffffff".hexToByteArray()), "a lease of -1") },
            { assertNotNull(decodeWith(COUNTER, "7fffffffffffffff".hexToByteArray()), "the control: the highest counter") },
            { assertNotNull(decodeWith(LEASE, "7fffffff".hexToByteArray()), "the control: the longest lease") },
        )
    }

    @Test
    fun aDepartureCarriesNoValue() = runTest {
        val signed = signedHeartbeat(FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE))
        val left = fieldsOf(signed).withField(LEASE, ByteArray(4))
        assertAll(
            { assertNull(PresenceStatement.decode(encode(left) + PLACEHOLDER_SIGNATURE), "a lease of 0 with a value") },
            {
                val departure = PresenceStatement.decode(encode(left.withField(VALUE, byteArrayOf())) + PLACEHOLDER_SIGNATURE)
                assertEquals(0, assertNotNull(departure, "the control: a lease of 0 with none").leaseMillis)
            },
        )
    }

    /** The limits hold in the type itself, and at signing before anything is signed. */
    @Test
    fun theLimitsAreRefusedAtConstructionAndBeforeSigning() = runTest {
        fun build(counter: Long, lease: Int, value: ByteArray) =
            PresenceStatement(SCOPE, GENERATOR_KEY, counter, lease, value, byteArrayOf())
        val bad = listOf(
            Input(SCOPE, -1, 1, byteArrayOf()) to "a negative counter",
            Input(SCOPE, 1, -1, byteArrayOf()) to "a negative lease",
            Input(SCOPE, 1, 0, byteArrayOf(1)) to "a lease of 0 with a value",
        )
        val signer = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)
        bad.forEach { (input, why) ->
            assertFailsWith<IllegalArgumentException>("$why, constructed") { build(input.counter, input.leaseMillis, input.value) }
            assertFailsWith<IllegalArgumentException>("$why, signed") {
                PresenceStatement.sign(signer, input.scope, input.counter, input.leaseMillis, input.value)
            }
        }
        assertFailsWith<IllegalArgumentException>("a value one byte too long for its length prefix") {
            PresenceStatement.sign(signer, SCOPE, 1, 1, ByteArray(Layout.MAX_FIELD_SIZE + 1))
        }
        assertFailsWith<IllegalArgumentException>("a scope one byte too long for its length prefix") {
            PresenceStatement.sign(signer, "s".repeat(Layout.MAX_FIELD_SIZE + 1), 1, 1, byteArrayOf())
        }
        assertFailsWith<IllegalArgumentException>("a scope holding an unpaired surrogate") {
            PresenceStatement.sign(signer, "s\uD800", 1, 1, byteArrayOf())
        }
        assertEquals(0, signer.signed.size, "nothing refused was ever signed")
        build(0, 0, byteArrayOf())
        PresenceStatement.sign(signer, SCOPE, 0, 0, byteArrayOf())
        assertEquals(1, signer.signed.size, "the control: the lowest legal values are signed")
    }

    /**
     * A real signature [author] made over the very same fields under each other kuilt tag, moved onto
     * a presence statement. Only the tag inside the signed bytes tells them apart.
     */
    @Test
    fun aSignatureFromAnotherStatementDoesNotVerifyHere() = runTest {
        val author = DeviceKey.generate()
        val fields = fieldsOf(signedHeartbeat(author))
        val otherTags = listOf("challenge", "admit-proof", "device-proof", "grant", "roster-entry", "welcome", "revocations", "persona")
        val verdicts = otherTags.associateWith { other ->
            val signature = author.sign(Layout.encode("kuilt/$other", VERSION, fields))
            assertNotNull(PresenceStatement.decode(encode(fields) + signature), "rig: $other's signature on a presence layout decodes")
                .isSignedByAuthor(KeyScheme.P256)
        }
        val control = assertNotNull(PresenceStatement.decode(encode(fields) + author.sign(encode(fields)))).isSignedByAuthor(KeyScheme.P256)
        val nonce = countingBytes(0x20, 16)
        val proof = AdmissionProof.signV2(author, null, "room", GENERATOR_KEY, null, "h", "j", null, nonce)
        val challenge = Challenge.signV3(author, null, "room", null, VersionRange(1, 1), VersionRange(1, 1), "h", "j", nonce, nonce)
        val proofSignature = assertNotNull(Layout.split(proof.wire)).second
        val lifted = assertNotNull(PresenceStatement.decode(encode(fields) + proofSignature)).isSignedByAuthor(KeyScheme.P256)
        val presence = signedHeartbeat(author)
        assertAll(
            { assertEquals(emptySet(), verdicts.filterValues { it }.keys, "tags whose signature passed as presence") },
            { assertTrue(control, "the control: the same fields under the presence tag") },
            { assertFalse(lifted, "a real admission proof's signature") },
            { assertNull(PresenceStatement.decode(proof.wire), "an admission proof is not a presence statement") },
            { assertNull(PresenceStatement.decode(challenge.wire), "nor is a challenge") },
            { assertNull(AdmissionProof.decode(presence.wire), "and presence is not an admission proof") },
            { assertNull(Challenge.decode(presence.wire), "nor a challenge") },
        )
    }

    @Test
    fun anImpostorsStatementDoesNotVerify() = runTest {
        val author = DeviceKey.generate()
        val impostor = signedHeartbeat(Impostor(claimed = author.id, actual = DeviceKey.generate()))
        // Decoding checks an author's syntax only, so a key whose x has no point on the curve gets this far.
        val offCurve = assertNotNull(PresenceStatement.decode(encode(fieldsOf(impostor).withField(AUTHOR, OFF_CURVE.hexToByteArray())) + PLACEHOLDER_SIGNATURE))
        val verdicts = listOf(impostor, offCurve, signedHeartbeat(author)).map { it.isSignedByAuthor(KeyScheme.P256) }
        assertEquals(listOf(false, false, true), verdicts, "an impostor, a key off the curve, and the control: the author")
    }

    @Test
    fun theCallersSchemeIsTheOneThatChecks() = runTest {
        val statement = signedHeartbeat(FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE))
        val asked = mutableListOf<Triple<DidKey, String, String>>()
        val scheme = object : KeyScheme by KeyScheme.P256 {
            override suspend fun verify(key: DidKey, message: ByteArray, signature: ByteArray): Boolean {
                asked += Triple(key, message.toHexString(), signature.toHexString())
                return true
            }
        }
        val verdict = statement.isSignedByAuthor(scheme)
        val real = statement.isSignedByAuthor(KeyScheme.P256)
        val (layout, signature) = assertNotNull(Layout.split(statement.wire))
        assertAll(
            { assertTrue(verdict, "the scheme's own answer") },
            { assertFalse(real, "the control: ECDSA refuses the placeholder") },
            { assertEquals(listOf(Triple(GENERATOR_KEY, layout.toHexString(), signature.toHexString())), asked.toList()) },
        )
    }

    @Test
    fun theArraysItHandsOutAreCopies() = runTest {
        val value = byteArrayOf(1, 2, 3)
        val statement = PresenceStatement.sign(FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE), SCOPE, 1, 1, value)
        val wire = statement.wire
        val decoded = assertNotNull(PresenceStatement.decode(wire))
        value[0] = 0x7f
        wire.fill(0x7f)
        decoded.value.fill(0x7f)
        decoded.wire.fill(0x7f)
        assertAll(
            { assertContentEquals(byteArrayOf(1, 2, 3), statement.value, "the caller's array") },
            { assertContentEquals(byteArrayOf(1, 2, 3), decoded.value, "a value handed out") },
            { assertContentEquals(statement.wire, decoded.wire, "a wire handed in, and one handed out") },
        )
    }

    private suspend fun signedHeartbeat(author: DeviceKey): PresenceStatement =
        PresenceStatement.sign(author, SCOPE, 0x0102030405060708, 15_000, "c0ffee".hexToByteArray())

    private fun fieldsOf(statement: PresenceStatement): List<ByteArray> =
        assertNotNull(Layout.decode(assertNotNull(Layout.split(statement.wire)).first, TAG, VERSION, 5))

    private fun encode(fields: List<ByteArray>): ByteArray = Layout.encode(TAG, VERSION, fields)

    private class Input(val scope: String, val counter: Long, val leaseMillis: Int, val value: ByteArray)

    private class Golden(
        val name: String,
        val counter: Long,
        val leaseMillis: Int,
        val value: String,
        val layout: String,
        val signature: String,
    )

    private data class GoldenRow(val vector: Golden, val decoded: PresenceStatement, val verdict: Boolean, val flipped: Boolean)

    private companion object {
        const val TAG = "kuilt/presence"
        const val VERSION = 1
        const val SCOPE = "chess/lobby"
        const val SCOPE_FIELD = 0
        const val AUTHOR = 1
        const val COUNTER = 2
        const val LEASE = 3
        const val VALUE = 4

        // wire vectors: presence statement
        /** RFC 6979 A.2.5's P-256 key: a published test key, so its private half is no secret. */
        const val VECTOR_POINT = "0360fed4ba255a9d31c961eb74c6356d68c049b8923b61fa6ce669622e60f29fb6"
        const val VECTOR_JWK = """{"kty":"EC","crv":"P-256",""" +
            """"x":"YP7UuiVanTHJYet0xjVtaMBJuJI7Yfps5mliLmDyn7Y",""" +
            """"y":"eQP-EAi4vJmkGunpVii8ZPLxsgwtfp9Rd6PClNRGIpk",""" +
            """"d":"ya-p2EW6dRZrXCFXZ7HWk05Qw9s26JsSe4piKxIPZyE"}"""
        /** x = 1, which no point on P-256 has. */
        const val OFF_CURVE = "020000000000000000000000000000000000000000000000000000000000000001"

        val VECTOR_KEY = DidKey.ofCompressedPoint(VECTOR_POINT.hexToByteArray())

        /** Every byte before the counter, the same in both vectors. */
        const val VECTOR_HEAD =
            "000e" + "6b75696c742f70726573656e6365" + // tag "kuilt/presence"
                "01" + // version
                "000b" + "63686573732f6c6f626279" + // scope "chess/lobby"
                "0021" + VECTOR_POINT // author

        val GOLDEN = listOf(
            Golden(
                name = "a heartbeat",
                counter = 0x0102030405060708,
                leaseMillis = 15_000,
                value = "c0ffee",
                layout = VECTOR_HEAD +
                    "0008" + "0102030405060708" + // counter
                    "0004" + "00003a98" + // lease: 15 000 ms
                    "0003" + "c0ffee", // value
                signature = "f0ca6e61d30bc23a83bbeac86cd04a07a640ea2ed3f3398f51e1d0304aac7d21" +
                    "88ecca20bad72c82f159184c04a64a1e27f1f1123001bf53da8909e724fd55d8",
            ),
            Golden(
                name = "a departure",
                counter = 0x0102030405060709,
                leaseMillis = 0,
                value = "",
                layout = VECTOR_HEAD +
                    "0008" + "0102030405060709" + // counter
                    "0004" + "00000000" + // lease: 0, so the author has left
                    "0000", // no value
                signature = "bec3939e927086788665bfbe1e6dd2780a3cc6085587b7319ad9eda30821a52d" +
                    "873fb131d26752eb83ad5cfe3f9d8e148bb997470bd4cddea054a07c5ab6a9f1",
            ),
        )
        // not wire vectors: made up for a test, or broken on purpose
    }
}
