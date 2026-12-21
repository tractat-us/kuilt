package us.tractat.kuilt.nw.sockets.samples

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.core.discovery.discoveryRoster
import us.tractat.kuilt.nw.NwLoom
import us.tractat.kuilt.nw.NwPeerDiscoverySource

/**
 * A Windows or Linux desktop joining the iPhones around it. They hold the same room code and call
 * `appleNwLoom` where this calls `desktopNwLoom`, which is passed in so that the sample compiles everywhere.
 * Closing the loom gives back its threads and sockets.
 */
internal suspend fun meetIPhonesFromADesktop(
    desktopNwLoom: (serviceType: String, roomKey: String) -> NwLoom,
    roomCode: String,
): String = desktopNwLoom("_kuilt._tcp", roomCode).use { loom ->
    val seam = loom.host(Pattern("quick-play", roomKey = roomCode)) // returns once somebody is there
    try {
        seam.broadcast("hello from a desktop".encodeToByteArray())
        seam.incoming.first().toByteArray().decodeToString()
    } finally {
        seam.close()
    }
}

/**
 * Who is nearby, on a desktop, before anyone taps "play". [selfId] is the id this computer advertises when it
 * hosts or joins, and is left out: an advertiser sees itself.
 */
internal fun whoIsNearbyOnADesktop(
    desktopNwDiscoverySource: (serviceType: String) -> NwPeerDiscoverySource,
    selfId: PeerId,
    scope: CoroutineScope,
): Flow<List<Tag>> =
    discoveryRoster(listOf(desktopNwDiscoverySource("_kuilt._tcp")), scope)
        .map { peers -> peers.filter { it.peerKey != selfId.value } }
