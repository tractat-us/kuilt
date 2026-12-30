package us.tractat.kuilt.core

import kotlinx.coroutines.flow.StateFlow
import us.tractat.kuilt.core.internal.ProjectedStateFlow

/**
 * Who a seam can reach: this peer, and the [others]. There is no roster without this peer, so a seam cannot publish one by mistake.
 *
 * It is a `Set` of all of them, [self] included. Two rosters with the same members are equal whoever [self] is, and a roster equals
 * a plain set with the same members. A `StateFlow` drops a value equal to the one it holds, so it would keep the old [self]. That
 * does no harm to a seam, which keeps one id for life.
 *
 * What you make from a roster with `+`, `-`, `map` or `filter` is a plain set. To publish a changed roster, make a new one:
 * `Roster(selfId, roster.others - gone)`.
 *
 * @property self this peer.
 * @param others the other peers. The roster keeps a copy, and drops [self] if it is among them.
 */
public class Roster(public val self: PeerId, others: Set<PeerId> = emptySet()) : AbstractSet<PeerId>() {
    /** Everybody but this peer. [self] is never among them. */
    public val others: Set<PeerId> = others - self

    override val size: Int get() = others.size + 1

    override fun contains(element: PeerId): Boolean = element == self || element in others

    override fun iterator(): Iterator<PeerId> = iterator {
        yield(self)
        yieldAll(others)
    }
}

/** For a fabric whose seams share one registry of who is there: what the seam of [self] shows of it. An equal roster is not repeated. */
@CoreInternalApi
public fun StateFlow<Set<PeerId>>.asRosterOf(self: PeerId): StateFlow<Roster> = ProjectedStateFlow(this) { Roster(self, it) }
