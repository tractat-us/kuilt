package us.tractat.kuilt.websocket

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.server.application.install
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.close
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: a real Ktor session needs real time and a thread that outlives the test's own job
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import us.tractat.kuilt.conformance.CancelledCallerFixture
import us.tractat.kuilt.conformance.ConnectionSendConformanceSuite
import us.tractat.kuilt.conformance.StalledLinkFixture
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.Flush
import us.tractat.kuilt.core.fabric.flush
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/**
 * [ConnectionSendConformanceSuite] over a real Netty server and a real Ktor client: one binding per
 * side of the session and per way it can die.
 *
 * Deterministic, not sampled. Each binding polls `outgoing.isClosedForSend`, which sends nothing,
 * so [deadLink] returns only once the session's own queue is dead. A session's queue dies either in
 * `runOutgoingProcessor`'s `finally`, which cancels it (Netty, CIO), or in the OkHttp listener's
 * `onClosed`, which closes it with a `CancellationException`. Both make `session.send` throw a
 * cancellation at a caller nobody cancelled.
 *
 * The session is opened in [rigScope], not by the caller: Ktor parents a client session's coroutines
 * to the job that opened it, and the caller here is `runTest`'s, which would then wait for them.
 */
abstract class WebSocketConnectionSendConformanceRig(
    private val engine: HttpClientEngineFactory<*>,
    private val liveClientAnswer: FlushOutcome = FlushOutcome.Drained,
    private val queueLimit: Int? = null,
) : ConnectionSendConformanceSuite() {

    private val rigScope = RealThreadTestScope(Dispatchers.Default)
    private val stalledPeers = CopyOnWriteArrayList<AutoCloseable>()
    private val serverSessions = Channel<DefaultWebSocketServerSession>(Channel.UNLIMITED)
    private lateinit var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>
    private lateinit var httpClient: HttpClient

    /** What the next handshake red needs to name its listener (#3754); rendered only on a failed dial. */
    private val forensics = HandshakeForensics(PATH)

    // Started here rather than in `runBlocking`, whose receiver would bind `embeddedServer` to the
    // `CoroutineScope` overload and parent the server to the blocking job.
    @BeforeTest
    fun startServer() {
        // Loopback, not the wildcard: the address the session dials (#3754; see LOOPBACK_HOST).
        server = embeddedServer(Netty, port = 0, host = LOOPBACK_HOST) {
            forensics.install(this)
            install(WebSockets) { channels { queueLimit?.let { outgoing = bounded(it) } } }
            routing {
                webSocket(PATH) {
                    serverSessions.send(this)
                    closeReason.await()
                }
            }
            forensics.routeInstalled()
        }
        server.start(wait = false)
        forensics.serverStarted(runBlocking { server.engine.resolvedConnectors().first() })
        httpClient = HttpClient(engine) { install(ClientWebSockets) { channels { queueLimit?.let { outgoing = bounded(it) } } } }
    }

    @AfterTest
    fun stopServer() {
        stalledPeers.forEach { it.close() }
        httpClient.close()
        server.stop(gracePeriodMillis = 100, timeoutMillis = 1_000)
        rigScope.close()
    }

    /** Kill the session in whichever way this binding is about, and return the end under test. */
    protected abstract suspend fun killOneEnd(
        serverEnd: DefaultWebSocketServerSession,
        clientEnd: DefaultClientWebSocketSession,
    ): DefaultWebSocketSession

    /** The server's end, whose client reads nothing after the upgrade. */
    override suspend fun stalledLink(): StalledLinkFixture = whileNobodyReads(serverOfAClientThatNeverReads())

    /** What a send waits for is room in Ktor's queue, and by default that has no limit. Pacing is what holds a kuilt sender back. */
    protected fun whileNobodyReads(link: Connection): StalledLinkFixture =
        if (queueLimit == null) StalledLinkFixture.NeverWaits(link, "Ktor queues every frame, without a limit") else StalledLinkFixture.Waits(link)

    private suspend fun serverOfAClientThatNeverReads(): Connection {
        val client = clientThatNeverReads().also { stalledPeers += it }
        check(client.isConnected)
        return WebSocketConnection(rigScope.async { withTimeout(SESSION_BOUND) { serverSessions.receive() } }.await())
    }

    /** The client's end, whose server reads nothing after the upgrade. */
    protected suspend fun clientOfAServerThatNeverReads(): Connection {
        val far = HeldHandshakeServer(observation = SESSION_BOUND, stopsReading = true).also { stalledPeers += it }
        far.finishHandshake()
        return WebSocketConnection(rigScope.async { httpClient.webSocketSession(far.url) }.await())
    }

    /** Every binding here is a channel send, which has a cancellation check on its closed path. */
    override fun cancelledCaller(): CancelledCallerFixture = CancelledCallerFixture.Observes

    /** The rig's port is its own: a loopback thief cannot bind it while the rig holds it (#3754). */
    @Test
    fun aLoopbackListenerCannotTakeTheRigPort(): TestResult = runTest {
        assertLoopbackThiefRefused(server.engine.resolvedConnectors().first().port)
    }

    private suspend fun openSession(): Pair<DefaultWebSocketServerSession, DefaultClientWebSocketSession> {
        val port = server.engine.resolvedConnectors().first().port
        val url = "ws://$LOOPBACK_HOST:$port$PATH"
        val clientEnd = forensics.dial(url) { httpClient.webSocketSession(url) }
        return withTimeout(SESSION_BOUND) { serverSessions.receive() } to clientEnd
    }

    override suspend fun deadLink(): Connection =
        rigScope.async {
            val (serverEnd, clientEnd) = openSession()
            val dead = killOneEnd(serverEnd, clientEnd)
            withTimeout(SESSION_BOUND) {
                while (!dead.outgoing.isClosedForSend) delay(POLL)
            }
            WebSocketConnection(dead)
        }.await()

    /**
     * A dead session cannot confirm anything. Ktor's own `flush` is no help here: on a session that has
     * closed it returns normally, having written nothing, and on OkHttp it does nothing at all.
     *
     * [deadLink] waits for `isClosedForSend`, so this sees only a session that already says it is dead.
     * The two tests below are the ones that see a session that does not.
     */
    @Test
    fun flushOnADeadSessionConfirmsNothing(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            val dead = deadLink()
            assertConfirmsNothing(dead, dead.flush(Duration.INFINITE))
        }

    /**
     * With no wait for `isClosedForSend`, because an OkHttp session's queue stays open until the far end
     * answers the close, and an answer read off that queue would be `Drained` for a closed link.
     */
    @Test
    fun flushStraightAfterALocalCloseConfirmsNothing(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            val outcomes = rigScope.async {
                val (serverEnd, clientEnd) = openSession()
                listOf(clientEnd, serverEnd).map { end ->
                    val link = WebSocketConnection(end)
                    link.close()
                    link to link.flush(Duration.INFINITE)
                }
            }.await()
            assertAll(
                { assertConfirmsNothing(outcomes[0].first, outcomes[0].second, "client end") },
                { assertConfirmsNothing(outcomes[1].first, outcomes[1].second, "server end") },
            )
        }

    /** An end that can answer says that the link is over. One that never can, on OkHttp, still says only that. */
    private fun assertConfirmsNothing(link: Connection, outcome: FlushOutcome, message: String? = null) {
        when (link.traits.flush) {
            is Flush.Confirms -> assertIs<FlushOutcome.Failed>(outcome, message)
            is Flush.No -> assertEquals(FlushOutcome.Unsupported, outcome, message)
        }
    }

    /**
     * What a healthy session answers on each end. OkHttp's `Drained` was the defect: its session ignores
     * what `WebSocket.send` returns, so a frame past OkHttp's 16 MiB queue is dropped with no error.
     */
    @Test
    fun flushOnALiveSessionAnswersWhatItsEngineCanConfirm(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            val outcomes = rigScope.async {
                val (serverEnd, clientEnd) = openSession()
                listOf(serverEnd, clientEnd).map { WebSocketConnection(it).flush(Duration.INFINITE) }
            }.await()
            assertEquals(listOf(FlushOutcome.Drained, liveClientAnswer), outcomes, "server end, then client end")
        }

    /** Each end aborts in turn. No close frame is sent, so this is also what the far end makes of that. */
    @Test
    fun anAbortEndsTheLinkAtBothEnds(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            val seen = rigScope.async {
                listOf(true, false).map { serverAborts ->
                    val (serverEnd, clientEnd) = openSession()
                    val ends = listOf(WebSocketConnection(serverEnd), WebSocketConnection(clientEnd))
                    val (near, far) = if (serverAborts) ends else ends.reversed()
                    val reads = listOf(near, far).map { rigScope.async { it.incoming.outcome() } }
                    delay(POLL)
                    near.abort()
                    val sent = try {
                        near.send(byteArrayOf(1))
                        null
                    } catch (failure: Throwable) {
                        currentCoroutineContext().ensureActive()
                        failure
                    }
                    Aborted(near, serverAborts, reads.map { withTimeoutOrNull(SESSION_BOUND) { it.await() } }, sent, near.flush(Duration.INFINITE))
                }
            }.await()
            assertAll(
                *seen.map { end ->
                    {
                        assertAll(
                            { assertEquals(listOf("ended", "ended"), end.reads.map { it?.substringBefore(':') }, "near then far, $end") },
                            { assertIs<IOException>(end.sent, "$end") },
                            { assertConfirmsNothing(end.near, end.flush, "$end") },
                        )
                    }
                }.toTypedArray(),
            )
        }

    /**
     * The server's end of a session whose client reads nothing after the upgrade. A raw socket, because Ktor's
     * clients go on reading theirs whatever the app does.
     */
    protected suspend fun <T> withAPeerThatNeverReads(body: suspend CoroutineScope.(DefaultWebSocketServerSession) -> T): T =
        clientThatNeverReads().use { rigScope.async { body(withTimeout(SESSION_BOUND) { serverSessions.receive() }) }.await() }

    private suspend fun clientThatNeverReads(): Socket {
        val port = server.engine.resolvedConnectors().first().port
        val upgrade = listOf(
            "GET $PATH HTTP/1.1", "Host: $LOOPBACK_HOST:$port", "Upgrade: websocket", "Connection: Upgrade",
            "Sec-WebSocket-Version: 13", "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==", "", "",
        )
        return Socket(LOOPBACK_HOST, port).also { it.getOutputStream().write(upgrade.joinToString("\r\n").encodeToByteArray()) }
    }

    private data class Aborted(
        val near: Connection,
        val serverAborts: Boolean,
        val reads: List<String?>,
        val sent: Throwable?,
        val flush: FlushOutcome,
    )

    /** How reading ended: a cancellation nobody asked for is told apart, since it would cancel the reader's seam. */
    private suspend fun Flow<ByteArray>.outcome(): String =
        try {
            collect { }
            "ended"
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            if (failure is CancellationException) "cancelled: $failure" else "ended: $failure"
        }

    private companion object {
        const val PATH = "/send-conformance"
        val SESSION_BOUND = 15.seconds
        val POLL = 5.milliseconds
    }
}

