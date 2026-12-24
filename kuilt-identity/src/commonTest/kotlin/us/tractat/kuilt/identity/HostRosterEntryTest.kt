@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A host's signed roster entry (#4123). Its golden vector is written out by hand, field by field, and
 * never derived from the encoder. Every refusal carries a control that is accepted.
 */
class HostRosterEntryTest {
    @Test
    fun signedDecodesAndVerifies() = runTest {
        val host = DeviceKey.generate()
        val entry = signFixed(host)
        val decoded = assertNotNull(HostRosterEntry.decode(entry.wire))
        val flipped = assertNotNull(HostRosterEntry.decode(entry.wire.withLowBitFlipped(entry.wire.size - 1)), "rig: a flipped signature byte still decodes")
        val verdicts = listOf(decoded.isSignedByHost(KeyScheme.P256), flipped.isSignedByHost(KeyScheme.P256))
        assertAll(
            { assertEquals(host.id, decoded.hostKey) },
            { assertEquals(ROOM, decoded.roomId) },
            { assertEquals("bob", decoded.peerId) },
            { assertEquals(MEMBER, decoded.memberKey) },
            { assertEquals(MEMBER_PERSONA, decoded.memberPersona) },
            { assertEquals("Bob", decoded.displayName) },
            { assertEquals("s-1", decoded.sessionId) },
            { assertEquals("d-1", decoded.deviceId) },
            { assertTrue(decoded.returning) },
            { assertEquals("p", decoded.previousPeerId) },
            { assertTrue(verdicts[0], "the control: the host's own signature verifies") },
            { assertFalse(verdicts[1], "a flipped signature byte does not") },
        )
    }

    /** An entry naming one host key but signed by another does not verify; the control names the signer. */
    @Test
    fun anEntrySignedByAnotherKeyDoesNotVerify() = runTest {
        val thief = DeviceKey.generate()
        val named = DeviceKey.generate()
        val forged = signFixed(Impostor(claimed = named.id, actual = thief))
        val honest = signFixed(named)
        val verdicts = listOf(forged.isSignedByHost(KeyScheme.P256), honest.isSignedByHost(KeyScheme.P256))
        assertAll(
            { assertEquals(named.id, forged.hostKey, "rig: the forgery names the honest host key") },
            { assertFalse(verdicts[0], "and does not verify under it") },
            { assertTrue(verdicts[1], "the control: signed by the key it names") },
        )
    }

    /**
     * Its own domain: a [HostWelcome] the same host signed does not decode as a roster entry, nor an
     * entry as a welcome. The controls are each decoded as itself.
     */
    @Test
    fun aWelcomeIsNotARosterEntryNorTheReverse() = runTest {
        val host = DeviceKey.generate()
        val welcome = HostWelcome.sign(host, ROOM, MEMBER, null, null, ByteArray(16) { 1 }, ByteArray(16) { 2 }, "m1", null, null, null)
        val entry = signFixed(host)
        assertAll(
            { assertNull(HostRosterEntry.decode(welcome.wire), "a signed welcome is no roster entry") },
            { assertNull(HostWelcome.decode(entry.wire), "a roster entry is no signed welcome") },
            { assertNotNull(HostWelcome.decode(welcome.wire), "control: the welcome decodes as itself") },
            { assertNotNull(HostRosterEntry.decode(entry.wire), "control: the entry decodes as itself") },
        )
    }

