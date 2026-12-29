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
import kotlin.test.assertTrue

// not wire vectors: made up for a test, or broken on purpose

/**
 * A person persona's signed word that an agent persona acts for it: a `kuilt/grant` v2 layout whose
 * scope field is arm `0x03`. The golden layouts are written out by hand, field by field, never derived
 * from the encoder, and every refusal sits beside a control of the same shape that is accepted, so a
 * decoder that refused everything could not pass.
 */
class DelegationTest {
    @Test
    fun layoutIsTheDocumentedBytes() = runTest {
        // Given out of order: the encoder sorts the scopes by their bytes.
        val delegation = Delegation.issue(FixedKey(SIGNER), PERSON, AGENT, setOf(WRITE, READ), ISSUED_AT, NOT_AFTER, FIXED_ID)
        val expected = DELEGATION_LAYOUT.hexToByteArray()
        val (layout, signature) = assertNotNull(Layout.split(delegation.wire))
        assertAll(
            { assertEquals(DELEGATION_LAYOUT, layout.toHexString()) },
            { assertContentEquals(FixedKey.SIGNATURE, signature, "the signature follows the layout") },
            { assertEquals(delegation, Delegation.decode(expected + FixedKey.SIGNATURE), "the documented bytes decode to this delegation") },
            { assertEquals(PERSON, delegation.issuer) },
            { assertEquals(AGENT, delegation.subject) },
            { assertEquals(listOf(READ, WRITE), delegation.scopes.toList(), "the scopes, in their wire order") },
            { assertEquals(ISSUED_AT, delegation.issuedAt) },
            { assertEquals(NOT_AFTER, delegation.notAfter) },
            { assertContentEquals(FIXED_ID, delegation.id) },
            { assertNull(delegation.parentHash(), "an issued delegation has no parent") },
        )
    }

    @Test
    fun grantDecodeRefusesADelegation() {
        val delegation = (DELEGATION_LAYOUT.hexToByteArray() + FixedKey.SIGNATURE)
        val pass = (PASS_LAYOUT.hexToByteArray() + FixedKey.SIGNATURE)
        assertAll(
            { assertNotNull(Grant.decode(pass), "control: the documented persona-to-persona pass is a grant") },
            { assertNull(Grant.decode(delegation), "the documented delegation is not a grant") },
        )
    }

    @Test
    fun delegationDecodeRefusesAPass() {
        val delegation = (DELEGATION_LAYOUT.hexToByteArray() + FixedKey.SIGNATURE)
        val pass = (PASS_LAYOUT.hexToByteArray() + FixedKey.SIGNATURE)
        // The same pass scoped to one room: the pass's other arm.
        val roomPass = wireOf(scope = byteArrayOf(0x01) + "room-7".encodeToByteArray())
        assertAll(
            { assertNotNull(Delegation.decode(delegation), "control: the documented delegation is a delegation") },
            { assertNull(Delegation.decode(pass), "a pass to any room of its issuer is not a delegation") },
            { assertNotNull(Grant.decode(roomPass), "control: the room pass is a grant") },
            { assertNull(Delegation.decode(roomPass), "a pass to one room is not a delegation") },
        )
    }

