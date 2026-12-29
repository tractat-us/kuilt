package us.tractat.kuilt.tcp

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.ServerSocket
import io.ktor.network.sockets.aSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real sockets on a real clock. The consumer's pace has to be real, or a burst and a close outrun nothing, and runTest's clock would skip it.
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.fabric.LinkSettings
import us.tractat.kuilt.core.fabric.Paced
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * What `Drained` promises, over a real socket: a burst that was flushed before the close arrives whole, although the
 * consumer is slow and still sending (#3111).
 *
 * Closing a socket with the consumer still sending resets the connection, and Ktor's read channel then drops what
 * the consumer had not read. So the closing end keeps the socket until the consumer closes too, as `TcpCloseTest` has it.
 * The reset is a race, so this alone would often pass without that.
 *
 * On a link that both ends pace, and with an older far end, which knows no pace. The `arrived` counts are in this
 * test's output, in the results XML.
 */
class TcpFlushPeerTrafficTest {
    private val rigScope = RealThreadTestScope(Dispatchers.Default)
    private val selector = SelectorManager(Dispatchers.IO)

    @AfterTest
    fun tearDown() {
        selector.close()
        rigScope.close()
    }

    private class Trial(val outcome: FlushOutcome, val arrived: List<Int>, val peerFramesSent: Int)

    private fun loom(selfId: PeerId, settings: LinkSettings, listener: ServerSocket? = null) =
        TcpLoom(selfId, selector, Dispatchers.Default.limitedParallelism(1), Dispatchers.IO, DeliveryPolicy.Reliable, listener, settings)

    private suspend fun trial(settings: LinkSettings, peerTraffic: Boolean): Trial = coroutineScope {
        val listener = aSocket(selector).tcp().bind("127.0.0.1", 0)
        val port = (listener.localAddress as InetSocketAddress).port
        val host = async { loom(PeerId("sender"), settings, listener).host(Pattern("limit")) }
        val receiver = loom(PeerId("consumer"), settings).join(TcpAddress("127.0.0.1", port))
        val sender = host.await()
        sender.peers.first { receiver.selfId in it }
        val peerFramesSent = AtomicInteger()
        val arrived = async {
            val indices = mutableListOf<Int>()
            receiver.incoming.take(BURST).collect { frame ->
                val head = frame.toByteArray()
                indices += ((head[0].toInt() and 0xFF) shl 8) or (head[1].toInt() and 0xFF)
                if (indices.size % CONSUMER_PAUSES_EVERY == 0) delay(CONSUMER_PAUSE)
            }
            indices.toList()
        }
        // The burst waits for the peer's first frame, so a trial cannot finish before the peer got going.
        val peerStarted = CompletableDeferred<Unit>()
        val peer = if (peerTraffic) launch { sendUntilTorn(receiver, peerFramesSent, peerStarted) } else null
        if (peerTraffic) peerStarted.await()
        repeat(BURST) { index ->
            val frame = ByteArray(FRAME_BYTES)
            frame[0] = (index shr 8).toByte()
            frame[1] = index.toByte()
            sender.sendTo(receiver.selfId, frame)
        }
        val outcome = sender.flush(Duration.INFINITE)
        sender.close()
        val result = arrived.await()
        peer?.cancelAndJoin()
        receiver.close()
        listener.close()
        Trial(outcome, result, peerFramesSent.get())
    }

    private suspend fun sendUntilTorn(seam: Seam, sent: AtomicInteger, started: CompletableDeferred<Unit>) {
        try {
            while (currentCoroutineContext().isActive) {
                seam.broadcast(ByteArray(PEER_FRAME_BYTES))
                sent.incrementAndGet()
                started.complete(Unit)
                delay(PEER_FRAME_EVERY)
            }
        } catch (_: IllegalStateException) {
            // A cancellation is an IllegalStateException too, and only this job's own may pass.
            currentCoroutineContext().ensureActive()
            // Otherwise the seam tore, which is what this rig is waiting for.
        }
    }

    private suspend fun trials(settings: LinkSettings, peerTraffic: Boolean): List<Trial> =
        rigScope.async { List(TRIALS) { trial(settings, peerTraffic) } }.await()

    private fun assertEveryTrialIsHonest(trials: List<Trial>) {
        assertAll(
            { assertEquals(TRIALS, trials.size, "rig: every trial ran") },
            { assertEquals(TRIALS, trials.count { it.outcome == FlushOutcome.Drained }, "every flush said Drained") },
            { assertTrue(trials.all { t -> t.arrived == t.arrived.indices.toList() }, "what arrives is an in-order prefix") },
        )
    }

    @Test
    fun aSlowConsumerStillSendingGetsAFlushedBurstWhole(): TestResult = burstArrivesWhole(PACES, peerTraffic = true)

    @Test
    fun soDoesOneOnALinkThatIsNotPaced(): TestResult = burstArrivesWhole(PLAIN, peerTraffic = true)

    /** The same slow consumer, with nothing coming back but its reports. */
    @Test
    fun withNothingComingBackTheSameBurstArrivesWhole(): TestResult = burstArrivesWhole(PACES, peerTraffic = false)

    private fun burstArrivesWhole(settings: LinkSettings, peerTraffic: Boolean): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            val trials = trials(settings, peerTraffic)
            println("peerTraffic=$peerTraffic burst=$BURST arrived=${trials.map { it.arrived.size }}")
            assertEveryTrialIsHonest(trials)
            assertEquals(List(trials.size) { BURST }, trials.map { it.arrived.size }, "every frame in every trial")
            if (peerTraffic) assertTrue(trials.all { it.peerFramesSent > 0 }, "rig: the peer sent nothing in some trial")
        }

    private companion object {
        val PACES = LinkSettings()

        @OptIn(CoreInternalApi::class)
        val PLAIN = PACES.without(Paced)
        const val TRIALS = 3
        const val BURST = 3_000
        const val FRAME_BYTES = 16 * 1024
        const val CONSUMER_PAUSES_EVERY = 50
        val CONSUMER_PAUSE = 1.milliseconds
        const val PEER_FRAME_BYTES = 4_096
        val PEER_FRAME_EVERY = 1.milliseconds
    }
}
