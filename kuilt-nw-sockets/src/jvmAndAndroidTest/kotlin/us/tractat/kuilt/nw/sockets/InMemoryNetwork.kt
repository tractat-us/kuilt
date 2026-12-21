package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * Every peer on one imaginary network, in memory. The peers and their ports are real, so what is found here
 * can be dialled. It behaves as Bonjour does: whoever comes second to a name is renamed, and a newcomer hears
 * about everyone already there.
 */
internal class InMemoryNetwork : PeerDiscovery {
    private class Listed(val serviceType: String, val peer: FoundPeer)
    private class Browser(val serviceType: String, val sightings: Channel<PeerSighting>)

    private val lock = Any()
    private val listed = LinkedHashMap<String, Listed>()
    private val browsers = mutableListOf<Browser>()

    /** Everything any peer has published here, in order. */
    val published = mutableListOf<Advertisement>()

    override fun advertise(advertisement: Advertisement): Flow<String> = flow {
        val address = InetSocketAddress(InetAddress.getLoopbackAddress(), advertisement.port)
        val name = synchronized(lock) {
            published += advertisement
            val free = generateSequence(1) { it + 1 }.map { if (it == 1) advertisement.name else "${advertisement.name} ($it)" }
                .first { it !in listed }
            list(advertisement.serviceType, FoundPeer(free, advertisement.peerId, listOf(address)))
            free
        }
        try {
            emit(name)
            awaitCancellation()
        } finally {
            unlist(name)
        }
    }

    override fun browse(serviceType: String): Flow<PeerSighting> = flow {
        val browser = Browser(serviceType, Channel(Channel.UNLIMITED))
        synchronized(lock) {
            listed.values.filter { it.serviceType == serviceType }.forEach { browser.sightings.trySend(PeerSighting.Found(it.peer)) }
            browsers += browser
        }
        try {
            for (sighting in browser.sightings) emit(sighting)
        } finally {
            synchronized(lock) { browsers -= browser }
        }
    }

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
        browsers.filter { it.serviceType == serviceType }.forEach { it.sightings.trySend(sighting) }
    }
}