    @Test
    fun aParentIsDecodedAsALayoutHash() {
        val hash = HASH_C.hexToByteArray()
        val withParent = (
            "000b" + "6b75696c742f6772616e74" +
                "02" +
                "0042" + "02" + EVEN_POINT + HASH_A +
                "0021" + "02" + HASH_B +
                "0018" + "03" + "0a" + "626f6172643a72656164" + "0b" + "626f6172643a7772697465" +
                "0008" + "0000018bcfe56800" +
                "0008" + "0000018bd01c5680" +
                "0010" + "000102030405060708090a0b0c0d0e0f" +
                "0021" + "01" + HASH_C // parent: 0x01, then the SHA-256 of the parent's signed layout
            ).hexToByteArray() + FixedKey.SIGNATURE
        val decoded = assertNotNull(Delegation.decode(withParent), "the documented parent form decodes")
        assertAll(
            { assertContentEquals(hash, decoded.parentHash(), "the parent is the hash it carried") },
            { assertNull(Delegation.decode(wireOf(parent = byteArrayOf(0x01) + hash.copyOf(31))), "a 31-byte hash") },
            { assertNull(Delegation.decode(wireOf(parent = byteArrayOf(0x01) + hash + 0)), "a 33-byte hash") },
            { assertNull(Delegation.decode(wireOf(parent = byteArrayOf(0x02) + hash)), "an unknown parent arm") },
            { assertNull(Delegation.decode(wireOf(parent = byteArrayOf(0x01))), "the arm with no hash") },
            { assertNull(Delegation.decode(wireOf(parent = FIXED_ID)), "a 16-byte id rather than a hash") },
        )
    }

    @Test
    fun issuerAndSubjectMustBePersonas() {
        val keyIssuer = byteArrayOf(0x01) + EVEN
        val keySubject = byteArrayOf(0x01) + ODD
        val samePersona = byteArrayOf(0x02) + HASH_A.hexToByteArray()
        assertAll(
            { assertNotNull(Delegation.decode(wireOf()), "control: a person delegating to another persona decodes") },
            { assertNull(Delegation.decode(wireOf(issuer = keyIssuer)), "a key issuer: only a persona delegates") },
            { assertNull(Delegation.decode(wireOf(subject = keySubject)), "a key subject: a delegation names a persona") },
            { assertNull(Delegation.decode(wireOf(subject = samePersona)), "a persona delegating to itself") },
            { assertNull(Delegation.decode(wireOf(version = 1, issuer = EVEN, subject = ODD)), "a v1 layout, which has no persona") },
        )
    }

    @Test
    fun aPersonaCannotDelegateToItself() = runTest {
        assertFailsWith<IllegalArgumentException> {
            Delegation.issue(FixedKey(SIGNER), PERSON, GrantSubject.Persona(PERSONA_A), setOf(READ), ISSUED_AT, NOT_AFTER, FIXED_ID)
        }
    }

    @Test
    fun theSignerMustBeTheIssuersSigner() = runTest {
        assertFailsWith<IllegalArgumentException> {
            Delegation.issue(FixedKey(OTHER_KEY), PERSON, AGENT, setOf(READ), ISSUED_AT, NOT_AFTER, FIXED_ID)
        }
    }

    @Test
    fun theScopeListIsStrict() {
        val read = entry("board:read")
        val write = entry("board:write")
        val refused = listOf(
            "out of byte order" to scopeArm(write, read),
            "the same scope twice" to scopeArm(read, read),
            "a zero-length scope" to scopeArm(byteArrayOf(0x00)),
            "a length running past the field" to scopeArm(byteArrayOf(0x05, 0x61)),
            "a scope that is not UTF-8" to scopeArm(byteArrayOf(0x01, 0xff.toByte())),
            "a scope in overlong UTF-8" to scopeArm(byteArrayOf(0x02, 0xc0.toByte(), 0x80.toByte())),
            "65 scopes" to scopeArm(*Array(65) { entry("s%02d".format2(it)) }),
        )
        assertAll(
            { assertEquals(listOf(READ, WRITE), Delegation.decode(wireOf(scope = scopeArm(read, write)))?.scopes?.toList(), "control: two scopes in byte order") },
            { assertEquals(emptySet(), Delegation.decode(wireOf(scope = scopeArm()))?.scopes, "control: the arm alone, no scopes") },
            { assertEquals(64, Delegation.decode(wireOf(scope = scopeArm(*Array(64) { entry("s%02d".format2(it)) })))?.scopes?.size, "control: 64 scopes") },
            {
                val longest = "x".repeat(255)
                assertEquals(setOf(DelegatedScope(longest)), Delegation.decode(wireOf(scope = scopeArm(entry(longest))))?.scopes, "control: a 255-byte scope")
            },
            *refused.map { (name, scope) -> { assertNull(Delegation.decode(wireOf(scope = scope)), name) } }.toTypedArray(),
        )
    }

