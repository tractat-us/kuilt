package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.flow.Flow
import us.tractat.kuilt.core.FabricAvailability
import java.net.Inet6Address
import java.net.InetSocketAddress

/**
 * How peers on one network find each other: publishing this peer, and watching for others. The sockets know
 * nothing of it, so it is plugged in, and a Bonjour library on a desktop and Android's `NsdManager` can both
 * stand behind it.
 *
 * Both flows are cold. Collecting one starts the work, cancelling the collector stops it, and the
 * implementation lets go of everything it holds then. Both kinds of library report on threads of their own,
 * which is what `callbackFlow` is for. A flow that throws or completes has stopped working.
 * [SocketNwApi] then browses again by itself. It reports a failed advertisement as a failed listener, and
 * `NwLoom` listens again.
 */
internal interface PeerDiscovery {
    /** Whether peers can be found here, as far as it can tell without trying. It says `Unknown` rather than guess. */
    val availability: FabricAvailability

    /**
     * Publishes [advertisement] while collected. Emits the name it is published under once the network has
     * accepted it, and again whenever that changes: a name somebody else already holds is altered. Emits
     * nothing before then, and throws if it cannot be published.
     *
     * **When its collector is cancelled, it must not finish until the name has been withdrawn.** A peer that
     * stops and starts again waits for that, and would otherwise find its own old name taken and be renamed.
     */
    fun advertise(advertisement: Advertisement): Flow<String>

    /**
     * Watches for peers advertising [serviceType] while collected, this one included.
     *
     * Comings and goings are one flow so that their order survives: two flows could not say whether a peer
     * left and came back or came and left.
     */
    fun browse(serviceType: String): Flow<PeerSighting>
}

/**
 * What this peer tells everyone on the network. It is public, and so are its four fields: there is nowhere in
 * it for the room key, or anything made from it.
 *
 * @property peerId goes in the TXT record, because [name] may be altered on the way.
 */
internal data class Advertisement(val serviceType: String, val name: String, val port: Int, val peerId: String)

/** One change in who is advertising. */
internal sealed interface PeerSighting {
    /** [peer] appeared, or more is known about it. Replaces everything known under the same name. */
    data class Found(val peer: FoundPeer) : PeerSighting

    /** The peer advertising as [name] has gone. */
    data class Lost(val name: String) : PeerSighting
}

/**
 * A peer as far as it is known. The name comes first, and the rest may follow later in another
 * [PeerSighting.Found].
 *
 * @property name the name it is advertised under, which no two peers share at one time.
 * @property peerId from its TXT record, or `null` while that has not arrived.
 * @property addresses **every** address it might be reached at, likeliest first, or none yet. A laptop has
 *   several and only some work, and nothing here can tell which. Two peers compare as equal when their
 *   IPv6 addresses differ only by interface, as Java's own addresses do.
 */
internal data class FoundPeer(val name: String, val peerId: String?, val addresses: List<InetSocketAddress>) {
    init {
        require(addresses.none { it.isUnresolved }) { "resolve the addresses first: dialling must not look names up" }
    }
}

/**
 * What tells one address from another. Java leaves the interface out when it compares two IPv6 addresses, but
 * the same link-local address on another interface is another place.
 */
internal fun InetSocketAddress.place(): Any = this to (address as? Inet6Address)?.scopeId
