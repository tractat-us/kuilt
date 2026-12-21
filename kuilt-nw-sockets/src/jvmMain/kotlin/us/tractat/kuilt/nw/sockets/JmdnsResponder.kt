package us.tractat.kuilt.nw.sockets

import us.tractat.kuilt.core.freshPeerId
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener
import javax.jmdns.impl.JmDNSImpl
import javax.jmdns.impl.ServiceInfoImpl

/** The TXT key a peer's id is under. Apple's binding writes and reads the same one. */
internal const val TXT_KEY_PEER_ID: String = "pid"

/** A DNS label holds 63 bytes. This leaves room for the number a renamed service gets. */
private const val LONGEST_NAME = 58

/** [MdnsResponder] over JmDNS. It needs JmDNS's `impl` package, for what the public one leaves out. */
internal class JmdnsResponder(private val network: LocalNetwork) : MdnsResponder {
    /** Tests feed it what a network would. */
    internal val dns: JmDNSImpl get() = jmdns
    private val jmdns: SingleUseJmdns

    init {
        // A name of its own. The machine's belongs to the system's responder, which would contest it. It is
        // set on the address too, or JmDNS asks the network's DNS server for one and waits for the answer.
        val host = "kuilt-${freshPeerId().value}"
        jmdns = SingleUseJmdns(InetAddress.getByAddress(host, network.address.address), host)
    }

    @Volatile
    private var published: ServiceInfoImpl? = null

    /** Names seen whose peer id has yet to arrive. */
    private val unresolved: MutableSet<String> = ConcurrentHashMap.newKeySet()

    override val isWorking: Boolean get() = !jmdns.hasBroken

    // JmDNS says nothing when it renames a service, so this has to be asked.
    override val publishedName: String? get() = published?.takeIf { it.isAnnouncing || it.isAnnounced }?.name

    override fun publish(advertisement: Advertisement) {
        val service = serviceFor(advertisement) as ServiceInfoImpl
        dns.registerService(service)
        published = service
    }

    override fun watch(serviceType: String, onSighting: (PeerSighting) -> Unit) {
        dns.addServiceListener(
            serviceType.inLocalDomain(),
            object : ServiceListener {
                override fun serviceAdded(event: ServiceEvent) {
                    unresolved += event.name
                    onSighting(PeerSighting.Found(FoundPeer(event.name, peerId = null, addresses = emptyList())))
                }

                override fun serviceResolved(event: ServiceEvent) {
                    val peer = event.info.foundOn(network)
                    if (peer.peerId != null) unresolved -= event.name
                    onSighting(PeerSighting.Found(peer))
                }

                override fun serviceRemoved(event: ServiceEvent) {
                    unresolved -= event.name
                    onSighting(PeerSighting.Lost(event.name))
                }
            },
        )
    }

    /** JmDNS asks three times in the first second and then only as records grow old. */
    override fun askAgain(serviceType: String) {
        dns.renewServiceCollector(serviceType.inLocalDomain())
        unresolved.forEach { dns.requestServiceInfo(serviceType.inLocalDomain(), it, 0) }
    }

    override fun close(): Unit = dns.close()
}

/**
 * JmDNS, without its attempt to repair itself. After a failed send it closes its socket and opens another on
 * the **same** address. When that address is what went away, it is left half shut: `close` then does nothing,
 * and its threads outlive it, one of them keeping the process alive. And when the repair does work, it has
 * forgotten the peers it knew without reporting them gone.
 */
private class SingleUseJmdns(address: InetAddress, host: String) : JmDNSImpl(address, host) {
    @Volatile
    var hasBroken: Boolean = false
        private set

    override fun recover() {
        hasBroken = true
    }
}

private fun String.inLocalDomain(): String = "$this.local."

/** What is published for [advertisement]: its peer id, and nothing else of its own. */
internal fun serviceFor(advertisement: Advertisement): ServiceInfo = ServiceInfo.create(
    advertisement.serviceType.inLocalDomain(),
    advertisement.name.asLabel(),
    advertisement.port,
    0, // weight
    0, // priority
    mapOf(TXT_KEY_PEER_ID to advertisement.peerId),
)

/**
 * The nearest thing to this that JmDNS can publish as one DNS label. It takes a dot for the start of another
 * label, and nobody then finds the service. Changing the name is allowed, since the id is in the TXT record.
 */
private fun String.asLabel(): String {
    val label = replace('.', '-').encodeToByteArray()
    return if (label.size <= LONGEST_NAME) label.decodeToString() else label.copyOf(LONGEST_NAME).decodeToString().trimEnd('\uFFFD')
}

/**
 * This service as a peer heard on [network]. JmDNS can have its addresses a moment before its id. They are left
 * out until then, because the loom would take the name for the id and go on dialling that.
 */
internal fun ServiceInfo.foundOn(network: LocalNetwork): FoundPeer {
    // As bytes, because as a string JmDNS gives "true" for a key with nothing after it.
    val peerId = getPropertyBytes(TXT_KEY_PEER_ID)?.decodeToString()?.takeIf { it.isNotEmpty() }
    val addresses = if (peerId == null) emptyList() else addressesOn(network, inetAddresses.toList(), port)
    return FoundPeer(name, peerId, addresses)
}

/**
 * [addresses] as this machine can dial them, likeliest first. A link-local IPv6 address means nothing without
 * the interface it was heard on, and does not carry it.
 */
internal fun addressesOn(network: LocalNetwork, addresses: List<InetAddress>, port: Int): List<InetSocketAddress> {
    val dialled = addresses.map {
        if (it is Inet6Address && it.isLinkLocalAddress) Inet6Address.getByAddress(null, it.address, network.index) else it
    }
    return dialled.sortedBy { if (it is Inet4Address) 0 else if (it.isLinkLocalAddress) 2 else 1 }.map { InetSocketAddress(it, port) }
}