    @Test
    fun scopesSortByTheirUtf8BytesNotTheirUtf16() = runTest {
        // U+FFFF is EF BF BF and U+1F600 is F0 9F 98 80: first by bytes, last by UTF-16 code units.
        val bmp = DelegatedScope("￿")
        val astral = DelegatedScope("😀")
        assertTrue("￿" > "😀", "precondition: UTF-16 order puts the astral scope first")
        val delegation = Delegation.issue(FixedKey(SIGNER), PERSON, AGENT, setOf(astral, bmp), ISSUED_AT, NOT_AFTER, FIXED_ID)
        val inByteOrder = scopeArm(entry("￿"), entry("😀"))
        assertAll(
            { assertEquals(listOf(bmp, astral), delegation.scopes.toList()) },
            { assertTrue(inByteOrder.toHexString() in delegation.wire.toHexString(), "written in byte order") },
            { assertNotNull(Delegation.decode(wireOf(scope = inByteOrder)), "control: byte order decodes") },
            { assertNull(Delegation.decode(wireOf(scope = scopeArm(entry("😀"), entry("￿")))), "UTF-16 order does not") },
        )
    }

    @Test
    fun aScopeIsOneTo255BytesOfWellFormedText() {
        assertAll(
            { assertEquals("board:write", DelegatedScope("board:write").value, "control") },
            { assertEquals(255, DelegatedScope("é".repeat(127) + "x").value.encodeToByteArray().size, "control: 255 bytes, multi-byte") },
            { assertFailsWith<IllegalArgumentException>("empty") { DelegatedScope("") } },
            { assertFailsWith<IllegalArgumentException>("256 bytes") { DelegatedScope("é".repeat(128)) } },
            { assertFailsWith<IllegalArgumentException>("an unpaired surrogate") { DelegatedScope("a\uD800") } },
        )
    }

    @Test
    fun anEncodedSurrogateDoesNotDecode() {
        // U+D7FF, the last code point before the surrogates, is ED 9F BF; ED A0 80 would be U+D800.
        val lastBeforeSurrogates = scopeArm(byteArrayOf(0x03, 0xed.toByte(), 0x9f.toByte(), 0xbf.toByte()))
        val encodedSurrogate = scopeArm(byteArrayOf(0x03, 0xed.toByte(), 0xa0.toByte(), 0x80.toByte()))
        assertAll(
            { assertEquals(setOf(DelegatedScope("\uD7FF")), Delegation.decode(wireOf(scope = lastBeforeSurrogates))?.scopes, "control: ED 9F BF") },
            { assertNull(Delegation.decode(wireOf(scope = encodedSurrogate)), "ED A0 80, an encoded surrogate") },
        )
    }

    @Test
    fun anAppCannotMintAReservedScope() {
        assertAll(
            { assertFailsWith<IllegalArgumentException>("kuilt/delegate") { DelegatedScope("kuilt/delegate") } },
            { assertFailsWith<IllegalArgumentException>("the bare prefix") { DelegatedScope("kuilt/") } },
            { assertEquals("kuilt", DelegatedScope("kuilt").value, "control: the name without its slash") },
            { assertEquals("Kuilt/x", DelegatedScope("Kuilt/x").value, "control: the prefix is matched byte for byte") },
            { assertEquals("app/kuilt/x", DelegatedScope("app/kuilt/x").value, "control: only a leading prefix is reserved") },
        )
    }

