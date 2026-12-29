package us.tractat.kuilt.nw.sockets

import kotlin.test.Test
import kotlin.test.assertEquals

/** The name under which a peer's id is in its Bonjour record, the same as `RealNwApi`'s on Apple (#4572). Don't change it. */
class TxtRecordGoldenVectorTest {
    // wire vectors: the Bonjour record of a desktop or Android peer in an Apple room
    @Test
    fun thePeersId() = assertEquals("pid", TXT_KEY_PEER_ID)
    // end of wire vectors
}
