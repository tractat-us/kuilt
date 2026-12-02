package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A statement's signatures are a list, proposer first. A bad proposer signature drops the whole
 * statement; a bad co-signature drops itself. Each arm runs real P-256, and each has a control that
 * shows the signature it breaks was good before.
 */
class SignerListTest {
    @Test
    fun proposerIsFirst() = runTest {
        val first = DeviceKey.generate()
        val coSigner = DeviceKey.generate()
        val inception = incept(first)
        val coSignature = coSigner.asStatementSigner().sign(inception.layout)
        val decoded = assertIs<Inception>(PersonaStatement.decode(PersonaStatementCodec.wire(inception.layout, inception.signatures + coSignature)))
        val wire = decoded.wire
        val verified = decoded.verifiedSigners(KeyScheme.P256)
        assertAll(
            { assertEquals(first.id, inception.proposer) },
            { assertEquals(first.id, inception.signatures.single().signer) },
            { assertEquals(first.id, decoded.proposer) },
            { assertEquals(listOf(first.id, coSigner.id), decoded.signatures.map { it.signer }) },
            { assertEquals(setOf(first.id, coSigner.id), verified) },
            // On the wire: the layout, a u16 count of two, then the proposer's point first.
            { assertContentEquals(inception.layout, wire.copyOfRange(0, inception.layout.size)) },
            { assertEquals("0002", wire.copyOfRange(inception.layout.size, inception.layout.size + 2).toHexString()) },
            { assertContentEquals(first.id.compressedPoint(), wire.copyOfRange(inception.layout.size + 2, inception.layout.size + 35)) },
            // Signed by a co-signer alone, the same layout names no proposer that matches its dot.
            { assertNull(PersonaStatement.decode(PersonaStatementCodec.wire(inception.layout, listOf(coSignature)))) },
            { assertNull(PersonaStatement.decode(PersonaStatementCodec.wire(inception.layout, emptyList()))) },
        )
    }

    @Test
    fun invalidProposerSignatureDropsTheWholeStatement() = runTest {
        val first = DeviceKey.generate()
        val coSigner = DeviceKey.generate()
        val inception = incept(first)
        val coSignature = coSigner.asStatementSigner().sign(inception.layout)
        val good = inception.signatures.single()
        val bad = StatementSignature(first.id, SignatureKind.P256, good.value.withLowBitFlipped(10))
        val control = assertNotNull(PersonaStatement.decode(PersonaStatementCodec.wire(inception.layout, listOf(good, coSignature))))
        val broken = assertNotNull(PersonaStatement.decode(PersonaStatementCodec.wire(inception.layout, listOf(bad, coSignature))))
        // The proposer is judged by key: its valid signature anywhere in the list stands, the bad one beside it is ignored.
        val rescued = assertNotNull(PersonaStatement.decode(PersonaStatementCodec.wire(inception.layout, listOf(bad, coSignature, good))))
        val controlSigners = control.verifiedSigners(KeyScheme.P256)
        val brokenSigners = broken.verifiedSigners(KeyScheme.P256)
        val rescuedSigners = rescued.verifiedSigners(KeyScheme.P256)
        assertAll(
            { assertEquals(setOf(first.id, coSigner.id), controlSigners) },
            { assertEquals(emptySet(), brokenSigners) },
            { assertEquals(setOf(first.id, coSigner.id), rescuedSigners) },
        )
    }

