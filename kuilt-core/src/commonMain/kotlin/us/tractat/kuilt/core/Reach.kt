package us.tractat.kuilt.core

/** How a seam's frames get to the peers it lists, nearest first. A seam over several says the furthest of theirs. */
public enum class Reach {
    /** This end has a link to each peer it lists, and [Seam.broadcast] and [Seam.sendTo] reach the same peers. */
    DIRECT,

    /**
     * The session has peers with no link between them, as the spokes of a hub are. What one sends another goes
     * through a third, which must be up for it to arrive.
     */
    ROUTED,

    /**
     * Peers pass a [Seam.broadcast] on, so it gets to peers that a [Seam.sendTo] cannot. `GossipSeam` is one.
     * [us.tractat.kuilt.core.composite.CompositeLoom] refuses one as a ply, because it sends every frame by
     * [Seam.sendTo] and would lose the peers further away without a word. Put it above the composite instead.
     */
    FLOODED,
}
