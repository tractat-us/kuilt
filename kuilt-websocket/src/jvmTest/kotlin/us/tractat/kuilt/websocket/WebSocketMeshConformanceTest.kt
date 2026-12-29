package us.tractat.kuilt.websocket

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real Ktor sessions need real time and threads that outlive the test's own job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.conformance.DeadLink
import us.tractat.kuilt.conformance.DeadLinkRig
import us.tractat.kuilt.conformance.LateLoser
import us.tractat.kuilt.conformance.MeshConformanceSuite
import us.tractat.kuilt.conformance.MeshReturn
import us.tractat.kuilt.conformance.RedialInDoubt
import us.tractat.kuilt.conformance.StallRig
import us.tractat.kuilt.conformance.StalledMember
import us.tractat.kuilt.conformance.meshDeadLinkPair
import us.tractat.kuilt.conformance.meshStrangers
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.test.RealThreadTestScope
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/**
 * A `peerMesh` with a real WebSocket session for each pair of members. The lower index holds the server's
 * end, which is a [KtorConnectionSource]'s, as on a hub.
 *
 * One thing here is Ktor's and not `MeshSeam`'s: the server pings. A member that reads nothing never answers, so Ktor may end
 * its session before the mesh's own limit lets it go. Netty would also end it
 * after a write has waited 10 s. That is off here, because other engines have no such limit and the ping is
 * what kuilt sets up.
 *
 * A member does not stop by leaving its `incoming` alone, since its session goes on reading the socket.
 * So the first member's session with the second runs through a [PausableTcpProxy], and the suite stops that.
 */
class WebSocketMeshConformanceTest : MeshConformanceSuite() {
    private val rigScope = RealThreadTestScope(Dispatchers.Default)
    private lateinit var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>
    private lateinit var source: KtorConnectionSource
    private lateinit var httpClient: HttpClient
    private lateinit var proxy: PausableTcpProxy
    private val dialling = Mutex()

    @BeforeTest
    fun startServer() {
        server = embeddedServer(
            Netty,
            configure = {
                connector {
                    host = LOOPBACK_HOST
                    port = 0
                }
                responseWriteTimeoutSeconds = 0
            },
        ) {
            source = KtorConnectionSource(this, PATH, PING_PERIOD)
        }
        server.start(wait = false)
        proxy = PausableTcpProxy(LOOPBACK_HOST, runBlocking { serverPort() })
        httpClient = HttpClient(CIO) { install(ClientWebSockets) }
    }

    @AfterTest
    fun stopServer() {
        proxy.close()
        httpClient.close()
        server.stop(gracePeriodMillis = 100, timeoutMillis = 1_000)
        rigScope.close()
    }

    // In the rig's scope: Ktor parents a client session to the job that opened it, and `runTest` would wait for it.
    override suspend fun newMeshOfSize(n: Int): List<Seam> = rigScope.async {
        val links = List(n) { mutableListOf<Connection>() }
        for (i in 0 until n) for (j in i + 1 until n) {
            val port = if (i == 0 && j == 1) proxy.port else serverPort()
            val client = httpClient.webSocketSession("ws://$LOOPBACK_HOST:$port$PATH")
            links[i] += withTimeout(15.seconds) { source.accept() }
            links[j] += WebSocketConnection(client)
        }
        links.mapIndexed { i, ends -> async { peerMesh(PeerId("peer-$i"), ends, Dispatchers.Default, Random(i)) } }.awaitAll()
    }.await()

    private suspend fun serverPort(): Int = server.engine.resolvedConnectors().first().port

    override fun stalledMember(): StalledMember = StalledMember.IsLetGo(
        StallRig(
            patience = PING_PERIOD * 3,
            context = Dispatchers.Default,
            memberTakes = 0,
            stop = { _, _ -> proxy.stopReadingUpstream() },
        ),
    )

    private companion object {
        const val PATH = "/mesh-conformance"

        /** A hub's own default is 15 s. Shorter, but long enough that a busy machine answers in time. */
        val PING_PERIOD = 4.seconds
    }

    override fun deadLink(): DeadLink = DeadLink.LetsThePeerBack(
        DeadLinkRig(
            MeshReturn.entries.toSet(), step = 2.seconds, patience = 6.seconds, inDoubt = RedialInDoubt.Wins,
            lateLoser = LateLoser.KeepsTheOrder, context = Dispatchers.Default,
            strangers = { favours -> meshStrangers(favours, drainBound = 100.milliseconds) { sessionPair() } },
        ) { favours, comesBack ->
            meshDeadLinkPair(favours, comesBack, drainBound = 100.milliseconds) { sessionPair() }
        },
    )

    /** The client's end and the server's. One at a time, since the server's next session is taken to be this one. */
    private suspend fun sessionPair(): Pair<Connection, Connection> = dialling.withLock {
        rigScope.async {
            val client = httpClient.webSocketSession("ws://$LOOPBACK_HOST:${serverPort()}$PATH")
            WebSocketConnection(client) to withTimeout(15.seconds) { source.accept() }
        }.await()
    }
}
