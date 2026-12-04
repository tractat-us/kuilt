package us.tractat.kuilt.websocket

import us.tractat.kuilt.core.PeerId

/**
 * What one dial of a [KtorHubLinkLoom] carries: the [context] that decorates the upgrade, and the
 * [peerId] the link announces. A weft supplies a fresh one on every dial, so each link can say who it
 * is: one loom dials a hub as several personas, one link each, and switching persona needs no new
 * loom.
 *
 * A [DeviceProofDialer] makes one for a device dialling as itself or as one of its personas
 * ([DeviceProofDialer.hubDialContext]). A dial as a persona also carries the persona's statements,
 * which the loom sends as the link's first frame, after the upgrade and before its `MeshHello`. Only
 * the dialer makes that kind: the frame is the hub's to read, and a frame anyone could put there
 * would reach a hub's mesh as a malformed hello. The public constructor makes a dial that sends no
 * first frame.
 *
 * Two dial contexts are equal when they carry the same context, peer id and first frame. It is a
 * plain class rather than a data class, so a field added later breaks no `copy` or `componentN`.
 */
public class HubDialContext internal constructor(
    /** The query parameters and headers the upgrade carries. */
    public val context: WebSocketDialContext,
    /** The peer id the link announces, in the `?peer=` query parameter and in its `MeshHello`. */
    public val peerId: PeerId,
    firstFrame: ByteArray?,
) {
    /** A dial that announces [peerId], decorated by [context], and sends no first frame. */
    public constructor(context: WebSocketDialContext, peerId: PeerId) : this(context, peerId, null)

    private val firstFrameBytes: ByteArray? = firstFrame?.copyOf()

    /** The frame the loom sends after the upgrade and before the `MeshHello`, or `null` for none. A copy. */
    internal val firstFrame: ByteArray? get() = firstFrameBytes?.copyOf()

    /** Whether this dial sends a persona's statements as its first frame: a dial as a persona. */
    public val sendsPersonaGraph: Boolean get() = firstFrameBytes != null

    override fun equals(other: Any?): Boolean =
        other is HubDialContext &&
            other.context == context &&
            other.peerId == peerId &&
            (other.firstFrameBytes?.contentEquals(firstFrameBytes) ?: (firstFrameBytes == null))

    override fun hashCode(): Int = (31 * context.hashCode() + peerId.hashCode()) * 31 + (firstFrameBytes?.contentHashCode() ?: 0)

    override fun toString(): String =
        "HubDialContext(peerId=${peerId.value}, sendsPersonaGraph=$sendsPersonaGraph)"
}
