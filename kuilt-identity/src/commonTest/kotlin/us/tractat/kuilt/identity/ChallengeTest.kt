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

/**
 * The host's signed Challenge. Its golden vector is written out by hand, field by field, and never
 * derived from the encoder. Every refusal arm carries a control that is accepted, so each one shows
 * the check can fail rather than only that it passed.
 */
class ChallengeTest {
    @Test
    fun layoutIsTheDocumentedBytes() = runTest {
        val host = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)
        val challenge = signFixed(host)
        val expected = (
            "000f" + "6b75696c742f6368616c6c656e6765" + // tag "kuilt/challenge"
                "01" + // version
                "0021" + GENERATOR_COMPRESSED_HEX + // host key: its 33-byte compressed point
                "0004" + "726f6f6d" + // room id "room"
                "0001" + "68" + // host peer id "h"
                "0001" + "6a" + // joiner peer id "j"
                "0010" + "101112131415161718191a1b1c1d1e1f" + // joiner nonce
                "0010" + "202122232425262728292a2b2c2d2e2f" // host nonce
            ).hexToByteArray()
        val split = assertNotNull(Layout.split(challenge.wire), "the wire splits")
        // The negative control: one length byte changed, and the vector no longer decodes.
        val mutated = (expected + PLACEHOLDER_SIGNATURE).withLowBitFlipped(HOST_KEY_LENGTH_OFFSET)
        assertAll(
            { assertEquals(expected.toHexString(), split.first.toHexString(), "layout bytes") },
            { assertContentEquals(PLACEHOLDER_SIGNATURE, split.second, "the signature follows the layout") },
            { assertEquals(1, host.signed.size, "signed once") },
            { assertEquals(expected.toHexString(), host.signed.single().toHexString(), "the signer was handed the layout itself") },
            {
                val decoded = assertNotNull(Challenge.decode(expected + PLACEHOLDER_SIGNATURE), "the vector decodes")
                assertEquals(challenge, decoded, "and decodes to the statement that was signed")
            },
            { assertNull(Challenge.decode(mutated), "the mutated vector does not decode") },
        )
    }

    @Test
    fun signedDecodesAndVerifies() = runTest {
        val host = DeviceKey.generate()
        val challenge = signFixed(host)
        val decoded = assertNotNull(Challenge.decode(challenge.wire))
        val flipped = assertNotNull(Challenge.decode(challenge.wire.withLowBitFlipped(challenge.wire.size - 1)))
        val verdicts = listOf(challenge.isSignedByHost(), decoded.isSignedByHost(), flipped.isSignedByHost())
        assertAll(
            { assertEquals(host.id, decoded.hostKey) },
            { assertEquals(ROOM, decoded.roomId) },
            { assertEquals(HOST_PEER, decoded.hostPeerId) },
            { assertEquals(JOINER_PEER, decoded.joinerPeerId) },
            { assertContentEquals(JOINER_NONCE, decoded.joinerNonce) },
            { assertContentEquals(HOST_NONCE, decoded.hostNonce) },
            { assertContentEquals(challenge.wire, decoded.wire) },
            { assertTrue(verdicts[0], "the signed statement verifies") },
            { assertTrue(verdicts[1], "and so does its decoded copy") },
            // The negative control: one signature bit flipped, and the same check refuses it.
            { assertFalse(verdicts[2], "a flipped signature bit") },
        )
    }

    @Test
    fun tamperedFieldFailsVerification() = runTest {
        val challenge = signFixed(DeviceKey.generate())
        val (layout, signature) = assertNotNull(Layout.split(challenge.wire))
        val fields = assertNotNull(Layout.decode(layout, TAG, 1, FIELD_COUNT))
        val rows = fields.indices.map { index ->
            // The field's first byte, flipped in place: re-encoding changes no length, so these are
            // exactly the original wire bytes with one bit changed inside field [index].
            val tampered = Layout.encode(TAG, 1, fields.withField(index, fields[index].withLowBitFlipped(0))) + signature
            val decoded = Challenge.decode(tampered)
            Triple(index, decoded, decoded?.isSignedByHost())
        }
        assertAll(
            { assertEquals(6, fields.size, "precondition: six fields, all non-empty") },
            { assertTrue(fields.all { it.isNotEmpty() }, "precondition: every field has a byte to flip") },
            *rows.flatMap<_, () -> Unit> { (index, decoded, verdict) ->
                listOf(
                    // Every flip here still decodes, so the signature check is what refuses it: the rig reached it.
                    { assertNotNull(decoded, "field $index tampered still decodes") },
                    { assertEquals(false, verdict, "field $index tampered fails verification") },
                )
            }.toTypedArray(),
        )
    }

    @Test
    fun wrongSignerFails() = runTest {
        val host = DeviceKey.generate()
        val other = DeviceKey.generate()
        val forged = signFixed(Impostor(claimed = host.id, actual = other))
        val honest = signFixed(host)
        val forgedVerdict = forged.isSignedByHost()
        val honestVerdict = honest.isSignedByHost()
        assertAll(
            { assertEquals(host.id, forged.hostKey, "precondition: the forgery names the host") },
            { assertFalse(forgedVerdict, "signed by another key") },
            { assertTrue(honestVerdict, "the control: signed by the key it names") },
        )
    }

    @Test
    fun decodeRejectsTheOtherStatementsTag() = runTest {
        val challenge = signFixed(DeviceKey.generate())
        val proof = AdmissionProof.sign(DeviceKey.generate(), ROOM, GENERATOR_KEY, HOST_PEER, JOINER_PEER, "dev", HOST_NONCE)
        val (layout, signature) = assertNotNull(Layout.split(challenge.wire))
        val fields = assertNotNull(Layout.decode(layout, TAG, 1, FIELD_COUNT))
        assertAll(
            { assertNull(Challenge.decode(proof.wire), "a proof's wire is not a challenge") },
            // Only the tag differs: the challenge's own fields under the proof's tag.
            { assertNull(Challenge.decode(Layout.encode("kuilt/admit-proof", 1, fields) + signature), "the proof's tag") },
            { assertNull(Challenge.decode(Layout.encode(TAG, 2, fields) + signature), "version 2 with version 1's six fields") },
            { assertNull(Challenge.decode(Layout.encode(TAG, 3, fields) + signature), "a version neither reads") },
            // The control: the same fields re-encoded under the challenge's tag decode.
            { assertNotNull(Challenge.decode(Layout.encode(TAG, 1, fields) + signature), "the control decodes") },
        )
    }

    @Test
    fun nonceOfFifteenBytesIsRefusedAtConstruction() = runTest {
        val host = DeviceKey.generate()
        // assertFailsWith is inline, so a suspending sign runs inside it; assertAll's arms cannot suspend.
        assertFailsWith<IllegalArgumentException>("15-byte joiner nonce") { sign(host, joinerNonce = ByteArray(15)) }
        assertFailsWith<IllegalArgumentException>("15-byte host nonce") { sign(host, hostNonce = ByteArray(15)) }
        assertFailsWith<IllegalArgumentException>("17-byte joiner nonce") { sign(host, joinerNonce = ByteArray(17)) }
        assertFailsWith<IllegalArgumentException>("17-byte host nonce") { sign(host, hostNonce = ByteArray(17)) }
        assertFailsWith<IllegalArgumentException>("15-byte joiner nonce at construction") {
            Challenge(host.id, ROOM, HOST_PEER, JOINER_PEER, ByteArray(15), HOST_NONCE, 1, null, null, ByteArray(0))
        }
        assertFailsWith<IllegalArgumentException>("15-byte host nonce at version 2") {
            Challenge.signV2(host, PERSONA, ROOM, EchoedTarget.ofOrNull(TARGET), HOST_PEER, JOINER_PEER, JOINER_NONCE, ByteArray(15))
        }
        // The control: sixteen bytes each is a challenge.
        val control = sign(host, ByteArray(16), ByteArray(16)).isSignedByHost()
        assertAll(
            { assertEquals(16, Challenge.NONCE_SIZE) },
            { assertTrue(control, "16-byte nonces") },
        )
    }

    @Test
    fun decodeRefusesMalformedFieldsWithoutThrowing() = runTest {
        val challenge = signFixed(FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE))
        val (layout, signature) = assertNotNull(Layout.split(challenge.wire))
        val fields = assertNotNull(Layout.decode(layout, TAG, 1, FIELD_COUNT))
        fun decodeWith(index: Int, field: ByteArray) = Challenge.decode(Layout.encode(TAG, 1, fields.withField(index, field)) + signature)
        assertAll(
            { assertNull(decodeWith(JOINER_NONCE_FIELD, ByteArray(15)), "a 15-byte joiner nonce") },
            { assertNull(decodeWith(HOST_NONCE_FIELD, ByteArray(17)), "a 17-byte host nonce") },
            { assertNull(decodeWith(HOST_KEY_FIELD, fields[HOST_KEY_FIELD].copyOf(32)), "a 32-byte host key") },
            { assertNull(decodeWith(HOST_KEY_FIELD, fields[HOST_KEY_FIELD].copyOf().also { it[0] = 0x04 }), "a 0x04 lead byte") },
            { assertNull(decodeWith(ROOM_FIELD, byteArrayOf(0xc3.toByte())), "a room id that is not UTF-8") },
            { assertNull(decodeWith(HOST_PEER_FIELD, byteArrayOf(0xff.toByte())), "a host peer id that is not UTF-8") },
            { assertNull(Challenge.decode(ByteArray(Layout.SIGNATURE_SIZE - 1)), "shorter than a signature") },
            // The control: the unaltered fields decode, and a multi-byte UTF-8 room id does too.
            { assertNotNull(decodeWith(ROOM_FIELD, fields[ROOM_FIELD]), "the unaltered fields") },
            { assertEquals("é", decodeWith(ROOM_FIELD, byteArrayOf(0xc3.toByte(), 0xa9.toByte()))?.roomId, "well-formed UTF-8") },
            // Two encodings a lenient decoder accepts and well-formed UTF-8 forbids.
            { assertNull(decodeWith(ROOM_FIELD, "c080".hexToByteArray()), "an overlong NUL, C0 80") },
            { assertNull(decodeWith(JOINER_PEER_FIELD, "eda080".hexToByteArray()), "an encoded surrogate, ED A0 80") },
        )
    }

    @Test
    fun anUnpairedSurrogateIsRefusedAtSigning() = runTest {
        val host = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)
        // A UTF-8 encoder that is not strict writes a replacement here instead (`?` on the JVM,
        // EF BF BD on wasmJs), so the statement would sign a value other than the one it was given.
        assertFailsWith<IllegalArgumentException>("a room id ending in a high surrogate") {
            Challenge.sign(host, "r\uD800", HOST_PEER, JOINER_PEER, JOINER_NONCE, HOST_NONCE)
        }
        assertFailsWith<IllegalArgumentException>("a host peer id starting with a low surrogate") {
            Challenge.sign(host, ROOM, "\uDC00h", JOINER_PEER, JOINER_NONCE, HOST_NONCE)
        }
        assertFailsWith<IllegalArgumentException>("a joiner peer id with its surrogates reversed") {
            Challenge.sign(host, ROOM, HOST_PEER, "\uDFB2\uD83C", JOINER_NONCE, HOST_NONCE)
        }
        // The control: a room id with characters of three and four UTF-8 bytes signs, and round-trips.
        val room = "部屋\uD83C\uDFB2"
        val challenge = Challenge.sign(host, room, HOST_PEER, JOINER_PEER, JOINER_NONCE, HOST_NONCE)
        val fields = assertNotNull(Layout.decode(assertNotNull(Layout.split(challenge.wire)).first, TAG, 1, FIELD_COUNT))
        assertAll(
            // 部 E9 83 A8, 屋 E5 B1 8B, U+1F3B2 F0 9F 8E B2: written by hand, not by the encoder.
            { assertEquals("e983a8e5b18bf09f8eb2", fields[ROOM_FIELD].toHexString(), "the room id's UTF-8") },
            { assertEquals(room, challenge.roomId, "the signed statement carries the value it was given") },
            { assertEquals(room, Challenge.decode(challenge.wire)?.roomId, "and so does its decoded copy") },
        )
    }

    /**
     * [requireSignableText] refuses exactly the strings signing refuses, so an entry point that checks
     * with it early can never accept a value the exchange later fails on, nor refuse one it would sign.
     * The values sit on both sides of each half of the rule: a surrogate, and a UTF-8 length at and
     * one past the field limit, reached once with one-byte and once with a three-byte character.
     */
    @Test
    fun requireSignableTextRefusesExactlyWhatSigningRefuses() = runTest {
        val host = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)
        val limit = Layout.MAX_FIELD_SIZE
        val values = listOf(
            "r\uD800", "部屋🎲",
            "x".repeat(limit), "x".repeat(limit + 1),
            "x".repeat(limit - 3) + "部", "x".repeat(limit - 2) + "部",
        )
        val verdicts = values.map { value ->
            val signs = try {
                Challenge.sign(host, value, HOST_PEER, JOINER_PEER, JOINER_NONCE, HOST_NONCE)
                true
            } catch (_: IllegalArgumentException) {
                false
            }
            val checks = try {
                requireSignableText(value, "roomId")
                true
            } catch (_: IllegalArgumentException) {
                false
            }
            Triple(value.length, signs, checks)
        }
        assertAll(
            { assertEquals(listOf(false, true, true, false, true, false), verdicts.map { it.second }, "rig: signing refuses each other one") },
            { assertEquals(verdicts.map { it.second }, verdicts.map { it.third }, "the check agrees with signing on every value") },
            {
                val e = assertFailsWith<IllegalArgumentException> { requireSignableText("r\uD800", "roomId") }
                assertTrue(e.message.orEmpty().startsWith("roomId cannot be signed"), "the refusal names the value: ${e.message}")
            },
        )
    }

    @Test
    fun aStatementIsItsWireBytes() = runTest {
        val host = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)
        val one = signFixed(host)
        val wire = one.wire
        wire[0] = 0x7f
        val nonce = one.joinerNonce
        nonce[0] = 0x7f
        val same = signFixed(host)
        val different = sign(host, hostNonce = ByteArray(16))
        assertAll(
            { assertEquals(one, same, "equal by wire bytes") },
            { assertEquals(one.hashCode(), same.hashCode()) },
            { assertNotEquals(one, different) },
            { assertEquals(0x00, one.wire[0].toInt(), "the wire is a copy: writing to it changes nothing") },
            { assertEquals(0x10, one.joinerNonce[0].toInt(), "and so is a nonce") },
        )
    }

    // ── Version 2 (#3945): the host's persona and the echoed target room, inside the signed bytes ──

    @Test
    fun v2LayoutIsTheDocumentedBytesWithAPersona() = runTest {
        val host = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)
        val challenge = signV2(host, PERSONA, TARGET)
        val expected = (
            "000f" + "6b75696c742f6368616c6c656e6765" + // tag "kuilt/challenge"
                "02" + // version
                "0021" + GENERATOR_COMPRESSED_HEX + // host key: its 33-byte compressed point
                "0004" + "726f6f6d" + // room id "room"
                "0001" + "68" + // host peer id "h"
                "0001" + "6a" + // joiner peer id "j"
                "0010" + "101112131415161718191a1b1c1d1e1f" + // joiner nonce
                "0010" + "202122232425262728292a2b2c2d2e2f" + // host nonce
                "0020" + "404142434445464748494a4b4c4d4e4f505152535455565758595a5b5c5d5e5f" + // host persona: its hash
                "0006" + "01" + "6c6f626279" // target room: the marker, then "lobby"
            ).hexToByteArray()
        val split = assertNotNull(Layout.split(challenge.wire), "the wire splits")
        val decoded = assertNotNull(Challenge.decode(expected + PLACEHOLDER_SIGNATURE), "the vector decodes")
        assertAll(
            { assertEquals(expected.toHexString(), split.first.toHexString(), "layout bytes") },
            { assertEquals(expected.toHexString(), host.signed.single().toHexString(), "the signer was handed the layout itself") },
            { assertEquals(challenge, decoded, "and decodes to the statement that was signed") },
            { assertEquals(2, decoded.version) },
            { assertEquals(PERSONA, decoded.hostPersona) },
            { assertEquals(TARGET, decoded.targetRoom) },
            // The negative control: the persona's length prefix one long, and the vector no longer decodes.
            { assertNull(Challenge.decode((expected + PLACEHOLDER_SIGNATURE).withLowBitFlipped(V2_PERSONA_LENGTH_OFFSET)), "mutated") },
        )
    }

    /** The echoed target is the room key, a secret on some fabrics, so the string form leaves it out (#4122). */
    @Test
    fun theStringFormNamesNoTargetRoom() = runTest {
        val challenge = signV2(FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE), PERSONA, TARGET)
        assertAll(
            { assertEquals(TARGET, challenge.targetRoom, "the rig: the challenge carries the target") },
            { assertFalse(TARGET in challenge.toString(), "the string form: $challenge") },
        )
    }

    /** A held echo always equals the host's room key, a secret on some fabrics, so its string form leaves it out (#4122). */
    @Test
    fun anEchoedTargetsStringFormNamesNoTarget() {
        val echoed = assertNotNull(EchoedTarget.ofOrNull(TARGET), "the rig: the target can be echoed")
        assertAll(
            { assertEquals(TARGET, echoed.value, "the rig: the echo holds the target") },
            { assertFalse(TARGET in echoed.toString(), "the string form: $echoed") },
        )
    }

    @Test
    fun v2LayoutIsTheDocumentedBytesWithoutAPersona() = runTest {
        val host = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)
        val prefix = "000f" + "6b75696c742f6368616c6c656e6765" + "02" +
            "0021" + GENERATOR_COMPRESSED_HEX + "0004" + "726f6f6d" + "0001" + "68" + "0001" + "6a" +
            "0010" + "101112131415161718191a1b1c1d1e1f" + "0010" + "202122232425262728292a2b2c2d2e2f"
        val noTarget = (prefix + "0000" + "0000").hexToByteArray() // no host persona, no target room
        val emptyTarget = (prefix + "0000" + "0001" + "01").hexToByteArray() // no host persona, the target ""
        val signedNoTarget = signV2(host, hostPersona = null, targetRoom = null)
        val signedEmptyTarget = signV2(host, hostPersona = null, targetRoom = "")
        val decodedNoTarget = assertNotNull(Challenge.decode(noTarget + PLACEHOLDER_SIGNATURE))
        val decodedEmptyTarget = assertNotNull(Challenge.decode(emptyTarget + PLACEHOLDER_SIGNATURE))
        assertAll(
            { assertEquals(noTarget.toHexString(), host.signed[0].toHexString(), "no persona, no target") },
            { assertEquals(emptyTarget.toHexString(), host.signed[1].toHexString(), "no persona, the empty target") },
            { assertEquals(signedNoTarget, decodedNoTarget) },
            { assertEquals(signedEmptyTarget, decodedEmptyTarget) },
            { assertEquals(2, decodedNoTarget.version, "still version 2: the device acts as itself") },
            { assertNull(decodedNoTarget.hostPersona) },
            { assertNull(decodedNoTarget.targetRoom, "no target is null") },
            { assertEquals("", decodedEmptyTarget.targetRoom, "and the empty target is not null") },
        )
    }

    /** #3990's F2: a persona id carried beside the signature could be swapped for the attacker's own. */
    @Test
    fun hostPersonaIdIsInsideTheSignedChallenge() = runTest {
        val host = DeviceKey.generate()
        val challenge = signV2(host, PERSONA, TARGET)
        val fields = v2Fields(challenge)
        val signature = assertNotNull(Layout.split(challenge.wire)).second
        fun withPersona(field: ByteArray) = assertNotNull(Challenge.decode(Layout.encode(TAG, 2, fields.withField(HOST_PERSONA_FIELD, field)) + signature))
        val swapped = withPersona(StatementCodec.persona(OTHER_PERSONA))
        val stripped = withPersona(ByteArray(0))
        val untouched = withPersona(fields[HOST_PERSONA_FIELD])
        val verdicts = listOf(swapped.isSignedByHost(), stripped.isSignedByHost(), untouched.isSignedByHost())
        assertAll(
            { assertEquals(OTHER_PERSONA, swapped.hostPersona, "rig: the swapped copy names the other persona") },
            { assertNull(stripped.hostPersona, "rig: the stripped copy names none") },
            { assertFalse(verdicts[0], "another persona under the host's signature") },
            { assertFalse(verdicts[1], "the persona stripped") },
            { assertTrue(verdicts[2], "the control: the persona the host signed") },
        )
    }

    /** #3990's F4, the format half: the echo the joiner compares with its own Hello is signed. */
    @Test
    fun targetRoomEchoIsInsideTheSignedChallenge() = runTest {
        val host = DeviceKey.generate()
        val challenge = signV2(host, PERSONA, TARGET)
        val fields = v2Fields(challenge)
        val signature = assertNotNull(Layout.split(challenge.wire)).second
        fun withTarget(field: ByteArray) = assertNotNull(Challenge.decode(Layout.encode(TAG, 2, fields.withField(TARGET_ROOM_FIELD, field)) + signature))
        val rewritten = withTarget(StatementCodec.optionalText("other-room"))
        val dropped = withTarget(ByteArray(0))
        val untouched = withTarget(fields[TARGET_ROOM_FIELD])
        val verdicts = listOf(rewritten.isSignedByHost(), dropped.isSignedByHost(), untouched.isSignedByHost())
        assertAll(
            { assertEquals("other-room", rewritten.targetRoom, "rig: the rewritten copy echoes another room") },
            { assertNull(dropped.targetRoom, "rig: the dropped copy echoes none") },
            { assertFalse(verdicts[0], "a rewritten target under the host's signature") },
            { assertFalse(verdicts[1], "the target dropped") },
            { assertTrue(verdicts[2], "the control: the target the host signed") },
        )
    }

    @Test
    fun v2TamperedFieldFailsVerification() = runTest {
        val host = DeviceKey.generate()
        val challenge = signV2(host, PERSONA, TARGET)
        val (_, signature) = assertNotNull(Layout.split(challenge.wire))
        val fields = v2Fields(challenge)
        val rows = fields.indices.map { index ->
            // The field's last byte, flipped in place: no length changes, and the target's marker
            // byte, the field's first, survives, so every copy still decodes.
            val field = fields[index]
            val tampered = Layout.encode(TAG, 2, fields.withField(index, field.withLowBitFlipped(field.size - 1))) + signature
            val decoded = Challenge.decode(tampered)
            Triple(index, decoded, decoded?.isSignedByHost())
        }
        assertAll(
            { assertEquals(8, fields.size, "precondition: eight fields, all non-empty") },
            { assertTrue(fields.all { it.isNotEmpty() }, "precondition: every field has a byte to flip") },
            *rows.flatMap<_, () -> Unit> { (index, decoded, verdict) ->
                listOf(
                    { assertNotNull(decoded, "field $index tampered still decodes") },
                    { assertEquals(false, verdict, "field $index tampered fails verification") },
                )
            }.toTypedArray(),
        )
    }

    /**
     * The echoed target is written behind a marker byte, so its UTF-8 fits one byte fewer than a plain
     * string field's. [EchoedTarget.ofOrNull] must refuse exactly what the layout cannot carry: no
     * more, or a host refuses a Hello it could have answered, and no less, or [Challenge.signV2]
     * throws inside the admit path on a target an unauthenticated joiner chose. The values sit on
     * both sides of the limit, reached once with one-byte and once with a three-byte character, and
     * include an unpaired surrogate. The plain-field check, [requireSignableText], is one byte too
     * generous here, which is why the target has its own type.
     */
    @Test
    fun anEchoedTargetIsRefusedExactlyWhereTheLayoutCannotCarryIt() = runTest {
        val host = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)
        val limit = Layout.MAX_FIELD_SIZE - 1
        val values = listOf(
            "x".repeat(limit), "x".repeat(limit + 1),
            "x".repeat(limit - 3) + "部", "x".repeat(limit - 2) + "部",
            "r\uD800",
        )
        // What the layout can carry, asked of the encoder itself rather than of the rule under test.
        val carried = values.map { value ->
            try {
                Layout.encode(TAG, 2, listOf(StatementCodec.optionalText(value)))
                true
            } catch (_: IllegalArgumentException) {
                false
            }
        }
        val plainCheckPasses = try {
            requireSignableText(values[1], "targetRoom")
            true
        } catch (_: IllegalArgumentException) {
            false
        }
        val targets = values.map { EchoedTarget.ofOrNull(it) }
        val signed = targets.filterNotNull().map { target ->
            Challenge.signV2(host, null, ROOM, target, HOST_PEER, JOINER_PEER, JOINER_NONCE, HOST_NONCE)
        }
        assertAll(
            { assertEquals(listOf(true, false, true, false, false), carried, "rig: the layout carries 65 534 bytes, not 65 535 or a surrogate") },
            { assertEquals(carried, targets.map { it != null }, "ofOrNull accepts exactly what the layout carries") },
            { assertEquals(listOf(values[0], values[2]), signed.map { Challenge.decode(it.wire)?.targetRoom }, "each accepted target signs and decodes back") },
            { assertEquals(listOf(Layout.MAX_FIELD_SIZE, Layout.MAX_FIELD_SIZE), signed.map { v2Fields(it)[TARGET_ROOM_FIELD].size }, "rig: they fill the field") },
            { assertTrue(plainCheckPasses, "the plain-field check would have let 65 535 bytes through") },
        )
    }

    @Test
    fun v2DecodeRefusesMalformedFieldsWithoutThrowing() = runTest {
        val challenge = signV2(FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE), PERSONA, TARGET)
        val (_, signature) = assertNotNull(Layout.split(challenge.wire))
        val fields = v2Fields(challenge)
        fun decodeWith(index: Int, field: ByteArray) = Challenge.decode(Layout.encode(TAG, 2, fields.withField(index, field)) + signature)
        assertAll(
            { assertNull(decodeWith(HOST_PERSONA_FIELD, fields[HOST_PERSONA_FIELD].copyOf(31)), "a 31-byte persona") },
            { assertNull(decodeWith(HOST_PERSONA_FIELD, fields[HOST_PERSONA_FIELD].copyOf(33)), "a 33-byte persona") },
            { assertNull(decodeWith(TARGET_ROOM_FIELD, byteArrayOf(0x02) + "lobby".encodeToByteArray()), "a target behind another marker") },
            { assertNull(decodeWith(TARGET_ROOM_FIELD, "lobby".encodeToByteArray()), "a target with no marker") },
            { assertNull(decodeWith(TARGET_ROOM_FIELD, byteArrayOf(0x01, 0xc3.toByte())), "a target that is not UTF-8") },
            { assertNull(decodeWith(JOINER_NONCE_FIELD, ByteArray(15)), "a 15-byte joiner nonce, at version 2 too") },
            { assertNull(Challenge.decode(Layout.encode(TAG, 1, fields) + signature), "version 2's eight fields under version 1") },
            { assertNull(Challenge.decode(Layout.encode(TAG, 2, fields.dropLast(1)) + signature), "seven fields at version 2") },
            // The controls: the unaltered fields decode, and so does the bare marker, the empty target.
            { assertNotNull(decodeWith(HOST_PERSONA_FIELD, fields[HOST_PERSONA_FIELD]), "the unaltered fields") },
            { assertEquals("", decodeWith(TARGET_ROOM_FIELD, byteArrayOf(0x01))?.targetRoom, "the marker alone") },
        )
    }

    /**
     * Version 1 is refused (personas Task 10.1): it signs no target room and no host persona, so a
     * joiner that read it would answer a challenge an attacker drew by rewriting its Hello's version
     * downward (ProVerif finding F4). The control is the same fields at version 2, as
     * [Challenge.signV2] writes them for a host acting as its device and no target, which decode.
     */
    @Test
    fun v1IsRefused() = runTest {
        // Version 1's vector, written out by hand rather than encoded: six fields.
        val sixFields = "0021" + GENERATOR_COMPRESSED_HEX + "0004" + "726f6f6d" + "0001" + "68" + "0001" + "6a" +
            "0010" + "101112131415161718191a1b1c1d1e1f" + "0010" + "202122232425262728292a2b2c2d2e2f"
        val v1 = ("000f" + "6b75696c742f6368616c6c656e6765" + "01" + sixFields).hexToByteArray() + PLACEHOLDER_SIGNATURE
        // The control: the same six fields at version 2, then an empty host persona and no target.
        val v2 = ("000f" + "6b75696c742f6368616c6c656e6765" + "02" + sixFields + "0000" + "0000").hexToByteArray() + PLACEHOLDER_SIGNATURE
        assertAll(
            { assertNull(Challenge.decode(v1), "a version-1 challenge is refused") },
            { assertEquals(ROOM, assertNotNull(Challenge.decode(v2), "control: version 2 decodes").roomId) },
        )
    }

    @Test
    fun aVersion1ChallengeCannotCarryVersion2Fields() = runTest {
        val host = DeviceKey.generate()
        assertFailsWith<IllegalArgumentException>("a version-1 challenge naming a persona") {
            Challenge(host.id, ROOM, HOST_PEER, JOINER_PEER, JOINER_NONCE, HOST_NONCE, 1, PERSONA, null, ByteArray(0))
        }
        assertFailsWith<IllegalArgumentException>("a version-1 challenge echoing a target") {
            Challenge(host.id, ROOM, HOST_PEER, JOINER_PEER, JOINER_NONCE, HOST_NONCE, 1, null, TARGET, ByteArray(0))
        }
        assertFailsWith<IllegalArgumentException>("version 3") {
            Challenge(host.id, ROOM, HOST_PEER, JOINER_PEER, JOINER_NONCE, HOST_NONCE, 3, null, null, ByteArray(0))
        }
        // The control: version 2 may carry both.
        val control = Challenge(host.id, ROOM, HOST_PEER, JOINER_PEER, JOINER_NONCE, HOST_NONCE, 2, PERSONA, TARGET, ByteArray(0))
        assertEquals(PERSONA, control.hostPersona)
    }

    private fun v2Fields(challenge: Challenge): List<ByteArray> =
        assertNotNull(Layout.decode(assertNotNull(Layout.split(challenge.wire)).first, TAG, 2, V2_FIELD_COUNT))

    private suspend fun signV2(host: DeviceKey, hostPersona: PersonaId?, targetRoom: String?): Challenge {
        val target = targetRoom?.let { assertNotNull(EchoedTarget.ofOrNull(it), "the target $it can be echoed") }
        return Challenge.signV2(host, hostPersona, ROOM, target, HOST_PEER, JOINER_PEER, JOINER_NONCE, HOST_NONCE)
    }

    private suspend fun signFixed(host: DeviceKey): Challenge = sign(host)

    private suspend fun sign(
        host: DeviceKey,
        joinerNonce: ByteArray = JOINER_NONCE,
        hostNonce: ByteArray = HOST_NONCE,
    ): Challenge = Challenge.sign(host, ROOM, HOST_PEER, JOINER_PEER, joinerNonce, hostNonce)

    private companion object {
        const val TAG = "kuilt/challenge"
        const val FIELD_COUNT = 6
        const val ROOM = "room"
        const val HOST_PEER = "h"
        const val JOINER_PEER = "j"
        val JOINER_NONCE = countingBytes(0x10, 16)
        val HOST_NONCE = countingBytes(0x20, 16)

        const val HOST_KEY_FIELD = 0
        const val ROOM_FIELD = 1
        const val HOST_PEER_FIELD = 2
        const val JOINER_PEER_FIELD = 3
        const val JOINER_NONCE_FIELD = 4
        const val HOST_NONCE_FIELD = 5

        /** The low byte of the host key's length prefix: after the `u16` tag length, 15 tag bytes, the version and the prefix's high byte. */
        const val HOST_KEY_LENGTH_OFFSET = 2 + 15 + 1 + 1

        const val V2_FIELD_COUNT = 8
        const val HOST_PERSONA_FIELD = 6
        const val TARGET_ROOM_FIELD = 7
        const val TARGET = "lobby"
        val PERSONA = PersonaId.of(StatementHash(countingBytes(0x40, 32)))
        val OTHER_PERSONA = PersonaId.of(StatementHash(countingBytes(0x60, 32)))

        /**
         * The low byte of the host persona's length prefix at version 2: the header (18 bytes), then
         * six fields of 33, 4, 1, 1, 16 and 16 bytes behind their `u16` prefixes, then the prefix's
         * high byte.
         */
        const val V2_PERSONA_LENGTH_OFFSET = 18 + (2 + 33) + (2 + 4) + (2 + 1) + (2 + 1) + (2 + 16) + (2 + 16) + 1
    }
}
