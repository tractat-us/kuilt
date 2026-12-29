package us.tractat.kuilt.gossip

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.asksOnlyThisDevice
import us.tractat.kuilt.core.flushFromThisDevice
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.liveness.HeartbeatPartitionDetector
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A neighbour whose sends hang holds up only itself (#4482): relayed frames and this device's own,
 * under both relay policies. A and C are well throughout, and B's relay frames go to `onSend`.
 */
@OptIn(ExperimentalCoroutinesApi::class, CoreInternalApi::class)
class GossipHungRelayTest {
    private val self = PeerId("self")
    private val a = PeerId("a")
    private val b = PeerId("b")
    private val c = PeerId("c")

    @Test
    fun aRelayedFrameThatHangsHoldsUpNobodyElseInOrder() = assertRelayGoesOn(RelayPolicy.InOrder)

    @Test
    fun aRelayedFrameThatHangsHoldsUpNobodyElseNewestPerAuthor() = assertRelayGoesOn(NEWEST)

    private fun assertRelayGoesOn(relay: RelayPolicy) =
        hungRelayTest {
            val rig = rig(relay)
            for (counter in 1..3) rig.deliver(a, author = 1, counter)
            rig.base.deliver(c, PING)
            advanceTimeBy(1.seconds)
            assertAll(
                { assertEquals(1, rig.sends.started, "rig: a send to B is hanging") },
                { assertEquals(listOf("1:1", "1:2", "1:3"), rig.sentTo(c), "the other neighbour hears all") },
                { assertEquals(listOf("1:1", "1:2", "1:3"), rig.delivered(), "and so does this device's app") },
                { assertEquals(1, rig.pongsTo(c), "and a ping is still answered") },
            )
        }

    @Test
    fun ourOwnBroadcastWaitsForNobodyInOrder() = assertBroadcastGoesOn(RelayPolicy.InOrder)

    @Test
    fun ourOwnBroadcastWaitsForNobodyNewestPerAuthor() = assertBroadcastGoesOn(NEWEST)

    private fun assertBroadcastGoesOn(relay: RelayPolicy) =
        hungRelayTest {
            val rig = rig(relay)
            val broadcasts = backgroundScope.launch { for (counter in 1..3) rig.seam.broadcast(entry(7, counter)) }
            runCurrent()
            assertAll(
                { assertEquals(1, rig.sends.started, "rig: a send to B is hanging") },
                { assertTrue(broadcasts.isCompleted, "broadcast returns") },
                { assertEquals(listOf("7:1", "7:2", "7:3"), rig.sentTo(c)) },
            )
        }

    @Test
    fun closingEndsAHungSendInOrder() = assertCloseEndsIt(RelayPolicy.InOrder)

    @Test
    fun closingEndsAHungSendNewestPerAuthor() = assertCloseEndsIt(NEWEST)

    private fun assertCloseEndsIt(relay: RelayPolicy) =
        hungRelayTest {
            val rig = rig(relay)
            backgroundScope.launch { for (counter in 1..2) rig.seam.broadcast(entry(7, counter)) }
            runCurrent()
            val before = rig.sends.ended
            rig.seam.close()
            runCurrent()
            assertAll(
                { assertEquals(0, before, "rig: still hanging") },
                { assertEquals(1, rig.sends.started, "what was queued behind it is not sent") },
                { assertEquals(1, rig.sends.ended) },
            )
        }

    @Test
    fun aNeighbourThatLeavesTakesItsQueueWithItInOrder() = assertLeavingEndsIt(RelayPolicy.InOrder)

    @Test
    fun aNeighbourThatLeavesTakesItsQueueWithItNewestPerAuthor() = assertLeavingEndsIt(NEWEST)

    private fun assertLeavingEndsIt(relay: RelayPolicy) =
        hungRelayTest {
            val rig = rig(relay)
            for (counter in 1..3) rig.deliver(a, author = 1, counter)
            runCurrent()
            rig.base.removePeer(b)
            runCurrent()
            val ended = rig.sends.ended
            rig.sends.hangs = false
            rig.base.addPeer(b)
            runCurrent()
            rig.deliver(a, author = 1, counter = 4)
            runCurrent()
            assertAll(
                { assertEquals(1, ended, "the send is given up when B leaves") },
                { assertEquals(listOf("1:4"), rig.sentTo(b), "back again, B gets what is new and nothing stale") },
            )
        }

    @Test
    fun aNeighbourThatReadsAgainHearsTheNewestFromEachAuthor() =
        hungRelayTest {
            val gate = CompletableDeferred<Unit>()
            val rig = rig(NEWEST) { gate.await() }
            for (counter in 1..4) {
                rig.deliver(a, author = 1, counter)
                rig.seam.broadcast(entry(7, counter))
                runCurrent()
            }
            gate.complete(Unit)
            runCurrent()
            assertEquals(listOf("7:1", "1:4", "7:4"), rig.sentTo(b), "7:1 was already on its way")
        }

    /** B takes a second for each frame. The direct one is sent last, so it must arrive last. */
    @Test
    fun aSlowNeighbourGetsEverythingInTheOrderItWasSent() =
        hungRelayTest {
            val rig = rig(RelayPolicy.InOrder) { delay(1.seconds) }
            val sender = backgroundScope.launch {
                for (counter in 1..3) rig.seam.broadcast(entry(7, counter))
                rig.seam.sendTo(b, entry(8, 1))
            }
            advanceTimeBy(10.seconds)
            val toB = rig.base.directed.filter { (to, bytes) -> to == b && !bytes.isHeartbeat() }
            assertAll(
                { assertTrue(sender.isCompleted) },
                { assertEquals(listOf("7:1", "7:2", "7:3"), rig.sentTo(b)) },
                { assertEquals("8:1", describe(toB.last().second), "the direct frame does not overtake") },
            )
        }

    /** With B gone there is nothing to wait for, and the fabric says so itself. */
    @Test
    fun aDirectSendStopsWaitingWhenTheNeighbourLeaves() =
        hungRelayTest {
            val rig = rig(RelayPolicy.InOrder)
            rig.seam.broadcast(entry(7, 1))
            val direct = backgroundScope.launch { runCatchingCancellable { rig.seam.sendTo(b, entry(8, 1)) } }
            runCurrent()
            val waited = !direct.isCompleted
            rig.sends.hangs = false
            rig.base.removePeer(b)
            runCurrent()
            assertAll(
                { assertTrue(waited, "rig: it waits behind the broadcast") },
                { assertTrue(direct.isCompleted) },
            )
        }

    @Test
    fun aFlushWaitsForWhatIsQueued() =
        hungRelayTest {
            val rig = rig(RelayPolicy.InOrder) { delay(1.seconds) }
            for (counter in 1..3) rig.seam.broadcast(entry(7, counter))
            val short = rig.seam.flush(1.seconds)
            val sentByThen = rig.sentTo(b).size
            val full = rig.seam.flush(Duration.INFINITE)
            assertAll(
                { assertEquals(FlushOutcome.TimedOut, short) },
                { assertTrue(sentByThen < 3, "rig: some were still queued") },
                { assertEquals(FlushOutcome.Drained, full) },
                { assertEquals(listOf("7:1", "7:2", "7:3"), rig.sentTo(b)) },
            )
        }

    @Test
    fun aNeighbourThatLeavesDoesNotCountAgainstAFlush() =
        hungRelayTest {
            val rig = rig(RelayPolicy.InOrder)
            for (counter in 1..2) rig.seam.broadcast(entry(7, counter))
            val flush = backgroundScope.async { rig.seam.flush(Duration.INFINITE) }
            runCurrent()
            rig.base.removePeer(b)
            runCurrent()
            assertTrue(flush.isCompleted)
            assertEquals(FlushOutcome.Drained, flush.await())
        }

    @Test
    fun aCloseEndsAFlushEvenIfTheSendIgnoresIt() =
        hungRelayTest {
            val released = CompletableDeferred<Unit>()
            val rig = rig(RelayPolicy.InOrder) { withContext(NonCancellable) { released.await() } }
            rig.seam.broadcast(entry(7, 1))
            val flush = backgroundScope.async { rig.seam.flush(Duration.INFINITE) }
            runCurrent()
            rig.seam.close()
            runCurrent()
            val flushed = flush.isCompleted
            val stillSending = rig.sends.ended == 0
            released.complete(Unit)
            assertAll(
                { assertTrue(stillSending, "rig: the send ignores the close") },
                { assertTrue(flushed) },
            )
        }

    /** The seam promises no wait here: [Seam.flush] is for that. What an idle link takes at once is not lost. */
    @Test
    fun aGoodbyeOnAnIdleLinkIsSentBeforeTheClose() =
        hungRelayTest {
            val rig = rig(RelayPolicy.InOrder)
            rig.seam.broadcast(entry(7, 1))
            rig.seam.broadcast(entry(7, 2))
            rig.seam.close()
            assertEquals(listOf("7:1", "7:2"), rig.sentTo(c), "with no turn given to any other coroutine")
        }

    // ── Rig ───────────────────────────────────────────────────────────────────

    @Test
    fun aFlushThatAsksOnlyThisDeviceArrivesAsOne() = hungRelayTest {
        val rig = rig(RelayPolicy.InOrder)
        rig.sends.hangs = false
        rig.seam.flushFromThisDevice(Duration.INFINITE)
        rig.seam.flush(Duration.INFINITE)
        assertEquals(listOf(true, false), rig.sends.onlyThisDevice)
    }

    private class Rig(
        val base: FakeSeam,
        val sends: RelaySends,
        val seam: GossipSeam,
        private val incoming: List<Swatch>,
    ) {
        /** A frame of [author]'s own making, with [counter] for its header's sequence as well. */
        suspend fun deliver(link: PeerId, author: Int, counter: Int) =
            base.deliver(link, GossipFrame.origin(PeerId("author-$author"), counter.toLong(), 16, entry(author, counter)).encode())

        fun delivered(): List<String> = incoming.map { describe(it.toByteArray()) }

        fun sentTo(peer: PeerId): List<String> =
            base.directed.filter { it.first == peer }.mapNotNull { GossipFrame.tryDecode(Swatch(it.second)) }.map { describe(it.payload) }

        fun pongsTo(peer: PeerId): Int = base.directed.count { (to, bytes) -> to == peer && bytes.contentEquals(PONG) }
    }

    /** Runs [onSend] before each send to [slow] but a heartbeat, while [hangs]. */
    private class RelaySends(
        private val base: FakeSeam,
        private val slow: PeerId,
        private val onSend: suspend () -> Unit,
    ) : Seam by base {
        var hangs = true
        var started = 0
        var ended = 0

        override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
            if (peer == slow && hangs && !payload.isHeartbeat()) {
                started++
                try {
                    onSend()
                } finally {
                    ended++
                }
            }
            base.sendTo(peer, payload)
        }

        /** Of each flush, whether it asked for no more ([asksOnlyThisDevice]). */
        val onlyThisDevice = mutableListOf<Boolean>()

        override suspend fun flush(timeout: Duration): FlushOutcome {
            onlyThisDevice += asksOnlyThisDevice()
            return FlushOutcome.Drained
        }
    }

    private fun TestScope.rig(
        relay: RelayPolicy,
        onSend: suspend () -> Unit = { awaitCancellation() },
    ): Rig {
        val base = FakeSeam(self, setOf(self, a, b, c))
        val sends = RelaySends(base, b, onSend)
        val seam =
            GossipSeam(
                base = sends,
                random = Random(0),
                clock = { Instant.fromEpochMilliseconds(0) },
                jitter = Duration.ZERO..Duration.ZERO,
                relay = relay,
            )
        seam.start(backgroundScope)
        val incoming = mutableListOf<Swatch>()
        backgroundScope.launch { seam.incoming.collect { incoming += it } }
        runCurrent()
        return Rig(base, sends, seam, incoming)
    }

    private fun hungRelayTest(body: suspend TestScope.() -> Unit) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { body() }

    private companion object {
        val PING = HeartbeatPartitionDetector.PING_PREFIX.encodeToByteArray()
        val PONG = HeartbeatPartitionDetector.PONG_PREFIX.encodeToByteArray()

        val NEWEST =
            RelayPolicy.NewestPerAuthor(
                read = { if (it.size == 2) RelayEntry(RelayAuthor(byteArrayOf(it[0])), it[1].toLong()) else null },
                verify = { true },
            )

        fun entry(author: Int, counter: Int): ByteArray = byteArrayOf(author.toByte(), counter.toByte())

        fun describe(payload: ByteArray): String = "${payload[0]}:${payload[1]}"

        fun ByteArray.isHeartbeat(): Boolean = decodeToString().let {
            it.startsWith(HeartbeatPartitionDetector.PING_PREFIX) || it.startsWith(HeartbeatPartitionDetector.PONG_PREFIX)
        }
    }
}
