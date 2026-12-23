package us.tractat.kuilt.nw.samples

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.core.discovery.discoveryRoster
import us.tractat.kuilt.nw.NwLoom
import us.tractat.kuilt.nw.NwPeerDiscoverySource
import us.tractat.kuilt.nw.NwWeaveReturn
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.election.ElectionLobby

/**
 * A Mac and an iPhone meeting in one room (#4189). Both platforms have an `appleNwLoom(serviceType,
 * roomKey)` with the same parameters, the desktop JVM's over the bundled dylib, so this body is the same
 * on both and only the function passed in differs. A desktop JVM off macOS gets a loom that reports
 * [FabricAvailability.Unavailable], which is the cue to offer another fabric.
 */
internal suspend fun electOneLobbyOnDesktopAndPhone(
    appleNwLoom: (serviceType: String, roomKey: String) -> NwLoom,
    roomFactoryOver: (Loom) -> SeamRoomFactory,
    roomCode: String,
): ElectionLobby? {
    val loom = appleNwLoom("_kuilt._tcp", roomCode)
    if (loom.availability() is FabricAvailability.Unavailable) return null
    return roomFactoryOver(loom).electLobby(Pattern("quick-play", roomKey = roomCode), priority = 0)
}

/**
 * A live list of who is nearby, before anyone taps "play" (#4355). The Apple targets have an
 * `appleNwDiscoverySource(serviceType)`, passed in here so the sample compiles everywhere. [selfId] is
 * the id this device advertises when it hosts or joins.
 */
internal fun whoIsNearby(
    appleNwDiscoverySource: (serviceType: String) -> NwPeerDiscoverySource,
    selfId: PeerId,
    scope: CoroutineScope,
): Flow<List<Tag>> {
    val nearby = discoveryRoster(listOf(appleNwDiscoverySource("_kuilt._tcp")), scope)
    // A device that is advertising sees itself, so leave it out of its own list.
    return nearby.map { peers -> peers.filter { it.peerKey != selfId.value } }
}

/**
 * The first device to open a nearby lobby (#4384). Alone, it still gets its seam at once, and the seam goes on
 * advertising, so whoever comes later finds it and joins. The loom is passed in so that the sample compiles
 * everywhere: `appleNwLoom`, `desktopNwLoom` and `androidNwLoom` all take `weaveReturns`.
 */
internal suspend fun openALobbyAlone(
    nwLoom: (serviceType: String, roomKey: String, weaveReturns: NwWeaveReturn) -> NwLoom,
    roomCode: String,
): Seam {
    val loom = nwLoom("_kuilt._tcp", roomCode, NwWeaveReturn.AtOnce)
    // Returns with nobody else there: `peers` is this device alone and the state is Weaving, until somebody comes.
    // Nothing times out, so the seam is yours to close, and then the loom.
    return loom.host(Pattern("lobby", roomKey = roomCode))
}
