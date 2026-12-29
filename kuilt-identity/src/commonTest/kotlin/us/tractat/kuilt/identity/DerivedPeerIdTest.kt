@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.identity

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * [derivedPeerIdValue] against golden vectors. Each expected id was computed outside kuilt, by
 * Python's `hashlib` and a hand-written base58btc over the bytes the format names, from the W3C
 * CCG P-256 `did:key` test vectors also used by `DidKeyTest`. So a change to the domain string,
 * the point encoding, the length's width or byte order, the number of digest bytes kept, or the
 * prefix reds here.
 */
class DerivedPeerIdTest {
    @Test
    fun goldenVectors() {
        // wire vectors: derived peer id
        assertAll(
            { assertEquals("kp-2qoABH6idowN7sb7x6Xx7J", derivedPeerIdValue(K1, ByteArray(0)), "nothing dialled") },
            { assertEquals("kp-Qac8baNvYEhRZ2P1U7B1nG", derivedPeerIdValue(K1, "abc".encodeToByteArray()), "first key, abc") },
            { assertEquals("kp-R3GL7jZgEngAdfFAfV27oF", derivedPeerIdValue(K2, "abc".encodeToByteArray()), "second key, abc") },
        )
        // end of wire vectors
    }

    @Test
    fun aDialledValueNoU16CanCountIsRefused() {
        derivedPeerIdValue(K1, ByteArray(65_535))
        assertFailsWith<IllegalArgumentException> { derivedPeerIdValue(K1, ByteArray(65_536)) }
    }

    private companion object {
        // wire vectors: the keys behind the derived peer ids
        val K1 = DidKey("did:key:zDnaerx9CtbPJ1q36T5Ln5wYt3MQYeGRG5ehnPAmxcf5mDZpv")
        val K2 = DidKey("did:key:zDnaerDaTF5BXEavCrfRZEk316dpbLsfPDZ3WJ5hRTPFU2169")
        // end of wire vectors
    }
}
