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
 * A host's signed pass that lets one device back in. The golden layouts are written out by hand,
 * field by field — never derived from the encoder — and every refusal arm sits beside a control the
 * same shape that is accepted, so a decoder that refused everything could not pass.
 */
class GrantTest {
    @Test
    fun layoutIsTheDocumentedBytesForAKeyIssuingToAKey() = runTest {
        // Written as v1, which every build reads: bare points for issuer and subject.
        val grant = Grant.issue(FixedKey(ISSUER), GrantAuthority.Key(ISSUER), GrantSubject.Key(SUBJECT), GrantScope.Room("room-7"), ISSUED_AT, NOT_AFTER, FIXED_ID)
        // wire vectors: grant, key to key
        val expected = (
            "000b" + "6b75696c742f6772616e74" + // tag length, "kuilt/grant"
                "01" + // version
                "0021" + EVEN_POINT + // issuer: the key's 33-byte compressed point
                "0021" + ODD_POINT + // subject: the key's point
                "0007" + "01" + "726f6f6d2d37" + // scope: Room, then "room-7" as UTF-8
                "0008" + "0000018bcfe56800" + // issuedAt, 1 700 000 000 000 ms
                "0008" + "0000018bd01c5680" + // notAfter, one hour later
                "0010" + "000102030405060708090a0b0c0d0e0f" + // grant id
                "0000" // parent grant: empty
            ).hexToByteArray()
        // not wire vectors: made up for a test, or broken on purpose
        assertLayout(grant, expected, version = 1)
    }

    @Test
    fun aKeyToKeyGrantWrittenAsV2StillDecodes() {
        // wire vectors: grant, key to key as version 2
        // No build writes this today, but the v2 layout can carry it, so decode reads it as a key to a key.
        val v2 = (
            "000b" + "6b75696c742f6772616e74" +
                "02" + // version 2
                "0022" + "01" + EVEN_POINT + // issuer: a key, then its 33-byte compressed point
                "0022" + "01" + ODD_POINT + // subject: a key, then its point
                "0007" + "01" + "726f6f6d2d37" +
                "0008" + "0000018bcfe56800" +
                "0008" + "0000018bd01c5680" +
                "0010" + "000102030405060708090a0b0c0d0e0f" +
                "0000"
            ).hexToByteArray()
        // not wire vectors: made up for a test, or broken on purpose
        val decoded = assertNotNull(Grant.decode(v2 + FixedKey.SIGNATURE), "the documented key-to-key v2 bytes decode")
        assertAll(
            { assertEquals(GrantAuthority.Key(ISSUER), decoded.issuer, "issued by a key") },
            { assertEquals(GrantSubject.Key(SUBJECT), decoded.subject, "to a key") },
            { assertEquals(GrantScope.Room("room-7"), decoded.scope) },
            { assertEquals(NOT_AFTER, decoded.notAfter) },
            { assertContentEquals(v2 + FixedKey.SIGNATURE, decoded.wire, "the v2 wire is kept as it came, not rewritten as v1") },
        )
    }

    @Test
    fun layoutIsTheDocumentedBytesForAKeyIssuingToAPersona() = runTest {
        val grant = Grant.issue(FixedKey(ISSUER), GrantAuthority.Key(ISSUER), GrantSubject.Persona(PERSONA_B), GrantScope.AnyRoomOfIssuer, ISSUED_AT, NOT_AFTER, FIXED_ID)
        // wire vectors: grant, key to persona
        val expected = (
            "000b" + "6b75696c742f6772616e74" +
                "02" +
                "0022" + "01" + EVEN_POINT + // issuer: a key
                "0021" + "02" + HASH_B + // subject: a persona, then its 32-byte inception hash
                "0001" + "02" + // scope: AnyRoomOfIssuer, a bare tag
                "0008" + "0000018bcfe56800" +
                "0008" + "0000018bd01c5680" +
                "0010" + "000102030405060708090a0b0c0d0e0f" +
                "0000"
            ).hexToByteArray()
        // not wire vectors: made up for a test, or broken on purpose
        assertLayout(grant, expected)
    }

    @Test
    fun layoutIsTheDocumentedBytesForAPersonaIssuingToAKey() = runTest {
        val grant = Grant.issue(FixedKey(ISSUER), GrantAuthority.Persona(PERSONA_A, ISSUER), GrantSubject.Key(SUBJECT), GrantScope.Room("room-7"), ISSUED_AT, NOT_AFTER, FIXED_ID)
        // wire vectors: grant, persona to key
        val expected = (
            "000b" + "6b75696c742f6772616e74" +
                "02" +
                "0042" + "02" + EVEN_POINT + HASH_A + // issuer: a persona, the signer's point, then the persona's hash
                "0022" + "01" + ODD_POINT + // subject: a key
                "0007" + "01" + "726f6f6d2d37" +
                "0008" + "0000018bcfe56800" +
                "0008" + "0000018bd01c5680" +
                "0010" + "000102030405060708090a0b0c0d0e0f" +
                "0000"
            ).hexToByteArray()
        // not wire vectors: made up for a test, or broken on purpose
        assertLayout(grant, expected)
    }

