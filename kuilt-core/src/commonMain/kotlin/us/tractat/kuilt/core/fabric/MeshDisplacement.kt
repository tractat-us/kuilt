package us.tractat.kuilt.core.fabric

import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.PeerId

/**
 * What a mesh did where a peer had more than one link. Both cases are *conditions* and not faults: the mesh keeps working through
 * either. But each is the only trace of a decision that moved a peer's frames between links.
 *
 * Every field is an identity or a state, never a size alone: a count says *that* something happened,
 * the identities say *what*.
 */
@OptIn(CoreInternalApi::class) // The far end chose its id, so a log line takes no more than [forLog] of it.
public abstract class MeshDisplacement internal constructor() : MeshEvent() {

    /** Which arm of the dedup produced the drained link. */
    public enum class Arm {
        /** The peer had been PUBLISHED on the drained link and was moved off it — the swap window. */
        Replace,

        /**
         * The peer was **never published on the drained link locally** — the dedup kept a link that was
         * already live and drained the newcomer.
         */
        Keep,
    }

    /** How a drain ended — the field that says whether the mechanism worked or was backstopped. */
    public enum class Outcome {
        /** The remote's in-band goodbye arrived: everything it wrote on that link is now behind us. */
        Goodbye,

        /** The link died under the drain — closed, errored, or refused the goodbye. */
        LinkLoss,

        /** No goodbye came in time, so the link was cut. */
        Bound,
    }

    /**
     * A displaced link finished draining and was disposed of, and the app has had all that arrived on it.
     *
     * [framesDrained] is what the drain actually *saved*: frames the remote delivered on that link
     * after this seam had already moved the peer off it, which the pre-#2474 abrupt close destroyed.
     * A zero is a benign displacement and is reported too — it is what makes a non-zero one legible.
     */
    public data class Drained(
        override val peer: PeerId,
        public val arm: Arm,
        public val outcome: Outcome,
        public val framesDrained: Int,
    ) : MeshDisplacement() {
        override fun toString(): String = "Drained(${peer.forLog()}, arm=$arm, outcome=$outcome, framesDrained=$framesDrained)"
    }

    /**
     * The hold for [peer] is full: [buffered] frames of its newer link, with [bufferedBytes] in all, wait until the app has read what arrived on an
     * older one. **The order stays, and nothing is lost.** The peer has to wait before it can send much more, so its
     * sends get slow. It means that the app reads slowly, or that the peer sends much while another link to it is still opening, for 2 s at most.
     *
     * It is told once, and not again until the hold has been empty. Before #4572 a full hold let its frames go early and
     * out of order.
     */
    public data class OrderingHoldOverflowed(
        override val peer: PeerId,
        public val buffered: Int,
        public val capacity: Int,
        public val bufferedBytes: Long,
    ) : MeshDisplacement() {
        override fun toString(): String = "OrderingHoldOverflowed(${peer.forLog()}, buffered=$buffered, capacity=$capacity, bufferedBytes=$bufferedBytes)"
    }
}
