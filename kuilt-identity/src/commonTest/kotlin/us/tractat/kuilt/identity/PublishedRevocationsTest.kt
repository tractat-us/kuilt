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
 * A person's signed list of agent cutoffs: a `kuilt/revocations` v1 layout. The golden layouts are
 * written out by hand, field by field, never derived from the encoder, and every refusal sits beside a
 * control of the same shape that is accepted, so a decoder that refused everything could not pass.
 */
class PublishedRevocationsTest {
    @Test
    fun layoutIsTheDocumentedBytes() = runTest {
        // Given out of order: the encoder sorts the agents by their hash.
        val list = PublishedRevocations.issue(FixedKey(SIGNER), PERSON, linkedMapOf(PERSONA_C to HOUR_LATER, PERSONA_B to CUTOFF))
        val (layout, signature) = assertNotNull(Layout.split(list.wire))
        assertAll(
            { assertEquals(LIST_LAYOUT, layout.toHexString()) },
            { assertContentEquals(FixedKey.SIGNATURE, signature, "the signature follows the layout") },
            { assertEquals(list, PublishedRevocations.decode(LIST_LAYOUT.hexToByteArray() + FixedKey.SIGNATURE), "the documented bytes decode to this list") },
            { assertEquals(PERSON, list.issuer) },
            { assertEquals(listOf(PERSONA_B to CUTOFF, PERSONA_C to HOUR_LATER), list.cutoffs.toList(), "the cutoffs, in their wire order") },
        )
    }

    @Test
    fun anEmptyListIsTheBareHeader() = runTest {
        // "My revocations reach you": a statement of its own, so it must have one encoding too.
        val list = PublishedRevocations.issue(FixedKey(SIGNER), PERSON, emptyMap())
        val (layout, _) = assertNotNull(Layout.split(list.wire))
        assertAll(
            { assertEquals(EMPTY_LAYOUT, layout.toHexString()) },
            { assertEquals(emptyMap(), assertNotNull(PublishedRevocations.decode(list.wire)).cutoffs) },
        )
    }

    @Test
    fun decodeRefusesWhatIssueWouldNotWrite() {
        fun decodes(list: String = LIST, issuer: String = ISSUER_FIELD, version: Int = 1, tag: String = "kuilt/revocations") =
            PublishedRevocations.decode(Layout.encode(tag, version, listOf(issuer.hexToByteArray(), list.hexToByteArray())) + FixedKey.SIGNATURE) != null
        val keyEntry = "01" + "0021" + EVEN_POINT + CUTOFF_HEX
        assertAll(
            { assertTrue(decodes(), "control: the documented list") },
            { assertTrue(decodes(list = KRL_V2), "control: the empty list") },
            { assertFalse(decodes(version = 2), "another version") },
            { assertFalse(decodes(tag = "kuilt/grant", version = 2), "another tag") },
            { assertFalse(decodes(issuer = "01$EVEN_POINT"), "a key issuer: only a persona revokes its delegations") },
            { assertFalse(decodes(list = "4b524c01"), "a v1 list, which holds keys alone") },
            { assertFalse(decodes(list = KRL_V2 + keyEntry), "a key in the list") },
            { assertFalse(decodes(list = KRL_V2 + ENTRY_C + ENTRY_B), "agents out of order") },
            { assertFalse(decodes(list = KRL_V2 + ENTRY_B + ENTRY_B), "an agent twice") },
            { assertFalse(decodes(list = LIST + "00"), "a trailing byte") },
            { assertFalse(decodes(list = KRL_V2 + "02" + "0020" + HASH_A + CUTOFF_HEX), "a cutoff for the issuer's own persona") },
            { assertFalse(decodes(list = KRL_V2 + "03" + "0020" + HASH_B + CUTOFF_HEX), "an arm this build does not know") },
            { assertNull(PublishedRevocations.decode(ByteArray(Layout.SIGNATURE_SIZE - 1)), "shorter than a signature") },
        )
    }