    @Test
    fun layoutIsTheDocumentedBytesForAPersonaIssuingToAPersona() = runTest {
        val grant = Grant.issue(FixedKey(ISSUER), GrantAuthority.Persona(PERSONA_A, ISSUER), GrantSubject.Persona(PERSONA_B), GrantScope.AnyRoomOfIssuer, ISSUED_AT, Grant.NO_EXPIRY, FIXED_ID)
        // wire vectors: grant, persona to persona
        val expected = (
            "000b" + "6b75696c742f6772616e74" +
                "02" +
                "0042" + "02" + EVEN_POINT + HASH_A + // issuer: a persona and its signer
                "0021" + "02" + HASH_B + // subject: a persona
                "0001" + "02" +
                "0008" + "0000018bcfe56800" +
                "0008" + "7fffffffffffffff" + // notAfter: NO_EXPIRY
                "0010" + "000102030405060708090a0b0c0d0e0f" +
                "0000"
            ).hexToByteArray()
        // not wire vectors: made up for a test, or broken on purpose
        assertLayout(grant, expected)
    }

    /** A pass to an agent let in on a delegation says so in the parent field, inside the signed bytes. */
    @Test
    fun layoutIsTheDocumentedBytesForAPassGivenOnADelegation() = runTest {
        val basis = GrantBasis(PERSONA_C, setOf(DelegatedScope("b"), DelegatedScope("a")))
        val grant = Grant.issue(FixedKey(ISSUER), GrantAuthority.Key(ISSUER), GrantSubject.Persona(PERSONA_B), GrantScope.AnyRoomOfIssuer, ISSUED_AT, NOT_AFTER, FIXED_ID, basis)
        // wire vectors: grant on a delegation
        val expected = (
            "000b" + "6b75696c742f6772616e74" +
                "02" +
                "0022" + "01" + EVEN_POINT +
                "0021" + "02" + HASH_B +
                "0001" + "02" +
                "0008" + "0000018bcfe56800" +
                "0008" + "0000018bd01c5680" +
                "0010" + "000102030405060708090a0b0c0d0e0f" +
                "0041" + "02" + HASH_C + SCOPES_A_B_HASH // the person, then SHA-256 of 03 0161 0162
            ).hexToByteArray()
        // not wire vectors: made up for a test, or broken on purpose
        assertLayout(grant, expected)
        assertAll(
            { assertEquals(basis, Grant.decode(grant.wire)?.basis) },
            { assertNotEquals(basis, GrantBasis(PERSONA_C, setOf(DelegatedScope("a"))), "other scopes") },
            { assertNotEquals(basis, GrantBasis(PERSONA_A, setOf(DelegatedScope("a"), DelegatedScope("b"))), "another person") },
        )
    }

    @Test
    fun aBasisIsOnlyForAnotherPersonasAgent() = runTest {
        val basis = GrantBasis(PERSONA_C, emptySet())
        val field = basis.encode()
        val toPersona = byteArrayOf(0x02) + HASH_B.hexToByteArray()
        val toThePerson = byteArrayOf(0x02) + HASH_C.hexToByteArray()
        suspend fun issueTo(subject: GrantSubject) =
            Grant.issue(FixedKey(ISSUER), GrantAuthority.Key(ISSUER), subject, GrantScope.AnyRoomOfIssuer, ISSUED_AT, NOT_AFTER, FIXED_ID, basis)
        assertFailsWith<IllegalArgumentException>("to a key") { issueTo(GrantSubject.Key(SUBJECT)) }
        assertFailsWith<IllegalArgumentException>("to the person") { issueTo(GrantSubject.Persona(PERSONA_C)) }
        assertAll(
            { assertEquals(basis, Grant.decode(wireOf(subject = toPersona, parent = field))?.basis, "control: to an agent persona") },
            { assertNull(Grant.decode(wireOf(parent = field)), "to a key") },
            { assertNull(Grant.decode(v1WireOf(parent = field)), "on a version 1 pass") },
            { assertNull(Grant.decode(wireOf(subject = toThePerson, parent = field)), "to the person itself") },
            { assertNull(Grant.decode(wireOf(subject = toPersona, parent = field.dropLast(1).toByteArray())), "a byte short") },
            { assertNull(Grant.decode(wireOf(subject = toPersona, parent = field + 0)), "a byte long") },
            { assertNull(Grant.decode(wireOf(subject = toPersona, parent = byteArrayOf(0x01) + field.drop(1).toByteArray())), "another arm") },
            { assertNull(Grant.decode(wireOf(subject = toPersona, parent = byteArrayOf(0x01) + HASH_A.hexToByteArray())), "a delegation's parent") },
        )
    }

