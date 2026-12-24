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
 * A mux built with this constructor puts nothing on its base but its channels' frames, and takes no
 * peer's word for who it is: every frame is credited to the base peer that sent it. That is the mux
 * for a mesh, where any peer could otherwise rename itself on every channel.
 *
 * Over a link to a [MuxServerLoom] hub, build a [MuxClientLoom] instead. Its mux says on the link
 * that it reads a room's chosen id ([HubControl.Hello]), and takes the hub's word for the id a room
 * presents as. A hub refuses a mux that has not said so, this one included, into a room hosted
 * as an id its rendezvous chose, as it refuses a client older than 16. A room hosted as the server's
 * own id admits this mux exactly as before 16.
 *
 * ## Late-subscriber semantics
 *
 * Each view subscribes before [channel] returns and buffers frames in its reliable spool,
 * so the caller can send immediately and collect the reply later. The shared upstream uses
 * `replay = 0`: frames emitted before the matching channel is created are still discarded.
 *
 * ## A room on a channel
 *
 * [loom] makes this mux a [Loom] whose every weave is a channel, so a room factory can host and join
 * a room on a channel of a seam that already carries other traffic, and never weave that seam again.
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
 * [channel] goes on returning a closed view. A weave through [loom] opens a fresh one in its place
 * while the base lives on, and the closed view, closed for good, stops reading the base.
 *
 * A send on a closed view is **refused** with an [IllegalStateException], as [Seam] requires of
 * any torn seam — it used to be swallowed, which was only defensible while the view still claimed
 * to be [SeamState.Woven] (#2372).
 *
 * @param delegate the underlying [Seam] whose [Seam.incoming] this class owns.
 * @param scope a [CoroutineScope] for the shared upstream collector and per-view pipes.
 * @sample us.tractat.kuilt.core.sampleNamedMuxChannels
 */
public class NamedMux internal constructor(
    delegate: Seam,
    scope: CoroutineScope,
    framing: MuxFraming<String>,
) {
    public constructor(delegate: Seam, scope: CoroutineScope) : this(delegate, scope, NamedFraming)

    private val base = MuxBase(delegate, scope, framing)

    /**
     * Lifecycle of the underlying [delegate] [Seam]. Owners that re-weave a fresh base on tear
     * (e.g. [MuxClientLoom]) read this to detect that this generation is dead.
     */
    public val baseState: StateFlow<SeamState> get() = base.baseState

    /** The id every channel of this mux presents: its base's own. */
    internal val selfId: PeerId get() = base.selfId

    /** The base's live verdict, which every channel forwards ([loom] answers with it). */
    internal val baseCapability: StateFlow<TransportCapability> get() = base.baseCapability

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
        requireChannelName(name)
        return base.channel(name)
    }

    private fun requireChannelName(name: String) {
        val nameBytes = name.encodeToByteArray()
        require(nameBytes.size in 1..NamedFrame.MAX_NAME_BYTES) {
            "channel name must encode to 1..${NamedFrame.MAX_NAME_BYTES} UTF-8 bytes, was ${nameBytes.size}"
        }
    }

    /**
     * [channel], opening a fresh view of [name] in place of one that was closed while the base lives on,
     * for [loom], whose weave must hand back a channel a room can use (#4386).
     */
    internal fun openChannel(name: String): Seam {
        requireChannelName(name)
        return base.openChannel(name)
    }

    /**
     * [channel], always as a fresh view, in place of whichever view held [name]. For [MuxClientLoom],
     * which calls it only once the handle on the old view has been closed ([MuxBase.renewedChannel]).
     */
    internal fun renewedChannel(name: String): Seam {
        requireChannelName(name)
        return base.renewedChannel(name)
    }

    /**
     * [channel], for a session resumed from [previous], a mux over an earlier base of the same link
     * (#4179). A view created here opens with the id [previous]'s view of [name] last took from its
     * far side, provisionally, so a resumed channel can reach a hub room hosted as a chosen id before
     * the hub says the id again. Only a hub link's framing ever takes such a word, so over any other
     * framing this is [channel].
     */
    internal fun resumedChannel(name: String, previous: NamedMux): Seam = base.resumedChannel(name, previous.base)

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
 * bytes once per channel (in [NamedChannelFraming]) so the send/receive path never re-encodes it.
 *
 * A mesh's framing: no preamble, and no control frame read.
 */
private object NamedFraming : MuxFraming<String> {
    override fun forKey(key: String): ChannelFraming = NamedChannelFraming(key)
}

/** One channel's [NamedFrame] header. */
private open class NamedChannelFraming(key: String) : ChannelFraming {
    private val nameBytes = key.encodeToByteArray()

    /** The `[len:1][name UTF-8]` header, on every frame. */
    override val overheadBytes: Int = NamedFrame.headerBytesFor(nameBytes)

    override fun wrap(payload: ByteArray): ByteArray = NamedFrame.encode(nameBytes, payload)

    override fun strip(swatch: Swatch): Swatch = NamedFrame.strip(swatch)

    override fun belongsTo(swatch: Swatch): Boolean = NamedFrame.belongsTo(nameBytes, swatch)
}

/**
 * Name framing over a link to a [MuxServerLoom] hub (protocol 16), which only [MuxClientLoom] builds.
 *
 * Adds the hub's control frames ([HubControl]) to [NamedFraming]: the mux sends its
 * [HubControl.Hello] before its first channel frame, and a channel presents its hub as the id the
 * hub names for that room.
 *
 * **A hub link has exactly one far side, and a word is honoured only while the base has one.** Over
 * a base with two or more far sides, a mesh a [MuxClientLoom] can also be built over, any of them
 * could rename itself on a channel, so a [HubControl.RoomId] is ignored there ([MuxBase]'s view
 * checks the roster on every read, not only when the word arrives). A word a resumed channel carries
 * from an earlier base ([NamedMux.resumedChannel]) is held to the same rule, against the base peer
 * that said it.
 *
 * The [HubControl.Hello] goes out whatever the roster, because it says only what this end reads,
 * and every peer that is not a hub drops it unread. Gating it on the roster would make whether a hub
 * learns it depend on when the base first published the hub, and a hub that never hears it refuses
 * this client from every room hosted as a chosen id.
 *
 * The hub's own [HubControl.Hello] is skipped, as every control frame but [HubControl.RoomId] is:
 * at 16 nothing here reads it. A later reader must take it from the base's single collection at the
 * [MuxBase] level, ahead of any channel, because a channel view subscribes to a `replay = 0` share
 * and the hub answers before any room frame, so a view opened after the answer arrived never sees it.
 */
internal object HubLinkFraming : MuxFraming<String> {
    override fun preamble(): List<ByteArray> = listOf(HubControl.encode(HubControl.Hello.THIS_BUILD))

    override fun presentedAs(swatch: Swatch): Pair<String, PeerId>? =
        (HubControl.decode(swatch) as? HubControl.RoomId)?.let { it.room to it.id }

    override fun forKey(key: String): ChannelFraming = object : NamedChannelFraming(key) {
        override fun presentedAs(swatch: Swatch): PeerId? =
            this@HubLinkFraming.presentedAs(swatch)?.takeIf { (room, _) -> room == key }?.second
    }
}
