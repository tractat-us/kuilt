package us.tractat.kuilt.websocket

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CoreInternalApi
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
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/**
 * What `Drained` promises, over a real socket: a burst that was flushed before the close arrives whole, although the
 * consumer is slow and still sending (#3111).
 *
 * Its send fails on the link that the close ended. That ends its sending, and not its reading:
 * `LinkSeamFlushTest.aSendThatFailsCostsNothingThatHadArrived` has it on one clock.
 *
 * On a link that both ends pace, and with an older far end, which knows no pace. The `arrived` counts are in this
 * test's output, in the results XML.
 */
class WebSocketFlushPeerTrafficTest {
    private val rigScope = RealThreadTestScope(Dispatchers.Default)
    private lateinit var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>
    private lateinit var hosts: Map<LinkSettings, KtorServerLoom>
    private lateinit var httpClient: HttpClient
    private var port = 0

    // Started here rather than in `runBlocking`, whose receiver would bind `embeddedServer` to the
    // `CoroutineScope` overload and parent the server to the blocking job.
    @BeforeTest
    fun setUp() {
        server = embeddedServer(Netty, port = 0, host = LOOPBACK_HOST) {
            hosts = PATHS.mapValues { (settings, path) ->
                KtorServerLoom(this, path, PeerId("host"), Dispatchers.IO, 15.seconds, { null }, UnobservedConnectivity, settings)
            }
        }
        server.start(wait = false)
        port = runBlocking { server.engine.resolvedConnectors().first().port }
        httpClient = HttpClient(CIO) { install(ClientWebSockets) }
    }

    @AfterTest
    fun tearDown() {
        httpClient.close()
        server.stop(gracePeriodMillis = 100, timeoutMillis = 1_000)
        rigScope.close()
    }

    private class Trial(val outcome: FlushOutcome, val arrived: List<Int>, val peerFramesSent: Int)

    private suspend fun connectedPair(settings: LinkSettings): Pair<Seam, Seam> = coroutineScope {
        val host = async { hosts.getValue(settings).host(Pattern("limit")) }
        val advertisement = WebSocketAdvertisement(
            url = "ws://$LOOPBACK_HOST:$port${PATHS.getValue(settings)}",
            serverPeerId = PeerId("host"),
            sessionName = "limit",
        )
        val joiner = KtorClientLoom(httpClient).join(advertisement)
        host.await() to joiner
    }

    private suspend fun trial(settings: LinkSettings, peerTraffic: Boolean, fromHost: Boolean): Trial = coroutineScope {
        val (host, joiner) = connectedPair(settings)
        val (sender, receiver) = if (fromHost) host to joiner else joiner to host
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

    private fun assertEveryTrialIsHonest(trials: List<Trial>) {
        assertAll(
            { assertEquals(TRIALS_PER_END * 2, trials.size, "rig: every trial ran") },
            { assertEquals(trials.size, trials.count { it.outcome == FlushOutcome.Drained }, "every flush said Drained") },
            { assertTrue(trials.all { t -> t.arrived == t.arrived.indices.toList() }, "what arrives is an in-order prefix") },
        )
    }

    private suspend fun trialsFromBothEnds(settings: LinkSettings, peerTraffic: Boolean): List<Trial> =
        rigScope.async {
            listOf(true, false).flatMap { fromHost -> List(TRIALS_PER_END) { trial(settings, peerTraffic, fromHost) } }
        }.await()

    @Test
    fun aSlowConsumerStillSendingGetsAFlushedBurstWhole(): TestResult = burstArrivesWhole(PACES, peerTraffic = true)

    @Test
    fun soDoesOneOnALinkThatIsNotPaced(): TestResult = burstArrivesWhole(PLAIN, peerTraffic = true)

    /** The same slow consumer, with nothing coming back but its reports. */
    @Test
    fun withNothingComingBackTheSameBurstArrivesWhole(): TestResult = burstArrivesWhole(PACES, peerTraffic = false)

    private fun burstArrivesWhole(settings: LinkSettings, peerTraffic: Boolean): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            val trials = trialsFromBothEnds(settings, peerTraffic)
            println("peerTraffic=$peerTraffic burst=$BURST arrived=${trials.map { it.arrived.size }}")
            assertEveryTrialIsHonest(trials)
            assertEquals(List(trials.size) { BURST }, trials.map { it.arrived.size }, "every frame in every trial")
            if (peerTraffic) assertTrue(trials.all { it.peerFramesSent > 0 }, "rig: the peer sent nothing in some trial")
        }

    private companion object {
        val PACES = LinkSettings()

        @OptIn(CoreInternalApi::class)
        val PLAIN = PACES.without(Paced)

        /** A server for each. The client offers a pace to both, and has it with the first. */
        val PATHS = mapOf(PACES to "/ws/paced", PLAIN to "/ws/plain")
        const val TRIALS_PER_END = 2
        const val BURST = 600
        const val FRAME_BYTES = 256
        const val CONSUMER_PAUSES_EVERY = 50
        val CONSUMER_PAUSE = 20.milliseconds
        const val PEER_FRAME_BYTES = 2_048
        val PEER_FRAME_EVERY = 100.milliseconds
    }
}