    @Test
    fun v1GrantStillDecodesAsKeyToKey() = runTest {
        // wire vectors: grant, version 1
        // A v1 grant, as every build before personas wrote it: bare points for issuer and subject.
        val v1 = (
            "000b" + "6b75696c742f6772616e74" +
                "01" + // version 1
                "0021" + EVEN_POINT + // issuer: its 33-byte compressed point
                "0021" + ODD_POINT + // subject
                "0007" + "01" + "726f6f6d2d37" +
                "0008" + "0000018bcfe56800" +
                "0008" + "0000018bd01c5680" +
                "0010" + "000102030405060708090a0b0c0d0e0f" +
                "0000"
            ).hexToByteArray()
        // not wire vectors: made up for a test, or broken on purpose
        val decoded = assertNotNull(Grant.decode(v1 + FixedKey.SIGNATURE), "the documented v1 bytes decode")
        // A real v1 pass a device stored before upgrading: signed over the v1 layout, it still verifies.
        val host = DeviceKey.generate()
        val v1Fields = listOf(host.id.compressedPoint(), ODD, byteArrayOf(0x02), ISSUED_AT.toBigEndian(), NOT_AFTER.toBigEndian(), FIXED_ID, byteArrayOf())
        val v1Layout = Layout.encode("kuilt/grant", 1, v1Fields)
        val stored = v1Layout + host.sign(v1Layout)
        val kept = assertNotNull(Grant.decode(stored), "a stored v1 pass decodes")
        val keptVerifies = kept.isSignedByIssuer()
        val damagedVerifies = assertNotNull(Grant.decode(stored.flipLowBit(stored.size - 1))).isSignedByIssuer()
        assertAll(
            { assertEquals(GrantAuthority.Key(ISSUER), decoded.issuer, "issued by a key") },
            { assertEquals(GrantSubject.Key(SUBJECT), decoded.subject, "to a key") },
            { assertEquals(GrantScope.Room("room-7"), decoded.scope) },
            { assertEquals(ISSUED_AT, decoded.issuedAt) },
            { assertEquals(NOT_AFTER, decoded.notAfter) },
            { assertContentEquals(FIXED_ID, decoded.id) },
            { assertContentEquals(v1 + FixedKey.SIGNATURE, decoded.wire, "the v1 wire is kept as it came") },
            { assertEquals(GrantAuthority.Key(host.id), kept.issuer) },
            { assertTrue(keptVerifies, "a stored v1 pass still verifies under its issuer") },
            { assertFalse(damagedVerifies, "control: and a damaged one does not") },
        )
    }

    @Test
    fun keyToKeyIsWrittenAsV1() = runTest {
        val host = DeviceKey.generate()
        val issued = listOf(
            "the key-to-key overload" to Grant.issue(host, SUBJECT, GrantScope.AnyRoomOfIssuer, ISSUED_AT, NOT_AFTER),
            "key to key" to Grant.issue(host, GrantAuthority.Key(host.id), GrantSubject.Key(SUBJECT), GrantScope.AnyRoomOfIssuer, ISSUED_AT, NOT_AFTER),
        )
        // What a build from before personas reads: the v1 layout and nothing else.
        val readByAnOlderBuild = issued.map { (_, grant) -> Layout.split(grant.wire)?.let { (layout, _) -> Layout.decode(layout, "kuilt/grant", 1, 7) } }
        val verified = issued.map { (_, grant) -> assertNotNull(Grant.decode(grant.wire)).isSignedByIssuer() }
        assertAll(
            *issued.map { (name, grant) -> { assertEquals(0x01, grant.wire[VERSION_OFFSET].toInt(), "$name is written as v1") } }.toTypedArray(),
            *issued.mapIndexed { i, (name, _) -> { assertNotNull(readByAnOlderBuild[i], "$name is a v1 layout an older build reads"); Unit } }.toTypedArray(),
            *issued.mapIndexed { i, (name, _) -> { assertTrue(verified[i], "$name round-trips and verifies") } }.toTypedArray(),
            { assertEquals(GrantAuthority.Key(host.id), issued[0].second.issuer, "the overload issues as the host's own key") },
            { assertEquals(GrantSubject.Key(SUBJECT), issued[0].second.subject, "to the subject's key") },
        )
    }

    @Test
    fun aPersonaArmIsWrittenAsV2() = runTest {
        val host = DeviceKey.generate()
        val issued = listOf(
            "key to persona" to Grant.issue(host, GrantAuthority.Key(host.id), GrantSubject.Persona(PERSONA_B), GrantScope.AnyRoomOfIssuer, ISSUED_AT, NOT_AFTER),
            "persona to key" to Grant.issue(host, GrantAuthority.Persona(PERSONA_A, host.id), GrantSubject.Key(SUBJECT), GrantScope.AnyRoomOfIssuer, ISSUED_AT, NOT_AFTER),
            "persona to persona" to
                Grant.issue(host, GrantAuthority.Persona(PERSONA_A, host.id), GrantSubject.Persona(PERSONA_B), GrantScope.AnyRoomOfIssuer, ISSUED_AT, NOT_AFTER),
        )
        val verified = issued.map { (_, grant) -> assertNotNull(Grant.decode(grant.wire)).isSignedByIssuer() }
        assertAll(
            *issued.map { (name, grant) -> { assertEquals(0x02, grant.wire[VERSION_OFFSET].toInt(), "$name is written as v2") } }.toTypedArray(),
            *issued.mapIndexed { i, (name, _) -> { assertTrue(verified[i], "$name round-trips and verifies") } }.toTypedArray(),
        )
    }

