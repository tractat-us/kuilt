package us.tractat.kuilt.websocket

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real Ktor sessions need real time and threads that outlive the test's own job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.conformance.MeshConformanceSuite
import us.tractat.kuilt.conformance.StallRig
import us.tractat.kuilt.conformance.StalledMember
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.test.RealThreadTestScope
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.time.Duration.Companion.seconds
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/**
 * A `peerMesh` with a real WebSocket session for each pair of members. The lower index holds the server's end.
 *
 * Here a member does not stop by leaving its `incoming` alone. A Ktor session goes on reading the socket
 * into a queue with no limit. A suspended app reads no socket at all, so the first member's session with
 * the second runs through a [StoppableRelay], and the suite stops that.
 */
class WebSocketMeshConformanceTest : MeshConformanceSuite() {
    private val rigScope = RealThreadTestScope(Dispatchers.Default)
    private val accepted = Channel<DefaultWebSocketServerSession>(Channel.UNLIMITED)
    private lateinit var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>
    private lateinit var httpClient: HttpClient

    /** The first member's link to the second, and the relay under it. Set by [newMeshOfSize]. */
    private lateinit var relay: StoppableRelay
    private lateinit var toTheMember: CountingConnection
    private val forensics = HandshakeForensics(PATH)

    @BeforeTest
    fun startServer() {
        server = embeddedServer(Netty, port = 0, host = LOOPBACK_HOST) {
            forensics.install(this)
            install(WebSockets)
            routing {
                webSocket(PATH) {
                    accepted.send(this)
                    closeReason.await()
                }
            }
            forensics.routeInstalled()
        }
        server.start(wait = false)
        forensics.serverStarted(runBlocking { server.engine.resolvedConnectors().first() })
        httpClient = HttpClient(CIO) { install(ClientWebSockets) }
    }

    @AfterTest
    fun stopServer() {
        relay.close()
        httpClient.close()
        server.stop(gracePeriodMillis = 100, timeoutMillis = 1_000)
        rigScope.close()
    }

    // In the rig's scope: Ktor parents a client session to the job that opened it, and `runTest` would wait for it.
    override suspend fun newMeshOfSize(n: Int): List<Seam> = rigScope.async {
        val links = List(n) { mutableListOf<Connection>() }
        for (i in 0 until n) for (j in i + 1 until n) {
            val relayed = i == 0 && j == 1
            val port = server.engine.resolvedConnectors().first().port
            if (relayed) relay = StoppableRelay(port, rigScope)
            val (atI, atJ) = sessionPair(if (relayed) relay.port else port)
            links[i] += if (relayed) CountingConnection(atI).also { toTheMember = it } else atI
            links[j] += atJ
        }
        links.mapIndexed { i, ends -> async { peerMesh(PeerId("peer-$i"), ends, Dispatchers.Default, Random(i)) } }.awaitAll()
    }.await()

    private suspend fun sessionPair(port: Int): Pair<Connection, Connection> {
        val url = "ws://$LOOPBACK_HOST:$port$PATH"
        val client = forensics.dial(url) { httpClient.webSocketSession(url) }
        val serverEnd = withTimeout(15.seconds) { accepted.receive() }
        return WebSocketConnection(serverEnd) to WebSocketConnection(client)
    }

    override fun stalledMember(): StalledMember = StalledMember.FallsShort(
        StallRig(
            patience = 3.seconds,
            context = Dispatchers.Default,
            sendsHeld = { ((toTheMember.sentBytes - relay.forwardedBytes).coerceAtLeast(0) / FRAME_BYTES).toInt() },
            stop = { _, _ -> relay.stop() },
            release = { relay.close() },
        ),
        holdsUpTheOthers = false,
        staysInPeers = true,
        reason = "a Ktor session's outgoing queue has no limit by default, so a send never waits: the hub keeps every frame in memory, and MeshSeam sees nothing to let the member go for (#4402)",
    )

    private class CountingConnection(private val delegate: Connection) : Connection by delegate {
        private val sent = AtomicLong()
        val sentBytes: Long get() = sent.get()

        override suspend fun send(frame: ByteArray) {
            delegate.send(frame)
            sent.addAndGet(frame.size.toLong())
        }
    }

    /** Passes one connection's bytes both ways to [target], until [stop]: from then on it reads nothing the server sends. */
    private class StoppableRelay(private val target: Int, scope: CoroutineScope) : AutoCloseable {
        private val listener = ServerSocket(0, 1, InetAddress.getByName(LOOPBACK_HOST))
        private val sockets = CopyOnWriteArrayList<Socket>()
        private val stopped = MutableStateFlow(false)
        private val forwarded = AtomicLong()
        val port: Int get() = listener.localPort
        val forwardedBytes: Long get() = forwarded.get()

        init {
            scope.launch(Dispatchers.IO) {
                try {
                    val client = listener.accept().also { sockets += it }
                    val server = Socket(LOOPBACK_HOST, target).also { sockets += it }
                    launch { copy(client, server) { } }
                    copy(server, client) { count ->
                        forwarded.addAndGet(count.toLong())
                        stopped.first { !it }
                    }
                } catch (_: IOException) {
                    // The far end closed, or the test did.
                }
            }
        }

        fun stop() {
            stopped.value = true
        }

        override fun close() {
            listener.close()
            sockets.forEach { it.close() }
        }

        private suspend fun copy(from: Socket, to: Socket, passed: suspend (Int) -> Unit) {
            val buffer = ByteArray(64 * 1024)
            try {
                while (true) {
                    val count = from.getInputStream().read(buffer)
                    if (count < 0) break
                    to.getOutputStream().write(buffer, 0, count)
                    passed(count)
                }
            } catch (_: IOException) {
                // As above.
            } finally {
                to.close()
            }
        }
    }

    private companion object {
        const val PATH = "/mesh-conformance"
        const val FRAME_BYTES = 16 * 1024
    }
}
