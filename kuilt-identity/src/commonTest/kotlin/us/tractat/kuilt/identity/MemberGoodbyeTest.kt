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
 * A member's signed goodbye (#4426). The golden vector is written out by hand, field by field, and never
 * derived from the encoder. Every refusal carries a control that is accepted.
 */
class MemberGoodbyeTest {
    @Test
    fun layoutIsTheDocumentedBytes() = runTest {
        val member = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)
        val goodbye = MemberGoodbye.sign(member, "room", HOST, NONCE, ADMISSION)
        val decoded = assertNotNull(MemberGoodbye.decode((SEATED + SOLE_SIGNER_HEX).hexToByteArray()))
        assertAll(
            { assertEquals(SEATED + SOLE_SIGNER_HEX, goodbye.wire.toHexString(), "the wire is the layout, then the signer list") },
            { assertEquals(SEATED, member.signed.single().toHexString(), "the signer was handed the layout itself, once") },
            { assertEquals(goodbye, decoded, "the vector decodes to the goodbye that was signed") },
            { assertEquals("room", decoded.roomId) },
            { assertEquals(HOST, decoded.hostKey) },
            { assertEquals(GENERATOR_KEY, decoded.memberKey) },
            { assertEquals(NONCE.toHexString(), decoded.joinerNonce.toHexString()) },
            { assertEquals(ADMISSION, decoded.admission) },
        )
    }

    /** A joiner that leaves before its Welcome names no admission, and both fields are empty. */
    @Test
    fun aGoodbyeBeforeTheWelcomeNamesNoAdmission() = runTest {
        val goodbye = MemberGoodbye.sign(FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE), "room", HOST, NONCE, admission = null)
        assertAll(
            { assertEquals(HEAD + "0000" + "0000" + SOLE_SIGNER_HEX, goodbye.wire.toHexString()) },
            { assertNull(goodbye.admission) },
        )
    }

    @Test
    fun everyFieldIsSigned() = runTest {
        val goodbye = MemberGoodbye.sign(DeviceKey.generate(), "room", HOST, NONCE, ADMISSION)
        val changes = mapOf(
            0 to "roon".encodeToByteArray(),
            1 to GENERATOR_COMPRESSED_HEX.hexToByteArray(),
            3 to countingBytes(0x21, 16),
            4 to countingBytes(0x11, 16),
            5 to StatementCodec.int64(8),
        )
        assertEachChangeUnsigns(goodbye.wire, "kuilt/goodbye", 1, 6, changes) { MemberGoodbye.decode(it)?.isSignedByMember(KeyScheme.P256) }
    }

    /** The host's own key signs no goodbye for a member: the control is the member signing. */
    @Test
    fun aGoodbyeSignedByAnotherKeyDoesNotVerify() = runTest {
        val member = DeviceKey.generate()
        val forged = MemberGoodbye.sign(Impostor(member.id, DeviceKey.generate()), "room", HOST, NONCE, ADMISSION)
        val honest = MemberGoodbye.sign(member, "room", HOST, NONCE, ADMISSION)
        val verdicts = listOf(forged, honest).map { it.isSignedByMember(KeyScheme.P256) }
        assertAll(
            { assertEquals(member.id, forged.memberKey, "rig: the forgery names the member") },
            { assertEquals(listOf(false, true), verdicts, "the forgery fails, and the control verifies") },
        )
    }

    @Test
    fun whatItCouldNotHaveWrittenDoesNotDecode() {
        fun decodes(layout: String, signers: String = SOLE_SIGNER_HEX) = MemberGoodbye.decode((layout + signers).hexToByteArray()) != null
        val refused = mapOf(
            "a run and no admission" to HEAD + "0010" + RUN_HEX + "0000",
            "an admission and no run" to HEAD + "0000" + "0008" + "0000000000000007",
            "admission 0" to HEAD + "0010" + RUN_HEX + "0008" + "0000000000000000",
            "a nonce of 15 bytes" to SEATED.swap("0010" + NONCE_HEX, "000f" + NONCE_HEX.drop(2)),
            "no nonce" to SEATED.swap("0010" + NONCE_HEX, "0000"),
            "another version" to SEATED.swap(TAG_HEX + "01", TAG_HEX + "02"),
        )
        assertAll(
            { assertTrue(decodes(SEATED), "control: with an admission") },
            { assertTrue(decodes(HEAD + "0000" + "0000"), "control: with none") },
            { assertTrue(!decodes(SEATED, SOLE_SIGNER_HEX.swap(GENERATOR_COMPRESSED_HEX, OTHER_POINT_HEX)), "signed by the host key it names, not the member's") },
            *refused.map { (what, layout) -> { assertTrue(!decodes(layout), what) } }.toTypedArray(),
        )
    }

    @Test
    fun aNonceOfAnotherWidthIsNotSigned() = runTest {
        val refusal = refusalOf { MemberGoodbye.sign(FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE), "room", HOST, ByteArray(15), ADMISSION) }
        assertTrue(refusal?.message.orEmpty().contains("nonce"), "$refusal")
    }

    private companion object {
        // wire vectors: goodbye
        const val TAG_HEX = "6b75696c742f676f6f64627965"
        const val NONCE_HEX = "202122232425262728292a2b2c2d2e2f"
        val NONCE = countingBytes(0x20, 16)
        val HOST = DidKey.ofCompressedPoint(OTHER_POINT_HEX.hexToByteArray())
        const val HEAD = "000d" + TAG_HEX + "01" + // tag "kuilt/goodbye", version
            "0004" + "726f6f6d" + // room id "room"
            "0021" + OTHER_POINT_HEX + // host key
            "0021" + GENERATOR_COMPRESSED_HEX + // member key
            "0010" + NONCE_HEX // joiner nonce
        const val SEATED = HEAD + "0010" + RUN_HEX + "0008" + "0000000000000007" // run, admission 7
        // not wire vectors: made up for a test, or broken on purpose
    }
}