    @Test
    fun aReservedScopeOnTheWireIsKeptButNotShown() {
        val wire = wireOf(scope = scopeArm(entry("board:read"), entry("kuilt/delegate")))
        val decoded = assertNotNull(Delegation.decode(wire), "a reserved scope this build may not know still decodes")
        assertAll(
            { assertEquals(setOf(READ), decoded.scopes, "scopes holds the app's alone") },
            { assertEquals(listOf("board:read", "kuilt/delegate"), decoded.allScopes.map { it.value }, "the reserved one is kept") },
            { assertContentEquals(wire, decoded.wire, "and signed: the wire is kept as it came") },
        )
    }

    @Test
    fun aReservedScopeCountsTowardTheCap() {
        // kuilt/delegate (0x6b…) sorts before every s-name (0x73…).
        val reserved = entry("kuilt/delegate")
        val sixtyFour = scopeArm(reserved, *Array(63) { entry("s%02d".format2(it)) })
        val sixtyFive = scopeArm(reserved, *Array(64) { entry("s%02d".format2(it)) })
        val decoded = assertNotNull(Delegation.decode(wireOf(scope = sixtyFour)), "control: one reserved and 63 app scopes decode")
        assertAll(
            { assertEquals(63, decoded.scopes.size, "control: the app's scopes") },
            { assertEquals(64, decoded.allScopes.size, "control: every scope on the wire") },
            { assertNull(Delegation.decode(wireOf(scope = sixtyFive)), "one reserved and 64 app scopes are 65") },
        )
    }

    @Test
    fun theEncoderRefusesMoreThan64Scopes() = runTest {
        val sixtyFour = (0 until 64).map { DelegatedScope("s%02d".format2(it)) }.toSet()
        val delegation = Delegation.issue(FixedKey(SIGNER), PERSON, AGENT, sixtyFour, ISSUED_AT, NOT_AFTER, FIXED_ID)
        assertEquals(64, delegation.scopes.size, "control: 64 scopes")
        assertFailsWith<IllegalArgumentException>("65 scopes") {
            Delegation.issue(FixedKey(SIGNER), PERSON, AGENT, sixtyFour + DelegatedScope("s64"), ISSUED_AT, NOT_AFTER, FIXED_ID)
        }
    }

    @Test
    fun timesAndIdAreStrict() = runTest {
        assertAll(
            { assertNull(Delegation.decode(wireOf(notAfter = ISSUED_AT)), "notAfter equal to issuedAt") },
            { assertNull(Delegation.decode(wireOf(issuedAt = null)), "a seven-byte issuedAt") },
            { assertNull(Delegation.decode(wireOf(id = ByteArray(15))), "a 15-byte id") },
            { assertNotNull(Delegation.decode(wireOf(notAfter = Grant.NO_EXPIRY)), "control: no expiry decodes") },
        )
        assertFailsWith<IllegalArgumentException>("notAfter not after issuedAt") {
            Delegation.issue(FixedKey(SIGNER), PERSON, AGENT, setOf(READ), ISSUED_AT, ISSUED_AT, FIXED_ID)
        }
        assertFailsWith<IllegalArgumentException>("a 15-byte id") {
            Delegation.issue(FixedKey(SIGNER), PERSON, AGENT, setOf(READ), ISSUED_AT, NOT_AFTER, ByteArray(15))
        }
    }

    @Test
    fun aRealSignatureCoversTheScopes() = runTest {
        val key = DeviceKey.generate()
        val person = GrantAuthority.Persona(PERSONA_A, key.id)
        val delegation = Delegation.issue(key, person, AGENT, setOf(READ), ISSUED_AT, NOT_AFTER)
        // Same length, one scope byte changed: "board:read" becomes "board:reae".
        val widened = delegation.wire.copyOf().also { wire ->
            val at = wire.toHexString().indexOf("626f6172643a72656164") / 2 + 9
            wire[at] = (wire[at] + 1).toByte()
        }
        val tampered = assertNotNull(Delegation.decode(widened), "precondition: the tampered bytes still decode")
        val original = delegation.isSignedByIssuer()
        val afterTampering = tampered.isSignedByIssuer()
        assertAll(
            { assertTrue(original, "control: the issuer's signature checks") },
            { assertNotEquals(delegation.scopes, tampered.scopes, "precondition: the tampering changed a scope") },
            { assertFalse(afterTampering, "a changed scope breaks the signature") },
        )
    }

