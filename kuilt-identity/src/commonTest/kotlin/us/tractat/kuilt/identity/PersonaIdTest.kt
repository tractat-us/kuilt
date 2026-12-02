package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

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
    fun idIgnoresSignatures() = runTest {
        val placeholder = goldenInception()
        val other = Inception.incept(
            FixedDeviceKey(GENERATOR_KEY, ByteArray(Layout.SIGNATURE_SIZE) { 0x33 }).asStatementSigner(),
            PersonaSealingKey(GENERATOR_COMPRESSED_HEX.hexToByteArray()),
            recoveryCommitments = emptyList(),
            witnessCommitments = emptyList(),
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
    fun commitmentIsSha256OfKeyThenSalt() {
        val commitment = Commitment.of(GENERATOR_KEY, countingBytes(0, Inception.SALT_SIZE))
        assertEquals(GOLDEN_COMMITMENT, commitment.bytes.toHexString())
    }

    internal companion object {
        val goldenKey = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)

        /** The first key and its sealing key are both `G`; the salt counts 0 to 15; no commitments. */
        suspend fun goldenInception(): Inception = Inception.incept(
            goldenKey.asStatementSigner(),
            PersonaSealingKey(GENERATOR_COMPRESSED_HEX.hexToByteArray()),
            recoveryCommitments = emptyList(),
            witnessCommitments = emptyList(),
            salt = countingBytes(0, Inception.SALT_SIZE),
        )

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
                "0000" + // witness commitments: none
                "0010" + "000102030405060708090a0b0c0d0e0f" + // the 16 random bytes
                "0000" // reserved: empty

        const val GOLDEN_HASH: String = "d8143a44734457e6b73c75e39d026e0dccd15e18b9b95c5c8fbdee05cfdef882"

        const val GOLDEN_ID: String = "persona:zFYUxDuymKGdq6ZTLoyuR6cpnAtDMSoukCRPyvBgHp6Ts"

        /** SHA-256 of `G`'s compressed point followed by the bytes 0 to 15. */
        const val GOLDEN_COMMITMENT: String = "287e0bf0cb1b7f541b4f9e6d6bb466b77760a94416586fc7c49925baa0bc9167"
    }
}