/** The hub's end after its client sent a close frame: the path a closed spoke takes on a real hub. */
class ServerEndAfterClientCloseFrameSendConformanceTest : WebSocketConnectionSendConformanceRig(CIO) {
    override suspend fun killOneEnd(
        serverEnd: DefaultWebSocketServerSession,
        clientEnd: DefaultClientWebSocketSession,
    ): DefaultWebSocketSession {
        clientEnd.close()
        return serverEnd
    }
}

/** The hub's end after its client's session was dropped without a close frame. */
class ServerEndAfterClientAbortSendConformanceTest : WebSocketConnectionSendConformanceRig(CIO) {
    override suspend fun killOneEnd(
        serverEnd: DefaultWebSocketServerSession,
        clientEnd: DefaultClientWebSocketSession,
    ): DefaultWebSocketSession {
        clientEnd.cancel()
        return serverEnd
    }
}

/** The hub's end after the hub itself closed it. */
class ServerEndAfterLocalCloseSendConformanceTest : WebSocketConnectionSendConformanceRig(CIO) {
    override suspend fun killOneEnd(
        serverEnd: DefaultWebSocketServerSession,
        clientEnd: DefaultClientWebSocketSession,
    ): DefaultWebSocketSession {
        serverEnd.close()
        return serverEnd
    }

