package us.tractat.kuilt.identity

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A key's first byte names its algorithm (personas spec § Crypto agility, A1 and A2): golden wires
 * with one lead byte changed, in each key field of each kind, and the reason decode gives for each.
 *
 * Every base wire is written out byte for byte from the layout rules, the same bytes the golden
 * vectors in [PersonaIdTest] and [PersonaStatementsTest] pin, and nothing here is re-signed: decode
 * checks bytes only, so a placeholder signature is enough. The control, [everyBaseWireDecodes], shows
 * each wire decodes untouched, so a refusal below is the changed byte's doing.
 */
class StatementKeyTagTest {
    @Test
    fun everyBaseWireDecodes() {
        assertAll(
            *FIELDS.map { field ->
                { assertDecodes(field.base(), field.name) }
            }.toTypedArray(),
            { assertEquals(11, FIELDS.size, "rig: one entry per key field A1 lists") },
        )
    }

    @Test
    fun eachUnassignedLeadByteInEachKeyFieldIsUnsupportedAlgorithm() {
        val wrong = FIELDS.flatMap { field ->
            UNASSIGNED.mapNotNull { lead ->
                val reason = reasonOf(field.withLead(lead))
                if (reason == StatementRefusal.UnsupportedAlgorithm) null else "${field.name} led by ${lead.hex()}: $reason"
            }
        }
        assertAll(
            { assertEquals(249, UNASSIGNED.size, "rig: every byte but the seven A1 assigns") },
            { assertTrue(wrong.isEmpty(), "${wrong.size} of ${FIELDS.size * UNASSIGNED.size}, first: ${wrong.take(3)}") },
        )
    }

    @Test
    fun digestReferenceIsUnsupportedAlgorithm() {
        assertAll(
            *FIELDS.map { field ->
                { assertEquals(StatementRefusal.UnsupportedAlgorithm, reasonOf(field.withLead(DIGEST_REFERENCE)), field.name) }
            }.toTypedArray(),
        )
    }

    @Test
    fun neverATagLeadByteIsMalformed() {
        assertAll(
            *FIELDS.flatMap { field ->
                NEVER_A_TAG.map { lead ->
                    { assertEquals(StatementRefusal.Malformed, reasonOf(field.withLead(lead)), "${field.name} led by ${lead.hex()}") }
                }
            }.toTypedArray(),
        )
    }

    /**
     * `0x04` is P-256 uncompressed, a `SealPublicKey`, never a persona signing key: an assigned tag
     * this build cannot read in a persona key field, so the spec's principle makes it
     * [StatementRefusal.UnsupportedAlgorithm], as `:kuilt-seal` refuses `0x02`/`0x03`.
     */
    @Test
    fun anUncompressedPointLeadIsUnsupportedAlgorithm() {
        assertAll(
            *FIELDS.map { field ->
                { assertEquals(StatementRefusal.UnsupportedAlgorithm, reasonOf(field.withLead(UNCOMPRESSED)), field.name) }
            }.toTypedArray(),
        )
    }

    /**
     * A2: a sealing key refuses every lead but `0x02`/`0x03` as [StatementRefusal.UnsupportedAlgorithm],
     * except the never-tags, which are malformed. `0x04` at its own 65 bytes, a real `SealPublicKey`'s
     * form, is refused the same way.
     */
    @Test
    fun sealingKeyWithAnotherLeadByteIsUnsupportedAlgorithm() {
        val sealingFields = FIELDS.filter { "sealing key" in it.name }
        val other = (0..255).filter { it != 0x02 && it != 0x03 && it !in NEVER_A_TAG }
        val wrong = sealingFields.flatMap { field ->
            other.mapNotNull { lead ->
                val reason = reasonOf(field.withLead(lead))
                if (reason == StatementRefusal.UnsupportedAlgorithm) null else "${field.name} led by ${lead.hex()}: $reason"
            }
        }
        val uncompressed = "04" + "ab".repeat(64)
        assertAll(
            { assertEquals(2, sealingFields.size, "rig: the inception's and the endorsement's") },
            { assertEquals(251, other.size, "rig: every lead but 0x02, 0x03 and the never-tags") },
            { assertTrue(wrong.isEmpty(), "${wrong.size} of ${sealingFields.size * other.size}, first: ${wrong.take(3)}") },
            *sealingFields.map { field ->
                { assertEquals(StatementRefusal.UnsupportedAlgorithm, reasonOf(field.withIntroduction(uncompressed)), "${field.name}: a 65-byte 0x04 point") }
            }.toTypedArray(),
        )
    }

