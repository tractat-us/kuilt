package us.tractat.kuilt.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/**
 * String-keyed multiplexer over a [Seam] — the unbounded-namespace sibling of [MuxSeam].
 *
 * Produces independent [Seam] views — one per [channel] name — that share a single
 * upstream collection of [delegate]'s [Seam.incoming]. This satisfies the kuilt contract
 * that [Seam.incoming] is **single-collection**: only [NamedMux] ever collects from
 * [delegate]; each channel view subscribes to the internally-shared flow.
 *
 * Where [MuxSeam] tags frames with a single byte (a hard ceiling of 256 channels, suited to
 * a fixed handful of internal channels), [NamedMux] tags frames with a UTF-8 name, giving an
 * effectively unbounded application namespace. The two compose by nesting: a [MuxSeam] tag
 * can carry a whole [NamedMux] subtree, so only that subtree pays the wider header.
 *
 * ## Framing
 *
 * Every outbound frame is prefixed with `[len:1 byte][name UTF-8]`, where `len` is the
 * number of UTF-8 bytes in the name (`1..255`). Every inbound frame is filtered by its
 * decoded name and delivered to the matching channel view with the header stripped. Frames
 * whose name matches no channel view are silently discarded.
 *
 * ## A hub room's chosen id (protocol 16)
 *
 * Before its first channel frame, a mux puts one control frame on its base saying it reads a
 * room's chosen id ([HubControl.ReadsRoomIds]). A [MuxServerLoom] hub hosting a room as an id the
 * caller chose answers with that id before it admits this client, and the room's channel view then
 * presents the hub under it: in [Seam.peers], as the sender of its frames, and as a [Seam.sendTo]
 * target. A peer that reads neither control frame, a build older than 16 included, drops both
 * unread, so over any other base the preamble is one frame nobody acts on.
 *
 * ## Late-subscriber semantics
 *
 * Each view subscribes before [channel] returns and buffers frames in its reliable spool,
 * so the caller can send immediately and collect the reply later. The shared upstream uses
 * `replay = 0`: frames emitted before the matching channel is created are still discarded.
 *
 * ## Channel identity
 *
 * [channel] is idempotent: calling it twice with the same [name][channel] returns the same
 * [Seam] instance. Thread-safe: concurrent [channel] calls are serialised by an internal
 * reentrant lock so the backing map is never raced.
 *
 * ## Unread channels
 *
 * Each view's spool holds [DeliveryPolicy.DEFAULT_CAPACITY] frames with [Overflow.SUSPEND].
 * An unread or slow view retains its frames and then blocks its internal subscriber. Once
 * the shared buffer also fills, this backpressures the single upstream collector and can
 * stall every channel on this mux. Consume created views promptly. The queue is bounded in
 * frames per view, not bytes or total views; channel creation has no aggregate memory bound.
 * This limitation also existed before subscriptions began starting at view creation.
 *
 * ## Per-channel close
 *
 * Closing a channel view ends **that view only**: its [Seam.incoming] completes, its
 * [Seam.state] latches [SeamState.Torn] and its [Seam.peers] collapses to `{ selfId }`, so a
 * holder reading either learns the channel is gone. The base [Seam] remains live for all other
 * channel views. The base closes only when the owner calls [closeBase] (or closes the [delegate]
 * directly). This deliberate owner-driven design avoids fragile last-channel reference-counting
 * and keeps lifecycle ownership clear: the entity that opened the [delegate] is the entity that
 * closes it.
 *
 * A send on a closed view is **refused** with an [IllegalStateException], as [Seam] requires of
 * any torn seam — it used to be swallowed, which was only defensible while the view still claimed
 * to be [SeamState.Woven] (#2372).
 *
 * @param delegate the underlying [Seam] whose [Seam.incoming] this class owns.
 * @param scope a [CoroutineScope] for the shared upstream collector and per-view pipes.
 * @sample us.tractat.kuilt.core.sampleNamedMuxChannels
 */
public class NamedMux(
    delegate: Seam,
    scope: CoroutineScope,
) {
    private val base = MuxBase<String>(delegate, scope, NamedFraming)

    /**
     * Lifecycle of the underlying [delegate] [Seam]. Owners that re-weave a fresh base on tear
     * (e.g. [MuxClientLoom]) read this to detect that this generation is dead.
     */
    public val baseState: StateFlow<SeamState> get() = base.baseState

    /**
     * Returns a [Seam] view carrying only frames named [name].
     *
     * Outbound frames are prefixed with [name]'s UTF-8 length and bytes; inbound frames
     * named [name] are delivered with that header stripped.
     *
     * This method is idempotent: multiple calls with the same [name] return the same [Seam]
     * instance. Thread-safe.
     *
     * @throws IllegalArgumentException if [name]'s UTF-8 encoding is empty or exceeds 255 bytes.
     */
    public fun channel(name: String): Seam {
        val nameBytes = name.encodeToByteArray()
        require(nameBytes.size in 1..NamedFrame.MAX_NAME_BYTES) {
            "channel name must encode to 1..${NamedFrame.MAX_NAME_BYTES} UTF-8 bytes, was ${nameBytes.size}"
        }
        return base.channel(name)
    }

    /**
     * Closes the underlying [delegate] [Seam].
     *
     * Call this when you are done with the mux entirely and want to tear down
     * the shared socket. Individual channel views are closed via [Seam.close] on
     * the view itself; that does **not** close the base — only this method does.
     */
    public suspend fun closeBase(reason: CloseReason = CloseReason.Normal): Unit = base.closeBase(reason)
}

/**
 * Name framing: the `[len:1 byte][name UTF-8]` header of [NamedFrame]. The name is encoded to
 * bytes once per channel (here in [forKey]) so the send/receive path never re-encodes it.
 *
 * Protocol 16 adds the hub's control frames ([HubControl]): the mux says it reads a room's chosen
 * id before its first channel frame, and a channel presents its hub as the id the hub names.
 */
private object NamedFraming : MuxFraming<String> {
    override val preamble: List<ByteArray> = listOf(HubControl.encode(HubControl.ReadsRoomIds))

    override fun forKey(key: String): ChannelFraming = object : ChannelFraming {
        private val nameBytes = key.encodeToByteArray()

        /** The `[len:1][name UTF-8]` header, on every frame. */
        override val overheadBytes: Int = NamedFrame.headerBytesFor(nameBytes)

        override fun wrap(payload: ByteArray): ByteArray = NamedFrame.encode(nameBytes, payload)

        override fun strip(swatch: Swatch): Swatch = NamedFrame.strip(swatch)

        override fun belongsTo(swatch: Swatch): Boolean = NamedFrame.belongsTo(nameBytes, swatch)

        override fun presentedAs(swatch: Swatch): PeerId? =
            (HubControl.decode(swatch) as? HubControl.RoomId)?.takeIf { it.room == key }?.id
    }
}
