package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.map
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.nw.NwEndpoint
import us.tractat.kuilt.nw.NwEndpointChange
import us.tractat.kuilt.nw.NwLoom
import us.tractat.kuilt.nw.NwPeerDiscoverySource
import us.tractat.kuilt.nw.NwWeaveReturn
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.AsynchronousChannelGroup
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration

/** The threads that complete socket operations are called this, and a number. */
internal const val SOCKET_THREADS: String = "kuilt-nw-sockets-"

/** They only hand results over, so two are plenty however many peers there are. */
private const val SOCKET_THREAD_COUNT = 2

/**
 * An [NwLoom] with threads of its own, which finds peers with [discovery]. The desktop's and Android's public
 * loom are both this one. Closing it gives back its threads and sockets, once the peers
 * have closed too or [Lateness] has run out.
 *
 * @param listenAddress where to accept peers: every address there is, so that a change of network needs no new port.
 */
internal fun loomOver(
    discovery: PeerDiscovery,
    serviceType: String,
    roomKey: String,
    selfId: PeerId,
    policy: DeliveryPolicy,
    weaveTimeout: Duration,
    wovenPathGrace: Duration,
    weaveReturns: NwWeaveReturn,
    maxQueuedBytes: Int,
    stallBound: Duration,
    replacementBound: Duration,
    listenAddress: InetAddress = InetSocketAddress(0).address,
): NwLoom {
    val started = AtomicInteger()
    val group = AsynchronousChannelGroup.withFixedThreadPool(SOCKET_THREAD_COUNT) { work ->
        Thread(work, SOCKET_THREADS + started.incrementAndGet()).apply { isDaemon = true }
    }
    val work = SupervisorJob()
    val loom = socketNwLoom(
        serviceType = serviceType,
        roomKey = roomKey,
        discovery = discovery,
        listenAddress = listenAddress,
        group = group,
        scope = CoroutineScope(work + Dispatchers.Default),
        secureRandom = SecureRandom(),
        selfId = selfId,
        policy = policy,
        weaveTimeout = weaveTimeout,
        wovenPathGrace = wovenPathGrace,
        weaveReturns = weaveReturns,
        maxQueuedBytes = maxQueuedBytes,
        stallBound = stallBound,
        replacementBound = replacementBound,
    )
    // It now waits for nothing but the binding. That is done once the loom is closed and so is every link to it, on both sides.
    work.complete()
    work.invokeOnCompletion { group.shutdown() }
    return loom
}

/** Whoever [discovery] finds advertising [serviceType], for an app to list. */
internal fun discoverySourceOver(discovery: PeerDiscovery, serviceType: String): NwPeerDiscoverySource =
    NwPeerDiscoverySource(discovery.browse(serviceType).map { it.asEndpointChange() })

private fun PeerSighting.asEndpointChange(): NwEndpointChange = when (this) {
    is PeerSighting.Found ->
        NwEndpointChange.Found(NwEndpoint(id = peer.peerId ?: peer.name, serviceName = peer.name, identityResolved = peer.peerId != null))
    is PeerSighting.Lost -> NwEndpointChange.Lost(NwEndpoint(id = name, serviceName = name, identityResolved = false))
}
