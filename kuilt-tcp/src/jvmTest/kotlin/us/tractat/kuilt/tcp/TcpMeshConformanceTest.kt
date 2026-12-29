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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
import us.tractat.kuilt.core.fabric.MeshLimits
import us.tractat.kuilt.core.fabric.peerMesh
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A `peerMesh` with a real loopback socket for each pair of members.
 *
 * Teardown closes the sockets, not only the seams: a send into a socket nobody reads blocks its thread,
 * and only closing the socket frees it.
 *
 * A member stops reading only once the buffers on the way to it are full, and Linux lets a receive buffer grow:
 * to 32 MiB or more on some kernels, which is more than the suite sends. So the higher index dials, with a
 * [RECEIVE_BUFFER_BYTES] of its own, which the kernel then leaves alone. The suite's stalled member is the
 * second seam and its sender the first. Ktor has no such setting for an accepted socket, so the sender's own
 * buffer still grows to the kernel's limit, by default 4 MiB.
 */
class TcpMeshConformanceTest : MeshConformanceSuite() {
    private val selector = SelectorManager(Dispatchers.IO)
    private lateinit var serverSocket: ServerSocket
    private val sockets = mutableListOf<Socket>()
    private val dialling = Mutex()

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
            val (atJ, atI) = socketPair()
            links[i] += tcpConnection(atI, Dispatchers.IO)
            links[j] += tcpConnection(atJ, Dispatchers.IO)
        }
        links.mapIndexed { i, ends -> async { peerMesh(PeerId("peer-$i"), ends, Dispatchers.IO, Random(i), limits = MeshLimits(stallBound = STALL_BOUND)) } }.awaitAll()
    }

    /** The end that dialed, whose receive buffer is fixed, and the end that accepted. One at a time, since the next one accepted is taken to be this one. */
    private suspend fun socketPair(): Pair<Socket, Socket> = dialling.withLock {
        withContext(Dispatchers.IO) {
            val port = (serverSocket.localAddress as InetSocketAddress).port
            val accepting = async { serverSocket.accept() }
            val dialed = aSocket(selector).tcp().connect("127.0.0.1", port) { receiveBufferSize = RECEIVE_BUFFER_BYTES }
            val accepted = accepting.await()
            sockets += listOf(dialed, accepted)
            dialed to accepted
        }
    }

    override fun stalledMember(): StalledMember = StalledMember.IsLetGo(
        StallRig(patience = STALL_BOUND * 3, context = Dispatchers.IO, release = { sockets.forEach { it.close() } }),
    )

    private companion object {
        /** Shorter than the mesh's own 10 s, to keep the test quick. */
        val STALL_BOUND = 2.seconds

        const val RECEIVE_BUFFER_BYTES = 64 * 1024
    }

    override fun deadLink(): DeadLink = DeadLink.LetsThePeerBack(
        DeadLinkRig(
            MeshReturn.entries.toSet(), step = 2.seconds, patience = 6.seconds, inDoubt = RedialInDoubt.Wins,
            lateLoser = LateLoser.KeepsTheOrder, context = Dispatchers.IO,
            strangers = { favours -> meshStrangers(favours, drainBound = 100.milliseconds) { linkPair() } },
        ) { favours, comesBack ->
            meshDeadLinkPair(favours, comesBack, drainBound = 100.milliseconds) { linkPair() }
        },
    )

    private suspend fun linkPair(): Pair<Connection, Connection> {
        val (dialed, accepted) = socketPair()
        return tcpConnection(dialed, Dispatchers.IO) to tcpConnection(accepted, Dispatchers.IO)
    }
}
