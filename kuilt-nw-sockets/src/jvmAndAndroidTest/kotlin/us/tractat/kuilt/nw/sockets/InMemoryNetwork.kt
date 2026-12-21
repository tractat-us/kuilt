package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.FabricAvailability
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.time.Duration

/**
 * Every peer on one imaginary network, in memory. The peers and their ports are real, so what is found here
 * can be dialled. It behaves as Bonjour does: whoever comes second to a name is renamed, and a newcomer hears
 * about everyone already there.
 *
 * @param withdrawal how long a name stays taken after its advertiser is told to stop.
 */
internal class InMemoryNetwork(private val withdrawal: Duration = Duration.ZERO) : PeerDiscovery {
    private class Listed(val serviceType: String, val peer: FoundPeer)
    private class Browser(val serviceType: String, val tell: (PeerSighting) -> Unit)

    private val lock = Any()
    private val listed = LinkedHashMap<String, Listed>()
    private val browsers = mutableListOf<Browser>()
    private val everPublished = mutableListOf<Advertisement>()

    /** Everything any peer has published here, in order. */
    val published: List<Advertisement> get() = synchronized(lock) { everPublished.toList() }

    override val availability: FabricAvailability = FabricAvailability.Available

    override fun advertise(advertisement: Advertisement): Flow<String> = flow {
        val address = InetSocketAddress(InetAddress.getLoopbackAddress(), advertisement.port)
        val name = synchronized(lock) {
            everPublished += advertisement
            val free = generateSequence(1) { it + 1 }.map { if (it == 1) advertisement.name else "${advertisement.name} ($it)" }
                .first { it !in listed }
            list(advertisement.serviceType, FoundPeer(free, advertisement.peerId, listOf(address)))
            free
        }
        try {
            emit(name)
            awaitCancellation()
        } finally {
            withContext(NonCancellable) { delay(withdrawal) }
            unlist(name)
        }
    }

    /** A `callbackFlow`, as over a real library: it reports from whichever thread changed something. */
    override fun browse(serviceType: String): Flow<PeerSighting> = callbackFlow {
        val browser = Browser(serviceType) { trySend(it) }
        synchronized(lock) {
            listed.values.filter { it.serviceType == serviceType }.forEach { browser.tell(PeerSighting.Found(it.peer)) }
            browsers += browser
        }
        awaitClose { synchronized(lock) { browsers -= browser } }
    }.buffer(Channel.UNLIMITED)

    /** Waits for a peer to be advertised as [name]. */
    suspend fun awaitListed(name: String): FoundPeer =
        browse(SERVICE_TYPE).filterIsInstance<PeerSighting.Found>().map { it.peer }.first { it.name == name }

    /** Adds a peer nobody is running, or replaces what is known of one. */
    fun list(serviceType: String, peer: FoundPeer): Unit = synchronized(lock) {
        listed[peer.name] = Listed(serviceType, peer)
        tellBrowsers(serviceType, PeerSighting.Found(peer))
    }

    fun unlist(name: String): Unit = synchronized(lock) {
        val gone = listed.remove(name) ?: return
        tellBrowsers(gone.serviceType, PeerSighting.Lost(name))
    }

    private fun tellBrowsers(serviceType: String, sighting: PeerSighting) {
        browsers.filter { it.serviceType == serviceType }.forEach { it.tell(sighting) }
    }
}