    @Test
    fun issuedIdsAreRandomAndEqualityIsByWire() = runTest {
        val key = DeviceKey.generate()
        val person = GrantAuthority.Persona(PERSONA_A, key.id)
        val first = Delegation.issue(key, person, AGENT, setOf(READ), ISSUED_AT, NOT_AFTER)
        val second = Delegation.issue(key, person, AGENT, setOf(READ), ISSUED_AT, NOT_AFTER)
        val again = assertNotNull(Delegation.decode(first.wire))
        assertAll(
            { assertFalse(first.id.contentEquals(second.id), "two delegations, two ids") },
            { assertEquals(first, again, "control: the same wire is equal") },
            { assertEquals(first.hashCode(), again.hashCode()) },
            { assertNotEquals(first, second) },
        )
    }

    @Test
    fun longLivedIsALifetimePastTheCeiling() = runTest {
        val ceiling = Delegation.MAX_UNHEARD_LIFETIME_MILLIS
        suspend fun lasting(issuedAt: Long, notAfter: Long) =
            Delegation.issue(FixedKey(SIGNER), PERSON, AGENT, setOf(READ), issuedAt, notAfter, FIXED_ID).isLongLived
        val atCeiling = lasting(ISSUED_AT, ISSUED_AT + ceiling)
        val pastCeiling = lasting(ISSUED_AT, ISSUED_AT + ceiling + 1)
        val justShortOfNoExpiry = lasting(ISSUED_AT, Grant.NO_EXPIRY - 1)
        val noExpiry = lasting(ISSUED_AT, Grant.NO_EXPIRY)
        val shortAtTheBottom = lasting(Long.MIN_VALUE, Long.MIN_VALUE + ceiling)
        val wholeRange = lasting(Long.MIN_VALUE, Grant.NO_EXPIRY)
        assertAll(
            { assertEquals(7L * 24 * 60 * 60 * 1000, ceiling, "seven days") },
            { assertFalse(atCeiling, "exactly the ceiling is short") },
            { assertTrue(pastCeiling, "a millisecond past it is long") },
            { assertTrue(justShortOfNoExpiry, "a millisecond short of no expiry is long") },
            { assertTrue(noExpiry, "no expiry is long") },
            { assertFalse(shortAtTheBottom, "a short lifetime at the bottom of the range is short") },
            { assertTrue(wholeRange, "a lifetime wider than a Long does not wrap to short") },
        )
    }

