@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// not wire vectors: made up for a test, or broken on purpose

/**
 * A host's roster entry that names the admission (#4425). The golden vector is written out by hand, field by
 * field, and never derived from the encoder. Every refusal carries a control that is accepted.
 */
class HostRosterEntryV2Test {
    @Test
    fun layoutIsTheDocumentedBytes() = runTest {
        val host = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)
        val entry = signFull(host)
        val decoded = assertNotNull(HostRosterEntryV2.decode((FULL + SOLE_SIGNER_HEX).hexToByteArray()))
        assertAll(
            { assertEquals(FULL + SOLE_SIGNER_HEX, entry.wire.toHexString(), "the wire is the layout, then the signer list") },
            { assertEquals(FULL, host.signed.single().toHexString(), "the signer was handed the layout itself, once") },
            { assertEquals(entry, decoded, "the vector decodes to the entry that was signed") },
            { assertEquals("room", decoded.roomId) },
            { assertEquals(GENERATOR_KEY, decoded.hostKey) },
            { assertEquals("bob", decoded.peerId) },
            { assertEquals(MEMBER, decoded.memberKey) },
            { assertEquals(PERSONA, decoded.memberPersona) },
            { assertEquals("Bob", decoded.displayName) },
            { assertEquals("s-1", decoded.sessionId) },
            { assertEquals("d-1", decoded.deviceId) },
            { assertTrue(decoded.returning) },
            { assertEquals("p", decoded.previousPeerId) },
            { assertEquals(ADMISSION, decoded.admission) },
            { assertEquals(PERSON, decoded.actingFor) },
        )
    }

    @Test
    fun anEntryWithNothingOptionalReadsBackAsNone() = runTest {
        val entry = HostRosterEntryV2.sign(
            FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE), "room", "bob", MEMBER, null, "Bob", "s-1", null,
            returning = false, previousPeerId = null, admission = ADMISSION, actingFor = null,
        )
        assertAll(
            { assertEquals(PLAIN + SOLE_SIGNER_HEX, entry.wire.toHexString()) },
            { assertNull(entry.memberPersona) },
            { assertNull(entry.deviceId) },
            { assertTrue(!entry.returning) },
            { assertNull(entry.previousPeerId) },
            { assertNull(entry.actingFor, "it acts for nobody, and that is signed") },
        )
    }

    /** Each field changed to another it could hold. The last is what version 1 could not stop: the person stripped. */
    @Test
    fun everyFieldIsSigned() = runTest {
        val changes = mapOf(
            0 to "roon".encodeToByteArray(),
            2 to "bof".encodeToByteArray(),
            3 to GENERATOR_COMPRESSED_HEX.hexToByteArray(),
            4 to HASH_B.hexToByteArray(),
            5 to "Bof".encodeToByteArray(),
            6 to "s-2".encodeToByteArray(),
            7 to ByteArray(0),
            9 to ByteArray(0),
            10 to countingBytes(0x11, 16),
            11 to StatementCodec.int64(8),
            12 to ByteArray(0),
        )
        assertEachChangeUnsigns(signFull(DeviceKey.generate()).wire, TAG, 2, 13, changes) { HostRosterEntryV2.decode(it)?.isSignedByHost(KeyScheme.P256) }
        // The returning mark, on an entry with no previous peer id for it to contradict.
        val plain = HostRosterEntryV2.sign(DeviceKey.generate(), "room", "bob", MEMBER, null, "Bob", "s-1", null, false, null, ADMISSION, null)
        assertEachChangeUnsigns(plain.wire, TAG, 2, 13, mapOf(8 to byteArrayOf(1))) { HostRosterEntryV2.decode(it)?.isSignedByHost(KeyScheme.P256) }
    }

    @Test
    fun anEntrySignedByAnotherKeyDoesNotVerify() = runTest {
        val named = DeviceKey.generate()
        val forged = signFull(Impostor(named.id, DeviceKey.generate()))
        val honest = signFull(named)
        val verdicts = listOf(forged, honest).map { it.isSignedByHost(KeyScheme.P256) }
        assertAll(
            { assertEquals(named.id, forged.hostKey, "rig: the forgery names the honest host") },
            { assertEquals(listOf(false, true), verdicts, "the forgery fails, and the control verifies") },
        )
    }

    /**
     * What the model's `READS_OLD_ENTRY` switch is about: an entry a host signed at version 1, for the same
     * member, is not read as this one, whole or with the new fields put after its ten. Version 1 is version 2
     * without the run, the admission and the person, so its bytes are the vector's own.
     */
    @Test
    fun aVersionOneEntryIsRefused() {
        val extended = FULL.swap(TAG_HEX + "02", TAG_HEX + "01")
        val whole = extended.removeSuffix(SEAT + "0020" + HASH_B)
        fun decodes(layout: String) = HostRosterEntryV2.decode((layout + SOLE_SIGNER_HEX).hexToByteArray()) != null
        assertAll(
            { assertTrue(decodes(FULL), "control: version 2 decodes") },
            { assertTrue(whole.endsWith("0002" + "01" + "70"), "rig: the ten fields version 1 had, the previous peer id last") },
            { assertTrue(!decodes(whole), "a version-1 entry") },
            { assertTrue(!decodes(extended), "nor with the three fields added") },
        )
    }

    @Test
    fun whatItCouldNotHaveWrittenDoesNotDecode() {
        fun decodes(layout: String, signers: String = SOLE_SIGNER_HEX) = HostRosterEntryV2.decode((layout + signers).hexToByteArray()) != null
        val refused = mapOf(
            "a previous peer id on a member not returning" to FULL.swap("0001" + "01" + "0002" + "01" + "70", "0000" + "0002" + "01" + "70"),
            "a returning mark of 2" to FULL.swap("0001" + "01" + "0002" + "01" + "70", "0001" + "02" + "0002" + "01" + "70"),
            "a person of 31 bytes" to FULL.swap("0020" + HASH_B, "001f" + HASH_B.drop(2)),
            "no run" to FULL.swap("0010" + RUN_HEX, "0000"),
            "no admission" to FULL.swap("0008" + "0000000000000007", "0000"),
            "admission 0" to FULL.swap("0008" + "0000000000000007", "0008" + "0000000000000000"),
        )
        assertAll(
            { assertTrue(decodes(FULL), "control: the full vector") },
            { assertTrue(decodes(PLAIN), "control: the plain one") },
            { assertTrue(!decodes(FULL, SOLE_SIGNER_HEX.swap(GENERATOR_COMPRESSED_HEX, OTHER_POINT_HEX)), "signed by the member it names, not the host") },
            *refused.map { (what, layout) -> { assertTrue(!decodes(layout), what) } }.toTypedArray(),
        )
    }

    @Test
    fun aPreviousPeerIdWithoutReturningIsNotSigned() = runTest {
        val refusal = refusalOf {
            HostRosterEntryV2.sign(DeviceKey.generate(), "room", "bob", MEMBER, null, "Bob", "s-1", null, false, "p", ADMISSION, null)
        }
        assertTrue(refusal?.message.orEmpty().contains("previous peer id"), "$refusal")
    }

    private suspend fun signFull(host: DeviceKey) = HostRosterEntryV2.sign(
        host, "room", "bob", MEMBER, PERSONA, "Bob", "s-1", "d-1",
        returning = true, previousPeerId = "p", admission = ADMISSION, actingFor = PERSON,
    )

    private companion object {
        const val TAG = "kuilt/roster-entry"
        // wire vectors: roster entry
        const val TAG_HEX = "6b75696c742f726f737465722d656e747279"
        const val HASH_A = "a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebf"
        const val HASH_B = "c0c1c2c3c4c5c6c7c8c9cacbcccdcecfd0d1d2d3d4d5d6d7d8d9dadbdcdddedf"
        val MEMBER = DidKey.ofCompressedPoint(OTHER_POINT_HEX.hexToByteArray())
        val PERSONA = PersonaId.of(StatementHash(HASH_A.hexToByteArray()))
        val PERSON = PersonaId.of(StatementHash(HASH_B.hexToByteArray()))

        const val HEAD = "0012" + TAG_HEX + "02" + // tag, version
            "0004" + "726f6f6d" + // room id "room"
            "0021" + GENERATOR_COMPRESSED_HEX + // host key
            "0003" + "626f62" + // peer id "bob"
            "0021" + OTHER_POINT_HEX // member key
        const val NAMES = "0003" + "426f62" + // display name "Bob"
            "0003" + "732d31" // session id "s-1"
        const val SEAT = "0010" + RUN_HEX + // run
            "0008" + "0000000000000007" // admission 7
        const val FULL = HEAD +
            "0020" + HASH_A + // member persona
            NAMES +
            "0004" + "01" + "642d31" + // device id: present, "d-1"
            "0001" + "01" + // returning
            "0002" + "01" + "70" + // previous peer id: present, "p"
            SEAT +
            "0020" + HASH_B // acting for
        const val PLAIN = HEAD + "0000" + NAMES + "0000" + "0000" + "0000" + SEAT + "0000"
        // not wire vectors: made up for a test, or broken on purpose
    }
}
