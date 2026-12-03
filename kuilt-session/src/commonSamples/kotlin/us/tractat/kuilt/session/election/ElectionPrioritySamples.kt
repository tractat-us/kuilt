package us.tractat.kuilt.session.election

import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.session.SeamRoomFactory

/** Elect a host over a set of peers and the priorities they announced. */
public fun electHostWithPrioritySample(): PeerId {
    val peers = setOf(PeerId("phone-a"), PeerId("phone-b"), PeerId("tablet"))
    // The tablet sits in the middle of the table, so it asked to host. The phones sent nothing and
    // count as 0.
    val priorities = mapOf(PeerId("tablet") to 1)
    return electHost(peers, priorities) // the tablet, though "phone-a" has the lowest id
}

/**
 * Open an election lobby where the device on mains power asks to host. Every other device passes 0,
 * the neutral value, and among equal priorities the lowest peer id hosts, as before.
 */
public suspend fun electLobbyWithPrioritySample(factory: SeamRoomFactory, onMains: Boolean): ElectionLobby =
    factory.electLobby(Pattern("table-7"), priority = if (onMains) 1 else 0)