    @Test
    fun unknownSignatureKindIsUnsupportedAlgorithm() {
        // Inception's signer list: count, the proposer's point, then the kind byte.
        val before = INCEPTION_LAYOUT + "0001" + GENERATOR_COMPRESSED_HEX
        val after = "0040" + "5a".repeat(64)
        // 0x01 is P-256 and 0x02 WebAuthn; every other byte is a kind this build does not know.
        val unknown = (0..255).filter { it != 0x01 && it != 0x02 }
        val wrong = unknown.mapNotNull { kind ->
            val reason = reasonOf((before + kind.hex() + after).hexToByteArray())
            if (reason == StatementRefusal.UnsupportedAlgorithm) null else "kind ${kind.hex()}: $reason"
        }
        assertAll(
            { assertDecodes((before + "01" + after).hexToByteArray(), "the control") },
            { assertTrue(wrong.isEmpty(), "${wrong.size} of ${unknown.size}, first: ${wrong.take(3)}") },
        )
    }

    /**
     * The additive promise: an introduction is framed by its own length, so a later algorithm's key
     * is longer than 33 bytes there, and every introduction reads the tag before the length. A
     * reference is fixed at 33 and never is. The readable tag at a wrong length, and an empty
     * introduction, are the controls: those are malformed.
     */
    @Test
    fun aLaterKeyAtItsOwnLengthIsUnsupportedAlgorithmOnlyInAnIntroduction() {
        val introductions = FIELDS.filter { it.introduction }
        val laterKey = "05" + "ab".repeat(99)
        fun revoking(field: String) = (REVOKE_BEFORE_KEY + field + REVOKE_AFTER_KEY + signerList(GENERATOR_COMPRESSED_HEX)).hexToByteArray()
        assertAll(
            { assertEquals(5, introductions.size, "rig: the five introductions A1 lists") },
            *introductions.flatMap { field ->
                listOf(
                    { assertEquals(StatementRefusal.UnsupportedAlgorithm, reasonOf(field.withIntroduction(laterKey)), "${field.name}: 100 bytes led by 0x05") },
                    { assertEquals(StatementRefusal.Malformed, reasonOf(field.withIntroduction("02" + "ab".repeat(99))), "${field.name}: 0x02 at 100 bytes") },
                    { assertEquals(StatementRefusal.Malformed, reasonOf(field.withIntroduction("")), "${field.name}: empty") },
                )
            }.toTypedArray(),
            { assertEquals(StatementRefusal.Malformed, reasonOf(revoking("0064$laterKey")), "a revoked key is a reference: 33 bytes") },
            { assertDecodes(revoking("0021" + "02" + "77".repeat(32)), "the control") },
        )
    }

    /**
     * One key field of one base wire: the key's 33 bytes sit between [before] and [after]. An
     * [introduction]'s [before] ends with its own `u16` length, `0021`.
     */
    private class KeyField(val name: String, val before: String, val point: String, val after: String, val introduction: Boolean = false) {
        fun base(): ByteArray = (before + point + after).hexToByteArray()

        fun withLead(lead: Int): ByteArray = (before + lead.hex() + point.drop(2) + after).hexToByteArray()

        /** This introduction with [keyHex] in place of the key, its length prefix rewritten to fit. */
        fun withIntroduction(keyHex: String): ByteArray {
            check(introduction && before.endsWith("0021")) { "$name is not an introduction" }
            return (before.dropLast(4) + (keyHex.length / 2).toString(16).padStart(4, '0') + keyHex + after).hexToByteArray()
        }
    }