    @Test
    fun aListALaterBuildWroteStillNamesItsIssuer() {
        // A verifier must tell a list it cannot read from one that is not a list at all: the first is
        // its person speaking, and makes the person not heard; the second says nothing.
        val later = Layout.encode(
            "kuilt/revocations",
            1,
            listOf(ISSUER_FIELD.hexToByteArray(), (KRL_V2 + "03" + "0020" + HASH_B + CUTOFF_HEX).hexToByteArray()),
        ) + FixedKey.SIGNATURE
        val read = assertNotNull(PublishedRevocations.read(later), "the outside reads")
        val good = assertNotNull(PublishedRevocations.read(LIST_LAYOUT.hexToByteArray() + FixedKey.SIGNATURE))
        assertAll(
            { assertEquals(PERSON, read.issuer) },
            { assertNull(read.cutoffs, "the list does not") },
            { assertEquals(mapOf(PERSONA_B to CUTOFF, PERSONA_C to HOUR_LATER), good.cutoffs, "control: a list it reads") },
            { assertNull(PublishedRevocations.read(ByteArray(80)), "not a list at all") },
        )
    }

    @Test
    fun aLaterVersionStillNamesItsIssuer() {
        // The rule v1 freezes for every later version: field 0 is the issuer, and the signature trails
        // the layout. So a v1 verifier shown a later list still knows whose it is, and fails closed.
        val later = LATER_LAYOUT.hexToByteArray() + FixedKey.SIGNATURE
        val read = assertNotNull(PublishedRevocations.read(later), "the outside of a version-2 list reads")
        fun withVersion(version: String) = (LATER_LAYOUT.substring(0, 38) + version + LATER_LAYOUT.substring(40)).hexToByteArray() + FixedKey.SIGNATURE
        val keyIssuer = ("0011" + TAG_HEX + "02" + "0022" + "01" + EVEN_POINT + "0003" + "c0ffee").hexToByteArray() + FixedKey.SIGNATURE
        val noField = ("0011" + TAG_HEX + "02").hexToByteArray() + FixedKey.SIGNATURE
        val otherTag = ("000b" + "6b75696c742f6772616e74" + LATER_LAYOUT.substring(38)).hexToByteArray() + FixedKey.SIGNATURE
        assertAll(
            { assertEquals(PERSON, read.issuer, "its issuer") },
            { assertNull(read.cutoffs, "and no cutoffs this build can read") },
            { assertNull(PublishedRevocations.decode(later), "so it is not a list this build decodes") },
            { assertNotNull(PublishedRevocations.read(withVersion("ff")), "control: version 255 the same") },
            { assertNull(PublishedRevocations.read(withVersion("00")), "version 0 is not a later one") },
            { assertNull(PublishedRevocations.read(keyIssuer), "a key where the issuer goes") },
            { assertNull(PublishedRevocations.read(noField), "no issuer at all") },
            { assertNull(PublishedRevocations.read(otherTag), "another tag") },
        )
    }

    @Test
    fun theSignatureCoversTheWholeList() = runTest {
        val device = DeviceKey.generate()
        val issuer = GrantAuthority.Persona(PERSONA_A, device.id)
        val list = PublishedRevocations.issue(device, issuer, mapOf(PERSONA_B to CUTOFF))
        // The cutoff's last byte, inside the signed layout.
        val cutoffAt = list.wire.size - Layout.SIGNATURE_SIZE - 1
        val moved = assertNotNull(PublishedRevocations.decode(list.wire.also { it[cutoffAt] = (it[cutoffAt] + 1).toByte() }), "rig: still a list")
        val v1 = list.isSignedByIssuer()
        val v2 = moved.isSignedByIssuer()
        assertAll(
            { assertTrue(v1, "control: as signed") },
            { assertEquals(CUTOFF + 1, moved.cutoffs[PERSONA_B], "rig: the cutoff moved") },
            { assertFalse(v2, "a cutoff moved after signing") },
        )
    }

    @Test
    fun issueRefusesAnotherSignerAndTheIssuersOwnPersona() = runTest {
        val e1 = assertFailsWith<IllegalArgumentException> { PublishedRevocations.issue(FixedKey(OTHER_KEY), PERSON, emptyMap()) }
        val e2 = assertFailsWith<IllegalArgumentException> { PublishedRevocations.issue(FixedKey(SIGNER), PERSON, mapOf(PERSONA_A to CUTOFF)) }
        val ok = PublishedRevocations.issue(FixedKey(SIGNER), PERSON, mapOf(PERSONA_B to CUTOFF))
        assertAll(
            { assertTrue(e1.message.orEmpty().contains("signer")) },
            { assertTrue(e2.message.orEmpty().contains("itself")) },
            { assertEquals(mapOf(PERSONA_B to CUTOFF), ok.cutoffs, "control") },
        )
    }

