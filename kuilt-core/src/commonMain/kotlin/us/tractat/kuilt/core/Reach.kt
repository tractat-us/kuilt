package us.tractat.kuilt.core

/** How a seam's frames get to the peers it lists, nearest first. A seam over several says the furthest of theirs. */
public enum class Reach {
    /** Each peer has a link of its own, and [Seam.broadcast] and [Seam.sendTo] reach the same peers. */
    DIRECT,

    /** Some frames go through another peer, which must be up for them to arrive. */
    ROUTED,

    /**
     * Peers pass a [Seam.broadcast] on, so it gets to peers that a [Seam.sendTo] cannot. `GossipSeam` is one.
     * [us.tractat.kuilt.core.composite.CompositeLoom] refuses one as a ply, because it sends every frame by
     * [Seam.sendTo] and would lose the peers further away without a word. Put it above the composite instead.
     */
    FLOODED,
}
