package us.tractat.kuilt.quilter

import us.tractat.kuilt.crdt.VersionVector

/**
 * What the live members have delivered, as [Quilter.cutFrontier] publishes it. Both halves are about
 * this replica and the members that it has not evicted, and come from the same moment.
 *
 * - [stableCut] is the elementwise **min** of their delivered vectors: what every live member has. It
 *   never goes down, since a member that joins is sent the whole state. An op log may drop what it covers.
 * - [frontierMax] is their elementwise **max**: what any live member has told of. This replica may still wait for some of it.
 *   Only [us.tractat.kuilt.crdt.MovableTree.compact] asks for it.
 *
 * **A live member is one in [us.tractat.kuilt.core.Seam.peers].** That names the members this one has a link to. In a star or
 * a partial mesh it leaves some out, and [stableCut] can cover what those do not have yet. A list does not mind, and a
 * tree does: see [MovableTreeGcCoordinator].
 *
 * An evicted member counts in neither. It may have told of a write that no one else got, and a
 * clean-up that waited for that write would wait for good (#4829).
 */
public data class CutFrontier(
    public val stableCut: VersionVector,
    public val frontierMax: VersionVector,
) {
    public companion object {
        /** The initial cut — nothing stable, nothing told of. */
        public val EMPTY: CutFrontier = CutFrontier(VersionVector.EMPTY, VersionVector.EMPTY)
    }
}