    /** A key whose name is fixed and whose "signature" is a constant, so a layout can be a golden vector. */
    private class FixedKey(override val id: DidKey) : DeviceKey {
        @IdentityInternalApi
        override suspend fun sign(message: ByteArray): ByteArray = SIGNATURE.copyOf()

        companion object {
            val SIGNATURE = ByteArray(Layout.SIGNATURE_SIZE) { 0x5a }
        }
    }

    private companion object {
        // wire vectors: published revocations
        /** The two fixed points of `CompressedPointProbeTest`, one of each parity. */
        const val EVEN_POINT = "02bb5e9f71cd43e4452723479973d0326f901ed963fee59f419bba6cd8649ffb17"
        const val ODD_POINT = "0339a9e222559fa1d3da385b00368b9d29258895752e83e3f9d34dfd29d957e296"
        val SIGNER = DidKey.ofCompressedPoint(EVEN_POINT.hexToByteArray())
        val OTHER_KEY = DidKey.ofCompressedPoint(ODD_POINT.hexToByteArray())

        /** Three inception hashes, fixed by hand, as in `GrantTest`. */
        const val HASH_A = "a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebf"
        const val HASH_B = "c0c1c2c3c4c5c6c7c8c9cacbcccdcecfd0d1d2d3d4d5d6d7d8d9dadbdcdddedf"
        const val HASH_C = "e0e1e2e3e4e5e6e7e8e9eaebecedeeeff0f1f2f3f4f5f6f7f8f9fafbfcfdfeff"
        val PERSONA_A = PersonaId.of(StatementHash(HASH_A.hexToByteArray()))
        val PERSONA_B = PersonaId.of(StatementHash(HASH_B.hexToByteArray()))
        val PERSONA_C = PersonaId.of(StatementHash(HASH_C.hexToByteArray()))
        val PERSON = GrantAuthority.Persona(PERSONA_A, SIGNER)

        const val CUTOFF = 1_700_000_000_001L
        const val CUTOFF_HEX = "0000018bcfe56801"
        const val HOUR_LATER = 1_700_000_000_000L + 3_600_000L

        const val ISSUER_FIELD = "02$EVEN_POINT$HASH_A"
        const val KRL_V2 = "4b524c02" // "KRL", version 2
        const val ENTRY_B = "02" + "0020" + HASH_B + CUTOFF_HEX // a persona, 32 bytes, B's hash, its cutoff
        const val ENTRY_C = "02" + "0020" + HASH_C + "0000018bd01c5680" // C's, an hour after 1 700 000 000 000 ms
        const val LIST = KRL_V2 + ENTRY_B + ENTRY_C

        /** Person A, through its key, cuts off agent B from a millisecond past 1 700 000 000 000, and agent C an hour later. */
        const val LIST_LAYOUT =
            "0011" + "6b75696c742f7265766f636174696f6e73" + // tag length, "kuilt/revocations"
                "01" + // version 1
                "0042" + "02" + EVEN_POINT + HASH_A + // issuer: a persona, the signer's point, then the persona's hash
                "005a" + "4b524c02" + // list: 90 bytes, "KRL" and version 2, then each agent in hash order
                "02" + "0020" + HASH_B + "0000018bcfe56801" + // persona B, cutoff 1 700 000 000 001
                "02" + "0020" + HASH_C + "0000018bd01c5680" // persona C, cutoff an hour after 1 700 000 000 000

        const val TAG_HEX = "6b75696c742f7265766f636174696f6e73" // "kuilt/revocations"

        /** A version-2 list as a later build might write it: the frozen issuer field, then fields of its own. */
        const val LATER_LAYOUT =
            "0011" + TAG_HEX +
                "02" + // version 2
                "0042" + "02" + EVEN_POINT + HASH_A + // issuer, as in every version: frozen by v1
                "0003" + "c0ffee" // whatever version 2 says

        /** The same person, with no agent cut off. */
        const val EMPTY_LAYOUT =
            "0011" + "6b75696c742f7265766f636174696f6e73" +
                "01" +
                "0042" + "02" + EVEN_POINT + HASH_A +
                "0004" + "4b524c02"
        // not wire vectors: made up for a test, or broken on purpose
    }
}