    /** A delegation's wire form built field by field through [Layout], so each field can be made wrong on its own. */
    private fun wireOf(
        version: Int = 2,
        issuer: ByteArray = byteArrayOf(0x02) + EVEN + HASH_A.hexToByteArray(),
        subject: ByteArray = byteArrayOf(0x02) + HASH_B.hexToByteArray(),
        scope: ByteArray = scopeArm(entry("board:read"), entry("board:write")),
        issuedAt: Long? = ISSUED_AT,
        notAfter: Long = NOT_AFTER,
        id: ByteArray = FIXED_ID,
        parent: ByteArray = byteArrayOf(),
    ): ByteArray {
        val issuedAtBytes = issuedAt?.toBigEndian() ?: ByteArray(7)
        val fields = listOf(issuer, subject, scope, issuedAtBytes, notAfter.toBigEndian(), id, parent)
        return Layout.encode("kuilt/grant", version, fields) + FixedKey.SIGNATURE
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
        // wire vectors: delegation
        /** The two fixed points of `CompressedPointProbeTest`, one of each parity. */
        const val EVEN_POINT = "02bb5e9f71cd43e4452723479973d0326f901ed963fee59f419bba6cd8649ffb17"
        const val ODD_POINT = "0339a9e222559fa1d3da385b00368b9d29258895752e83e3f9d34dfd29d957e296"
        val SIGNER = DidKey.ofCompressedPoint(EVEN_POINT.hexToByteArray())
        val OTHER_KEY = DidKey.ofCompressedPoint(ODD_POINT.hexToByteArray())
        val EVEN = EVEN_POINT.hexToByteArray()
        val ODD = ODD_POINT.hexToByteArray()

        /** Three inception hashes, fixed by hand, as in `GrantTest`. */
        const val HASH_A = "a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebf"
        const val HASH_B = "c0c1c2c3c4c5c6c7c8c9cacbcccdcecfd0d1d2d3d4d5d6d7d8d9dadbdcdddedf"
        const val HASH_C = "e0e1e2e3e4e5e6e7e8e9eaebecedeeeff0f1f2f3f4f5f6f7f8f9fafbfcfdfeff"
        val PERSONA_A = PersonaId.of(StatementHash(HASH_A.hexToByteArray()))
        val PERSONA_B = PersonaId.of(StatementHash(HASH_B.hexToByteArray()))
        val PERSON = GrantAuthority.Persona(PERSONA_A, SIGNER)
        val AGENT = GrantSubject.Persona(PERSONA_B)
        val READ = DelegatedScope("board:read")
        val WRITE = DelegatedScope("board:write")
        const val ISSUED_AT = 1_700_000_000_000L
        const val NOT_AFTER = ISSUED_AT + 3_600_000L
        val FIXED_ID = ByteArray(16) { it.toByte() }

        /** Person A, through its key, delegates `board:read` and `board:write` to persona B for an hour. */
        const val DELEGATION_LAYOUT =
            "000b" + "6b75696c742f6772616e74" + // tag length, "kuilt/grant"
                "02" + // version 2
                "0042" + "02" + EVEN_POINT + HASH_A + // issuer: a persona, the signer's point, then the persona's hash
                "0021" + "02" + HASH_B + // subject: the agent persona's hash
                "0018" + "03" + // scope: arm 0x03, then each scope as a u8 length and its UTF-8, in byte order
                "0a" + "626f6172643a72656164" + // "board:read"
                "0b" + "626f6172643a7772697465" + // "board:write"
                "0008" + "0000018bcfe56800" + // issuedAt, 1 700 000 000 000 ms
                "0008" + "0000018bd01c5680" + // notAfter, one hour later
                "0010" + "000102030405060708090a0b0c0d0e0f" + // id
                "0000" // parent: empty

        /** The same persona-to-persona terms as a pass: scope `0x02`, any room of the issuer. */
        const val PASS_LAYOUT =
            "000b" + "6b75696c742f6772616e74" +
                "02" +
                "0042" + "02" + EVEN_POINT + HASH_A +
                "0021" + "02" + HASH_B +
                "0001" + "02" + // scope: AnyRoomOfIssuer
                "0008" + "0000018bcfe56800" +
                "0008" + "0000018bd01c5680" +
                "0010" + "000102030405060708090a0b0c0d0e0f" +
                "0000"
        // not wire vectors: made up for a test, or broken on purpose

        fun entry(scope: String): ByteArray = scope.encodeToByteArray().let { byteArrayOf(it.size.toByte()) + it }

        fun scopeArm(vararg entries: ByteArray): ByteArray = entries.fold(byteArrayOf(0x03)) { acc, e -> acc + e }

        /** Two decimal digits, so a run of names sorts by its bytes as it does by number. */
        fun String.format2(n: Int): String = replace("%02d", n.toString().padStart(2, '0'))

        fun Long.toBigEndian(): ByteArray = ByteArray(8) { (this ushr (56 - 8 * it)).toByte() }
    }
}
