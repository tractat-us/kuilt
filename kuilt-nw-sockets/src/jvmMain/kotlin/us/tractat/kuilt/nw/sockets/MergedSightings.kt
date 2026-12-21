package us.tractat.kuilt.nw.sockets

/**
 * What is heard on several networks, as one list of peers. A peer is lost only when the last network that had
 * it loses it, and is known by its addresses on all of them.
 *
 * Not thread-safe: one coroutine takes in every report.
 */
internal class MergedSightings {
    private val heard = LinkedHashMap<Listening, LinkedHashMap<String, FoundPeer>>()

    /** What changes, for whoever watches the merged list, when [report] comes in. */
    fun take(report: Report): List<PeerSighting> = when (report) {
        is Report.Began -> emptyList<PeerSighting>().also { heard[report.by] = LinkedHashMap() }
        // A thread that was already reporting when its network was closed can come after the end. Whoever it
        // found would then stay for ever, as nobody is left to report them gone.
        is Report.Sighted -> heard[report.by]?.let { listOfNotNull(it.take(report.sighting)) }.orEmpty()
        is Report.Ended -> heard.remove(report.by).orEmpty().keys.map(::nowKnownOf)
    }

    private fun MutableMap<String, FoundPeer>.take(sighting: PeerSighting): PeerSighting? = when (sighting) {
        is PeerSighting.Found -> {
            put(sighting.peer.name, sighting.peer)
            nowKnownOf(sighting.peer.name)
        }
        is PeerSighting.Lost -> remove(sighting.name)?.let { nowKnownOf(it.name) }
    }

    private fun nowKnownOf(name: String): PeerSighting {
        val everywhere = heard.values.mapNotNull { it[name] }
        if (everywhere.isEmpty()) return PeerSighting.Lost(name)
        return PeerSighting.Found(
            FoundPeer(
                name = name,
                peerId = everywhere.firstNotNullOfOrNull { it.peerId },
                addresses = everywhere.flatMap { it.addresses }.distinctBy { it.place() },
            ),
        )
    }
}

/** One stretch of listening on one network. Compared by identity: listening there again is another. */
internal class Listening

/** What [MergedSightings] is told, by several networks at once. */
internal sealed interface Report {
    val by: Listening

    class Began(override val by: Listening) : Report
    class Sighted(override val by: Listening, val sighting: PeerSighting) : Report
    class Ended(override val by: Listening) : Report
}
