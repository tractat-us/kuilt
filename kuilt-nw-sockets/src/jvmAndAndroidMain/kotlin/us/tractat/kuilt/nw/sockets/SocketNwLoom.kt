package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.CoroutineScope
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.freshPeerId
import us.tractat.kuilt.nw.NwLoom
import us.tractat.kuilt.nw.NwPsk
import us.tractat.kuilt.nw.NwWeaveReturn
import java.net.InetAddress
import java.nio.channels.AsynchronousChannelGroup
import java.security.SecureRandom
import kotlin.random.Random
import kotlin.time.Duration

/**
 * An [NwLoom] over sockets, with the key derived as `appleNwLoom` derives it, so that the two meet in one
 * room. Closing the loom closes its [SocketNwApi].
 *
 * Weave on a real clock: the loom takes its own timeouts from whoever calls it.
 *
 * @param discovery finds peers, and is told nothing about [roomKey].
 * @param listenAddress where to accept peers.
 * @param group the threads that complete socket operations. The caller owns it, and shuts it down only once
 *   what ran in [scope] has ended.
 * @param scope what the binding runs in, and on. After the loom is closed its work ends
 *   once the peers have closed too, or [Lateness] has run out. Cancelling it ends that wait.
 */
internal fun socketNwLoom(
    serviceType: String,
    roomKey: String,
    discovery: PeerDiscovery,
    listenAddress: InetAddress,
    group: AsynchronousChannelGroup,
    scope: CoroutineScope,
    secureRandom: SecureRandom,
    selfId: PeerId = freshPeerId(),
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    random: Random = Random.Default,
    weaveTimeout: Duration = NwLoom.DEFAULT_WEAVE_TIMEOUT,
    wovenPathGrace: Duration = NwLoom.DEFAULT_WOVEN_PATH_GRACE,
    weaveReturns: NwWeaveReturn = NwWeaveReturn.OnFirstPeer,
    maxQueuedBytes: Int = NwLoom.DEFAULT_MAX_QUEUED_BYTES,
    stallBound: Duration = NwLoom.DEFAULT_STALL_BOUND,
    replacementBound: Duration = NwLoom.DEFAULT_REPLACEMENT_BOUND,
): NwLoom {
    val sockets = PskSockets(NwPsk.derive(roomKey, serviceType), group, secureRandom, scope)
    val binding = SocketNwApi(sockets, discovery, listenAddress, scope)
    return NwLoom(
        binding, serviceType, selfId, policy, random, weaveTimeout, wovenPathGrace, weaveReturns,
        maxQueuedBytes, stallBound, replacementBound, ownedBinding = binding,
    )
}
