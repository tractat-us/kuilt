package us.tractat.kuilt.nw.sockets

/**
 * Everybody heard on several networks, by name. A peer is known by its addresses on all of them, and is there
 * for as long as any one network has it.
 */
internal fun merged(heard: Collection<List<FoundPeer>>): Map<String, FoundPeer> =
    heard.flatten().groupBy { it.name }.mapValues { (name, same) ->
        FoundPeer(name, peerId = same.first().peerId, addresses = same.flatMap { it.addresses }.distinctBy { it.place() })
    }

/** What to tell somebody who knew of the peers in [before], now that they are those in [after]. */
internal fun changes(before: Map<String, FoundPeer>, after: Map<String, FoundPeer>): List<PeerSighting> {
    val lost = (before.keys - after.keys).map(PeerSighting::Lost)
    val found = after.filterNot { (name, peer) -> before[name]?.isLike(peer) == true }.values.map(PeerSighting::Found)
    return lost + found
}

/** Whether nothing has changed. Not equality, because that would take one address on two interfaces for one. */
private fun FoundPeer.isLike(other: FoundPeer): Boolean =
    peerId == other.peerId && addresses.map { it.place() }.toSet() == other.addresses.map { it.place() }.toSet()
