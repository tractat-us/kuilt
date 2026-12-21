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
 * An Android phone joining the iPhones around it. They hold the same room code and call `appleNwLoom` where this
 * calls `androidNwLoom`, with the app's context. It is passed in so that the sample compiles everywhere.
 * Closing the loom gives back its threads and sockets.
 */
internal suspend fun meetIPhonesFromAnAndroidPhone(
    androidNwLoom: (serviceType: String, roomKey: String) -> NwLoom,
    roomCode: String,
): String = androidNwLoom("_kuilt._tcp", roomCode).use { loom ->
    val seam = loom.host(Pattern("quick-play", roomKey = roomCode)) // returns once somebody is there
    try {
        seam.broadcast("hello from an Android phone".encodeToByteArray())
        seam.incoming.first().toByteArray().decodeToString()
    } finally {
        seam.close()
    }
}

/**
 * Who is nearby, on an Android phone, before anyone taps "play". [selfId] is the id this phone advertises when it
 * hosts or joins, and is left out: an advertiser sees itself.
 */
internal fun whoIsNearbyOnAnAndroidPhone(
    androidNwDiscoverySource: (serviceType: String) -> NwPeerDiscoverySource,
    selfId: PeerId,
    scope: CoroutineScope,
): Flow<List<Tag>> =
    discoveryRoster(listOf(androidNwDiscoverySource("_kuilt._tcp")), scope)
        .map { peers -> peers.filter { it.peerKey != selfId.value } }
