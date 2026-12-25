package us.tractat.kuilt.tcp

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.ServerSocket
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real loopback sockets, whose sends block their thread
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import us.tractat.kuilt.conformance.MeshConformanceSuite
import us.tractat.kuilt.conformance.StallRig
import us.tractat.kuilt.conformance.StalledMember
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.peerMesh
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.time.Duration.Companion.seconds

/**
 * A `peerMesh` with a real loopback socket for each pair of members.
 *
 * Teardown closes the sockets, not only the seams: a send into a socket nobody reads blocks its thread,
 * and only closing the socket frees it.
 */
class TcpMeshConformanceTest : MeshConformanceSuite() {
    private val selector = SelectorManager(Dispatchers.IO)
    private lateinit var serverSocket: ServerSocket
    private val sockets = mutableListOf<Socket>()

    @BeforeTest
    fun listen() {
        serverSocket = runBlocking { aSocket(selector).tcp().bind("127.0.0.1", 0) }
    }

    @AfterTest
    fun closeSockets() {
        sockets.forEach { it.close() }
        serverSocket.close()
        selector.close()
    }

    override suspend fun newMeshOfSize(n: Int): List<Seam> = withContext(Dispatchers.IO) {
        val links = List(n) { mutableListOf<Connection>() }
        for (i in 0 until n) for (j in i + 1 until n) {
            val (atI, atJ) = socketPair()
            links[i] += tcpConnection(atI, Dispatchers.IO)
            links[j] += tcpConnection(atJ, Dispatchers.IO)
        }
        links.mapIndexed { i, ends -> async { peerMesh(PeerId("peer-$i"), ends, Dispatchers.IO, Random(i)) } }.awaitAll()
    }

    private suspend fun socketPair(): Pair<Socket, Socket> = withContext(Dispatchers.IO) {
        val port = (serverSocket.localAddress as InetSocketAddress).port
        val accepting = async { serverSocket.accept() }
        val dialed = aSocket(selector).tcp().connect("127.0.0.1", port)
        val accepted = accepting.await()
        sockets += listOf(dialed, accepted)
        dialed to accepted
    }

    override fun stalledMember(): StalledMember = StalledMember.FallsShort(
        StallRig(patience = 3.seconds, context = Dispatchers.IO, release = { sockets.forEach { it.close() } }),
        holdsUpTheOthers = true,
        staysInPeers = true,
        reason = "MeshSeam.broadcast sends to one link after another, and a send into a full socket blocks its thread (#4402)",
    )
}