    @Test
    fun theSignerMustBeTheAuthoritysSigner() = runTest {
        val host = DeviceKey.generate()
        val other = DeviceKey.generate().id
        assertFailsWith<IllegalArgumentException>("a key authority naming another key") {
            Grant.issue(host, GrantAuthority.Key(other), GrantSubject.Key(SUBJECT), GrantScope.AnyRoomOfIssuer, ISSUED_AT, NOT_AFTER)
        }
        assertFailsWith<IllegalArgumentException>("a persona authority naming another signer") {
            Grant.issue(host, GrantAuthority.Persona(PERSONA_A, other), GrantSubject.Key(SUBJECT), GrantScope.AnyRoomOfIssuer, ISSUED_AT, NOT_AFTER)
        }
        val control = Grant.issue(host, GrantAuthority.Persona(PERSONA_A, host.id), GrantSubject.Key(SUBJECT), GrantScope.AnyRoomOfIssuer, ISSUED_AT, NOT_AFTER)
        assertEquals(GrantAuthority.Persona(PERSONA_A, host.id), control.issuer, "control: the persona's own signer issues")
    }

    @Test
    fun noExpiryGrantToAPersonaSubjectRoundTrips() = runTest {
        // A pass to a persona that never runs out, to be cut off through the RevocationList instead:
        // the format must carry it. Revoking a persona subject comes with RevocationList by subject.
        val host = DeviceKey.generate()
        val grant = Grant.issue(host, GrantAuthority.Key(host.id), GrantSubject.Persona(PERSONA_B), GrantScope.AnyRoomOfIssuer, ISSUED_AT, Grant.NO_EXPIRY)
        val decoded = assertNotNull(Grant.decode(grant.wire))
        val verifies = decoded.isSignedByIssuer()
        assertAll(
            { assertEquals(grant, decoded) },
            { assertEquals(Grant.NO_EXPIRY, decoded.notAfter) },
            { assertEquals(GrantSubject.Persona(PERSONA_B), decoded.subject) },
            { assertTrue(verifies) },
        )
    }

    @Test
    fun issuerAndSubjectFieldsAreStrict() {
        val hashA = HASH_A.hexToByteArray()
        val hashB = HASH_B.hexToByteArray()
        val refusedIssuers = listOf(
            "an empty issuer" to byteArrayOf(),
            "an unknown issuer tag 0x03" to byteArrayOf(0x03) + EVEN,
            "a bare point, as v1 wrote it" to EVEN,
            "a key issuer with a byte too few" to byteArrayOf(0x01) + EVEN.copyOf(32),
            "a key issuer with a trailing byte" to byteArrayOf(0x01) + EVEN + byteArrayOf(0),
            "a key issuer whose point is uncompressed" to byteArrayOf(0x01, 0x04) + ByteArray(32),
            "a persona issuer with no persona" to byteArrayOf(0x02) + EVEN,
            "a persona issuer with a short hash" to byteArrayOf(0x02) + EVEN + hashA.copyOf(31),
            "a persona issuer with a trailing byte" to byteArrayOf(0x02) + EVEN + hashA + byteArrayOf(0),
            "a persona issuer whose signer is not a point" to byteArrayOf(0x02, 0x04) + ByteArray(32) + hashA,
        )
        val refusedSubjects = listOf(
            "an empty subject" to byteArrayOf(),
            "an unknown subject tag 0x00" to byteArrayOf(0x00) + ODD,
            "a key subject with a byte too few" to byteArrayOf(0x01) + ODD.copyOf(32),
            "a persona subject with a short hash" to byteArrayOf(0x02) + hashB.copyOf(31),
            "a persona subject with a trailing byte" to byteArrayOf(0x02) + hashB + byteArrayOf(0),
            "a persona subject carrying a key" to byteArrayOf(0x02) + ODD,
        )
        val personaIssuer = byteArrayOf(0x02) + EVEN + hashA
        val personaSubject = byteArrayOf(0x02) + hashB
        assertAll(
            { assertEquals(GrantAuthority.Key(ISSUER), Grant.decode(wireOf())?.issuer, "control: a key issuer") },
            { assertEquals(GrantAuthority.Persona(PERSONA_A, ISSUER), Grant.decode(wireOf(issuer = personaIssuer))?.issuer, "control: a persona issuer") },
            { assertEquals(GrantSubject.Key(SUBJECT), Grant.decode(wireOf())?.subject, "control: a key subject") },
            { assertEquals(GrantSubject.Persona(PERSONA_B), Grant.decode(wireOf(subject = personaSubject))?.subject, "control: a persona subject") },
            *refusedIssuers.map { (name, issuer) -> { assertNull(Grant.decode(wireOf(issuer = issuer)), name) } }.toTypedArray(),
            *refusedSubjects.map { (name, subject) -> { assertNull(Grant.decode(wireOf(subject = subject)), name) } }.toTypedArray(),
            { assertNull(Grant.decode(wireOf(version = 1, issuer = personaIssuer)), "v1 never carries a tagged issuer") },
            { assertNull(Grant.decode(wireOf(version = 1)), "nor a tagged key") },
        )
    }

