package us.tractat.kuilt.gossip

import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.liveness.HeartbeatPartitionDetector

/**
 * How a direct frame ([GossipSeam.sendTo]) that starts like one of the overlay's own gets through to the layer above (#4853).
 *
 * The overlay takes a frame that starts like a heartbeat, or like a [GossipFrame], for its own, and keeps it. But the layer above may
 * have heartbeats of its own: a room does, and they start the same. So the sending overlay puts [MARK] in front of such a frame, and the
 * receiving one takes it off and hands the frame up as it was. A frame that starts with [MARK] itself is marked too, so nothing the
 * layer above sends is ever read as something else. Every other direct frame goes as it is.
 *
 * ```
 * [MARK: 4][the frame…]
 * ```
 */
internal object MarkedFrame {
    /** `gsd1`. */
    val MARK: ByteArray = byteArrayOf(0x67, 0x73, 0x64, 0x31)

    /** What to send for [payload]: itself, or with [MARK] in front. */
    fun toSend(payload: ByteArray): ByteArray =
        if (HeartbeatPartitionDetector.isHeartbeatFrame(payload) || payload.startsWith(GossipFrame.MAGIC) || payload.startsWith(MARK)) MARK + payload else payload

    /** The frame behind the mark, or `null` if [swatch] has none. */
    fun unmarked(swatch: Swatch): Swatch? {
        if (swatch.payloadSize < MARK.size || MARK.indices.any { swatch.byteAt(it) != MARK[it] }) return null
        return swatch.dropFirst(MARK.size)
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean = size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }
}
