package us.tractat.kuilt.core.fabric

import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import kotlin.time.Duration

/**
 * Something that happened on a mesh and that nothing else tells. `kuilt-core` has no logger, so **write a log line for each** in the
 * `onEvent` that you give the mesh.
 *
 * A peer that leaves in good order is no event: it leaves [Seam.peers], and that is all. **A transport that ends its stream without an error looks
 * like a peer that left.** A WebSocket or TCP socket that is closed under the link does, as when an app is killed or a proxy restarts.
 *
 * **Do not keep a roster from events.** One may come after its peer is back. [Seam.peers] has who is there. Of one loss, [FramesLost] comes after
 * the [Stalled] or [LinkLost] that caused it.
 *
 * It is not sealed, since a later version may have more kinds of event. So a `when` over it needs an `else`.
 *
 * **`onEvent` must return soon and must not suspend.** It is called on whatever thread the event was found on, outside the mesh's lock, so
 * it may be called by several at once. An exception from it is dropped. An [Error] is not.
 */
@OptIn(CoreInternalApi::class) // The far end chose its id, so a log line takes no more than [forLog] of it.
public abstract class MeshEvent internal constructor() {
    /** The peer whose link or frames it is about. */
    public abstract val peer: PeerId

    /**
     * [peer] showed no sign of reading for [MeshLimits.stallBound], and was let go.
     *
     * @property refusedFor how long it is kept out for ([Mesh.refused]). Zero the first time: then it may come back at once.
     */
    public data class Stalled(override val peer: PeerId, public val refusedFor: Duration) : MeshEvent() {
        override fun toString(): String = "Stalled(${peer.forLog()}, refusedFor=$refusedFor)"
    }

    /**
     * The link that [peer] was on failed, and with no other one it has left [Seam.peers]. It may come back at once.
     *
     * A socket that is closed under the link without an error is a peer that left, and not this. See [MeshEvent].
     *
     * @property why what went wrong: the transport's own failure, or what the far end or the path did. [toString] has the start of it, with
     *   anything escaped that could break a log line. The far end may have had a hand in the text.
     */
    public data class LinkLost(override val peer: PeerId, public val why: Throwable) : MeshEvent() {
        override fun toString(): String = "LinkLost(${peer.forLog()}, ${"$why".forLog(LOGGED_WHY)})"
    }

    /**
     * [frames] that were queued for [peer] have not been sent, as far as this end can tell. **One event for all that was lost at one time.**
     *
     * It comes when the peer has gone, when the mesh was closed with frames still queued ([Seam.flush] first avoids that), and when a
     * frame's link broke under it. A frame from [Seam.sendTo] counts too, though its sender has been told. So does one that fitted the link it was
     * queued for, and not the one that took its place. One that a broadcast did not queue, since it was too large for the peer's link, does
     * not. Nor does one whose [Seam.sendTo] was cancelled.
     *
     * **The peer may have missed more, and it may have one of these.** Frames that the transport had taken are not in the count, up to a window of
     * 256 KiB, though they may not have arrived. A frame that was on its way as its link was cut is, though it may have arrived.
     *
     * @property bytes the length of their payloads, all together.
     */
    public data class FramesLost(override val peer: PeerId, public val frames: Int, public val bytes: Long) : MeshEvent() {
        override fun toString(): String = "FramesLost(${peer.forLog()}, frames=$frames, bytes=$bytes)"
    }
}

/** How much of a failure's text a log line gets: enough for its kind and its first sentence. */
private const val LOGGED_WHY = 200
