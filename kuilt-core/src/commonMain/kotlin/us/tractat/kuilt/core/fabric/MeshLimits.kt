package us.tractat.kuilt.core.fabric

import us.tractat.kuilt.core.Seam
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How long a mesh waits and how much it holds. The defaults suit most apps, so name only what you change: `MeshLimits(maxQueuedBytes = 1 shl 20)`.
 *
 * Both ends of a link may have different ones.
 *
 * @property stallBound how long a peer may show no sign of reading before the mesh lets it go. It is also how long a peer is first kept
 *   out, and how long it has to keep up to start again from the beginning: see [Mesh.refused]. While this end's app reads slowly, a peer may hear of
 *   progress only every third of this. So a peer whose own bound is less than a third of yours can drop a healthy link. More at
 *   [DEFAULT_MESH_STALL_BOUND].
 * @property maxQueuedBytes how much may wait for one peer before a [Seam.broadcast] waits. More at [DEFAULT_MESH_MAX_QUEUED_BYTES].
 * @property drainBound how long a link that another has replaced waits for the far end's goodbye, once nothing is under way on it. It is
 *   also how long such a link has to show that it is alive, if the far end says on a newer link that it has none it trusts. More at
 *   [DEFAULT_MESH_DRAIN_BOUND].
 * @property orderingHoldCapacity how many frames of a peer's newer link are held while the app has still to read what arrived on an older
 *   one, or while a link that may be older is still opening. More at [DEFAULT_MESH_ORDERING_HOLD_CAPACITY].
 * @property maxUnreadBytes how much may wait for this end's app, in the seam's inbox and again in the hold of each peer. More at
 *   [DEFAULT_MESH_MAX_UNREAD_BYTES].
 * @property drainLimit how long a link that another has replaced is kept in all, however much is still under way on it: 30 s by default.
 * @property pathBound how long one outage of a link's path may last before the link is given up: 30 s by default. It counts only on a link
 *   whose transport watches its path ([LinkTraits.path]).
 * @throws IllegalArgumentException if any of them is zero or less, if [stallBound] is below 1 ms, and if [stallBound], [drainLimit] or
 *   [pathBound] is infinite. A mesh that never let a peer go would wait for a dead one for ever, so name a long time if that is what you want.
 */
public class MeshLimits(
    public val stallBound: Duration = DEFAULT_MESH_STALL_BOUND,
    public val maxQueuedBytes: Int = DEFAULT_MESH_MAX_QUEUED_BYTES,
    public val drainBound: Duration = DEFAULT_MESH_DRAIN_BOUND,
    public val orderingHoldCapacity: Int = DEFAULT_MESH_ORDERING_HOLD_CAPACITY,
    public val drainLimit: Duration = 30.seconds,
    public val pathBound: Duration = 30.seconds,
    public val maxUnreadBytes: Int = DEFAULT_MESH_MAX_UNREAD_BYTES,
) {
    init {
        require(stallBound.isFinite() && stallBound >= 1.milliseconds) {
            "stallBound must be finite and at least 1 ms (got $stallBound): with none, every send that waits at all drops its peer"
        }
        require(maxQueuedBytes > 0) { "maxQueuedBytes must be positive (got $maxQueuedBytes)" }
        require(maxUnreadBytes > 0) { "maxUnreadBytes must be positive (got $maxUnreadBytes)" }
        require(drainBound.isPositive()) { "drainBound must be positive (got $drainBound): with none, a replaced link is cut with frames still on it" }
        // A hold of nothing would switch the order off, and not tune it.
        require(orderingHoldCapacity > 0) {
            "orderingHoldCapacity must be positive (got $orderingHoldCapacity): with none, a peer's frames could not stay in order when its link is replaced"
        }
        require(drainLimit.isPositive() && drainLimit.isFinite()) { "drainLimit must be positive and finite (got $drainLimit): with none, a replaced link is cut with frames still on it" }
        require(pathBound.isPositive() && pathBound.isFinite()) { "pathBound must be positive and finite (got $pathBound): with none, any short outage of the path ends the link" }
    }

    override fun equals(other: Any?): Boolean = other is MeshLimits && stallBound == other.stallBound && maxQueuedBytes == other.maxQueuedBytes &&
        drainBound == other.drainBound && orderingHoldCapacity == other.orderingHoldCapacity &&
        drainLimit == other.drainLimit && pathBound == other.pathBound && maxUnreadBytes == other.maxUnreadBytes

    override fun hashCode(): Int = listOf(stallBound, maxQueuedBytes, drainBound, orderingHoldCapacity, drainLimit, pathBound, maxUnreadBytes).hashCode()

    override fun toString(): String =
        "MeshLimits(stallBound=$stallBound, maxQueuedBytes=$maxQueuedBytes, drainBound=$drainBound, orderingHoldCapacity=$orderingHoldCapacity, " +
            "drainLimit=$drainLimit, pathBound=$pathBound, maxUnreadBytes=$maxUnreadBytes)"
}
