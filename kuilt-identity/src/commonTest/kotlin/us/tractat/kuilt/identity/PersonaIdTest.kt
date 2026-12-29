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

// not wire vectors: made up for a test, or broken on purpose

/**
 * A persona's name: `persona:z` and the base58btc of its inception's layout hash. The golden vector's
 * layout is written out field by field, and its hash, id and commitment were computed outside this
 * code base (Python's `hashlib` and a hand-written base58), never derived from the encoder.
 */
class PersonaIdTest {
    @Test
    fun personaIdIsPrefixPlusBase58OfLayoutHash() = runTest {
        val inception = goldenInception()
        assertAll(
            { assertContentEquals(GOLDEN_LAYOUT.hexToByteArray(), inception.layout) },
            { assertEquals(GOLDEN_HASH, inception.hash.bytes.toHexString()) },
            { assertEquals(GOLDEN_ID, inception.persona.value) },
            { assertEquals(PersonaId.parse(GOLDEN_ID), inception.persona) },
            // The layout is what the signer was handed, byte for byte.
            { assertContentEquals(GOLDEN_LAYOUT.hexToByteArray(), goldenKey.signed.single()) },
        )
    }

    @Test
    fun aLayoutStillCarryingAWitnessCommitmentsFieldDoesNotDecode() = runTest {
        val signatures = goldenInception().signatures
        // The golden layout as it was before the witness-commitments field was dropped: one more
        // empty field between the recovery commitments and the salt.
        val withWitnessField = GOLDEN_LAYOUT.replace(
            "0000" + "0010" + "000102030405060708090a0b0c0d0e0f",
            "0000" + "0000" + "0010" + "000102030405060708090a0b0c0d0e0f",
        )
        assertAll(
            { assertEquals(GOLDEN_LAYOUT.length + 4, withWitnessField.length, "rig: exactly one empty field was added") },
            // The control: the same signer list behind the current layout decodes.
            { assertNotNull(PersonaStatement.decode(PersonaStatementCodec.wire(GOLDEN_LAYOUT.hexToByteArray(), signatures))) },
            { assertNull(PersonaStatement.decode(PersonaStatementCodec.wire(withWitnessField.hexToByteArray(), signatures))) },
        )
    }

    @Test
    fun idIgnoresSignatures() = runTest {
        val placeholder = goldenInception()
        val other = Inception.incept(
            FixedDeviceKey(GENERATOR_KEY, ByteArray(Layout.SIGNATURE_SIZE) { 0x33 }).asStatementSigner(),
            PersonaSealingKey(GENERATOR_COMPRESSED_HEX.hexToByteArray()),
            recoveryCommitments = emptyList(),
            salt = countingBytes(0, Inception.SALT_SIZE),
        )
        assertAll(
            { assertFalse(placeholder.wire.contentEquals(other.wire)) },
            { assertEquals(placeholder.hash, other.hash) },
            { assertEquals(placeholder.persona, other.persona) },
        )
    }

    @Test
    fun parseRefusesWrongPrefixAndBadBase58AndWrongLength() {
        val digits = GOLDEN_ID.removePrefix("persona:z")
        // 31 bytes, and 33: base58 of a hash one byte short and one byte long.
        val short = "persona:z" + Base58.encode(ByteArray(31) { 0x7f })
        val long = "persona:z" + Base58.encode(ByteArray(33) { 0x7f })
        assertAll(
            // The control: the same digits under the right prefix parse.
            { assertEquals(GOLDEN_ID, assertNotNull(PersonaId.parse(GOLDEN_ID)).value) },
            { assertNull(PersonaId.parse("persona:$digits"), "no multibase z") },
            { assertNull(PersonaId.parse("persona:Z$digits"), "a capital Z") },
            { assertNull(PersonaId.parse("did:key:z$digits"), "a did:key prefix") },
            { assertNull(PersonaId.parse(digits), "no prefix at all") },
            { assertNull(PersonaId.parse("persona:z"), "nothing after the prefix") },
            { assertNull(PersonaId.parse("persona:z" + digits.dropLast(1) + "0"), "0 is not base58btc") },
            { assertNull(PersonaId.parse("persona:z" + digits.dropLast(1) + "l"), "l is not base58btc") },
            { assertNull(PersonaId.parse("persona:z" + digits + " "), "a trailing space") },
            { assertNull(PersonaId.parse(short), "31 bytes") },
            { assertNull(PersonaId.parse(long), "33 bytes") },
            { assertNull(PersonaId.parse("persona:z1$digits"), "a leading 1 adds a zero byte: 33 bytes") },
        )
    }

    @Test
    fun parseAcceptsAHashWithLeadingZeroBytes() {
        val hash = StatementHash(ByteArray(StatementHash.SIZE) { if (it < 2) 0 else 0x42 })
        val id = PersonaId.of(hash)
        assertAll(
            { assertEquals("persona:z11", id.value.take(11)) },
            { assertEquals(id, PersonaId.parse(id.value)) },
        )
    }

