package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.map
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.freshPeerId
import us.tractat.kuilt.nw.NwEndpoint
import us.tractat.kuilt.nw.NwEndpointChange
import us.tractat.kuilt.nw.NwLoom
import us.tractat.kuilt.nw.NwPeerDiscoverySource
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
 * Put a Windows or Linux desktop in the same room as the iPhones on its Wi-Fi.
 *
 * This is `appleNwLoom` for a computer without Apple's Network.framework, and takes the same two things: the
 * [serviceType] the peers advertise, and the [roomKey] they were all given some other way. Each finds the
 * others over Bonjour, and any two that hold the key connect directly, with no server. On a Mac use
 * `appleNwLoom` from `:kuilt-nw`, which also reaches phones that are not on its Wi-Fi.
 *
 * The [roomKey] is a **bearer secret, not a label**. The key that encrypts every link is derived from it, so
 * whoever does not hold it cannot connect. It is never advertised, nor is anything made from it. What
 * everybody on the network does see is the [serviceType] and the peer's id.
 *
 * **It needs a network that lets them meet.** Everyone has to be on one local network that passes multicast,
 * and this computer's firewall has to let the app receive. Guest networks and firewalls often block one or the
 * other and say nothing, and then a weave finds nobody. So [NwLoom.availability] answers `Unknown`, with the
 * reason, and never `Available`. Only a weave can tell.
 *
 * It looks on every IPv4 network the computer is on, and follows it to another. After a change of Wi-Fi it can
 * take twenty seconds to be found again. The loom then redials whoever it was connected to, and the session
 * comes back, now and then only after some more tries.
 *
 * **Close the loom when you are done with it**, after the seam. Its threads and sockets go within seconds, once
 * the peers have been told goodbye. A loom that is only dropped keeps them, and an open seam keeps the process
 * from ending. A process that is killed says no goodbye, and stays on other devices' lists for up to an hour.
 *
 * Weave on a real clock: the loom takes its own timeouts from whoever calls it.
 *
 * @param serviceType the Bonjour service type both advertised and browsed (e.g. `"_kuilt._tcp"`).
 * @param roomKey the shared secret, handed out some other way.
 * @param selfId this peer's stable identity; defaults to a fresh random one per loom.
 * @param policy inbound delivery policy for each woven seam.
 * @param weaveTimeout how long [NwLoom.weave] waits for the first peer before failing.
 * @param wovenPathGrace how long a connection is kept once this computer has lost the address it runs on. It
 *   works again if the address comes back in time.
 * @sample us.tractat.kuilt.nw.sockets.samples.meetIPhonesFromADesktop
 */
public fun desktopNwLoom(
    serviceType: String,
    roomKey: String,
    selfId: PeerId = freshPeerId(),
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    weaveTimeout: Duration = NwLoom.DEFAULT_WEAVE_TIMEOUT,
    wovenPathGrace: Duration = NwLoom.DEFAULT_WOVEN_PATH_GRACE,
): NwLoom = desktopNwLoom(
    serviceType = serviceType,
    roomKey = roomKey,
    selfId = selfId,
    policy = policy,
    weaveTimeout = weaveTimeout,
    wovenPathGrace = wovenPathGrace,
    discovery = mdnsDiscovery(),
    // Every address there is, so that a change of network needs no new port.
    listenAddress = InetSocketAddress(0).address,
)

/** As the public one, given how to find peers and where to accept them. */
internal fun desktopNwLoom(
    serviceType: String,
    roomKey: String,
    selfId: PeerId,
    policy: DeliveryPolicy,
    weaveTimeout: Duration,
    wovenPathGrace: Duration,
    discovery: PeerDiscovery,
    listenAddress: InetAddress,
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
    )
    // It now waits for nothing but the binding, whose own work ends once the loom is closed and the goodbyes are said.
    work.complete()
    work.invokeOnCompletion { group.shutdown() }
    return loom
}

/**
 * List the peers advertising [serviceType] on this computer's networks, so an app can show who is around
 * before anyone hosts or joins. It is `appleNwDiscoverySource` for a computer without Network.framework.
 *
 * It only browses, and needs no room key. Nothing touches the network until one of its flows is collected, and
 * everything it used is given back within seconds of the collection ending. [NwPeerDiscoverySource] says what
 * the list is good for, and why a device has to filter itself out of it. An empty list does not mean that
 * nobody is there, for the reasons [desktopNwLoom] gives.
 *
 * @param serviceType the Bonjour service type to browse, the same one the peers' looms advertise.
 * @sample us.tractat.kuilt.nw.sockets.samples.whoIsNearbyOnADesktop
 */
public fun desktopNwDiscoverySource(serviceType: String): NwPeerDiscoverySource =
    discoverySourceOver(mdnsDiscovery(), serviceType)

internal fun discoverySourceOver(discovery: PeerDiscovery, serviceType: String): NwPeerDiscoverySource =
    NwPeerDiscoverySource(discovery.browse(serviceType).map { it.asEndpointChange() })

private fun PeerSighting.asEndpointChange(): NwEndpointChange = when (this) {
    is PeerSighting.Found ->
        NwEndpointChange.Found(NwEndpoint(id = peer.peerId ?: peer.name, serviceName = peer.name, identityResolved = peer.peerId != null))
    is PeerSighting.Lost -> NwEndpointChange.Lost(NwEndpoint(id = name, serviceName = name, identityResolved = false))
}

private fun mdnsDiscovery() = MdnsDiscovery(LocalNetwork::all, ::JmdnsResponder, blocking = Dispatchers.IO)
