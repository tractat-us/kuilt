@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The host's signed `Welcome` (ProVerif finding F3, personas Task 5.3). Its golden vector is written
 * out by hand, field by field, and never derived from the encoder. Every refusal carries a control
 * that is accepted, so each shows the check can fail rather than only that it passed.
 */
class HostWelcomeTest {
    @Test
    fun layoutAndSignerListAreTheDocumentedBytes() = runTest {
        val host = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)
        val welcome = signFixed(host)
        val layout = (
            "000d" + "6b75696c742f77656c636f6d65" + // tag "kuilt/welcome"
                "01" + // version
                "0004" + "726f6f6d" + // room id "room"
                "0021" + GENERATOR_COMPRESSED_HEX + // host key: its 33-byte compressed point
                "0021" + JOINER_POINT + // joiner key
                "0020" + HASH_A + // host persona: the hash its id names
                "0000" + // joiner persona: none, admitted as its device
                "0010" + "101112131415161718191a1b1c1d1e1f" + // joiner nonce
                "0010" + "202122232425262728292a2b2c2d2e2f" // host nonce
            )
        val signers = "0001" + // one signature
            GENERATOR_COMPRESSED_HEX + // its signer, the host key
            "01" + // kind: P-256
            "0040" + "5a".repeat(Layout.SIGNATURE_SIZE) // the value, length-prefixed rather than fixed
        // The negative control: the signer count says two, and the vector no longer decodes.
        val twoSigners = (layout + "0002" + signers.drop(4)).hexToByteArray()
        assertAll(
            { assertEquals(layout + signers, welcome.wire.toHexString(), "the wire is the layout, then the signer list") },
            { assertEquals(layout, host.signed.single().toHexString(), "the signer was handed the layout itself, once") },
            { assertEquals(welcome, HostWelcome.decode((layout + signers).hexToByteArray()), "the vector decodes to the welcome that was signed") },
            { assertNull(HostWelcome.decode(twoSigners), "a signer count of two does not decode") },
        )
    }

    @Test
    fun signedDecodesAndVerifies() = runTest {
        val host = DeviceKey.generate()
        val welcome = signFixed(host)
        val decoded = assertNotNull(HostWelcome.decode(welcome.wire))
        val flipped = assertNotNull(HostWelcome.decode(welcome.wire.withLowBitFlipped(welcome.wire.size - 1)), "rig: a flipped signature byte still decodes")
        val verdicts = listOf(decoded.isSignedByHost(KeyScheme.P256), flipped.isSignedByHost(KeyScheme.P256))
        assertAll(
            { assertEquals(host.id, decoded.hostKey) },
            { assertEquals(ROOM, decoded.roomId) },
            { assertEquals(JOINER, decoded.joinerKey) },
            { assertEquals(HOST_PERSONA, decoded.hostPersona) },
            { assertNull(decoded.joinerPersona) },
            { assertEquals(JOINER_NONCE.toHexString(), decoded.joinerNonce.toHexString()) },
            { assertEquals(HOST_NONCE.toHexString(), decoded.hostNonce.toHexString()) },
            { assertTrue(verdicts[0], "the control: the host's own signature verifies") },
            { assertFalse(verdicts[1], "a flipped signature byte does not") },
        )
    }

    /**
     * Every field is inside the signed bytes: changing any one under the host's signature either stops
     * the wire decoding or stops the signature verifying. The room, both keys, both personas and both
     * nonces are what F3 asks the host to sign.
     */
    @Test
    fun everyFieldIsInsideTheSignedBytes() = runTest {
        val host = DeviceKey.generate()
        val welcome = HostWelcome.sign(host, ROOM, JOINER, HOST_PERSONA, JOINER_PERSONA, JOINER_NONCE, HOST_NONCE)
        val end = assertNotNull(Layout.prefixLength(welcome.wire, 7))
        val fields = assertNotNull(Layout.decode(welcome.wire.copyOfRange(0, end), TAG, 1, 7))
        val signers = welcome.wire.copyOfRange(end, welcome.wire.size)
        val verdicts = fields.indices.map { index ->
            val tampered = Layout.encode(TAG, 1, fields.withField(index, fields[index].withLowBitFlipped(fields[index].lastIndex))) + signers
            HostWelcome.decode(tampered)?.isSignedByHost(KeyScheme.P256) ?: false
        }
        val untouched = welcome.isSignedByHost(KeyScheme.P256)
        assertAll(
            { assertEquals(7, verdicts.size, "rig: seven fields tampered, one at a time") },
            { assertEquals(List(7) { false }, verdicts, "no tampered field keeps the host's signature good") },
            { assertTrue(untouched, "the control: untouched, it verifies") },
        )
    }

    /** A welcome naming one host key but signed by another does not verify; the control names the signer. */
    @Test
    fun aWelcomeSignedByAnotherKeyDoesNotVerify() = runTest {
        val thief = DeviceKey.generate()
        val named = DeviceKey.generate()
        val forged = HostWelcome.sign(Impostor(claimed = named.id, actual = thief), ROOM, JOINER, null, null, JOINER_NONCE, HOST_NONCE)
        val honest = HostWelcome.sign(named, ROOM, JOINER, null, null, JOINER_NONCE, HOST_NONCE)
        val verdicts = listOf(forged.isSignedByHost(KeyScheme.P256), honest.isSignedByHost(KeyScheme.P256))
        assertAll(
            { assertEquals(named.id, forged.hostKey, "rig: the forgery names the honest host key") },
            { assertFalse(verdicts[0], "and does not verify under it") },
            { assertTrue(verdicts[1], "the control: signed by the key it names") },
        )
    }

    /** The one signature must be the host key's: a list whose signer is any other key does not decode. */
    @Test
    fun aSignerOtherThanTheHostKeyDoesNotDecode() = runTest {
        val welcome = signFixed(FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE))
        val hex = welcome.wire.toHexString()
        val signerAt = hex.lastIndexOf("0001$GENERATOR_COMPRESSED_HEX")
        val otherSigner = hex.substring(0, signerAt) + "0001" + JOINER_POINT + hex.substring(signerAt + 4 + GENERATOR_COMPRESSED_HEX.length)
        assertAll(
            { assertTrue(otherSigner.contains("0001$JOINER_POINT"), "rig: the signer entry now names the joiner key") },
            { assertNull(HostWelcome.decode(otherSigner.hexToByteArray()), "another signer does not decode") },
            { assertNotNull(HostWelcome.decode(welcome.wire), "the control: the host key signing does") },
            { assertNull(HostWelcome.decode(welcome.wire + byteArrayOf(0)), "nor does a trailing byte") },
        )
    }

    /**
     * The signer list is a persona statement's, whose readers throw on a signature kind or key tag
     * this build cannot read. A welcome arrives from the network, so decode must still answer `null`
     * for both, never throw.
     */
    @Test
    fun anUnknownSignatureKindDoesNotDecode() = runTest {
        val welcome = signFixed(FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE))
        val hex = welcome.wire.toHexString()
        val kindAt = hex.lastIndexOf("0001$GENERATOR_COMPRESSED_HEX") + 4 + GENERATOR_COMPRESSED_HEX.length
        val unknownKind = hex.substring(0, kindAt) + "09" + hex.substring(kindAt + 2)
        assertAll(
            { assertEquals("01", hex.substring(kindAt, kindAt + 2), "rig: the byte replaced is the kind") },
            { assertNull(HostWelcome.decode(unknownKind.hexToByteArray()), "kind 0x09 does not decode") },
            { assertNotNull(HostWelcome.decode(welcome.wire), "the control: the untouched wire does") },
        )
    }

    /** See [anUnknownSignatureKindDoesNotDecode]: the same for a signer whose tag is unassigned. */
    @Test
    fun aSignerLedByAnUnassignedTagDoesNotDecode() = runTest {
        val welcome = signFixed(FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE))
        val hex = welcome.wire.toHexString()
        val leadAt = hex.lastIndexOf("0001$GENERATOR_COMPRESSED_HEX") + 4
        val laterSigner = hex.substring(0, leadAt) + "05" + hex.substring(leadAt + 2)
        assertAll(
            { assertEquals(GENERATOR_COMPRESSED_HEX.take(2), hex.substring(leadAt, leadAt + 2), "rig: the byte replaced is the signer's lead") },
            { assertNull(HostWelcome.decode(laterSigner.hexToByteArray()), "a signer led by 0x05 does not decode") },
            { assertNotNull(HostWelcome.decode(welcome.wire), "the control: the untouched wire does") },
        )
    }

    /**
     * Version 2's golden vector (spec § Crypto agility A9): version 1's seven fields, then the
     * membership, the return kind, the previous peer id and the grant digest. The digest is SHA-256 of
     * the bytes "abc", the FIPS 180-2 test vector, written out rather than computed.
     */
    @Test
    fun versionTwoLayoutIsTheDocumentedBytes() = runTest {
        val host = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)
        val welcome = HostWelcome.signV2(host, ROOM, JOINER, HOST_PERSONA, null, JOINER_NONCE, HOST_NONCE, "m1", 2, "p", "abc".encodeToByteArray())
        val layout = (
            "000d" + "6b75696c742f77656c636f6d65" + // tag "kuilt/welcome"
                "02" + // version
                "0004" + "726f6f6d" + // room id "room"
                "0021" + GENERATOR_COMPRESSED_HEX + // host key
                "0021" + JOINER_POINT + // joiner key
                "0020" + HASH_A + // host persona
                "0000" + // joiner persona: none
                "0010" + "101112131415161718191a1b1c1d1e1f" + // joiner nonce
                "0010" + "202122232425262728292a2b2c2d2e2f" + // host nonce
                "0002" + "6d31" + // membership "m1"
                "0001" + "02" + // return kind: one byte
                "0002" + "01" + "70" + // previous peer id: present, "p"
                "0020" + "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad" // SHA-256("abc")
            )
        val signers = "0001" + GENERATOR_COMPRESSED_HEX + "01" + "0040" + "5a".repeat(Layout.SIGNATURE_SIZE)
        val decoded = assertNotNull(HostWelcome.decode((layout + signers).hexToByteArray()))
        assertAll(
            { assertEquals(layout + signers, welcome.wire.toHexString(), "the wire is the layout, then the signer list") },
            { assertEquals(layout, host.signed.single().toHexString(), "the signer was handed the layout itself") },
            { assertEquals(2, decoded.version) },
            { assertEquals("m1", decoded.membership) },
            { assertEquals(2.toByte(), decoded.returnKind) },
            { assertEquals("p", decoded.previousPeerId) },
            { assertTrue(decoded.signsGrant("abc".encodeToByteArray()), "it signs the grant whose digest it carries") },
            { assertFalse(decoded.signsGrant("abd".encodeToByteArray()), "and no other") },
            { assertFalse(decoded.signsGrant(null), "nor none") },
        )
    }

    /**
     * Every one of version 2's eleven fields is inside the signed bytes:
     * `welcomeV2SignsMembershipReturnKindPreviousPeerIdAndGrantDigest` at the layout level. Changing
     * any one under the host's signature stops it verifying.
     */
    @Test
    fun everyVersionTwoFieldIsInsideTheSignedBytes() = runTest {
        val host = DeviceKey.generate()
        val welcome = HostWelcome.signV2(host, ROOM, JOINER, HOST_PERSONA, JOINER_PERSONA, JOINER_NONCE, HOST_NONCE, "m1", 1, "p", "abc".encodeToByteArray())
        val end = assertNotNull(Layout.prefixLength(welcome.wire, 11))
        val fields = assertNotNull(Layout.decode(welcome.wire.copyOfRange(0, end), TAG, 2, 11))
        val signers = welcome.wire.copyOfRange(end, welcome.wire.size)
        val verdicts = fields.indices.map { index ->
            val tampered = Layout.encode(TAG, 2, fields.withField(index, fields[index].withLowBitFlipped(fields[index].lastIndex))) + signers
            HostWelcome.decode(tampered)?.isSignedByHost(KeyScheme.P256) ?: false
        }
        val untouched = welcome.isSignedByHost(KeyScheme.P256)
        assertAll(
            { assertEquals(11, verdicts.size, "rig: eleven fields tampered, one at a time") },
            { assertEquals(List(11) { false }, verdicts, "no tampered field keeps the host's signature good") },
            { assertTrue(untouched, "the control: untouched, it verifies") },
        )
    }

    /** A version-2 welcome naming none of the four reads them all back as none, and signs no grant. */
    @Test
    fun versionTwoWithNothingBesideReadsBackAsNone() = runTest {
        val welcome = HostWelcome.signV2(DeviceKey.generate(), ROOM, JOINER, null, null, JOINER_NONCE, HOST_NONCE, null, null, null, null)
        val v1 = signFixed(DeviceKey.generate())
        assertAll(
            { assertEquals(2, welcome.version) },
            { assertNull(welcome.membership) },
            { assertNull(welcome.returnKind) },
            { assertNull(welcome.previousPeerId) },
            { assertNull(welcome.grantDigest) },
            { assertTrue(welcome.signsGrant(null), "it signs that no grant rides") },
            { assertFalse(welcome.signsGrant("abc".encodeToByteArray()), "so a grant put beside it is not signed") },
            { assertEquals(1, v1.version, "the control: sign still writes version 1") },
            { assertFalse(v1.signsGrant(null), "and version 1 signs nothing about a grant") },
        )
    }

    private suspend fun signFixed(host: DeviceKey): HostWelcome =
        HostWelcome.sign(host, ROOM, JOINER, HOST_PERSONA, null, JOINER_NONCE, HOST_NONCE)

    private companion object {
        const val TAG = "kuilt/welcome"
        const val ROOM = "room"
        const val JOINER_POINT = "02bb5e9f71cd43e4452723479973d0326f901ed963fee59f419bba6cd8649ffb17"
        const val HASH_A = "a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebf"
        const val HASH_B = "c0c1c2c3c4c5c6c7c8c9cacbcccdcecfd0d1d2d3d4d5d6d7d8d9dadbdcdddedf"
        val JOINER = DidKey.ofCompressedPoint(JOINER_POINT.hexToByteArray())
        val HOST_PERSONA = PersonaId.of(StatementHash(HASH_A.hexToByteArray()))
        val JOINER_PERSONA = PersonaId.of(StatementHash(HASH_B.hexToByteArray()))
        val JOINER_NONCE = countingBytes(0x10, 16)
        val HOST_NONCE = countingBytes(0x20, 16)
    }
}