    /**
     * Why `abort` is not `close`: a close frame waits behind the frames the peer has not read, and the session
     * waits with it.
     */
    @Test
    fun anAbortEndsASessionWhosePeerHasStoppedReading(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            val (stuck, ended) = withAPeerThatNeverReads { serverEnd ->
                val link = WebSocketConnection(serverEnd)
                launch(start = CoroutineStart.UNDISPATCHED) { runCatchingCancellable { repeat(UNREAD_FRAMES) { link.send(ByteArray(UNREAD_FRAME_BYTES)) } } }
                val stuck = withTimeoutOrNull(1.seconds) { serverEnd.flush() } == null
                launch { link.abort() }
                stuck to withTimeoutOrNull(3.seconds) { checkNotNull(serverEnd.coroutineContext[Job]).join() }
            }
            assertAll(
                { assertTrue(stuck, "rig: frames are waiting for the far end to read") },
                { assertNotNull(ended, "the session is over") },
            )
        }

    private companion object {
        const val UNREAD_FRAMES = 200
        const val UNREAD_FRAME_BYTES = 256 * 1024
    }
}

class CioClientEndAfterServerCloseSendConformanceTest : CioClientEndSendConformanceRig()

/** An app can limit Ktor's queue. A send then waits for room in it, and [WebSocketConnection.abort] has a send to end. */
class CioClientEndWithALimitedQueueSendConformanceTest : CioClientEndSendConformanceRig(queueLimit = 4)