    private companion object {
        /** The bytes A1 assigns: P-256 compressed, uncompressed, the digest reference, and the three never-tags. */
        const val DIGEST_REFERENCE = 0x01
        const val UNCOMPRESSED = 0x04
        val NEVER_A_TAG = listOf(0x00, 0x06, 0x07)
        val UNASSIGNED = (0..255).filter { it !in setOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x06, 0x07) }

        fun Int.hex(): String = toString(16).padStart(2, '0')

        fun assertDecodes(wire: ByteArray, what: String) {
            assertIs<StatementDecoding.Decoded>(PersonaStatement.decodeOrRefusal(wire), what)
        }

        fun reasonOf(wire: ByteArray): StatementRefusal? =
            (PersonaStatement.decodeOrRefusal(wire) as? StatementDecoding.Refused)?.reason

        // wire vectors: where the keys are in the persona statements
        /** One placeholder P-256 signature by [proposerHex]. */
        fun signerList(proposerHex: String): String = "0001" + proposerHex + "01" + "0040" + "5a".repeat(64)

        const val EVEN_HEX: String = "02" + "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20"
        const val OTHER_HEX: String = "02" + "7777777777777777777777777777777777777777777777777777777777777777"
        const val THIRD_HEX: String = "03" + "7878787878787878787878787878787878787878787878787878787878787878"
        const val SEALING_HEX: String = "02" + "5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a"
        const val PERSONA_FIELD: String = "0020808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f"

        // The inception of PersonaIdTest's golden vector: first key and sealing key both G.
        const val INCEPTION_HEAD: String = "000d6b75696c742f706572736f6e6101" + "000101" + "0029"
        const val INCEPTION_TAIL: String = "0000" + "0010" + "000102030405060708090a0b0c0d0e0f" + "0000"
        const val INCEPTION_LAYOUT: String = INCEPTION_HEAD + GENERATOR_COMPRESSED_HEX + "0000000000000001" + "0000" + "0000" +
            "0021" + GENERATOR_COMPRESSED_HEX + "0021" + GENERATOR_COMPRESSED_HEX + INCEPTION_TAIL

        // PersonaStatementsTest's device-signed causal block: dot (G, 2), prev 0x44…, context (EVEN, 0), (G, 1).
        const val DOT_BEFORE: String = "000101" + "0029"
        const val DOT_AFTER: String = "0000000000000002" + "0020" + "4444444444444444444444444444444444444444444444444444444444444444" + "0092"
        const val ENTRY_0_AFTER: String = "0000000000000000" + "3333333333333333333333333333333333333333333333333333333333333333"
        const val ENTRY_1_AFTER: String = "0000000000000001" + "4444444444444444444444444444444444444444444444444444444444444444"
        const val CAUSAL: String = DOT_BEFORE + GENERATOR_COMPRESSED_HEX + DOT_AFTER + EVEN_HEX + ENTRY_0_AFTER + GENERATOR_COMPRESSED_HEX + ENTRY_1_AFTER

        const val ENDORSE_HEAD: String = "00156b75696c742f706572736f6e612d656e646f72736501" + PERSONA_FIELD
        const val ENDORSE_LAYOUT_BEFORE_KEY: String = ENDORSE_HEAD + CAUSAL
        const val ENDORSE_LAYOUT_AFTER_KEY: String = "0021" + SEALING_HEX + "000101"

        const val REVOKE_HEAD: String = "00146b75696c742f706572736f6e612d7265766f6b6501" + PERSONA_FIELD
        const val REVOKE_BEFORE_KEY: String = REVOKE_HEAD + CAUSAL
        const val REVOKE_AFTER_KEY: String = "0042" + EVEN_HEX + THIRD_HEX

