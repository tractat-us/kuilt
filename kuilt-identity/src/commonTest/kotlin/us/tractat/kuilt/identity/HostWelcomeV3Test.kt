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
 * The host's signed `Welcome` that lists who is present (#4425, #4426). The golden vector is written out by
 * hand, field by field, and never derived from the encoder. Every refusal carries a control that is accepted.
 */
class HostWelcomeV3Test {
    /** The live list is given out of order, and signed in order. The digest is SHA-256 of "abc", from FIPS 180-2. */
    @Test
    fun layoutIsTheDocumentedBytes() = runTest {
        val host = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)
        val welcome = signFull(host)
        val decoded = assertNotNull(HostWelcomeV3.decode((FULL + SOLE_SIGNER_HEX).hexToByteArray()))
        assertAll(
            { assertEquals(FULL + SOLE_SIGNER_HEX, welcome.wire.toHexString(), "the wire is the layout, then the signer list") },
            { assertEquals(FULL, host.signed.single().toHexString(), "the signer was handed the layout itself, once") },
            { assertEquals(welcome, decoded, "the vector decodes to the welcome that was signed") },
            { assertEquals("room", decoded.roomId) },
            { assertEquals(GENERATOR_KEY, decoded.hostKey) },
            { assertEquals(JOINER, decoded.joinerKey) },
            { assertEquals(HOST_PERSONA, decoded.hostPersona) },
            { assertEquals(JOINER_PERSONA, decoded.joinerPersona) },
            { assertEquals(JOINER_NONCE.toHexString(), decoded.joinerNonce.toHexString()) },
            { assertEquals(HOST_NONCE.toHexString(), decoded.hostNonce.toHexString()) },
            { assertEquals(ADMISSION, decoded.admission) },
            { assertEquals(2.toByte(), decoded.returnKind) },
            { assertEquals("p", decoded.previousPeerId) },
            { assertEquals(listOf(true, false, false), listOf("abc".encodeToByteArray(), "abd".encodeToByteArray(), null).map(decoded::signsGrant)) },
            { assertEquals(9, decoded.admitted) },
            { assertEquals(listOf(LiveAdmission(2, 5), LiveAdmission(9, 0)), decoded.live) },
            { assertEquals("Hal", decoded.hostDisplayName) },
            { assertEquals("h-1", decoded.hostSessionId) },
        )
    }

    /** The first joiner of a room: nobody else to list, and nothing optional. */
    @Test
    fun aWelcomeWithNothingOptionalReadsBackAsNone() = runTest {
        val first = AdmissionId(ADMISSION.run, 1)
        val welcome = sign(FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE), first, admitted = 1, live = emptyList())
        assertAll(
            { assertEquals(PLAIN + SOLE_SIGNER_HEX, welcome.wire.toHexString()) },
            { assertNull(welcome.hostPersona) },
            { assertNull(welcome.joinerPersona) },
            { assertNull(welcome.returnKind) },
            { assertNull(welcome.previousPeerId) },
            { assertEquals(listOf(true, false), listOf(null, "abc".encodeToByteArray()).map(welcome::signsGrant)) },
            { assertEquals(emptyList(), welcome.live) },
        )
    }

    @Test
    fun everyFieldIsSigned() = runTest {
        val changes = mapOf(
            0 to "roon".encodeToByteArray(),
            2 to GENERATOR_COMPRESSED_HEX.hexToByteArray(),
            3 to ByteArray(0),
            4 to ByteArray(0),
            5 to countingBytes(0x21, 16),
            6 to countingBytes(0x31, 16),
            7 to countingBytes(0x11, 16),
            8 to StatementCodec.int64(8),
            9 to ByteArray(0),
            10 to ByteArray(0),
            11 to ByteArray(0),
            12 to StatementCodec.int64(10),
            13 to LiveAdmission.encode(listOf(LiveAdmission(2, 5))), // somebody present, dropped from the list
            14 to "Hap".encodeToByteArray(),
            15 to "h-2".encodeToByteArray(),
        )
        assertEachChangeUnsigns(signFull(DeviceKey.generate()).wire, TAG, 3, 16, changes) { HostWelcomeV3.decode(it)?.isSignedByHost(KeyScheme.P256) }
    }

    @Test
    fun aWelcomeSignedByAnotherKeyDoesNotVerify() = runTest {
        val named = DeviceKey.generate()
        val forged = signFull(Impostor(named.id, DeviceKey.generate()))
        val honest = signFull(named)
        val verdicts = listOf(forged, honest).map { it.isSignedByHost(KeyScheme.P256) }
        assertAll(
            { assertEquals(named.id, forged.hostKey, "rig: the forgery names the honest host") },
            { assertEquals(listOf(false, true), verdicts, "the forgery fails, and the control verifies") },
        )
    }

    /** One list has one spelling, and it cannot contradict the count or the joiner's own admission beside it. */
    @Test
    fun aListItCouldNotHaveSignedDoesNotDecode() {
        fun decodes(count: Int, vararg entries: String) =
            HostWelcomeV3.decode((FULL.swap(LIVE_HEX, (count * 12).toString(16).padStart(4, '0') + entries.joinToString("")) + SOLE_SIGNER_HEX).hexToByteArray()) != null
        val two = "0000000000000002" + "00000005"
        val nine = "0000000000000009" + "00000000"
        assertAll(
            { assertTrue(decodes(2, two, nine), "control: the vector's own list") },
            { assertTrue(decodes(0), "control: an empty one") },
            { assertTrue(!decodes(2, nine, two), "out of order") },
            { assertTrue(!decodes(2, two, two), "one admission twice") },
            { assertTrue(!decodes(1, "0000000000000007" + "00000000"), "the joiner's own admission") },
            { assertTrue(!decodes(1, "000000000000000a" + "00000000"), "one past the count") },
            { assertTrue(!decodes(1, "0000000000000000" + "00000000"), "admission 0") },
            { assertTrue(!decodes(1, "0000000000000002" + "80000000"), "a negative notice") },
            { assertNull(HostWelcomeV3.decode((FULL.swap(LIVE_HEX, "000b" + two.drop(2)) + SOLE_SIGNER_HEX).hexToByteArray()), "eleven bytes") },
        )
    }

    @Test
    fun whatItCouldNotHaveWrittenDoesNotDecode() {
        fun decodes(layout: String, signers: String = SOLE_SIGNER_HEX) = HostWelcomeV3.decode((layout + signers).hexToByteArray()) != null
        val refused = mapOf(
            "fewer admissions than the joiner's own" to FULL.swap(ADMITTED_HEX + LIVE_HEX, "0008" + "0000000000000006" + "0000"),
            "a joiner nonce of 15 bytes" to FULL.swap("0010" + JOINER_NONCE_HEX, "000f" + JOINER_NONCE_HEX.drop(2)),
            "a host nonce of 15 bytes" to FULL.swap("0010" + HOST_NONCE_HEX, "000f" + HOST_NONCE_HEX.drop(2)),
            "a digest of 31 bytes" to FULL.swap("0020" + ABC_SHA256, "001f" + ABC_SHA256.drop(2)),
            "a return kind of two bytes" to FULL.swap("0001" + "02" + "0002" + "01" + "70", "0002" + "0202" + "0002" + "01" + "70"),
            "version 2" to FULL.swap(TAG_HEX + "03", TAG_HEX + "02"),
        )
        assertAll(
            { assertTrue(decodes(FULL), "control: the full vector") },
            { assertTrue(decodes(PLAIN), "control: the plain one") },
            { assertTrue(!decodes(FULL, SOLE_SIGNER_HEX.swap(GENERATOR_COMPRESSED_HEX, OTHER_POINT_HEX)), "signed by the joiner it names, not the host") },
            *refused.map { (what, layout) -> { assertTrue(!decodes(layout), what) } }.toTypedArray(),
        )
    }

    /**
     * The signer list is a persona statement's, whose readers throw on a signature kind or key tag this build
     * cannot read. A statement arrives from the network, so decode must answer `null` for both, never throw.
     */
    @Test
    fun aSignerThisBuildCannotReadDoesNotDecode() {
        fun decodes(signers: String) = HostWelcomeV3.decode((FULL + signers).hexToByteArray()) != null
        val lead = GENERATOR_COMPRESSED_HEX.take(2)
        assertAll(
            { assertTrue(decodes(SOLE_SIGNER_HEX), "control: the signer as it was") },
            { assertTrue(!decodes(SOLE_SIGNER_HEX.swap(GENERATOR_COMPRESSED_HEX + "01", GENERATOR_COMPRESSED_HEX + "09")), "signature kind 0x09") },
            { assertTrue(!decodes(SOLE_SIGNER_HEX.swap("0001" + lead, "0001" + "05")), "a signer led by 0x05") },
        )
    }

    /** What [HostWelcomeV3.sign] refuses, each beside the nearest thing it signs. */
    @Test
    fun aListThatContradictsItselfIsNotSigned() = runTest {
        val host = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)
        suspend fun refusal(admitted: Long, live: List<LiveAdmission>) = refusalOf { sign(host, ADMISSION, admitted, live) }?.message
        val most = (1L..HostWelcomeV3.MAX_LIVE + 1).filter { it != ADMISSION.number }.map { LiveAdmission(it, 0) }
        val answers = mapOf(
            "own" to refusal(9, listOf(LiveAdmission(7, 0))),
            "twice" to refusal(9, listOf(LiveAdmission(2, 0), LiveAdmission(2, 1))),
            "past" to refusal(9, listOf(LiveAdmission(10, 0))),
            "count" to refusal(6, emptyList()),
            "too many" to refusal(9_999, most + LiveAdmission(9_000, 0)),
        )
        val atTheMost = refusal(9_999, most)
        assertAll(
            { assertTrue(answers["own"].orEmpty().contains("the joiner's own admission 7"), "$answers") },
            { assertTrue(answers["twice"].orEmpty().contains("strictly increasing"), "$answers") },
            { assertTrue(answers["past"].orEmpty().contains("names 10, past the 9"), "$answers") },
            { assertTrue(answers["count"].orEmpty().contains("7 is past the 6"), "$answers") },
            { assertTrue(answers["too many"].orEmpty().contains("at most 5461"), "$answers") },
            { assertEquals(5461, most.size, "rig: the control lists the most a field holds") },
            { assertNull(atTheMost, "the control: the most a field holds is signed") },
        )
    }

    private suspend fun signFull(host: DeviceKey) = HostWelcomeV3.sign(
        host, "room", JOINER, HOST_PERSONA, JOINER_PERSONA, JOINER_NONCE, HOST_NONCE, ADMISSION, 2, "p", "abc".encodeToByteArray(),
        admitted = 9, live = listOf(LiveAdmission(9, 0), LiveAdmission(2, 5)), hostDisplayName = "Hal", hostSessionId = "h-1",
    )

    private suspend fun sign(host: DeviceKey, admission: AdmissionId, admitted: Long, live: List<LiveAdmission>) = HostWelcomeV3.sign(
        host, "room", JOINER, null, null, JOINER_NONCE, HOST_NONCE, admission, null, null, null, admitted, live, "Hal", "h-1",
    )

    private companion object {
        const val TAG = "kuilt/welcome"
        // wire vectors: welcome
        const val TAG_HEX = "6b75696c742f77656c636f6d65"
        const val HASH_A = "a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebf"
        const val HASH_B = "c0c1c2c3c4c5c6c7c8c9cacbcccdcecfd0d1d2d3d4d5d6d7d8d9dadbdcdddedf"
        const val JOINER_NONCE_HEX = "202122232425262728292a2b2c2d2e2f"
        const val HOST_NONCE_HEX = "303132333435363738393a3b3c3d3e3f"
        const val ABC_SHA256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val JOINER = DidKey.ofCompressedPoint(OTHER_POINT_HEX.hexToByteArray())
        val HOST_PERSONA = PersonaId.of(StatementHash(HASH_A.hexToByteArray()))
        val JOINER_PERSONA = PersonaId.of(StatementHash(HASH_B.hexToByteArray()))
        val JOINER_NONCE = countingBytes(0x20, 16)
        val HOST_NONCE = countingBytes(0x30, 16)

        const val HEAD = "000d" + TAG_HEX + "03" + // tag, version
            "0004" + "726f6f6d" + // room id "room"
            "0021" + GENERATOR_COMPRESSED_HEX + // host key
            "0021" + OTHER_POINT_HEX // joiner key
        const val EXCHANGE = "0010" + JOINER_NONCE_HEX + "0010" + HOST_NONCE_HEX +
            "0010" + RUN_HEX // run
        const val HOST = "0003" + "48616c" + // host display name "Hal"
            "0003" + "682d31" // host session id "h-1"
        const val ADMITTED_HEX = "0008" + "0000000000000009" // nine admissions so far
        const val LIVE_HEX = "0018" + // two live
            "0000000000000002" + "00000005" + // admission 2, last notice 5
            "0000000000000009" + "00000000" // admission 9, no notice
        const val FULL = HEAD +
            "0020" + HASH_A + // host persona
            "0020" + HASH_B + // joiner persona
            EXCHANGE +
            "0008" + "0000000000000007" + // the joiner's own admission, 7
            "0001" + "02" + // return kind
            "0002" + "01" + "70" + // previous peer id: present, "p"
            "0020" + ABC_SHA256 + // grant digest
            ADMITTED_HEX +
            LIVE_HEX +
            HOST
        const val PLAIN = HEAD + "0000" + "0000" + EXCHANGE +
            "0008" + "0000000000000001" + // own admission, 1
            "0000" + "0000" + "0000" +
            "0008" + "0000000000000001" + // one admission so far
            "0000" + // nobody else
            HOST
        // not wire vectors: made up for a test, or broken on purpose
    }
}