    @Test
    fun tamperedPersonaFailsIssuerSignature() = runTest {
        val host = DeviceKey.generate()
        val grant = Grant.issue(host, GrantAuthority.Persona(PERSONA_A, host.id), GrantSubject.Persona(PERSONA_B), GrantScope.AnyRoomOfIssuer, ISSUED_AT, NOT_AFTER)
        val otherIssuer = assertNotNull(Grant.decode(grant.wire.replacing(HASH_A.hexToByteArray(), HASH_C.hexToByteArray())))
        val otherSubject = assertNotNull(Grant.decode(grant.wire.replacing(HASH_B.hexToByteArray(), HASH_C.hexToByteArray())))
        val untouched = grant.isSignedByIssuer()
        val otherIssuerVerifies = otherIssuer.isSignedByIssuer()
        val otherSubjectVerifies = otherSubject.isSignedByIssuer()
        assertAll(
            { assertTrue(untouched, "control: the untouched grant verifies") },
            { assertEquals(GrantAuthority.Persona(PERSONA_C, host.id), otherIssuer.issuer, "precondition: the issuing persona really was swapped") },
            { assertFalse(otherIssuerVerifies, "a pass relabelled to another issuing persona fails") },
            { assertEquals(GrantSubject.Persona(PERSONA_C), otherSubject.subject, "precondition: the subject persona really was swapped") },
            { assertFalse(otherSubjectVerifies, "a pass relabelled to another subject persona fails") },
        )
    }

    @Test
    fun unknownScopeTagDoesNotDecode() {
        val refused = listOf(
            "an unknown tag 0x03" to byteArrayOf(0x03),
            "an empty scope" to byteArrayOf(),
            "AnyRoomOfIssuer with a trailing byte" to byteArrayOf(0x02, 0x00),
            "a room id that is not UTF-8" to byteArrayOf(0x01, 0xff.toByte()),
            "a room id in overlong UTF-8" to byteArrayOf(0x01, 0xc0.toByte(), 0x80.toByte()),
            "a room id holding an encoded surrogate" to byteArrayOf(0x01, 0xed.toByte(), 0xa0.toByte(), 0x80.toByte()),
        )
        assertAll(
            { assertEquals(GrantScope.AnyRoomOfIssuer, Grant.decode(wireOf(scope = byteArrayOf(0x02)))?.scope, "control: 0x02") },
            {
                assertEquals(
                    GrantScope.Room("room-7"),
                    Grant.decode(wireOf(scope = byteArrayOf(0x01) + "room-7".encodeToByteArray()))?.scope,
                    "control: 0x01 + room id",
                )
            },
            *refused.map { (name, scope) -> { assertNull(Grant.decode(wireOf(scope = scope)), name) } }.toTypedArray(),
        )
    }

    @Test
    fun roomIdMustBeValidUnicodeToIssue() = runTest {
        val issuer = DeviceKey.generate()
        // A lenient encoder would sign "r?" on the JVM and "r�" elsewhere: not the id it was given.
        assertFailsWith<IllegalArgumentException>("an unpaired high surrogate") {
            Grant.issue(issuer, SUBJECT, GrantScope.Room("r\uD800"), ISSUED_AT, NOT_AFTER)
        }
        assertFailsWith<IllegalArgumentException>("an unpaired low surrogate") {
            Grant.issue(issuer, SUBJECT, GrantScope.Room("\uDC00r"), ISSUED_AT, NOT_AFTER)
        }
        val multiByte = "ré🃏" // r, é, and U+1F0CF as a surrogate pair
        val grant = Grant.issue(issuer, SUBJECT, GrantScope.Room(multiByte), ISSUED_AT, NOT_AFTER)
        assertAll(
            { assertEquals(GrantScope.Room(multiByte), Grant.decode(grant.wire)?.scope, "control: a valid multi-byte id round-trips") },
            {
                // scope length 8, Room tag, then 72 · c3 a9 · f0 9f 83 8f
                assertTrue("0008" + "01" + "72c3a9f09f838f" in grant.wire.toHexString(), "the id is signed as its exact UTF-8")
            },
        )
    }

    @Test
    fun parentSlotMustBeEmpty() {
        assertAll(
            { assertNotNull(Grant.decode(wireOf(parent = byteArrayOf())), "control: an empty parent decodes") },
            { assertNull(Grant.decode(wireOf(parent = byteArrayOf(0))), "a one-byte parent") },
            { assertNull(Grant.decode(wireOf(parent = FIXED_ID)), "a 16-byte parent") },
            { assertNull(Grant.decode(wireOf(parent = ByteArray(300))), "a parent longer than one byte can count") },
            { assertNotNull(Grant.decode(v1WireOf(parent = byteArrayOf())), "control: an empty v1 parent decodes") },
            { assertNull(Grant.decode(v1WireOf(parent = FIXED_ID)), "a v1 parent") },
        )
    }

