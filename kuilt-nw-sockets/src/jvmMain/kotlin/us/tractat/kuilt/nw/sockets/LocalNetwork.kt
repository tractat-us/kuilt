package us.tractat.kuilt.nw.sockets

import java.math.BigInteger
import java.net.Inet4Address
import java.net.InterfaceAddress
import java.net.NetworkInterface
import java.net.SocketException

/**
 * One network this machine is on: an interface, and the IPv4 address it has there. A laptop that moves to
 * another Wi-Fi gets another address, and that makes it another network.
 *
 * @property index the interface's number, which is also the scope id of the link-local IPv6 addresses heard on it.
 */
internal data class LocalNetwork(val device: String, val index: Int, val address: Inet4Address, val prefixLength: Int) {

    /**
     * What tells one link from another, as far as can be told. Two interfaces on one subnet are on one link, as
     * a docked laptop's cable and Wi-Fi are. Self-assigned addresses are on one subnet everywhere, so they say
     * nothing.
     */
    val link: Any get() = if (address.isLinkLocalAddress) device else networkPart(address) to prefixLength

    /** Whether [other] could be on this network, going by its number. */
    operator fun contains(other: Inet4Address): Boolean = networkPart(other) == networkPart(address)

    private fun networkPart(of: Inet4Address): BigInteger = BigInteger(1, of.address).shiftRight(32 - prefixLength)

    companion object {
        /**
         * The networks worth looking for peers on. Loopback has nobody else on it, and a point-to-point link,
         * which most VPNs are, has no multicast.
         *
         * Container and virtual-machine networks stay in, and cost four idle threads each. Nothing tells them
         * from real ones: a machine that bridges its Ethernet has its only address on the bridge.
         */
        fun all(): List<LocalNetwork> {
            val devices = try {
                NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            } catch (_: SocketException) {
                emptyList()
            }
            return devices.mapNotNull { it.network() }
        }

        /** `null` if it is not worth looking on, or went away while being asked. */
        private fun NetworkInterface.network(): LocalNetwork? = try {
            if (isUp && !isLoopback && !isPointToPoint && supportsMulticast()) ipv4()?.let { LocalNetwork(name, index, it.first, it.second) } else null
        } catch (_: SocketException) {
            null
        }

        /** Its address and the length of the network part, a routable address before one it gave itself. */
        private fun NetworkInterface.ipv4(): Pair<Inet4Address, Int>? = interfaceAddresses
            .filterNotNull() // Windows has been seen to put nulls in
            .mapNotNull { held: InterfaceAddress -> (held.address as? Inet4Address)?.let { it to held.networkPrefixLength.toInt() } }
            .minByOrNull { (address, _) -> address.isLinkLocalAddress }
    }
}

/**
 * One network for each link. A name advertised twice on one link collides with itself, and one of the two is
 * renamed. One that works is not given up for another: those in [failed], the latest last, are the last choice, and
 * those in [current] win over the rest, so that plugging in a cable does not disturb what already works.
 */
internal fun List<LocalNetwork>.onePerLink(current: Set<LocalNetwork>, failed: List<LocalNetwork>): List<LocalNetwork> =
    sortedWith(compareBy({ failed.indexOf(it) }, { it !in current })).distinctBy { it.link }
