package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real loopback sockets, which no test scheduler can drive, and several threads so that races can happen
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.nw.NwConnState
import us.tractat.kuilt.nw.NwLoom
import us.tractat.kuilt.nw.NwWeaveReturn
import us.tractat.kuilt.test.RealThreadTestScope
import java.net.InetAddress
import java.nio.channels.AsynchronousChannelGroup
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal const val ROOM_KEY: String = "swatch-oyster-42"

/**
 * Real looms over real loopback sockets, for a suite that builds its own and never closes them. [close] ends
 * them all and then **checks that nothing is left**: no coroutine, no socket, no port and no thread, and that
 * nothing on the looms' own threads threw.
 */
internal class SocketLooms : AutoCloseable {
    private val group = AsynchronousChannelGroup.withFixedThreadPool(2, daemons)
    private val scope = RealThreadTestScope(Dispatchers.Default)
    private val looms = mutableListOf<NwLoom>()
    private val bindings = mutableListOf<SocketNwApi>()

    fun loom(network: PeerDiscovery, seed: Int): NwLoom = socketNwLoom(
        serviceType = SERVICE_TYPE,
        roomKey = ROOM_KEY,
        discovery = network,
        listenAddress = InetAddress.getLoopbackAddress(),
        group = group,
        scope = scope,
        secureRandom = SecureRandom(),
        selfId = PeerId("peer-$seed"),
        random = Random(seed),
        weaveTimeout = 60.seconds,
    ).also { looms += it }

    /** As [loom], but with [SHORT_STALL_BOUND], and built by hand to keep hold of the binding, for [dropEveryConnection]. */
    fun droppableLoom(network: PeerDiscovery, seed: Int): NwLoom {
        val sockets = PskSockets(keyFor(ROOM_KEY), group, SecureRandom(), scope)
        val binding = SocketNwApi(sockets, network, InetAddress.getLoopbackAddress(), scope).also { bindings += it }
        return NwLoom(
            api = binding,
            serviceType = SERVICE_TYPE,
            selfId = PeerId("peer-$seed"),
            policy = DeliveryPolicy.Reliable,
            random = Random(seed),
            weaveTimeout = 60.seconds,
            wovenPathGrace = NwLoom.DEFAULT_WOVEN_PATH_GRACE,
            weaveReturns = NwWeaveReturn.OnFirstPeer,
            maxQueuedBytes = NwLoom.DEFAULT_MAX_QUEUED_BYTES,
            stallBound = SHORT_STALL_BOUND,
            replacementBound = NwLoom.DEFAULT_REPLACEMENT_BOUND,
            ownedBinding = binding,
        ).also { looms += it }
    }

    /** Ends every open connection of the [droppableLoom]s from underneath the seams. Returns how many there were. */
    suspend fun dropEveryConnection(): Int = bindings.sumOf { binding ->
        val open = binding.connectionStates.value.filterValues { it is NwConnState.Viable }.keys
        open.forEach { binding.disconnect(it) }
        open.size
    }

    override fun close() {
        looms.forEach { it.close() }
        try {
            runBlocking { withTimeout(10.seconds) { scope.job.children.forEach { it.join() } } }
            group.shutdown()
            assertTrue(group.awaitTermination(10, TimeUnit.SECONDS), "closing the looms left a socket open")
            scope.assertNoneEscaped()
        } finally {
            group.shutdownNow()
        }
    }
}

/** Shorter than nw's 10 s, since the cases of a slow reader and a stopped one wait for several of these on the real clock. */
internal val SHORT_STALL_BOUND: Duration = 2.seconds

/** A loom takes its clock from whoever weaves, so a suite on virtual time has to step off it. */
internal fun Loom.weavingOnARealClock(): Loom = object : Loom {
    override suspend fun weave(rendezvous: Rendezvous): Seam = withContext(Dispatchers.Default) { this@weavingOnARealClock.weave(rendezvous) }
    override fun capability(): TransportCapability = this@weavingOnARealClock.capability()
}
