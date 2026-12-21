package us.tractat.kuilt.nw.sockets

import io.github.oshai.kotlinlogging.KotlinLogging
import us.tractat.kuilt.core.freshPeerId
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener
import javax.jmdns.impl.DNSCache
import javax.jmdns.impl.DNSRecord
import javax.jmdns.impl.JmDNSImpl
import javax.jmdns.impl.ServiceInfoImpl
import javax.jmdns.impl.constants.DNSRecordClass
import javax.jmdns.impl.constants.DNSRecordType
import kotlin.random.Random

/** The TXT key a peer's id is under. Apple's binding writes and reads the same one. */
internal const val TXT_KEY_PEER_ID: String = "pid"

/** A DNS label holds 63 bytes. This leaves room for the number a renamed service gets. */
private const val LONGEST_NAME = 58

/** How many addresses are kept for one peer, of IPv4, of routable IPv6 and of link-local IPv6 each. */
internal const val ADDRESSES_OF_A_KIND = 4

/** How many names are asked about at a time. */
private const val ASKED_AT_ONCE = 8

private val log = KotlinLogging.logger("us.tractat.kuilt.nw.sockets.JmdnsResponder")

/** [MdnsResponder] over JmDNS. It needs JmDNS's `impl` package, for what the public one leaves out. */
internal class JmdnsResponder(private val network: LocalNetwork, private val random: Random = Random.Default) : MdnsResponder {
    /** Tests feed it what a network would. */
    internal val dns: SingleUseJmdns

    init {
        // A name of its own. The machine's belongs to the system's responder, which would contest it. It is
        // set on the address too, or JmDNS asks the network's DNS server for one and waits for the answer.
        val host = "kuilt-${freshPeerId().value}"
        dns = SingleUseJmdns(InetAddress.getByAddress(host, network.address.address), host)
    }

    @Volatile
    private var published: ServiceInfoImpl? = null

    override val isWorking: Boolean get() = !dns.hasBroken && dns.hasAllItsThreads

    // JmDNS says nothing when it renames a service, so this has to be asked.
    override val publishedName: String? get() = published?.takeIf { it.isAnnouncing || it.isAnnounced }?.name

    override fun publish(advertisement: Advertisement) {
        val service = serviceFor(advertisement) as ServiceInfoImpl
        dns.registerService(service)
        published = service
    }

    /** JmDNS looks only for what has a listener. This one has nothing to do, since [heard] reads what comes of it. */
    override fun watch(serviceType: String): Unit = dns.addServiceListener(
        serviceType.inLocalDomain(),
        object : ServiceListener {
            override fun serviceAdded(event: ServiceEvent) = Unit
            override fun serviceResolved(event: ServiceEvent) = Unit
            override fun serviceRemoved(event: ServiceEvent) = Unit
        },
    )

    override fun heard(serviceType: String): List<FoundPeer> =
        namesOf(serviceType).mapNotNull { dns.cache.peerNamed(it, serviceType.inLocalDomain(), network) }

    /**
     * JmDNS asks three times in the first second and then only as records grow old. The first question is for
     * everybody, and most answer it with all there is to know. The others are for those who did not. Each of those
     * takes a fifth of a second, so a few are picked at random: whoever makes up names by the hundred then delays the
     * real ones, and cannot shut them out.
     */
    override fun askAgain(serviceType: String) {
        val type = serviceType.inLocalDomain()
        dns.renewServiceCollector(type)
        namesOf(serviceType).filter { dns.cache.peerNamed(it, type, network) == null }
            .shuffled(random).take(ASKED_AT_ONCE)
            .forEach {
                try {
                    dns.requestServiceInfo(type, it, 0)
                } catch (failure: RuntimeException) {
                    log.debug(failure) { "nw.mdns.ask-failed name=$it" }
                }
            }
    }

    private fun namesOf(serviceType: String): List<String> = dns.cache.namesOf(serviceType.inLocalDomain())

    override fun close(): Unit = dns.close()
}

/**
 * JmDNS, without its attempt to repair itself. After a failed send it closes its socket and opens another on
 * the **same** address. When that address is what went away, it is left half shut: `close` then does nothing,
 * and its threads outlive it, one of them keeping the process alive. And when the repair does work, it has
 * forgotten the peers it knew without reporting them gone.
 *
 * If it cannot open at all, the constructor throws and leaves its sockets to the garbage collector. Nothing
 * outside it can reach them.
 */
