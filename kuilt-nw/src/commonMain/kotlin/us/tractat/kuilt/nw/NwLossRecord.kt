package us.tractat.kuilt.nw

import us.tractat.kuilt.core.PeerId

/**
 * What [NwSeam] remembers of each peer it has lost: enough to keep that peer's messages in order if it comes back (#4368).
 *
 * It holds the last [cap] peers lost, and forgets the one lost longest ago. That peer then gets two smaller promises.
 * A link that was already open when it was lost is no longer refused, so it may come back for a moment on one that is
 * ending too (#4492), or have an older message arrive after a newer one. And what it sent on a link it has since lost
 * may be delivered late, after what it sent on the next. Either takes [cap] other losses while a link of the first
 * peer's is still unsettled, or while its messages are still being held back.
 *
 * Not thread-safe: [NwSeam] calls it under its lock.
 */
internal class NwLossRecord(private val cap: Int) {
    private val openLinks = LinkedHashMap<PeerId, Set<NwConnectionId>>()
    private val lostLinks = LinkedHashMap<PeerId, List<NwConnectionId>>()

    /** How many peers have a link in [wasOpen] still. */
    val peersWithOpenLinks: Int get() = openLinks.size

    /**
     * [peer] is lost, and [live] was its live link, if it had one. [unsettled] is every open link that has not said
     * whose it is yet. It takes the place of the last such set, whose links are in it if they are still unsettled.
     */
    fun lost(peer: PeerId, live: NwConnectionId?, unsettled: Set<NwConnectionId>) {
        openLinks.putNewest(peer, unsettled)
        if (unsettled.isEmpty()) openLinks.remove(peer)
        if (live != null) lostLinks.putNewest(peer, (lostLinks[peer].orEmpty() + live).takeLast(MAX_LOST_LINKS))
    }

    /** Whether [link] was already open when [peer] was last lost. Not to be asked once [link] is [settled]. */
    fun wasOpen(peer: PeerId, link: NwConnectionId): Boolean = link in openLinks[peer].orEmpty()

    /**
     * [link] has said whose it is, or has gone, so nobody will ask about it again. It stays among the lost links if it is
     * there. Those have all gone, and it is their order that counts.
     */
    fun settled(link: NwConnectionId) {
        for ((peer, links) in openLinks.filterValues { link in it }) {
            val left = links - link
            if (left.isEmpty()) openLinks.remove(peer) else openLinks[peer] = left
        }
    }

    /** The live links [peer] has lost since this was last asked, oldest first. Only the last [MAX_LOST_LINKS]. */
    fun takeLostLinks(peer: PeerId): List<NwConnectionId> = lostLinks.remove(peer).orEmpty()

    fun clear() {
        openLinks.clear()
        lostLinks.clear()
    }

    private fun <V> LinkedHashMap<PeerId, V>.putNewest(peer: PeerId, value: V) {
        remove(peer)
        put(peer, value)
        if (size > cap) remove(keys.first())
    }

    private companion object {
        const val MAX_LOST_LINKS = 64
    }
}
