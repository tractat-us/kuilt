package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The joiner's signed Admission proof. Its golden vector is written out by hand, field by field, and
 * never derived from the encoder. Every refusal arm carries a control that is accepted, so each one
 * shows the check can fail rather than only that it passed.
 */
class AdmissionProofTest {
    @Test
    fun layoutIsTheDocumentedBytes() = runTest {
        val joiner = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)
        val proof = sign(joiner)
        val expected = (
            "0011" + "6b75696c742f61646d69742d70726f6f66" + // tag "kuilt/admit-proof"
                "01" + // version
                "0004" + "726f6f6d" + // room id "room"
                "0021" + GENERATOR_COMPRESSED_HEX + // host key: its 33-byte compressed point
                "0001" + "68" + // host peer id "h"
                "0001" + "6a" + // joiner peer id "j"
                "0003" + "646576" + // device id "dev"
                "0010" + "202122232425262728292a2b2c2d2e2f" + // host nonce
                "0000" // channel binding: reserved, empty
            ).hexToByteArray()
        val split = assertNotNull(Layout.split(proof.wire), "the wire splits")
        // The negative control: the reserved field's length byte changed, and the vector no longer decodes.
        val mutated = (expected + PLACEHOLDER_SIGNATURE).withLowBitFlipped(expected.size - 1)
        assertAll(
            { assertEquals(expected.toHexString(), split.first.toHexString(), "layout bytes") },
            { assertContentEquals(PLACEHOLDER_SIGNATURE, split.second, "the signature follows the layout") },
            { assertEquals(expected.toHexString(), joiner.signed.single().toHexString(), "the signer was handed the layout itself") },
            {
                val decoded = assertNotNull(AdmissionProof.decode(expected + PLACEHOLDER_SIGNATURE), "the vector decodes")
                assertEquals(proof, decoded, "and decodes to the statement that was signed")
            },
            { assertNull(AdmissionProof.decode(mutated), "the mutated vector does not decode") },
        )
    }

    @Test
    fun anAbsentDeviceIdIsTheEmptyField() = runTest {
        val proof = sign(FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE), deviceId = null)
        val fields = assertNotNull(Layout.decode(assertNotNull(Layout.split(proof.wire)).first, TAG, 1, FIELD_COUNT))
        assertAll(
            { assertEquals(0, fields[DEVICE_ID_FIELD].size, "no device id is zero bytes") },
            { assertEquals("", proof.deviceId) },
            { assertEquals("", assertNotNull(AdmissionProof.decode(proof.wire)).deviceId) },
        )
    }

    @Test
    fun signedDecodesAndVerifies() = runTest {
        val joiner = DeviceKey.generate()
        val proof = sign(joiner)
        val decoded = assertNotNull(AdmissionProof.decode(proof.wire))
        val flipped = assertNotNull(AdmissionProof.decode(proof.wire.withLowBitFlipped(proof.wire.size - 1)))
        val verdicts = listOf(proof.isSignedBy(joiner.id), decoded.isSignedBy(joiner.id), flipped.isSignedBy(joiner.id))
        assertAll(
            { assertEquals(ROOM, decoded.roomId) },
            { assertEquals(GENERATOR_KEY, decoded.hostKey) },
            { assertEquals(HOST_PEER, decoded.hostPeerId) },
            { assertEquals(JOINER_PEER, decoded.joinerPeerId) },
            { assertEquals(DEVICE, decoded.deviceId) },
            { assertContentEquals(HOST_NONCE, decoded.hostNonce) },
            { assertContentEquals(proof.wire, decoded.wire) },
            { assertTrue(verdicts[0], "the signed statement verifies") },
            { assertTrue(verdicts[1], "and so does its decoded copy") },
            // The negative control: one signature bit flipped, and the same check refuses it.
            { assertFalse(verdicts[2], "a flipped signature bit") },
        )
    }

    @Test
    fun tamperedFieldFailsVerification() = runTest {
        val joiner = DeviceKey.generate()
        val proof = sign(joiner)
        val (layout, signature) = assertNotNull(Layout.split(proof.wire))
        val fields = assertNotNull(Layout.decode(layout, TAG, 1, FIELD_COUNT))
        // Every field but the reserved channel binding, which is empty and has no byte to flip;
        // nonEmptyChannelBindingDoesNotDecode covers it.
        val tamperable = fields.indices.filter { it != CHANNEL_BINDING_FIELD }
        val rows = tamperable.map { index ->
            val tampered = Layout.encode(TAG, 1, fields.withField(index, fields[index].withLowBitFlipped(0))) + signature
            val decoded = AdmissionProof.decode(tampered)
            Triple(index, decoded, decoded?.isSignedBy(joiner.id))
        }
        assertAll(
            { assertEquals(7, fields.size, "precondition: seven fields") },
            { assertEquals(6, tamperable.size, "precondition: six of them carry bytes") },
            { assertTrue(tamperable.all { fields[it].isNotEmpty() }, "precondition: every tamperable field has a byte to flip") },
            *rows.flatMap<_, () -> Unit> { (index, decoded, verdict) ->
                listOf(
                    // Every flip here still decodes, so the signature check is what refuses it: the rig reached it.
                    { assertNotNull(decoded, "field $index tampered still decodes") },
                    { assertEquals(false, verdict, "field $index tampered fails verification") },
                )
            }.toTypedArray(),
        )
    }

    @Test
    fun wrongSignerFails() = runTest {
        val joiner = DeviceKey.generate()
        val other = DeviceKey.generate()
        val proof = sign(joiner)
        val underOther = proof.isSignedBy(other.id)
        val underHost = proof.isSignedBy(GENERATOR_KEY)
        val underSigner = proof.isSignedBy(joiner.id)
        assertAll(
            { assertFalse(underOther, "checked under another key") },
            { assertFalse(underHost, "checked under the host's key it names") },
            { assertTrue(underSigner, "the control: checked under the signer's key") },
        )
    }

    @Test
    fun decodeRejectsTheOtherStatementsTag() = runTest {
        val proof = sign(DeviceKey.generate())
        val challenge = Challenge.sign(DeviceKey.generate(), ROOM, HOST_PEER, JOINER_PEER, countingBytes(0x10, 16), HOST_NONCE)
        val (layout, signature) = assertNotNull(Layout.split(proof.wire))
        val fields = assertNotNull(Layout.decode(layout, TAG, 1, FIELD_COUNT))
        assertAll(
            { assertNull(AdmissionProof.decode(challenge.wire), "a challenge's wire is not a proof") },
            // Only the tag differs: the proof's own fields under the challenge's tag.
            { assertNull(AdmissionProof.decode(Layout.encode("kuilt/challenge", 1, fields) + signature), "the challenge's tag") },
            { assertNull(AdmissionProof.decode(Layout.encode(TAG, 2, fields) + signature), "version 2 with version 1's seven fields") },
            { assertNull(AdmissionProof.decode(Layout.encode(TAG, 3, fields) + signature), "a version neither reads") },
            // The control: the same fields re-encoded under the proof's tag decode.
            { assertNotNull(AdmissionProof.decode(Layout.encode(TAG, 1, fields) + signature), "the control decodes") },
        )
    }

    @Test
    fun nonEmptyChannelBindingDoesNotDecode() = runTest {
        val proof = sign(DeviceKey.generate())
        val (layout, signature) = assertNotNull(Layout.split(proof.wire))
        val fields = assertNotNull(Layout.decode(layout, TAG, 1, FIELD_COUNT))
        fun decodeWithBinding(binding: ByteArray) =
            AdmissionProof.decode(Layout.encode(TAG, 1, fields.withField(CHANNEL_BINDING_FIELD, binding)) + signature)
        assertAll(
            { assertEquals(0, fields[CHANNEL_BINDING_FIELD].size, "precondition: the signer wrote it empty") },
            { assertNull(decodeWithBinding(byteArrayOf(0)), "one byte of channel binding") },
            { assertNull(decodeWithBinding(ByteArray(32)), "a 32-byte exporter value") },
            { assertNotNull(decodeWithBinding(byteArrayOf()), "the control: empty decodes") },
        )
    }

    @Test
    fun nonceOfFifteenBytesIsRefusedAtConstruction() = runTest {
        val joiner = DeviceKey.generate()
        // assertFailsWith is inline, so a suspending sign runs inside it; assertAll's arms cannot suspend.
        assertFailsWith<IllegalArgumentException>("15-byte host nonce") { sign(joiner, hostNonce = ByteArray(15)) }
        assertFailsWith<IllegalArgumentException>("17-byte host nonce") { sign(joiner, hostNonce = ByteArray(17)) }
        assertFailsWith<IllegalArgumentException>("15-byte host nonce at construction") {
            AdmissionProof(ROOM, GENERATOR_KEY, HOST_PEER, JOINER_PEER, DEVICE, ByteArray(15), 1, null, null, ByteArray(0))
        }
        assertFailsWith<IllegalArgumentException>("15-byte host nonce at version 2") {
            AdmissionProof.signV2(joiner, JOINER_PERSONA, ROOM, GENERATOR_KEY, HOST_PERSONA, HOST_PEER, JOINER_PEER, DEVICE, ByteArray(15))
        }
        assertTrue(sign(joiner, hostNonce = ByteArray(16)).isSignedBy(joiner.id), "the control: 16 bytes")
    }

    @Test
    fun decodeRefusesMalformedFieldsWithoutThrowing() = runTest {
        val proof = sign(FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE))
        val (layout, signature) = assertNotNull(Layout.split(proof.wire))
        val fields = assertNotNull(Layout.decode(layout, TAG, 1, FIELD_COUNT))
        fun decodeWith(index: Int, field: ByteArray) = AdmissionProof.decode(Layout.encode(TAG, 1, fields.withField(index, field)) + signature)
        assertAll(
            { assertNull(decodeWith(HOST_NONCE_FIELD, ByteArray(15)), "a 15-byte host nonce") },
            { assertNull(decodeWith(HOST_KEY_FIELD, fields[HOST_KEY_FIELD].copyOf(34)), "a 34-byte host key") },
            { assertNull(decodeWith(HOST_KEY_FIELD, byteArrayOf()), "an empty host key") },
            { assertNull(decodeWith(DEVICE_ID_FIELD, byteArrayOf(0xc3.toByte())), "a device id that is not UTF-8") },
            { assertNull(AdmissionProof.decode(byteArrayOf()), "no bytes") },
            { assertNull(decodeWith(DEVICE_ID_FIELD, "c080".hexToByteArray()), "an overlong NUL, C0 80") },
            { assertNull(decodeWith(ROOM_FIELD, "eda080".hexToByteArray()), "an encoded surrogate, ED A0 80") },
            { assertNotNull(decodeWith(DEVICE_ID_FIELD, fields[DEVICE_ID_FIELD]), "the control: the unaltered fields") },
        )
    }

    @Test
    fun anUnpairedSurrogateIsRefusedAtSigning() = runTest {
        val joiner = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)
        // A UTF-8 encoder that is not strict writes a replacement here instead (`?` on the JVM,
        // EF BF BD on wasmJs), so the proof would sign a value other than the one it was given.
        assertFailsWith<IllegalArgumentException>("a device id ending in a high surrogate") {
            sign(joiner, deviceId = "d\uD800")
        }
        assertFailsWith<IllegalArgumentException>("a room id starting with a low surrogate") {
            AdmissionProof.sign(joiner, "\uDC00r", GENERATOR_KEY, HOST_PEER, JOINER_PEER, DEVICE, HOST_NONCE)
        }
        // The control: a device id with characters of three and four UTF-8 bytes signs, and round-trips.
        val device = "端末\uD83D\uDCF1"
        val proof = sign(joiner, deviceId = device)
        val fields = assertNotNull(Layout.decode(assertNotNull(Layout.split(proof.wire)).first, TAG, 1, FIELD_COUNT))
        assertAll(
            // 端 E7 AB AF, 末 E6 9C AB, U+1F4F1 F0 9F 93 B1: written by hand, not by the encoder.
            { assertEquals("e7abafe69cabf09f93b1", fields[DEVICE_ID_FIELD].toHexString(), "the device id's UTF-8") },
            { assertEquals(device, proof.deviceId, "the signed proof carries the value it was given") },
            { assertEquals(device, AdmissionProof.decode(proof.wire)?.deviceId, "and so does its decoded copy") },
        )
    }

    @Test
    fun aStatementIsItsWireBytes() = runTest {
        val joiner = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)
        val one = sign(joiner)
        one.wire[0] = 0x7f
        one.hostNonce[0] = 0x7f
        val same = sign(joiner)
        val different = sign(joiner, deviceId = "other")
        assertAll(
            { assertEquals(one, same, "equal by wire bytes") },
            { assertEquals(one.hashCode(), same.hashCode()) },
            { assertNotEquals(one, different) },
            { assertEquals(0x00, one.wire[0].toInt(), "the wire is a copy: writing to it changes nothing") },
            { assertEquals(0x20, one.hostNonce[0].toInt(), "and so is the nonce") },
        )
    }

    // ── Version 2 (#3945): both personas, inside the signed bytes ──

    @Test
    fun v2LayoutIsTheDocumentedBytesWithPersonas() = runTest {
        val joiner = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)
        val proof = signV2(joiner, JOINER_PERSONA, HOST_PERSONA)
        val expected = (
            "0011" + "6b75696c742f61646d69742d70726f6f66" + // tag "kuilt/admit-proof"
                "02" + // version
                "0004" + "726f6f6d" + // room id "room"
                "0021" + GENERATOR_COMPRESSED_HEX + // host key: its 33-byte compressed point
                "0001" + "68" + // host peer id "h"
                "0001" + "6a" + // joiner peer id "j"
                "0003" + "646576" + // device id "dev"
                "0010" + "202122232425262728292a2b2c2d2e2f" + // host nonce
                "0000" + // channel binding: reserved, empty
                "0020" + "606162636465666768696a6b6c6d6e6f707172737475767778797a7b7c7d7e7f" + // joiner persona: its hash
                "0020" + "404142434445464748494a4b4c4d4e4f505152535455565758595a5b5c5d5e5f" // host persona: its hash
            ).hexToByteArray()
        val split = assertNotNull(Layout.split(proof.wire), "the wire splits")
        val decoded = assertNotNull(AdmissionProof.decode(expected + PLACEHOLDER_SIGNATURE), "the vector decodes")
        assertAll(
            { assertEquals(expected.toHexString(), split.first.toHexString(), "layout bytes") },
            { assertEquals(expected.toHexString(), joiner.signed.single().toHexString(), "the signer was handed the layout itself") },
            { assertEquals(proof, decoded, "and decodes to the statement that was signed") },
            { assertEquals(2, decoded.version) },
            { assertEquals(JOINER_PERSONA, decoded.joinerPersona) },
            { assertEquals(HOST_PERSONA, decoded.hostPersona) },
            // The negative control: the host persona one byte short, and the vector no longer decodes.
            { assertNull(AdmissionProof.decode(expected.copyOf(expected.size - 1) + PLACEHOLDER_SIGNATURE), "mutated") },
        )
    }

    @Test
    fun v2LayoutIsTheDocumentedBytesWithoutPersonas() = runTest {
        val joiner = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)
        val proof = signV2(joiner, joinerPersona = null, hostPersona = null)
        val expected = (
            "0011" + "6b75696c742f61646d69742d70726f6f66" + "02" +
                "0004" + "726f6f6d" + "0021" + GENERATOR_COMPRESSED_HEX + "0001" + "68" + "0001" + "6a" +
                "0003" + "646576" + "0010" + "202122232425262728292a2b2c2d2e2f" +
                "0000" + // channel binding
                "0000" + // no joiner persona: it joins as its device
                "0000" // no host persona: the host acts as its device
            ).hexToByteArray()
        val decoded = assertNotNull(AdmissionProof.decode(expected + PLACEHOLDER_SIGNATURE))
        assertAll(
            { assertEquals(expected.toHexString(), joiner.signed.single().toHexString(), "layout bytes") },
            { assertEquals(proof, decoded) },
            { assertEquals(2, decoded.version, "still version 2") },
            { assertNull(decoded.joinerPersona) },
            { assertNull(decoded.hostPersona) },
        )
    }

    /** The joiner's persona is signed, so the proof cannot be relabelled as another persona listing its key. */
    @Test
    fun personaIdIsInsideTheSignedBytes() = runTest {
        val joiner = DeviceKey.generate()
        val (swapped, stripped, untouched) = relabelled(signV2(joiner, JOINER_PERSONA, HOST_PERSONA), JOINER_PERSONA_FIELD)
        val verdicts = listOf(swapped.isSignedBy(joiner.id), stripped.isSignedBy(joiner.id), untouched.isSignedBy(joiner.id))
        assertAll(
            { assertEquals(OTHER_PERSONA, swapped.joinerPersona, "rig: the swapped copy names the other persona") },
            { assertNull(stripped.joinerPersona, "rig: the stripped copy names none") },
            { assertFalse(verdicts[0], "another joiner persona under the joiner's signature") },
            { assertFalse(verdicts[1], "the joiner persona stripped") },
            { assertTrue(verdicts[2], "the control: the persona the joiner signed") },
        )
    }

    /**
     * #3990's F1, the format half: the host persona the joiner was shown is signed into the proof, so
     * a host acting as another persona can tell (its refusal is the session's, `checkProof`).
     */
    @Test
    fun hostPersonaIsInsideTheSignedProof() = runTest {
        val joiner = DeviceKey.generate()
        val (swapped, stripped, untouched) = relabelled(signV2(joiner, JOINER_PERSONA, HOST_PERSONA), HOST_PERSONA_FIELD)
        val verdicts = listOf(swapped.isSignedBy(joiner.id), stripped.isSignedBy(joiner.id), untouched.isSignedBy(joiner.id))
        assertAll(
            { assertEquals(OTHER_PERSONA, swapped.hostPersona, "rig: the swapped copy names the other persona") },
            { assertNull(stripped.hostPersona, "rig: the stripped copy names none") },
            { assertFalse(verdicts[0], "another host persona under the joiner's signature") },
            { assertFalse(verdicts[1], "the host persona stripped") },
            { assertTrue(verdicts[2], "the control: the host persona the joiner signed") },
        )
    }

    @Test
    fun v2TamperedFieldFailsVerification() = runTest {
        val joiner = DeviceKey.generate()
        val proof = signV2(joiner, JOINER_PERSONA, HOST_PERSONA)
        val (_, signature) = assertNotNull(Layout.split(proof.wire))
        val fields = v2Fields(proof)
        val tamperable = fields.indices.filter { it != CHANNEL_BINDING_FIELD }
        val rows = tamperable.map { index ->
            val tampered = Layout.encode(TAG, 2, fields.withField(index, fields[index].withLowBitFlipped(0))) + signature
            val decoded = AdmissionProof.decode(tampered)
            Triple(index, decoded, decoded?.isSignedBy(joiner.id))
        }
        assertAll(
            { assertEquals(9, fields.size, "precondition: nine fields") },
            { assertEquals(8, tamperable.size, "precondition: eight of them carry bytes") },
            { assertTrue(tamperable.all { fields[it].isNotEmpty() }, "precondition: every tamperable field has a byte to flip") },
            *rows.flatMap<_, () -> Unit> { (index, decoded, verdict) ->
                listOf(
                    { assertNotNull(decoded, "field $index tampered still decodes") },
                    { assertEquals(false, verdict, "field $index tampered fails verification") },
                )
            }.toTypedArray(),
        )
    }

    @Test
    fun v2DecodeRefusesMalformedFieldsWithoutThrowing() = runTest {
        val proof = signV2(FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE), JOINER_PERSONA, HOST_PERSONA)
        val (_, signature) = assertNotNull(Layout.split(proof.wire))
        val fields = v2Fields(proof)
        fun decodeWith(index: Int, field: ByteArray) = AdmissionProof.decode(Layout.encode(TAG, 2, fields.withField(index, field)) + signature)
        assertAll(
            { assertNull(decodeWith(JOINER_PERSONA_FIELD, fields[JOINER_PERSONA_FIELD].copyOf(31)), "a 31-byte joiner persona") },
            { assertNull(decodeWith(HOST_PERSONA_FIELD, fields[HOST_PERSONA_FIELD].copyOf(33)), "a 33-byte host persona") },
            { assertNull(decodeWith(CHANNEL_BINDING_FIELD, byteArrayOf(0)), "a channel binding at version 2 too") },
            { assertNull(decodeWith(HOST_NONCE_FIELD, ByteArray(15)), "a 15-byte host nonce at version 2 too") },
            { assertNull(AdmissionProof.decode(Layout.encode(TAG, 1, fields) + signature), "version 2's nine fields under version 1") },
            { assertNull(AdmissionProof.decode(Layout.encode(TAG, 2, fields.dropLast(1)) + signature), "eight fields at version 2") },
            { assertNotNull(decodeWith(HOST_PERSONA_FIELD, fields[HOST_PERSONA_FIELD]), "the control: the unaltered fields") },
            { assertNull(decodeWith(HOST_PERSONA_FIELD, byteArrayOf())?.hostPersona, "the control: an empty persona is none") },
        )
    }

    /** Version 1 is still read, and [AdmissionProof.sign] still writes it, for a device acting as itself (Decided 30). */
    @Test
    fun v1StillDecodes() = runTest {
        // Version 1's vector from layoutIsTheDocumentedBytes, written out again rather than encoded.
        val v1 = (
            "0011" + "6b75696c742f61646d69742d70726f6f66" + "01" +
                "0004" + "726f6f6d" + "0021" + GENERATOR_COMPRESSED_HEX + "0001" + "68" + "0001" + "6a" +
                "0003" + "646576" + "0010" + "202122232425262728292a2b2c2d2e2f" + "0000"
            ).hexToByteArray() + PLACEHOLDER_SIGNATURE
        val decoded = assertNotNull(AdmissionProof.decode(v1), "a version-1 proof decodes")
        val joiner = DeviceKey.generate()
        val signed = sign(joiner)
        val verdict = assertNotNull(AdmissionProof.decode(signed.wire)).isSignedBy(joiner.id)
        assertAll(
            { assertEquals(1, decoded.version) },
            { assertNull(decoded.joinerPersona, "version 1 names no joiner persona") },
            { assertNull(decoded.hostPersona, "nor a host persona") },
            { assertEquals(DEVICE, decoded.deviceId) },
            { assertEquals(1, signed.version, "sign still writes version 1") },
            { assertTrue(verdict, "and a version-1 proof still verifies") },
        )
    }

    @Test
    fun aVersion1ProofCannotCarryPersonas() = runTest {
        assertFailsWith<IllegalArgumentException>("a version-1 proof naming a joiner persona") {
            AdmissionProof(ROOM, GENERATOR_KEY, HOST_PEER, JOINER_PEER, DEVICE, HOST_NONCE, 1, JOINER_PERSONA, null, ByteArray(0))
        }
        assertFailsWith<IllegalArgumentException>("a version-1 proof naming a host persona") {
            AdmissionProof(ROOM, GENERATOR_KEY, HOST_PEER, JOINER_PEER, DEVICE, HOST_NONCE, 1, null, HOST_PERSONA, ByteArray(0))
        }
        assertFailsWith<IllegalArgumentException>("version 3") {
            AdmissionProof(ROOM, GENERATOR_KEY, HOST_PEER, JOINER_PEER, DEVICE, HOST_NONCE, 3, null, null, ByteArray(0))
        }
        val control = AdmissionProof(ROOM, GENERATOR_KEY, HOST_PEER, JOINER_PEER, DEVICE, HOST_NONCE, 2, JOINER_PERSONA, HOST_PERSONA, ByteArray(0))
        assertEquals(HOST_PERSONA, control.hostPersona, "the control: version 2 may carry both")
    }

    @Test
    fun aVersion2ChallengeIsNotAVersion2Proof() = runTest {
        val challenge = Challenge.signV2(DeviceKey.generate(), HOST_PERSONA, ROOM, EchoedTarget.ofOrNull("lobby"), HOST_PEER, JOINER_PEER, countingBytes(0x10, 16), HOST_NONCE)
        val proof = signV2(DeviceKey.generate(), JOINER_PERSONA, HOST_PERSONA)
        assertAll(
            { assertNull(AdmissionProof.decode(challenge.wire), "a v2 challenge's wire is not a proof") },
            { assertNull(Challenge.decode(proof.wire), "a v2 proof's wire is not a challenge") },
            { assertNotNull(AdmissionProof.decode(proof.wire), "the control: the proof decodes as one") },
        )
    }

    /** [proof] with the persona at [index] swapped for [OTHER_PERSONA], stripped, and left alone, each under its original signature. */
    private fun relabelled(proof: AdmissionProof, index: Int): Triple<AdmissionProof, AdmissionProof, AdmissionProof> {
        val fields = v2Fields(proof)
        val signature = assertNotNull(Layout.split(proof.wire)).second
        fun with(field: ByteArray) = assertNotNull(AdmissionProof.decode(Layout.encode(TAG, 2, fields.withField(index, field)) + signature))
        return Triple(with(StatementCodec.persona(OTHER_PERSONA)), with(ByteArray(0)), with(fields[index]))
    }

    private fun v2Fields(proof: AdmissionProof): List<ByteArray> =
        assertNotNull(Layout.decode(assertNotNull(Layout.split(proof.wire)).first, TAG, 2, V2_FIELD_COUNT))

    private suspend fun signV2(joiner: DeviceKey, joinerPersona: PersonaId?, hostPersona: PersonaId?): AdmissionProof =
        AdmissionProof.signV2(joiner, joinerPersona, ROOM, GENERATOR_KEY, hostPersona, HOST_PEER, JOINER_PEER, DEVICE, HOST_NONCE)

    private suspend fun sign(
        joiner: DeviceKey,
        deviceId: String? = DEVICE,
        hostNonce: ByteArray = HOST_NONCE,
    ): AdmissionProof = AdmissionProof.sign(joiner, ROOM, GENERATOR_KEY, HOST_PEER, JOINER_PEER, deviceId, hostNonce)

    private companion object {
        const val TAG = "kuilt/admit-proof"
        const val FIELD_COUNT = 7
        const val ROOM = "room"
        const val HOST_PEER = "h"
        const val JOINER_PEER = "j"
        const val DEVICE = "dev"
        val HOST_NONCE = countingBytes(0x20, 16)

        const val ROOM_FIELD = 0
        const val HOST_KEY_FIELD = 1
        const val DEVICE_ID_FIELD = 4
        const val HOST_NONCE_FIELD = 5
        const val CHANNEL_BINDING_FIELD = 6

        const val V2_FIELD_COUNT = 9
        const val JOINER_PERSONA_FIELD = 7
        const val HOST_PERSONA_FIELD = 8
        val HOST_PERSONA = PersonaId.of(StatementHash(countingBytes(0x40, 32)))
        val JOINER_PERSONA = PersonaId.of(StatementHash(countingBytes(0x60, 32)))
        val OTHER_PERSONA = PersonaId.of(StatementHash(countingBytes(0x80, 32)))
    }
}