    @Test
    fun issueRequiresNotAfterAfterIssuedAt() = runTest {
        val issuer = DeviceKey.generate()
        val control = Grant.issue(issuer, SUBJECT, GrantScope.AnyRoomOfIssuer, ISSUED_AT, ISSUED_AT + 1)
        assertFailsWith<IllegalArgumentException>("notAfter == issuedAt") {
            Grant.issue(issuer, SUBJECT, GrantScope.AnyRoomOfIssuer, ISSUED_AT, ISSUED_AT)
        }
        assertFailsWith<IllegalArgumentException>("notAfter < issuedAt") {
            Grant.issue(issuer, SUBJECT, GrantScope.AnyRoomOfIssuer, ISSUED_AT, ISSUED_AT - 1)
        }
        assertAll(
            { assertEquals(ISSUED_AT + 1, control.notAfter, "control: one millisecond of life is enough") },
            { assertNotNull(Grant.decode(wireOf(issuedAt = ISSUED_AT, notAfter = ISSUED_AT + 1)), "control: decodes") },
            { assertNull(Grant.decode(wireOf(issuedAt = ISSUED_AT, notAfter = ISSUED_AT)), "a zero-length life does not decode") },
            { assertNull(Grant.decode(wireOf(issuedAt = ISSUED_AT, notAfter = ISSUED_AT - 1)), "a negative life does not decode") },
        )
    }

    @Test
    fun tamperedSubjectFailsIssuerSignature() = runTest {
        val issuer = DeviceKey.generate()
        val subject = DeviceKey.generate().id
        val stranger = DeviceKey.generate().id
        val grant = Grant.issue(issuer, subject, GrantScope.Room("room-7"), ISSUED_AT, NOT_AFTER)
        val swappedSubject = grant.wire.replacing(subject.compressedPoint(), stranger.compressedPoint())
        val swappedIssuer = grant.wire.replacing(issuer.id.compressedPoint(), stranger.compressedPoint())
        val tampered = assertNotNull(Grant.decode(swappedSubject), "a swapped subject is still a well-formed layout")
        val relabelled = assertNotNull(Grant.decode(swappedIssuer), "a swapped issuer is still a well-formed layout")
        val flipped = assertNotNull(Grant.decode(grant.wire.flipLowBit(grant.wire.size - 1)))
        val untouchedVerifies = grant.isSignedByIssuer()
        val tamperedVerifies = tampered.isSignedByIssuer()
        val relabelledVerifies = relabelled.isSignedByIssuer()
        val flippedVerifies = flipped.isSignedByIssuer()
        assertAll(
            { assertTrue(untouchedVerifies, "control: the untouched grant verifies") },
            { assertEquals(GrantSubject.Key(stranger), tampered.subject, "precondition: the subject really was swapped") },
            { assertFalse(tamperedVerifies, "a swapped subject fails the issuer's signature") },
            { assertEquals(GrantAuthority.Key(stranger), relabelled.issuer, "precondition: the issuer really was swapped") },
            { assertFalse(relabelledVerifies, "a signature does not verify under another key") },
            { assertFalse(flippedVerifies, "a flipped signature bit fails") },
        )
    }

    @Test
    fun tamperedLayoutBytesAreRefused() = runTest {
        val grant = Grant.issue(DeviceKey.generate(), SUBJECT, GrantScope.Room("room-7"), ISSUED_AT, NOT_AFTER)
        val layoutSize = grant.wire.size - Layout.SIGNATURE_SIZE
        // Every third byte, so each field's content is hit at least twice (the shortest non-empty field
        // here is 7 bytes) at a third of the cost: a verify runs big-integer point decompression, which
        // takes seconds per hundred on a loaded Kotlin/Native target.
        val flipped = (0 until layoutSize step 3).toList()
        var reachedVerification = 0
        val accepted = flipped.filter { index ->
            val decoded = Grant.decode(grant.wire.flipLowBit(index)) ?: return@filter false
            reachedVerification++
            decoded.isSignedByIssuer()
        }
        val untouchedVerifies = grant.isSignedByIssuer()
        assertAll(
            { assertTrue(untouchedVerifies, "control: the untouched grant verifies") },
            // Most flips leave a well-formed layout, so the signature, not the decoder, has to refuse them.
            { assertTrue(reachedVerification > flipped.size / 2, "precondition: $reachedVerification of ${flipped.size} flips reached verification") },
            { assertEquals(emptyList(), accepted, "layout bytes whose flip still verified") },
        )
    }

    @Test
    fun noExpiryRoundTrips() = runTest {
        val grant = Grant.issue(DeviceKey.generate(), SUBJECT, GrantScope.AnyRoomOfIssuer, ISSUED_AT, Grant.NO_EXPIRY)
        val decoded = assertNotNull(Grant.decode(grant.wire))
        val decodedVerifies = decoded.isSignedByIssuer()
        assertAll(
            { assertEquals(Long.MAX_VALUE, Grant.NO_EXPIRY) },
            { assertEquals(Long.MAX_VALUE, decoded.notAfter) },
            { assertEquals(grant, decoded) },
            { assertTrue(decodedVerifies) },
            { assertTrue("0008" + "7fffffffffffffff" in grant.wire.toHexString(), "notAfter is Long.MAX_VALUE on the wire") },
        )
    }

