package us.tractat.kuilt.nw

import kotlin.test.Test
import kotlin.test.assertEquals

/** The name under which a peer's id is in its Bonjour record, the same as `:kuilt-nw-sockets`'s (#4572). Don't change it. */
class TxtRecordGoldenVectorTest {
    // wire vectors: the Bonjour record of an Apple peer
    @Test
    fun thePeersId() = assertEquals("pid", RealNwApi.TXT_KEY_PEER_ID)
    // end of wire vectors
}