    /** The one signature must be the host key's: a list whose signer is any other key does not decode. */
    @Test
    fun aSignerOtherThanTheHostKeyDoesNotDecode() = runTest {
        val entry = signFixed(FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE))
        val hex = entry.wire.toHexString()
        val signerAt = hex.lastIndexOf("0001$GENERATOR_COMPRESSED_HEX")
        val otherSigner = hex.substring(0, signerAt) + "0001" + MEMBER_POINT + hex.substring(signerAt + 4 + GENERATOR_COMPRESSED_HEX.length)
        assertAll(
            { assertTrue(otherSigner.contains("0001$MEMBER_POINT"), "rig: the signer entry now names the member key") },
            { assertNull(HostRosterEntry.decode(otherSigner.hexToByteArray()), "another signer does not decode") },
            { assertNotNull(HostRosterEntry.decode(entry.wire), "the control: the host key signing does") },
            { assertNull(HostRosterEntry.decode(entry.wire + byteArrayOf(0)), "nor does a trailing byte") },
        )
    }

    /** The documented layout, byte for byte, then the signer list. */
    @Test
    fun layoutIsTheDocumentedBytes() = runTest {
        val host = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)
        val entry = signFixed(host)
        val layout = (
            "0012" + "6b75696c742f726f737465722d656e747279" + // tag "kuilt/roster-entry"
                "01" + // version
                "0004" + "726f6f6d" + // room id "room"
                "0021" + GENERATOR_COMPRESSED_HEX + // host key
                "0003" + "626f62" + // peer id "bob"
                "0021" + MEMBER_POINT + // member key
                "0020" + HASH_A + // member persona
                "0003" + "426f62" + // display name "Bob"
                "0003" + "732d31" + // session id "s-1"
                "0004" + "01" + "642d31" + // device id: present, "d-1"
                "0001" + "01" + // returning
                "0002" + "01" + "70" // previous peer id: present, "p"
            )
        val signers = "0001" + GENERATOR_COMPRESSED_HEX + "01" + "0040" + "5a".repeat(Layout.SIGNATURE_SIZE)
        val decoded = assertNotNull(HostRosterEntry.decode((layout + signers).hexToByteArray()))
        val notReturningButNamed = layout.replace("0001" + "01" + "0002" + "01" + "70", "0000" + "0002" + "01" + "70")
        assertAll(
            { assertEquals(layout + signers, entry.wire.toHexString(), "the wire is the layout, then the signer list") },
            { assertEquals(layout, host.signed.single().toHexString(), "the signer was handed the layout itself, once") },
            { assertEquals(entry, decoded, "the vector decodes to the entry that was signed") },
            { assertTrue(notReturningButNamed != layout, "rig: the returning field was emptied") },
            { assertNull(HostRosterEntry.decode((notReturningButNamed + signers).hexToByteArray()), "a previous id without returning does not decode") },
        )
    }

    /** Every one of the ten fields is inside the signed bytes: changing any one stops it verifying. */
    @Test
    fun everyFieldIsInsideTheSignedBytes() = runTest {
        val host = DeviceKey.generate()
        val entry = signFixed(host)
        val end = assertNotNull(Layout.prefixLength(entry.wire, 10))
        val fields = assertNotNull(Layout.decode(entry.wire.copyOfRange(0, end), TAG, 1, 10))
        val signers = entry.wire.copyOfRange(end, entry.wire.size)
        val verdicts = fields.indices.map { index ->
            val tampered = Layout.encode(TAG, 1, fields.withField(index, fields[index].withLowBitFlipped(fields[index].lastIndex))) + signers
            HostRosterEntry.decode(tampered)?.isSignedByHost(KeyScheme.P256) ?: false
        }
        val untouched = entry.isSignedByHost(KeyScheme.P256)
        assertAll(
            { assertEquals(10, verdicts.size, "rig: ten fields tampered, one at a time") },
            { assertEquals(List(10) { false }, verdicts, "no tampered field keeps the host's signature good") },
            { assertTrue(untouched, "the control: untouched, it verifies") },
        )
    }

    /** An entry naming none of the optional fields reads them back as none. */
    @Test
    fun anEntryWithNothingOptionalReadsBackAsNone() = runTest {
        val entry = HostRosterEntry.sign(DeviceKey.generate(), ROOM, "bob", MEMBER, null, "", "s-1", null, returning = false, previousPeerId = null)
        assertAll(
            { assertNull(entry.memberPersona) },
            { assertEquals("", entry.displayName, "an empty display name is one") },
            { assertNull(entry.deviceId) },
            { assertFalse(entry.returning) },
            { assertNull(entry.previousPeerId) },
        )
    }

    /** A previous peer id names where a returning device sat: a host cannot sign one for any other member. */
    @Test
    fun aPreviousPeerIdWithoutReturningIsRefusedAtSigning() = runTest {
        val refused = assertFailsWith<IllegalArgumentException> {
            HostRosterEntry.sign(DeviceKey.generate(), ROOM, "bob", MEMBER, null, "Bob", "s-1", null, returning = false, previousPeerId = "p")
        }
        assertTrue(refused.message.orEmpty().contains("previous peer id"))
    }

    private suspend fun signFixed(host: DeviceKey): HostRosterEntry =
        HostRosterEntry.sign(host, ROOM, "bob", MEMBER, MEMBER_PERSONA, "Bob", "s-1", "d-1", returning = true, previousPeerId = "p")

    private companion object {
        const val TAG = "kuilt/roster-entry"
        const val ROOM = "room"
        const val MEMBER_POINT = "02bb5e9f71cd43e4452723479973d0326f901ed963fee59f419bba6cd8649ffb17"
        const val HASH_A = "a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebf"
        val MEMBER = DidKey.ofCompressedPoint(MEMBER_POINT.hexToByteArray())
        val MEMBER_PERSONA = PersonaId.of(StatementHash(HASH_A.hexToByteArray()))
    }
}
