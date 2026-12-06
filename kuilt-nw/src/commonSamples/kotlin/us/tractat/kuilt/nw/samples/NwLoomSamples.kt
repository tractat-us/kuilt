package us.tractat.kuilt.nw.samples

import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.nw.NwLoom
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
