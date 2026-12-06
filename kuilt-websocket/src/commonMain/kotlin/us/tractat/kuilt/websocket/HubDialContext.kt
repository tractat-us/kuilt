package us.tractat.kuilt.websocket

import us.tractat.kuilt.core.PeerId

/**
 * What one dial of a [KtorHubLinkLoom] carries: the [dialContext] that decorates the upgrade, and the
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
 * It is a plain class rather than a data class, so a field added later breaks no `copy` or
 * `componentN`; two are equal only when they are the same instance.
 */
public class HubDialContext internal constructor(
    /** The query parameters and headers the upgrade carries. */
    public val dialContext: WebSocketDialContext,
    /** The peer id the link announces, in the `?peer=` query parameter and in its `MeshHello`. */
    public val peerId: PeerId,
    firstFrame: ByteArray?,
) {
    /** A dial that announces [peerId], decorated by [dialContext], and sends no first frame. */
    public constructor(dialContext: WebSocketDialContext, peerId: PeerId) : this(dialContext, peerId, null)

    private val firstFrameBytes: ByteArray? = firstFrame?.copyOf()

    /** The frame the loom sends after the upgrade and before the `MeshHello`, or `null` for none. A copy. */
    internal val firstFrame: ByteArray? get() = firstFrameBytes?.copyOf()

    /** Whether this dial sends a persona's statements as its first frame: a dial as a persona. */
    public val sendsPersonaGraph: Boolean get() = firstFrameBytes != null

    /** This dial announcing [peerId] instead, with the same [dialContext] and first frame. */
    internal fun announcing(peerId: PeerId): HubDialContext = HubDialContext(dialContext, peerId, firstFrameBytes)

    override fun toString(): String =
        "HubDialContext(peerId=${peerId.value}, sendsPersonaGraph=$sendsPersonaGraph)"
}