    @Test
    fun issuedIdsAreDistinct() = runTest {
        val issuer = DeviceKey.generate()
        val ids = List(100) { Grant.issue(issuer, SUBJECT, GrantScope.AnyRoomOfIssuer, ISSUED_AT, NOT_AFTER).id }
        assertAll(
            { assertTrue(ids.all { it.size == Grant.ID_SIZE }, "every id is ${Grant.ID_SIZE} bytes") },
            { assertEquals(100, ids.map { it.toHexString() }.toSet().size, "distinct ids") },
        )
    }

    @Test
    fun idOtherThanSixteenBytesIsRefused() = runTest {
        val issuer = DeviceKey.generate()
        assertFailsWith<IllegalArgumentException>("15 bytes") { issue(issuer, ByteArray(15)) }
        assertFailsWith<IllegalArgumentException>("17 bytes") { issue(issuer, ByteArray(17)) }
        assertAll(
            { assertNull(Grant.decode(wireOf(id = ByteArray(15))), "a 15-byte id does not decode") },
            { assertNotNull(Grant.decode(wireOf(id = ByteArray(16))), "control: a 16-byte id decodes") },
        )
    }

    @Test
    fun decodeRefusesWhatIsNotAGrant() {
        val good = wireOf()
        assertAll(
            { assertNotNull(Grant.decode(good), "control: the well-formed wire decodes") },
            { assertNull(Grant.decode(good.copyOf(Layout.SIGNATURE_SIZE - 1)), "shorter than a signature") },
            { assertNull(Grant.decode(good.copyOfRange(1, good.size)), "a byte dropped from the front") },
            { assertNull(Grant.decode(good + byteArrayOf(0)), "a trailing byte past the signature") },
            { assertNull(Grant.decode(wireOf(tag = "kuilt/challenge")), "another statement's tag") },
            { assertNull(Grant.decode(wireOf(version = 3)), "another version") },
            { assertNull(Grant.decode(wireOf(issuer = byteArrayOf(0x01, 0x04) + ByteArray(32))), "an uncompressed lead byte") },
            { assertNull(Grant.decode(wireOf(subject = byteArrayOf(0x01) + EVEN.copyOf(32))), "a 32-byte subject key") },
            { assertNull(Grant.decode(wireOf(issuedAt = null)), "a 7-byte time") },
        )
    }

    @Test
    fun equalityIsByWireBytes() = runTest {
        val issuer = DeviceKey.generate()
        val grant = Grant.issue(issuer, SUBJECT, GrantScope.Room("room-7"), ISSUED_AT, NOT_AFTER)
        val twin = Grant.issue(issuer, SUBJECT, GrantScope.Room("room-7"), ISSUED_AT, NOT_AFTER)
        val decoded = assertNotNull(Grant.decode(grant.wire))
        // decode keeps its own copy: overwriting the array it read afterwards changes nothing.
        val source = grant.wire
        val fromSource = assertNotNull(Grant.decode(source))
        source.fill(0)
        val fromSourceVerifies = fromSource.isSignedByIssuer()
        // Same id, same terms, other signature bytes: another grant, since equality is by wire.
        val otherSignature = assertNotNull(Grant.decode(grant.wire.flipLowBit(grant.wire.size - 1)))
        val id = grant.id
        grant.id[0] = (id[0] + 1).toByte()
        grant.wire[0] = 0x7f
        assertAll(
            { assertEquals(grant, decoded) },
            { assertEquals(grant.hashCode(), decoded.hashCode()) },
            { assertEquals(0, source.count { it != 0.toByte() }, "precondition: the source array really was overwritten") },
            { assertEquals(grant, fromSource, "a grant decoded from an array overwritten afterwards") },
            { assertTrue(fromSourceVerifies, "and it still verifies") },
            { assertContentEquals(grant.id, otherSignature.id, "precondition: the flipped copy has the same id") },
            { assertNotEquals(grant, otherSignature, "equal ids, other signature bytes: unequal") },
            { assertNotEquals(grant, twin, "the same terms issued twice are two grants") },
            { assertContentEquals(id, grant.id, "id hands out a copy") },
            { assertContentEquals(decoded.wire, grant.wire, "wire hands out a copy") },
        )
    }

    @Test
    fun aSignatureOfTheWrongSizeIsRefused() = runTest {
        val short = object : DeviceKey {
            override val id: DidKey = ISSUER
            @IdentityInternalApi
            override suspend fun sign(message: ByteArray): ByteArray = ByteArray(63)
        }
        assertFailsWith<IllegalStateException> {
            Grant.issue(short, SUBJECT, GrantScope.AnyRoomOfIssuer, ISSUED_AT, NOT_AFTER)
        }
    }

    private fun assertLayout(grant: Grant, expected: ByteArray, version: Int = 2) {
        val (layout, signature) = assertNotNull(Layout.split(grant.wire))
        val otherVersion = 3 - version
        val versionFlipped = grant.wire.copyOf().also { it[VERSION_OFFSET] = otherVersion.toByte() }
        assertAll(
            { assertEquals(expected.toHexString(), layout.toHexString()) },
            { assertContentEquals(FixedKey.SIGNATURE, signature, "the signature follows the layout") },
            { assertEquals(grant, Grant.decode(expected + FixedKey.SIGNATURE), "the documented bytes decode to this grant") },
            { assertContentEquals(FIXED_ID, grant.id) },
            { assertEquals(version, grant.wire[VERSION_OFFSET].toInt(), "precondition: the version byte is where the control flips it") },
            { assertNull(Grant.decode(versionFlipped), "control: the same bytes under version $otherVersion do not decode") },
        )
    }

