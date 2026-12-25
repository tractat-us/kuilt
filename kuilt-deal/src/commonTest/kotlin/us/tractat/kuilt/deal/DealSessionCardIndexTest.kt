@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.deal

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.encodeToByteArray
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DealSessionCardIndexTest {
    private val alice = PeerId("alice")
    private val bob = PeerId("bob")

    @Test
    fun negativeIndexDoesNotStopDelivery() = rejectsIndex(-1)

    @Test
    fun skippedIndexDoesNotGrowEmptyDeck() = rejectsIndex(1)

    @Test
    fun skippedIndexDoesNotGrowPopulatedDeck() = rejectsIndex(3, initialCards = 2)

    @Test
    fun minimumIndexDoesNotStopDelivery() = rejectsIndex(Int.MIN_VALUE)

    // The modest skipped-index cases above are safe positive controls when the
    // guard is removed; running Int.MAX_VALUE against that mutant would OOM.
    @Test
    fun maximumIndexDoesNotGrowDeckOrStopDelivery() = rejectsIndex(Int.MAX_VALUE)

    /** An array that states 2^31 - 1 items makes a list builder ask for all of them, and an `Error` would escape the pump. */
    @Test
    fun aCiphertextClaimingTwoBillionBytesDoesNotStopDelivery() = rejects(frame(0).claimingTwoBillion(), "a false length")

    private fun rejectsIndex(index: Int, initialCards: Int = 0) = rejects(frame(index), "index $index", initialCards)

    private fun rejects(refused: ByteArray, what: String, initialCards: Int = 0) = runTest {
        val failures = mutableListOf<Throwable>()
        val scope = CoroutineScope(coroutineContext + CoroutineExceptionHandler { _, failure -> failures.add(failure) })
        val seam = FakeSeam(alice, setOf(alice, bob))
        val scheme = SraScheme()
        val session = DealSession(seam, scheme, scheme.generateKey(), setOf(alice, bob), alice, scope)
        try {
            repeat(initialCards) { card -> seam.deliver(bob, frame(card)) }
            runCurrent()
            assertEquals(initialCards, session.state.value.cards.size, "fixture must populate the deck")
            val before = session.state.value

            seam.deliver(bob, refused)
            runCurrent()
            assertAll(
                { assertEquals(before, session.state.value, "$what must not grow or change the deck") },
                { assertTrue(failures.isEmpty(), "$what escaped the pump: $failures") },
                { assertTrue(session.incomingJobForTest.isActive, "$what stopped delivery") },
            )

            seam.deliver(bob, frame(initialCards))
            runCurrent()
            assertAll(
                { assertEquals(initialCards + 1, session.state.value.cards.size, "next valid frame must be delivered") },
                { assertEquals(setOf(bob), session.state.value.cards.last().encryptedBy.elements) },
            )
        } finally {
            session.close()
        }
    }

    /** This frame cut at the first byte array it holds, which now states 2^31 - 1 items. */
    private fun ByteArray.claimingTwoBillion(): ByteArray {
        val start = (0..size - 3).first { this[it] == 0x9F.toByte() && this[it + 1] == 1.toByte() && this[it + 2] == (-1).toByte() }
        return copyOfRange(0, start) + byteArrayOf(0x9A.toByte(), 0x7F, -1, -1, -1)
    }

    private fun frame(index: Int): ByteArray = Cbor.encodeToByteArray(
        IndexedCardOp(
            index,
            CardOp.Encrypt(bob, byteArrayOf(1), EncryptProof(byteArrayOf()), emptySet(), emptySet()),
        ),
    )
}
