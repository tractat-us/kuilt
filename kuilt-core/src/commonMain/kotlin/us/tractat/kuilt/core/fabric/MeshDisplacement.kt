package us.tractat.kuilt.core.fabric

import us.tractat.kuilt.core.PeerId

/**
 * Something the mesh's duplicate-link dedup did that a consumer's own logger should be able to see.
 *
 * `kuilt-core` is logger-free by contract, so a mesh takes an `onDisplacement` callback the way
 * [CompositeLoom] takes `onPlyFailure`: the seam raises the event, the consumer records it. Both
 * cases below are *conditions*, not faults — the mesh keeps working through either — but each is
 * the only externally visible trace of a decision that moved a peer's frames between links.
 *
 * Every field is an identity or a state, never a size alone: a count says *that* something happened,
 * the identities say *what*.
 */
public sealed interface MeshDisplacement {

    /** The peer whose links were involved. */
    public val peer: PeerId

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
    ) : MeshDisplacement

    /**
     * The hold for [peer] is full: [buffered] frames of its newer link wait until the app has read what arrived on an
     * older one. **The order stays, and nothing is lost.** The peer has to wait before it can send much more, so its
     * sends get slow. It mostly means that the app reads slowly.
     *
     * It is told once, and not again until the hold has been empty. Before #4572 a full hold let its frames go early and
     * out of order.
     */
    public data class OrderingHoldOverflowed(
        override val peer: PeerId,
        public val buffered: Int,
        public val capacity: Int,
    ) : MeshDisplacement
}
