package us.tractat.kuilt.core.composite

import us.tractat.kuilt.core.NamedFrame
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The frames that a composite and a named channel put around a payload, written by hand from [PlyFrame] and [NamedFrame]
 * (#4572). No serializer has them. A byte channel adds its number and nothing else, which `GameChannelGoldenVectorTest`
 * pins for a game.
 *
 * ## Changing a vector
 *
 * Don't, once a release holds it. Two members that differ here take part in one room and never hear each other.
 */
class CompositeAndMuxGoldenVectorTest {

    // wire vectors: the frames of a composite and of a named channel
    @Test
    fun aCompositesFrames() = assertAll(
        { assertPly("03" + "0000000000000001" + "0000000000000002" + "0000000000000003" + "616c696365", PlyFrame.Hello(PeerId("alice"), 1, 2, 3)) },
        { assertPly("04" + "0000000000000005" + "0000000000000004" + "0000000000000003", PlyFrame.Start(from = 5, first = 4, to = 3)) },
        { assertPly("05" + "0000000000000007" + "0000000000000002" + "aabbcc", PlyFrame.Data(7, 2, "aabbcc".hexToByteArray())) },
    )

    @Test
    fun aNamedChannelsFrame() =
        assertEquals("04" + "63686174" + "aabbcc", NamedFrame.encode("chat".encodeToByteArray(), "aabbcc".hexToByteArray()).toHexString())
    // end of wire vectors

    /** Both ways, and written again, since a frame has no `equals` of its own. */
    private fun assertPly(hex: String, frame: PlyFrame) = assertAll(
        { assertEquals(hex, PlyFrame.encode(frame).toHexString()) },
        { assertEquals(hex, PlyFrame.encode(PlyFrame.decode(hex.hexToByteArray())).toHexString(), "read and written again") },
    )
}