    @Test
    fun aGarbageCopyOfTheProposersSignatureCannotDropAValidStatement() = runTest {
        val first = DeviceKey.generate()
        val inception = incept(first)
        val good = inception.signatures.single()
        // Bytes anyone can write without the key: a signature by the proposer that is not one.
        val garbage = StatementSignature(first.id, SignatureKind.P256, ByteArray(Layout.SIGNATURE_SIZE) { 0x5a })
        val listings = mapOf(
            "garbage first" to listOf(garbage, good),
            "garbage last" to listOf(good, garbage),
            "garbage on both sides" to listOf(garbage, good, garbage),
        )
        val verdicts = listings.mapValues { (_, signatures) ->
            val copy = assertNotNull(PersonaStatement.decode(PersonaStatementCodec.wire(inception.layout, signatures)))
            copy.hash to copy.verifiedSigners(KeyScheme.P256)
        }
        val garbageOnly = assertNotNull(PersonaStatement.decode(PersonaStatementCodec.wire(inception.layout, listOf(garbage))))
        val garbageOnlySigners = garbageOnly.verifiedSigners(KeyScheme.P256)
        assertAll(
            *verdicts.map { (what, verdict) ->
                {
                    assertEquals(inception.hash, verdict.first, "$what shares the statement's hash")
                    assertEquals(setOf(first.id), verdict.second, "$what still stands")
                }
            }.toTypedArray(),
            // The control: with no good copy of the proposer's signature anywhere, the statement is dropped.
            { assertEquals(inception.hash, garbageOnly.hash) },
            { assertEquals(emptySet(), garbageOnlySigners) },
        )
    }

