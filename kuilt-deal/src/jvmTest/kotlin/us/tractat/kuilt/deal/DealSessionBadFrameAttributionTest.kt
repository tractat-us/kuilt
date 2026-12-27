@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.deal

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.test.TestScope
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

/**
 * A frame [DealSession] drops must name the peer that sent it, once at WARN and then at DEBUG (#2959).
 *
 * Reads the real log lines, as [FairRandomMalformedFrameAttributionTest] does, and is a `jvmTest` for
 * the same reason: Logback is a JVM backend.
 */
class DealSessionBadFrameAttributionTest {

    @Test
    fun undecodableFramesCostTheirSenderOneWarn() = runTest {
        val bob = PeerId("undecodable-bob")
        dealing(setOf(bob)) { seam, _, log ->
            repeat(3) { seam.deliver(bob, NOT_CBOR) }
            runCurrent()
            assertCounts(log, bob, warns = 1, debugs = 2)
        }
    }

    @Test
    fun anOutOfRangeIndexNamesItsSenderTheIndexAndTheDeckSize() = runTest {
        val bob = PeerId("gap-bob")
        dealing(setOf(bob)) { seam, session, log ->
            repeat(2) { seam.deliver(bob, frame(bob, it)) }
            repeat(3) { seam.deliver(bob, frame(bob, 71)) }
            runCurrent()
            val warning = log.namingIn(Level.WARN, bob).firstOrNull().orEmpty()
            assertAll(
                { assertEquals(2, session.state.value.cards.size, "control: the two good frames must land") },
                { assertCounts(log, bob, warns = 1, debugs = 2) },
                { assertTrue("card index 71" in warning, "the index must be named: '$warning'") },
                { assertTrue("2 card(s)" in warning, "the deck size must be named: '$warning'") },
            )
        }
    }

    /** One allowance per sender, not one per reason: two ways to be wrong must not buy two warnings. */
    @Test
    fun bothRefusalsShareOneWarnPerSender() = runTest {
        val bob = PeerId("both-bob")
        dealing(setOf(bob)) { seam, _, log ->
            seam.deliver(bob, frame(bob, -1))
            seam.deliver(bob, NOT_CBOR)
            runCurrent()
            assertCounts(log, bob, warns = 1, debugs = 1)
        }
    }

    @Test
    fun aSecondBadSenderGetsItsOwnWarn() = runTest {
        val bob = PeerId("second-bob")
        val carol = PeerId("second-carol")
        dealing(setOf(bob, carol)) { seam, _, log ->
            repeat(2) { seam.deliver(bob, NOT_CBOR) }
            repeat(2) { seam.deliver(carol, frame(carol, 9)) }
            runCurrent()
            assertAll(
                { assertCounts(log, bob, warns = 1, debugs = 1) },
                { assertCounts(log, carol, warns = 1, debugs = 1) },
            )
        }
    }

    /** Only players can earn a warning, so peers that come and go under new ids cannot buy one each. */
    @Test
    fun aPeerOutsideTheDealIsLoggedAtDebugOnly() = runTest {
        val bob = PeerId("outsider-bob")
        val stranger = PeerId("outsider-stranger")
        dealing(setOf(bob)) { seam, _, log ->
            seam.deliver(stranger, NOT_CBOR)
            runCurrent()
            assertCounts(log, stranger, warns = 0, debugs = 1)
        }
    }

    /** The exception's message quotes the peer's own text, so the lines hold a short, escaped piece of it (#4628). */
    @Test
    fun aHugeTypeNameHoldingALineBreakLeavesShortLines() = runTest {
        val bob = PeerId("hostile-bob")
        dealing(setOf(bob)) { seam, _, log ->
            repeat(2) { seam.deliver(bob, hostileOp()) }
            runCurrent()
            assertAll(
                { assertCounts(log, bob, warns = 1, debugs = 1) },
                { assertShortAndOnOneLine(log.namingIn(Level.WARN, bob).first()) },
                { assertShortAndOnOneLine(log.namingIn(Level.DEBUG, bob).first()) },
            )
        }
    }

    /** `{"cardIndex": 0, "op": <hostile>}`: the sealed type sits inside the frame here. */
    private fun hostileOp(): ByteArray =
        byteArrayOf(0xA2.toByte(), 0x69) + "cardIndex".encodeToByteArray() + 0 + byteArrayOf(0x62) + "op".encodeToByteArray() +
            hostileTypeNameFrame()

    private fun assertCounts(log: ListAppender<ILoggingEvent>, sender: PeerId, warns: Int, debugs: Int) = assertAll(
        { assertEquals(warns, log.namingIn(Level.WARN, sender).size, "WARN lines naming '${sender.value}': ${log.dump()}") },
        { assertEquals(debugs, log.namingIn(Level.DEBUG, sender).size, "DEBUG lines naming '${sender.value}': ${log.dump()}") },
    )

    private inline fun TestScope.dealing(
        others: Set<PeerId>,
        block: (FakeSeam, DealSession, ListAppender<ILoggingEvent>) -> Unit,
    ) {
        val self = PeerId("deal-self")
        val players = others + self
        val seam = FakeSeam(self, players)
        val scheme = SraScheme()
        withDealLogCapture { log ->
            val session = DealSession(seam, scheme, scheme.generateKey(), players, self, backgroundScope)
            try {
                block(seam, session, log)
            } finally {
                session.close()
            }
        }
    }

    private fun frame(from: PeerId, index: Int): ByteArray = Cbor.encodeToByteArray(
        IndexedCardOp(index, CardOp.Encrypt(from, byteArrayOf(1), EncryptProof(byteArrayOf()), emptySet(), emptySet())),
    )

    private companion object {
        val NOT_CBOR = byteArrayOf(-1, -1, -1)
    }
}
