package us.tractat.kuilt.identity

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

// not wire vectors: the known answers of an algorithm that kuilt does not define

/**
 * [Sha256] against the FIPS 180-2 example messages, on every target. The 448-bit message is the
 * padding edge: at 56 bytes its length field no longer fits in the first block, so the digest takes
 * a second one. The million-`a` message runs the compression function 15,625 times.
 */
class Sha256Test {
    @Test
    fun nistVectors() {
        assertAll(
            { assertEquals(EMPTY, hex(""), "the empty message") },
            { assertEquals(ABC, hex("abc"), "\"abc\", one block") },
            { assertEquals(TWO_BLOCK, hex(TWO_BLOCK_MESSAGE), "the 448-bit message, two blocks") },
            { assertEquals(MILLION_A, Sha256.digest(ByteArray(1_000_000) { 'a'.code.toByte() }).toHexString(), "one million a") },
        )
    }

    /**
     * Personas hash a statement inside plain functions (`StatementHash.of`, `PersonaId.of`) that
     * run on wasmJs on virtual time, where WebCrypto's digest is a promise. This test is itself a
     * plain function outside `runTest`, so the call below compiles only while `digest` is not
     * `suspend`.
     */
    @Test
    fun digestIsNotSuspend() {
        val digest: ByteArray = plainCaller("abc".encodeToByteArray())
        assertAll(
            { assertEquals(32, digest.size, "a SHA-256 digest is 32 bytes") },
            { assertEquals(ABC, digest.toHexString(), "the same digest as through the vectors") },
        )
    }

    private fun plainCaller(bytes: ByteArray): ByteArray = Sha256.digest(bytes)

    private fun hex(message: String): String = Sha256.digest(message.encodeToByteArray()).toHexString()

    private companion object {
        const val TWO_BLOCK_MESSAGE = "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"
        const val EMPTY = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        const val ABC = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        const val TWO_BLOCK = "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"
        const val MILLION_A = "cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0"
    }
}