    @Test
    fun statementSignerRefusesEveryNonPersonaTag() = runTest {
        val key = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)
        val signer = key.asStatementSigner()
        val nonAsciiTag = Layout.header("kuilt/persona", 1).also { it[2 + "kuilt/".length] = 0xC3.toByte() }
        val refused = mapOf(
            "kuilt/grant" to Layout.header("kuilt/grant", 1),
            "kuilt/admit-proof" to Layout.header("kuilt/admit-proof", 1),
            "kuilt/challenge" to Layout.header("kuilt/challenge", 1),
            "kuilt/device-proof" to Layout.header("kuilt/device-proof", 1),
            "kuilt/personaX" to Layout.header("kuilt/personaX", 1),
            "kuilt/persona/" to Layout.header("kuilt/persona/", 1),
            "an app/ header" to Layout.header("app/chess/move", 1) + "move 12".encodeToByteArray(),
            "shorter than a header" to Layout.header("kuilt/persona", 1).copyOf(14),
            "a non-ASCII tag" to nonAsciiTag,
        )
        val accepted = mapOf(
            "kuilt/persona" to Layout.header("kuilt/persona", 1),
            "kuilt/persona-endorse" to Layout.header("kuilt/persona-endorse", 1),
        )
        val refusals = refused.mapValues { (_, layout) -> refuses(signer, layout) }
        val signedBefore = key.signed.size
        val acceptances = accepted.mapValues { (_, layout) -> signer.sign(layout) }
        assertAll(
            *refusals.map { (what, wasRefused) -> { assertTrue(wasRefused, "$what was signed") } }.toTypedArray(),
            // Nothing refused ever reached the key.
            { assertEquals(0, signedBefore) },
            // The controls: a persona tag is signed, by this key, over exactly the bytes given.
            *acceptances.map { (what, signature) ->
                {
                    assertEquals(GENERATOR_KEY, signature.signer, what)
                    assertContentEquals(PLACEHOLDER_SIGNATURE, signature.value, what)
                }
            }.toTypedArray(),
            { assertEquals(accepted.values.map { it.toHexString() }, key.signed.map { it.toHexString() }) },
        )
    }

    /** Whether [signer] refuses to sign [layout] with the [IllegalArgumentException] its tag fence throws. */
    private suspend fun refuses(signer: StatementSigner, layout: ByteArray): Boolean = try {
        signer.sign(layout)
        false
    } catch (_: IllegalArgumentException) {
        true
    }

    @Test
    fun invalidCoSignatureIsDiscardedAlone() = runTest {
        val first = DeviceKey.generate()
        val good = DeviceKey.generate()
        val forged = DeviceKey.generate()
        val inception = incept(first)
        val goodSignature = good.asStatementSigner().sign(inception.layout)
        val forgedSignature = forged.asStatementSigner().sign(inception.layout)
        val forgedBroken = StatementSignature(forged.id, SignatureKind.P256, forgedSignature.value.withLowBitFlipped(10))
        // A well-formed WebAuthn assertion, but another key's over another layout: discarded as a bad one is.
        val webAuthn = WebAuthnSignature(
            WebAuthnVectors.RP_ID,
            WebAuthnVectors.VALID_AUTH_DATA.hexToByteArray(),
            WebAuthnVectors.VALID_CLIENT_DATA.hexToByteArray(),
            WebAuthnVectors.VALID_SIGNATURE.hexToByteArray(),
        ).toStatementSignature(good.id)
        val control = assertNotNull(
            PersonaStatement.decode(PersonaStatementCodec.wire(inception.layout, inception.signatures + goodSignature + forgedSignature)),
        )
        val broken = assertNotNull(
            PersonaStatement.decode(PersonaStatementCodec.wire(inception.layout, inception.signatures + goodSignature + forgedBroken)),
        )
        val unverifiable = assertNotNull(
            PersonaStatement.decode(PersonaStatementCodec.wire(inception.layout, inception.signatures + webAuthn)),
        )
        val controlSigners = control.verifiedSigners(KeyScheme.P256)
        val brokenSigners = broken.verifiedSigners(KeyScheme.P256)
        val unverifiableSigners = unverifiable.verifiedSigners(KeyScheme.P256)
        assertAll(
            { assertEquals(setOf(first.id, good.id, forged.id), controlSigners) },
            { assertEquals(setOf(first.id, good.id), brokenSigners) },
            { assertEquals(3, broken.signatures.size) },
            { assertEquals(setOf(first.id), unverifiableSigners) },
            { assertEquals(SignatureKind.WebAuthn, unverifiable.signatures[1].kind) },
        )
    }

    @Test
    fun duplicateSignerCountsOnce() = runTest {
        val first = DeviceKey.generate()
        val coSigner = DeviceKey.generate()
        val inception = incept(first)
        val once = coSigner.asStatementSigner().sign(inception.layout)
        val twice = coSigner.asStatementSigner().sign(inception.layout)
        val broken = StatementSignature(coSigner.id, SignatureKind.P256, once.value.withLowBitFlipped(10))
        val listed = inception.signatures + once + twice + inception.signatures
        val decoded = assertNotNull(PersonaStatement.decode(PersonaStatementCodec.wire(inception.layout, listed)))
        // One bad copy beside a good one: the good one counts.
        val mixed = assertNotNull(PersonaStatement.decode(PersonaStatementCodec.wire(inception.layout, inception.signatures + broken + once)))
        val decodedSigners = decoded.verifiedSigners(KeyScheme.P256)
        val mixedSigners = mixed.verifiedSigners(KeyScheme.P256)
        assertAll(
            { assertEquals(4, decoded.signatures.size) },
            { assertEquals(setOf(first.id, coSigner.id), decodedSigners) },
            { assertEquals(setOf(first.id, coSigner.id), mixedSigners) },
        )
    }

    @Test
    fun signerListRefusesMalformedEntries() = runTest {
        val first = DeviceKey.generate()
        val inception = incept(first)
        val layout = inception.layout
        val good = inception.wire
        val tail = good.copyOfRange(layout.size, good.size)
        fun withTail(hex: String) = layout + hex.hexToByteArray()
        val entry = tail.copyOfRange(2, tail.size).toHexString()
        assertAll(
            { assertNotNull(PersonaStatement.decode(withTail("0001$entry"))) },
            { assertNull(PersonaStatement.decode(withTail("0002$entry")), "a count past the end") },
            { assertNull(PersonaStatement.decode(withTail("0001${entry}00")), "a trailing byte") },
            { assertNull(PersonaStatement.decode(withTail("0001" + entry.dropLast(2))), "a signature cut short") },
            { assertNull(PersonaStatement.decode(withTail("0001" + entry.substring(0, 66) + "03" + entry.substring(68))), "an unknown kind") },
            {
                assertNull(
                    PersonaStatement.decode(withTail("0001" + entry.substring(0, 68) + "003f" + entry.substring(72, entry.length - 2))),
                    "a 63-byte P-256 signature",
                )
            },
            { assertNull(PersonaStatement.decode(layout)) },
            { assertNull(PersonaStatement.decode(withTail("0000"))) },
        )
    }

    private suspend fun incept(first: DeviceKey): Inception = Inception.incept(
        first.asStatementSigner(),
        PersonaSealingKey(GENERATOR_COMPRESSED_HEX.hexToByteArray()),
        recoveryCommitments = emptyList(),
        salt = countingBytes(0, Inception.SALT_SIZE),
    )
}
