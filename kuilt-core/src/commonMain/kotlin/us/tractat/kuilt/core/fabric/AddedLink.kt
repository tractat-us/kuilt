package us.tractat.kuilt.core.fabric

import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.PeerId
import kotlin.time.Duration

/**
 * What became of a link that [Mesh.addLink] opened, or turned away without a fault. A link that fails to open is an exception there.
 *
 * It tells whoever dials what to do next. It is not sealed, since a later version may have more cases. So a `when` over it needs an `else`.
 */
@OptIn(CoreInternalApi::class) // The far end chose its id, so a log line takes no more than [forLog] of it.
public abstract class AddedLink internal constructor() {
    /** The link is open and in use. [peer] is in [Mesh.peers]. */
    public data class Live(public val peer: PeerId) : AddedLink() {
        override fun toString(): String = "Live(${peer.forLog()})"
    }

    /**
     * The link opened, and another one to [peer] is in use. The mesh closes this one once the app has all that arrived on it.
     *
     * There is nothing more to dial. That goes for a dial with `redialOf` as well: it loses only to another link that opened at the same moment, and not
     * to the one that you doubted. If [peer] leaves [Mesh.peers] after that, dial again, as after any loss.
     */
    public data class Duplicate(public val peer: PeerId) : AddedLink() {
        override fun toString(): String = "Duplicate(${peer.forLog()})"
    }

    /** The link leads back to this very mesh, and is cut. Do not dial that address again. */
    public data object Itself : AddedLink()

    /**
     * The mesh let [peer] go while this link was still opening, and has closed it. It had said on it that it still had the other link, so
     * the far end could have kept that one, which is dead. **Dial again now:** the next link says that the other is lost.
     *
     * A link that both ends rank above the dead one is not stale, but [Live].
     */
    public data class Stale(public val peer: PeerId) : AddedLink() {
        override fun toString(): String = "Stale(${peer.forLog()})"
    }

    /**
     * [peer] is in [Mesh.refused], so the link is cut. Mostly that is before the far end can list this mesh. If the peer stalled while this
     * link was opening, the far end may list it for a moment.
     *
     * This is only what this mesh refuses. A *far end* that keeps this one out is a [LinkNotOpenedException], with no time.
     *
     * @property wait about how long that will last, and always more than nothing. A dial before then is turned away as well. To be told
     *   when it is over, watch [Mesh.refused].
     */
    public data class Refused(public val peer: PeerId, public val wait: Duration) : AddedLink() {
        override fun toString(): String = "Refused(${peer.forLog()}, wait=$wait)"
    }

    /**
     * The mesh ended while the link was still opening, and has closed it. A mesh that had ended before is a
     * [us.tractat.kuilt.core.SeamTorn].
     */
    public data object SeamOver : AddedLink()
}