    private suspend fun issue(issuer: DeviceKey, id: ByteArray): Grant =
        Grant.issue(issuer, GrantAuthority.Key(issuer.id), GrantSubject.Key(SUBJECT), GrantScope.AnyRoomOfIssuer, ISSUED_AT, NOT_AFTER, id)

    /** A grant's wire form built field by field through [Layout], so each field can be made wrong on its own. */
    private fun wireOf(
        tag: String = "kuilt/grant",
        version: Int = 2,
        issuer: ByteArray = byteArrayOf(0x01) + EVEN,
        subject: ByteArray = byteArrayOf(0x01) + ODD,
        scope: ByteArray = byteArrayOf(0x02),
        issuedAt: Long? = ISSUED_AT,
        notAfter: Long = NOT_AFTER,
        id: ByteArray = FIXED_ID,
        parent: ByteArray = byteArrayOf(),
    ): ByteArray {
        val issuedAtBytes = issuedAt?.toBigEndian() ?: ByteArray(7)
        val fields = listOf(issuer, subject, scope, issuedAtBytes, notAfter.toBigEndian(), id, parent)
        return Layout.encode(tag, version, fields) + FixedKey.SIGNATURE
    }

    /** A v1 grant's wire form: [wireOf] with the bare points v1 carried for issuer and subject. */
    private fun v1WireOf(parent: ByteArray = byteArrayOf()): ByteArray = wireOf(version = 1, issuer = EVEN, subject = ODD, parent = parent)

    /** A key whose name is fixed and whose "signature" is a constant, so a layout can be a golden vector. */
    private class FixedKey(override val id: DidKey) : DeviceKey {
        @IdentityInternalApi
        override suspend fun sign(message: ByteArray): ByteArray = SIGNATURE.copyOf()

        companion object {
            val SIGNATURE = ByteArray(Layout.SIGNATURE_SIZE) { 0x5a }
        }
    }

    private companion object {
        // wire vectors: the keys and hashes in the grants
        /** The two fixed points of `CompressedPointProbeTest`, one of each parity. */
        const val EVEN_POINT = "02bb5e9f71cd43e4452723479973d0326f901ed963fee59f419bba6cd8649ffb17"
        const val ODD_POINT = "0339a9e222559fa1d3da385b00368b9d29258895752e83e3f9d34dfd29d957e296"
        val ISSUER = DidKey.ofCompressedPoint(EVEN_POINT.hexToByteArray())
        val SUBJECT = DidKey.ofCompressedPoint(ODD_POINT.hexToByteArray())
        val EVEN = EVEN_POINT.hexToByteArray()
        val ODD = ODD_POINT.hexToByteArray()

        /** Three inception hashes, fixed by hand: a grant names a persona by its hash and nothing else. */
        const val HASH_A = "a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebf"
        const val HASH_B = "c0c1c2c3c4c5c6c7c8c9cacbcccdcecfd0d1d2d3d4d5d6d7d8d9dadbdcdddedf"
        const val HASH_C = "e0e1e2e3e4e5e6e7e8e9eaebecedeeeff0f1f2f3f4f5f6f7f8f9fafbfcfdfeff"
        /** SHA-256 of `03 0161 0162`, the scope field listing "a" and "b", computed outside this code. */
        const val SCOPES_A_B_HASH = "6ca8f8c6164adc971fad3bf94403948c93dd3fd1479a25e385a3e952d68be63f"
        // not wire vectors: made up for a test, or broken on purpose
        val PERSONA_A = PersonaId.of(StatementHash(HASH_A.hexToByteArray()))
        val PERSONA_B = PersonaId.of(StatementHash(HASH_B.hexToByteArray()))
        val PERSONA_C = PersonaId.of(StatementHash(HASH_C.hexToByteArray()))
        const val ISSUED_AT = 1_700_000_000_000L
        const val NOT_AFTER = ISSUED_AT + 3_600_000L
        val FIXED_ID = ByteArray(16) { it.toByte() }

        /** `u16` tag length, then the 11 bytes of "kuilt/grant": the version byte follows. */
        const val VERSION_OFFSET = 2 + 11

        fun Long.toBigEndian(): ByteArray = ByteArray(8) { (this ushr (56 - 8 * it)).toByte() }

        fun ByteArray.flipLowBit(index: Int): ByteArray = copyOf().also { it[index] = (it[index].toInt() xor 0x01).toByte() }

        /** These bytes with the one occurrence of [from] replaced by [to], which is the same length. */
        fun ByteArray.replacing(from: ByteArray, to: ByteArray): ByteArray {
            val hex = toHexString()
            val at = hex.indexOf(from.toHexString())
            check(at >= 0 && at % 2 == 0 && hex.indexOf(from.toHexString(), at + 1) < 0) { "expected exactly one occurrence" }
            return (hex.substring(0, at) + to.toHexString() + hex.substring(at + 2 * from.size)).hexToByteArray()
        }
    }
}
