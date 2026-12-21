package us.tractat.kuilt.nw.sockets

import android.content.Context
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.annotation.RequiresApi
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException

private val log = KotlinLogging.logger("us.tractat.kuilt.nw.sockets.AndroidNsd")

/**
 * [Nsd] over the real `NsdManager`.
 *
 * Its listeners are called on a thread that belongs to the `NsdManager`, and each is used once: it takes one back
 * only after it has been stopped.
 */
internal class AndroidNsd(private val appContext: Context) : Nsd {
    private val manager: NsdManager by lazy { appContext.nsdManager() }

    override fun publish(advertisement: Advertisement, report: (PublishingEvent) -> Unit): NsdTask {
        val listener = object : NsdManager.RegistrationListener {
            // Its name alone: the type is missing from what this is given.
            override fun onServiceRegistered(info: NsdServiceInfo) = report(PublishingEvent.Published(info.serviceName))
            override fun onRegistrationFailed(info: NsdServiceInfo?, errorCode: Int) = report(PublishingEvent.Failed(errorCode))
            override fun onServiceUnregistered(info: NsdServiceInfo?) = report(PublishingEvent.Withdrawn)
            override fun onUnregistrationFailed(info: NsdServiceInfo?, errorCode: Int) {
                log.warn { "nw.nsd.withdraw-failed name=${advertisement.name} code=$errorCode" }
                report(PublishingEvent.Withdrawn) // it has let go of it all the same
            }
        }
        manager.registerService(advertisement.asServiceInfo(), NsdManager.PROTOCOL_DNS_SD, listener)
        return NsdTask { manager.unregisterService(listener) }
    }

    override fun discover(serviceType: String, report: (DiscoveryEvent) -> Unit): NsdTask {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) = report(DiscoveryEvent.Found(info.asService(serviceType)))
            override fun onServiceLost(info: NsdServiceInfo) = report(DiscoveryEvent.Lost(info.asService(serviceType)))
            override fun onStartDiscoveryFailed(type: String?, errorCode: Int) = report(DiscoveryEvent.Failed(errorCode))
            override fun onDiscoveryStarted(type: String?) = Unit
            override fun onDiscoveryStopped(type: String?) = Unit
            override fun onStopDiscoveryFailed(type: String?, errorCode: Int) {
                log.warn { "nw.nsd.stop-failed type=$serviceType code=$errorCode" }
            }
        }
        manager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
        return NsdTask { manager.stopServiceDiscovery(listener) }
    }

    override fun follow(service: NsdService): Flow<FoundPeer?> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) watch(service) else Connections.lookups(appContext).follow(service)

    /** The system says by itself when anything about the service changes. */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun watch(service: NsdService): Flow<FoundPeer?> = callbackFlow {
        val watching = Connections.watching(appContext)
        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceUpdated(info: NsdServiceInfo) {
                trySend(info.asPeer(service.name, info.hostAddresses))
            }

            override fun onServiceLost() {
                trySend(null)
            }

            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                close(NsdFailure("could not follow ${service.name}: $errorCode"))
            }

            override fun onServiceInfoCallbackUnregistered() = Unit
        }
        asking("follow ${service.name}") { watching.registerServiceInfoCallback(service.asServiceInfo(), Runnable::run, callback) }
        awaitClose { NsdTask { watching.unregisterServiceInfoCallback(callback) }.stopIfRunning() }
    }.conflate() // only what is known last is of any use
}

/**
 * Connections to the system besides the app's own. A lookup on the app's own could fail because the app has one
 * under way itself. On Android 14 everything that is followed counts against the ten things the app may have under
 * way on a connection, the next advertisement included.
 *
 * Each has a thread for as long as the process lives, because Android has no way to close one. So the whole
 * process shares these, however many looms it makes.
 */
private object Connections {
    private const val MOST_LOOKUPS = 16

    private var watching: NsdManager? = null
    private var lookups: Lookups? = null

    fun watching(appContext: Context): NsdManager = synchronized(this) {
        watching ?: appContext.anotherNsdManager().also { watching = it }
    }

    fun lookups(appContext: Context): Lookups = synchronized(this) {
        lookups ?: Lookups(MOST_LOOKUPS) { ResolvingLine(appContext.anotherNsdManager()) }.also { lookups = it }
    }

    /** A context keeps its managers, so another manager takes another context. */
    private fun Context.anotherNsdManager(): NsdManager = createAttributionContext(null).nsdManager()
}

/** [LookupLine] over `resolveService`, all there is before Android 14. */
@Suppress("DEPRECATION")
private class ResolvingLine(private val manager: NsdManager) : LookupLine {
    override fun lookUp(service: NsdService, answer: (FoundPeer?) -> Unit) {
        val listener = object : NsdManager.ResolveListener {
            override fun onServiceResolved(info: NsdServiceInfo) = answer(info.asPeer(service.name, listOfNotNull(info.host)))
            override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) {
                log.debug { "nw.nsd.lookup-failed name=${service.name} code=$errorCode" }
                answer(null)
            }
        }
        manager.resolveService(service.asServiceInfo(), listener)
    }
}

private fun Context.nsdManager(): NsdManager =
    checkNotNull(getSystemService(NsdManager::class.java)) { "this device has no NsdManager" }

private fun Advertisement.asServiceInfo() = NsdServiceInfo().also {
    it.serviceType = serviceType
    it.serviceName = name
    it.port = port
    it.setAttribute(TXT_KEY_PEER_ID, peerId)
}

/** Under the type that was asked for, because Android adds a dot to it on one side or the other. */
private fun NsdServiceInfo.asService(type: String) = NsdService(
    type = type,
    name = serviceName,
    network = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) network?.networkHandle else null,
)

private fun NsdService.asServiceInfo() = NsdServiceInfo().also {
    it.serviceType = type
    it.serviceName = name
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) it.network = network?.let(Network::fromNetworkHandle)
}

/**
 * The peer advertised as [name], or `null` while its id or its port is not known. The loom would take the name for
 * the id and go on dialling that, so a peer waits for its id.
 */
private fun NsdServiceInfo.asPeer(name: String, addresses: List<InetAddress>): FoundPeer? {
    val peerId = attributes[TXT_KEY_PEER_ID]?.decodeToString()?.takeIf { it.isNotEmpty() } ?: return null
    if (port == 0) return null
    return FoundPeer(name, peerId, likeliestFirst(addresses.withInterfaces(::linkLocalInterfaces), port))
}

/**
 * These addresses with the interface each link-local one is on. Before Android 14 it is missing, and then the
 * address could be on any of [candidates], so all of them are given.
 */
internal fun List<InetAddress>.withInterfaces(candidates: () -> List<Int>): List<InetAddress> = flatMap { address ->
    if (address is Inet6Address && address.isLinkLocalAddress && address.scopeId == 0) candidates().map { address.on(it) } else listOf(address)
}

/** The interfaces that have a link-local address of their own, and so can reach others'. */
private fun linkLocalInterfaces(): List<Int> = try {
    NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        .filter { device -> device.isUp && !device.isLoopback && device.supportsMulticast() && device.inetAddresses.asSequence().any { it is Inet6Address && it.isLinkLocalAddress } }
        .map { it.index }
} catch (_: SocketException) {
    emptyList()
}