    @Test
    fun commitmentIsSha256OfKeyThenLengthPrefixedRpIdThenSalt() {
        val salt = countingBytes(0, Inception.SALT_SIZE)
        assertAll(
            // A P-256 key commits with an empty rpId: its length prefix alone, 0x0000.
            { assertEquals(GOLDEN_P256_COMMITMENT, Commitment.of(GENERATOR_KEY, salt).bytes.toHexString()) },
            {
                assertEquals(
                    GOLDEN_P256_COMMITMENT,
                    Commitment.of(CommittedKey(GENERATOR_KEY, SignatureKind.P256, rpId = ""), salt).bytes.toHexString(),
                )
            },
            {
                assertEquals(
                    GOLDEN_WEBAUTHN_COMMITMENT,
                    Commitment.of(CommittedKey(GENERATOR_KEY, SignatureKind.WebAuthn, rpId = "example.com"), salt).bytes.toHexString(),
                )
            },
        )
    }

    @Test
    fun oneKeyAndSaltUnderTwoRpIdsGiveTwoCommitments() {
        val salt = countingBytes(0, Inception.SALT_SIZE)
        val com = Commitment.of(CommittedKey(GENERATOR_KEY, SignatureKind.WebAuthn, rpId = "example.com"), salt)
        val org = Commitment.of(CommittedKey(GENERATOR_KEY, SignatureKind.WebAuthn, rpId = "example.org"), salt)
        val p256 = Commitment.of(GENERATOR_KEY, salt)
        assertAll(
            { assertEquals(GOLDEN_WEBAUTHN_ORG_COMMITMENT, org.bytes.toHexString()) },
            { assertNotEquals(com, org) },
            { assertNotEquals(com, p256) },
            { assertNotEquals(org, p256) },
        )
    }

    @Test
    fun committedKeyRpIdIsEmptyExactlyForP256AndBounded() {
        val atBound = "a".repeat(CommittedKey.MAX_RP_ID_SIZE)
        assertAll(
            // The controls: the accepted shapes, the longest rpId included.
            { CommittedKey(GENERATOR_KEY, SignatureKind.P256, rpId = "") },
            { CommittedKey(GENERATOR_KEY, SignatureKind.WebAuthn, rpId = "example.com") },
            { assertEquals(atBound, CommittedKey(GENERATOR_KEY, SignatureKind.WebAuthn, rpId = atBound).rpId) },
            { assertFailsWith<IllegalArgumentException> { CommittedKey(GENERATOR_KEY, SignatureKind.P256, rpId = "example.com") } },
            { assertFailsWith<IllegalArgumentException> { CommittedKey(GENERATOR_KEY, SignatureKind.WebAuthn, rpId = "") } },
            { assertFailsWith<IllegalArgumentException> { CommittedKey(GENERATOR_KEY, SignatureKind.WebAuthn, rpId = atBound + "a") } },
            // The bound counts UTF-8 bytes, not chars: 128 two-byte chars are 256 bytes.
            { assertFailsWith<IllegalArgumentException> { CommittedKey(GENERATOR_KEY, SignatureKind.WebAuthn, rpId = "\u00e9".repeat(128)) } },
            { assertFailsWith<IllegalArgumentException> { CommittedKey(GENERATOR_KEY, SignatureKind.WebAuthn, rpId = "a\ud800b") } },
        )
    }

    internal companion object {
        val goldenKey = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)

        /** The first key and its sealing key are both `G`; the salt counts 0 to 15; no commitments. */
        suspend fun goldenInception(): Inception = Inception.incept(
            goldenKey.asStatementSigner(),
            PersonaSealingKey(GENERATOR_COMPRESSED_HEX.hexToByteArray()),
            recoveryCommitments = emptyList(),
            salt = countingBytes(0, Inception.SALT_SIZE),
        )

        // wire vectors: inception and persona id
        const val GOLDEN_LAYOUT: String =
            "000d" + "6b75696c742f706572736f6e61" + // tag length, "kuilt/persona"
                "01" + // version
                "0001" + "01" + // causal tag: device-signed
                "0029" + GENERATOR_COMPRESSED_HEX + "0000000000000001" + // dot: the first key, seq 1
                "0000" + // prev: empty at seq 1
                "0000" + // context: empty
                "0021" + GENERATOR_COMPRESSED_HEX + // the first key
                "0021" + GENERATOR_COMPRESSED_HEX + // its sealing key
                "0000" + // recovery commitments: none
                "0010" + "000102030405060708090a0b0c0d0e0f" + // the 16 random bytes
                "0000" // reserved: empty

        const val GOLDEN_HASH: String = "824a716bfe727e22ea6d598014c20381dc7a18dd955840a5643a1dde4746503b"

        const val GOLDEN_ID: String = "persona:z9mbqdnydzaqvpZCkD7CB3BuJvkSorSPFDcVnEhY7P78W"

        /** SHA-256 of `G`'s compressed point, `0000` (an empty rpId), then the bytes 0 to 15. */
        const val GOLDEN_P256_COMMITMENT: String = "65e2c22340a138b0de5573e1eec71f9bdae1511aeb7d7df2bcd481464c86cf68"

        /** SHA-256 of `G`'s compressed point, `000b` `example.com`, then the bytes 0 to 15. */
        const val GOLDEN_WEBAUTHN_COMMITMENT: String = "7bd13a7d5a7d7e54dbafde12a45df5f016156da0af6ddc14389cc898fb182eb0"

        /** SHA-256 of `G`'s compressed point, `000b` `example.org`, then the bytes 0 to 15. */
        const val GOLDEN_WEBAUTHN_ORG_COMMITMENT: String = "da9431692baf9b3d0bc388cbbbb68fbe3ab1bbb497d23caa6887e32028b0679b"
        // not wire vectors: made up for a test, or broken on purpose
    }
}