        // PersonaStatementsTest's recovery-signed revocation: EVEN reveals itself, context (G, 2).
        const val RECOVERY_BEFORE_SIGNER: String = REVOKE_HEAD + "000102" + "0021"
        const val RECOVERY_AFTER_SIGNER: String = "0049" + GENERATOR_COMPRESSED_HEX + "0000000000000002" + "5555555555555555555555555555555555555555555555555555555555555555" +
            "0021" + GENERATOR_COMPRESSED_HEX + "0000"

        val FIELDS: List<KeyField> = listOf(
            // References, 33 bytes at a fixed width.
            KeyField("the dot's key", ENDORSE_HEAD + DOT_BEFORE, GENERATOR_COMPRESSED_HEX, DOT_AFTER + EVEN_HEX + ENTRY_0_AFTER + GENERATOR_COMPRESSED_HEX + ENTRY_1_AFTER + "0021" + OTHER_HEX + ENDORSE_LAYOUT_AFTER_KEY + signerList(GENERATOR_COMPRESSED_HEX)),
            KeyField("a context entry's key", ENDORSE_HEAD + DOT_BEFORE + GENERATOR_COMPRESSED_HEX + DOT_AFTER, EVEN_HEX, ENTRY_0_AFTER + GENERATOR_COMPRESSED_HEX + ENTRY_1_AFTER + "0021" + OTHER_HEX + ENDORSE_LAYOUT_AFTER_KEY + signerList(GENERATOR_COMPRESSED_HEX)),
            KeyField("a revocation's revoked key", REVOKE_BEFORE_KEY + "0021", OTHER_HEX, REVOKE_AFTER_KEY + signerList(GENERATOR_COMPRESSED_HEX)),
            KeyField("a revocation's first kept key", REVOKE_BEFORE_KEY + "0021" + OTHER_HEX + "0042", EVEN_HEX, THIRD_HEX + signerList(GENERATOR_COMPRESSED_HEX)),
            KeyField("a revocation's last kept key", REVOKE_BEFORE_KEY + "0021" + OTHER_HEX + "0042" + EVEN_HEX, THIRD_HEX, signerList(GENERATOR_COMPRESSED_HEX)),
            KeyField("a signer-list signer", INCEPTION_LAYOUT + "0001", GENERATOR_COMPRESSED_HEX, "01" + "0040" + "5a".repeat(64)),
            // Introductions, each its own u16-framed field.
            KeyField(
                "an inception's first key",
                INCEPTION_HEAD + GENERATOR_COMPRESSED_HEX + "0000000000000001" + "0000" + "0000" + "0021",
                GENERATOR_COMPRESSED_HEX,
                "0021" + GENERATOR_COMPRESSED_HEX + INCEPTION_TAIL + signerList(GENERATOR_COMPRESSED_HEX),
                introduction = true,
            ),
            KeyField(
                "an inception's sealing key",
                INCEPTION_HEAD + GENERATOR_COMPRESSED_HEX + "0000000000000001" + "0000" + "0000" + "0021" + GENERATOR_COMPRESSED_HEX + "0021",
                GENERATOR_COMPRESSED_HEX,
                INCEPTION_TAIL + signerList(GENERATOR_COMPRESSED_HEX),
                introduction = true,
            ),
            KeyField("an endorsement's endorsed key", ENDORSE_LAYOUT_BEFORE_KEY + "0021", OTHER_HEX, ENDORSE_LAYOUT_AFTER_KEY + signerList(GENERATOR_COMPRESSED_HEX), introduction = true),
            KeyField("an endorsement's sealing key", ENDORSE_LAYOUT_BEFORE_KEY + "0021" + OTHER_HEX + "0021", SEALING_HEX, "000101" + signerList(GENERATOR_COMPRESSED_HEX), introduction = true),
            KeyField("a recovery-signed statement's signer", RECOVERY_BEFORE_SIGNER, EVEN_HEX, RECOVERY_AFTER_SIGNER + signerList(EVEN_HEX), introduction = true),
        )
        // end of wire vectors
    }
}
