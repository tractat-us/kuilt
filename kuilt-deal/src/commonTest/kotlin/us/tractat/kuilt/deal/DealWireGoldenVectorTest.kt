@file:OptIn(
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package us.tractat.kuilt.deal

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.descriptors.elementNames
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The committed bytes of what the players of a deal send each other (#2557): every [CardOp] in its
 * [IndexedCardOp], and both [FairRandomMessage]s. `FairRandomRevealWireCodecTest` checks the widths
 * of a reveal, not its layout.
 *
 * [aSessionSendsItsOpsInThePinnedForm] and [aRollSendsTheCommittedBytes] read the frames a real
 * session and a real roll sent, so a new codec at the sender shows.
 *
 * Every `ByteArray` here is written as a list of numbers, two bytes for most values.
 *
 * ## Changing a vector on purpose
 *
 * A red vector is a decision about versions, never a constant to regenerate. Ask what a peer on the
 * last release does with the new bytes, and what this build does with that release's. If they can
 * no longer read each other, the wire needs a new version or the change needs another shape. Only
 * then write the new vector, and keep the old bytes in the test beside it: as a form this build
 * still reads, or as one it refuses.
 */
class DealWireGoldenVectorTest {

    /** Both sides of the range CBOR writes in one byte. */
    private val ciphertext = byteArrayOf(0x00, 0x17, 0x18, 0x7F, 0x80.toByte(), 0xFF.toByte())
    private val proof = byteArrayOf(1, 2)

    private val alice = PeerId("alice")
    private val bob = PeerId("bob")
    private val carol = PeerId("carol")
    private val dave = PeerId("dave")

    private val ops: Map<String, IndexedCardOp> = mapOf(
        ENCRYPT to IndexedCardOp(200, encrypt(alice, setOf(bob, carol), setOf(dave))),
        STRIP to IndexedCardOp(23, strip(alice, setOf(alice, bob), setOf(carol))),
        QUORUM_STRIP to IndexedCardOp(24, quorumStrip(alice, forMember = bob, setOf(carol, dave))),
        DEPOSIT_KEY to IndexedCardOp(0, CardOp.DepositKey(alice, EncryptedKey(ciphertext))),
    )

    private val secret = ByteArray(FairRandomMessage.Reveal.SECRET_BYTES) { (it * 8).toByte() }
    private val nonce = ByteArray(FairRandomMessage.Reveal.NONCE_BYTES) { (it + 1).toByte() }

    /** The hash is SHA-256 of [secret] then [nonce], which is the commitment a roll makes to them. */
    private val messages: Map<String, FairRandomMessage> = mapOf(
        COMMIT to FairRandomMessage.Commit(COMMITMENT.hexToByteArray()),
        REVEAL to FairRandomMessage.Reveal(secret, nonce),
    )

    @Test
    fun everyCardOpIsItsCommittedBytesBothWays() = assertAll(
        *ops.map { (hex, op) -> { assertBothWays(hex, IndexedCardOp.serializer(), op) } }.toTypedArray(),
        { assertEquals(emptyList(), variantsMissing(CardOp.serializer(), ops.keys), "a new variant needs a vector") },
    )

    @Test
    fun everyFairRandomMessageIsItsCommittedBytesBothWays() = assertAll(
        *messages.map { (hex, message) -> { assertBothWays(hex, FairRandomMessage.serializer(), message) } }.toTypedArray(),
        { assertEquals(emptyList(), variantsMissing(FairRandomMessage.serializer(), messages.keys), "a new variant needs a vector") },
    )

    /** The base sets are written in their own order, so two equal ops can differ on the wire. Both read the same. */
    @Test
    fun equalOpsAreWrittenInTheirOwnOrder() {
        val reversed = IndexedCardOp(200, encrypt(alice, setOf(carol, bob), setOf(dave)))
        assertAll(
            { assertEquals(ops.getValue(ENCRYPT), reversed) },
            { assertBothWays(ENCRYPT_OTHER_ORDER, IndexedCardOp.serializer(), reversed) },
        )
    }

    /** Three players. Card 0 is for bob alone and card 1 for alice and bob, so alice sends all three ops a session sends. */
    @Test
    fun aSessionSendsItsOpsInThePinnedForm() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val players = setOf(alice, bob, carol)
        val seam = FakeSeam(selfId = alice, initialPeers = players)
        val key = SchemeKey(byteArrayOf(1))
        val session = DealSession(seam, FixedScheme(ciphertext, proof), SchemeKeyPair(key, key), players, alice, backgroundScope)
        session.shuffle(listOf(byteArrayOf(1), byteArrayOf(2)))
        session.assignQuorums(mapOf(0 to setOf(bob), 1 to setOf(alice, bob)))
        listOf(encrypt(carol, setOf(alice), emptySet()), strip(carol, setOf(alice, carol), emptySet())).forEach {
            seam.deliver(from = carol, payload = Cbor.encodeToByteArray(IndexedCardOp.serializer(), IndexedCardOp(1, it)))
        }
        runCurrent()
        session.strip()
        val expected = listOf(
            IndexedCardOp(0, encrypt(alice, emptySet(), emptySet())),
            IndexedCardOp(1, encrypt(alice, emptySet(), emptySet())),
            IndexedCardOp(0, strip(alice, setOf(alice), emptySet())),
            IndexedCardOp(1, quorumStrip(alice, forMember = bob, emptySet())),
        )
        assertEquals(
            expected.map { Cbor.encodeToByteArray(IndexedCardOp.serializer(), it).toHexString() },
            seam.broadcasts.map { it.toHexString() },
        )
        session.close()
    }

    @Test
    fun aRollSendsTheCommittedBytes() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val seam = FakeSeam(selfId = alice, initialPeers = setOf(alice, bob))
        val roll = FairRandom(seam, setOf(alice, bob), fixedSecret = secret, fixedNonce = nonce)
        backgroundScope.launch { roll.roll() }
        runCurrent()
        // Bob commits to the same secret, which nothing here forbids. Alice then reveals.
        seam.deliver(from = bob, payload = COMMIT.hexToByteArray())
        runCurrent()
        assertEquals(listOf(COMMIT, REVEAL), seam.broadcasts.map { it.toHexString() })
    }

    private fun encrypt(player: PlayerId, encryptedBy: Set<PlayerId>, strippedBy: Set<PlayerId>) =
        CardOp.Encrypt(player, ciphertext, EncryptProof(proof), encryptedBy, strippedBy)

    private fun strip(player: PlayerId, encryptedBy: Set<PlayerId>, strippedBy: Set<PlayerId>) =
        CardOp.Strip(player, ciphertext, StripProof(proof), encryptedBy, strippedBy)

    private fun quorumStrip(player: PlayerId, forMember: PlayerId, strippedBy: Set<PlayerId>) =
        CardOp.QuorumStrip(player, forMember, ciphertext, StripProof(proof), strippedBy)

    /** An op's equality leaves out its proof, so what was read is also compared by the bytes it writes. */
    private fun <T> assertBothWays(hex: String, serializer: KSerializer<T>, value: T) {
        val read = Cbor.decodeFromByteArray(serializer, hex.hexToByteArray())
        assertAll(
            { assertEquals(hex, Cbor.encodeToByteArray(serializer, value).toHexString(), "$value") },
            { assertEquals(value, read) },
            { assertEquals(hex, Cbor.encodeToByteArray(serializer, read).toHexString(), "read back: $value") },
            { assertEquals(emptyList(), fieldsLeftOut(serializer, value), "a new field needs a vector") },
        )
    }

    /** The variants of a sealed type whose tag is in none of [vectors]. */
    private fun variantsMissing(sealed: KSerializer<*>, vectors: Set<String>): List<String> =
        sealed.descriptor.getElementDescriptor(1).elementNames
            .filterNot { tag -> vectors.any { tag.cborText() in it } }

    /** A CBOR text string of 24 to 255 bytes, which every tag here is. */
    private fun String.cborText(): String = "78" + length.toByte().toHexString() + encodeToByteArray().toHexString()

    /** Answers every encrypt and strip with the same bytes. */
    private class FixedScheme(private val ciphertext: ByteArray, private val proof: ByteArray) : CommutativeScheme {
        override fun encrypt(plaintext: ByteArray, key: SchemeKey) = ciphertext to EncryptProof(proof)
        override fun strip(ciphertext: ByteArray, key: SchemeKey) = this.ciphertext to StripProof(proof)
        override fun verifyEncrypt(prev: ByteArray, next: ByteArray, proof: EncryptProof, pubKey: SchemeKey) = true
        override fun verifyStrip(prev: ByteArray, next: ByteArray, proof: StripProof, pubKey: SchemeKey) = true
        override fun generateKey() = error("the test supplies the key")
    }

    private companion object {
        const val COMMITMENT = "a0c7ddaf7b43f805552835172d8b024cb47e1a633556fe364f2a61e4256685b8"
        const val ENCRYPT =
            "bf6963617264496e64657818c8626f709f782475732e747261637461742e6b75696c742e6465616c2e436172644f702e456e" +
            "6372797074bf66706c6179657265616c6963656d6e6577436970686572746578749f00171818187f387f20ff6570726f6f66" +
            "bf6562797465739f0102ffff6f62617365456e6372797074656442799f63626f62656361726f6cff6e626173655374726970" +
            "70656442799f6464617665ffffffff"
        const val STRIP =
            "bf6963617264496e64657817626f709f782275732e747261637461742e6b75696c742e6465616c2e436172644f702e537472" +
            "6970bf66706c6179657265616c6963656d6e6577436970686572746578749f00171818187f387f20ff6570726f6f66bf6562" +
            "797465739f0102ffff6f62617365456e6372797074656442799f65616c69636563626f62ff6e626173655374726970706564" +
            "42799f656361726f6cffffffff"
        const val QUORUM_STRIP =
            "bf6963617264496e6465781818626f709f782875732e747261637461742e6b75696c742e6465616c2e436172644f702e5175" +
            "6f72756d5374726970bf66706c6179657265616c69636569666f724d656d62657263626f626d6e6577436970686572746578" +
            "749f00171818187f387f20ff6570726f6f66bf6562797465739f0102ffff7362617365547261636b53747269707065644279" +
            "9f656361726f6c6464617665ffffffff"
        const val DEPOSIT_KEY =
            "bf6963617264496e64657800626f709f782775732e747261637461742e6b75696c742e6465616c2e436172644f702e446570" +
            "6f7369744b6579bf66706c6179657265616c6963656b657363726f7765644b6579bf6562797465739f00171818187f387f20" +
            "ffffffffff"
        const val ENCRYPT_OTHER_ORDER =
            "bf6963617264496e64657818c8626f709f782475732e747261637461742e6b75696c742e6465616c2e436172644f702e456e" +
            "6372797074bf66706c6179657265616c6963656d6e6577436970686572746578749f00171818187f387f20ff6570726f6f66" +
            "bf6562797465739f0102ffff6f62617365456e6372797074656442799f656361726f6c63626f62ff6e626173655374726970" +
            "70656442799f6464617665ffffffff"
        const val COMMIT =
            "9f782e75732e747261637461742e6b75696c742e6465616c2e4661697252616e646f6d4d6573736167652e436f6d6d6974bf" +
            "64686173689f385f383838223850187b1843270518551828183517182d387402184c384b187e181a18631835185621183618" +
            "4f182a1861381b18251866387a3847ffffff"
        const val REVEAL =
            "9f782e75732e747261637461742e6b75696c742e6465616c2e4661697252616e646f6d4d6573736167652e52657665616cbf" +
            "667365637265749f0008101818182018281830183818401848185018581860186818701878387f3877386f3867385f385738" +
            "4f3847383f3837382f3827381f372f27ff656e6f6e63659f0102030405060708090a0b0c0d0e0f10ffffff"
    }
}