/** The same at the hub's end. */
class ServerEndWithALimitedQueueSendConformanceTest : WebSocketConnectionSendConformanceRig(CIO, queueLimit = 4) {
    override suspend fun killOneEnd(
        serverEnd: DefaultWebSocketServerSession,
        clientEnd: DefaultClientWebSocketSession,
    ): DefaultWebSocketSession {
        clientEnd.close()
        return serverEnd
    }
}

/** A CIO client's end after the server closed it. */
abstract class CioClientEndSendConformanceRig(queueLimit: Int? = null) : WebSocketConnectionSendConformanceRig(CIO, queueLimit = queueLimit) {
    override suspend fun stalledLink(): StalledLinkFixture = whileNobodyReads(clientOfAServerThatNeverReads())

    override suspend fun killOneEnd(
        serverEnd: DefaultWebSocketServerSession,
        clientEnd: DefaultClientWebSocketSession,
    ): DefaultWebSocketSession {
        serverEnd.close()
        return clientEnd
    }
}

/**
 * An OkHttp client's end after the server closed it. A different mechanism from CIO's, and the reason
 * this binding exists: the OkHttp engine has its own session class, whose `onClosed` closes the
 * outgoing channel with a `CancellationException` rather than cancelling it.
 */
class OkHttpClientEndAfterServerCloseSendConformanceTest :
    WebSocketConnectionSendConformanceRig(OkHttp, liveClientAnswer = FlushOutcome.Unsupported) {
    override suspend fun stalledLink(): StalledLinkFixture = StalledLinkFixture.NeverWaits(
        clientOfAServerThatNeverReads(),
        "OkHttp takes each frame at once into a queue of its own, and drops what goes past 16 MiB there",
    )

    override suspend fun killOneEnd(
        serverEnd: DefaultWebSocketServerSession,
        clientEnd: DefaultClientWebSocketSession,
    ): DefaultWebSocketSession {
        serverEnd.close()
        return clientEnd
    }
}
