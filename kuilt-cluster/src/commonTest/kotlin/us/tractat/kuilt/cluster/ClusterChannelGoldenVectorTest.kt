package us.tractat.kuilt.cluster

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The room channels a cluster uses (#4572). What a name becomes on the wire is in `RoomChannelGoldenVectorTest`.
 *
 * ## Changing a vector
 *
 * Don't, once a release holds it. Two members that differ here take part in one room and never hear each other.
 */
class ClusterChannelGoldenVectorTest {

    // wire vectors: the channels of a cluster
    @Test
    fun theRoomChannels() = assertAll(
        { assertEquals("raft", RAFT_ROOM_CHANNEL) },
        { assertEquals("overlay-unicast", OVERLAY_UNICAST_CHANNEL) },
    )
    // end of wire vectors
}
