package us.tractat.kuilt.gossip

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The bytes of a [GossipFrame] (#4572). It has no room for a new field, and an older member hands a frame with another
 * version number to the app. So a change to these bytes raises the floor: the oldest release that a room lets in.
 */
class GossipFrameGoldenVectorTest {

    // wire vectors: a gossiped frame
    /** The magic, version 1, seven hops, the origin with its length, a sequence number with every byte in it, the payload. */
    @Test
    fun aFrameIsItsCommittedBytesBothWays() {
        val written = GossipFrame.origin(PeerId("alpha"), seq = 0x0102030405060708L, ttl = 7, payload = "move".encodeToByteArray())
        val read = assertNotNull(GossipFrame.tryDecode(Swatch(FRAME.hexToByteArray())))
        assertAll(
            { assertEquals(FRAME, written.encode().toHexString()) },
            { assertEquals(PeerId("alpha"), read.origin) },
            { assertEquals(0x0102030405060708L, read.seq) },
            { assertEquals(7, read.ttl) },
            { assertContentEquals("move".encodeToByteArray(), read.payload) },
        )
    }

    private companion object {
        const val FRAME = "67737031010700" + "05616c706861" + "0102030405060708" + "6d6f7665"
    }
}
