package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.Dispatchers
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.freshPeerId
import us.tractat.kuilt.nw.NwLoom
import us.tractat.kuilt.nw.NwPeerDiscoverySource
import us.tractat.kuilt.nw.NwWeaveReturn
import kotlin.time.Duration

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
 * **Close the loom when you are done with it**, after the seam. It tells the peers goodbye. Its threads and sockets
 * go once the peers have closed too, 60 seconds later at the latest. A loom that is only dropped keeps them, and an
 * open seam keeps the process from ending. A process that is killed says no goodbye, and stays on other devices' lists for up to an hour.
 *
 * Weave on a real clock: the loom takes its own timeouts from whoever calls it.
 *
 * @param serviceType the Bonjour service type both advertised and browsed (e.g. `"_kuilt._tcp"`).
 * @param roomKey the shared secret, handed out some other way.
 * @param selfId this peer's stable identity; defaults to a fresh random one per loom.
 * @param policy inbound delivery policy for each woven seam. With `Overflow.FAIL`, a frame that
 *   finds the buffer full costs its peer the link, and not the session: see [NwLoom].
 * @param weaveTimeout how long [NwLoom.weave] waits for the first peer before failing, when it waits for one at all:
 *   see [weaveReturns].
 * @param wovenPathGrace how long a connection is kept once this computer has lost the address it runs on. It
 *   works again if the address comes back in time.
 * @param weaveReturns when [NwLoom.weave] returns: once it has a peer (default), or at once, alone, with a seam
 *   that goes on advertising until it is closed ([NwWeaveReturn.AtOnce]), for a lobby a device may open first.
 * @param maxQueuedBytes how many bytes may wait to be sent to one peer. A send to a peer with more than that
 *   waiting waits for room (default [NwLoom.DEFAULT_MAX_QUEUED_BYTES], 4 MiB).
 * @param stallBound how long a peer may take none of what it is sent before the seam drops it (default
 *   [NwLoom.DEFAULT_STALL_BOUND], 10s). It may come back at once, and is kept out for a while only if it stops again soon: see *A peer that
 *   stops reading* in [NwLoom].
 * @param replacementBound how long, in all, a duplicate link to a peer may take to finish the message it is on once
 *   another link has replaced it (default [NwLoom.DEFAULT_REPLACEMENT_BOUND], 30s). See [NwLoom].
 * @sample us.tractat.kuilt.nw.sockets.samples.meetIPhonesFromADesktop
 */
public fun desktopNwLoom(
    serviceType: String,
    roomKey: String,
    selfId: PeerId = freshPeerId(),
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    weaveTimeout: Duration = NwLoom.DEFAULT_WEAVE_TIMEOUT,
    wovenPathGrace: Duration = NwLoom.DEFAULT_WOVEN_PATH_GRACE,
    weaveReturns: NwWeaveReturn = NwWeaveReturn.OnFirstPeer,
    maxQueuedBytes: Int = NwLoom.DEFAULT_MAX_QUEUED_BYTES,
    stallBound: Duration = NwLoom.DEFAULT_STALL_BOUND,
    replacementBound: Duration = NwLoom.DEFAULT_REPLACEMENT_BOUND,
): NwLoom = loomOver(
    discovery = mdnsDiscovery(),
    serviceType = serviceType,
    roomKey = roomKey,
    selfId = selfId,
    policy = policy,
    weaveTimeout = weaveTimeout,
    wovenPathGrace = wovenPathGrace,
    weaveReturns = weaveReturns,
    maxQueuedBytes = maxQueuedBytes,
    stallBound = stallBound,
    replacementBound = replacementBound,
)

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

private fun mdnsDiscovery() = MdnsDiscovery(LocalNetwork::all, ::JmdnsResponder, blocking = Dispatchers.IO)