internal class SingleUseJmdns(address: InetAddress, private val host: String) : JmDNSImpl(address, host) {
    @Volatile
    var hasBroken: Boolean = false
        private set

    /** The one that listens and the two that send. They are named after [host], which nothing else is. */
    private val threads: List<Thread> = arrayOfNulls<Thread>(Thread.activeCount() * 2 + 16)
        .also { Thread.enumerate(it) }.filterNotNull().filter { host in it.name }

    /** `false` once an exception has ended one of them. JmDNS does not notice, and hears or says nothing more. */
    val hasAllItsThreads: Boolean get() = threads.isNotEmpty() && threads.all { it.isAlive }

    override fun recover() {
        hasBroken = true
    }

    /** One record that cannot be made sense of, which anybody on the network can send, would end the listening thread. */
    override fun updateRecord(now: Long, rec: DNSRecord, operation: Operation) {
        try {
            super.updateRecord(now, rec, operation)
        } catch (failure: RuntimeException) {
            log.debug(failure) { "nw.mdns.bad-record name=${rec.name}" }
        }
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

/** Every name under which [type] is advertised, whatever else is known of them. */
private fun DNSCache.namesOf(type: String): List<String> = live(type, DNSRecordType.TYPE_PTR)
    .mapNotNull { (it as? DNSRecord.Pointer)?.alias }
    .filter { it.endsWith(".$type", ignoreCase = true) }
    .map { it.dropLast(type.length + 1) }
    .distinct()

/**
 * What is known of the peer advertising [type] as [name], or `null` while its port or its id is not. The loom would
 * take the name for the id and go on dialling that, so a peer waits for its id.
 *
 * That it exists is remembered for over an hour, and the rest for two minutes. So a peer that falls silent is gone
 * when its port is, and not when its name is.
 */
private fun DNSCache.peerNamed(name: String, type: String, network: LocalNetwork): FoundPeer? {
    val service = live("$name.$type", DNSRecordType.TYPE_SRV).lastOrNull()?.contents() ?: return null
    // As bytes, because as a string JmDNS gives "true" for a key with nothing after it.
    val peerId = live("$name.$type", DNSRecordType.TYPE_TXT).lastOrNull()?.contents()
        ?.getPropertyBytes(TXT_KEY_PEER_ID)?.decodeToString()?.takeIf { it.isNotEmpty() } ?: return null
    val addresses = listOf(DNSRecordType.TYPE_A, DNSRecordType.TYPE_AAAA)
        .flatMap { live(service.server, it) }
        .flatMap { it.contents()?.inetAddresses.orEmpty().filterNotNull() }
    return FoundPeer(name, peerId, addressesOn(network, addresses, service.port))
}

private fun DNSCache.live(name: String, kind: DNSRecordType): List<DNSRecord> {
    val now = System.currentTimeMillis()
    return getDNSEntryList(name, kind, DNSRecordClass.CLASS_IN).filterIsInstance<DNSRecord>().filterNot { it.isExpired(now) }
}

/** `null` for a record that is not what it says it is. JmDNS finds that out only now, by a cast. */
private fun DNSRecord.contents(): ServiceInfo? = try {
    serviceInfo
} catch (_: ClassCastException) {
    null
}

/**
 * [addresses] as this machine can dial them, likeliest first. A link-local IPv6 address means nothing without
 * the interface it was heard on, and does not carry it.
 *
 * Anybody can add to another's addresses, so only a few of each kind are kept: those heard first, and before them
 * any on this very network, where a peer heard here should have one.
 */
internal fun addressesOn(network: LocalNetwork, addresses: List<InetAddress>, port: Int): List<InetSocketAddress> {
    val (v4, v6) = addresses.partition { it is Inet4Address }
    val (local, global) = v6.partition { it.isLinkLocalAddress }
    val scoped = local.map { Inet6Address.getByAddress(null, it.address, network.index) }
    return listOf(v4.sortedBy { it as Inet4Address !in network }, global, scoped)
        .flatMap { it.distinct().take(ADDRESSES_OF_A_KIND) }
        .map { InetSocketAddress(it, port) }
}
