package us.tractat.kuilt.core

/**
 * A [Loom] that weaves nothing: each [Loom.weave] hands out a channel of this mux, a seam that is
 * already woven. [nameOf] names the channel a [Rendezvous] lands on, and `host` and `join` of one
 * session must name the same one.
 *
 * It is for a room on a seam that carries other traffic too: a device's one woven seam, with a
 * lobby below the mux and a room per table on channels such as `table/<id>`. A room factory built
 * over this loom hosts, joins and elects over a channel, and never weaves the seam a second time.
 *
 * **A weave again is the same channel.** [NamedMux.channel] returns one view per name while it is
 * open, so a joiner's resume weaves again and gets the very handle it holds. That handle heals when
 * the seam under it heals in place, and tears for good when the seam tears.
 *
 * **A closed channel opens afresh.** A room that leaves closes its channel. The next weave of that
 * name opens a new view, so a device can leave a table and sit down at it again.
 *
 * **A channel presents the seam's own id.** Every channel of one seam is a view of that seam, so a
 * weave whose [Rendezvous.selfId] chooses another id throws [IllegalArgumentException]. Over this
 * loom a room acting as a persona, which derives an id per room, is refused rather than shown to the
 * room under the seam's id.
 *
 * **A channel's peers are the seam's peers.** Every peer of the seam is listed on every channel,
 * whether or not it has opened that channel. So an election over a channel elects among every peer of
 * the seam, and commits only once each of them takes part.
 *
 * **Host first, then tell the lobby.** A frame reaching a peer that has not opened its channel is
 * dropped there, and a joiner says its `Hello` once. So the host opens the room, which opens its
 * channel, before it tells the lobby the table exists, and a joiner joins only once it has heard that
 * from the host. The host's channel is then open before any joiner can know to send to it, so the
 * `Hello` always finds it, however the news travels. A joiner that sends before the host's room is
 * open loses its `Hello` and times out.
 *
 * **One room per channel.** Two rooms on one open channel read one stream, and each frame reaches
 * only one of them. A weave again returns the open channel, so host or join a name once per device
 * until that room leaves.
 *
 * The mux owns the seam: closing a channel leaves the seam up, and [NamedMux.closeBase] ends it.
 *
 * @param nameOf the channel a [Rendezvous] lands on: a non-empty name of at most 255 UTF-8 bytes,
 *   as [NamedMux.channel] takes.
 * @sample us.tractat.kuilt.core.sampleNamedMuxLoom
 */
public fun NamedMux.loom(nameOf: (Rendezvous) -> String): Loom = NamedMuxLoom(this, nameOf)

/** [NamedMux.loom]. */
private class NamedMuxLoom(private val mux: NamedMux, private val nameOf: (Rendezvous) -> String) : Loom {
    override suspend fun weave(rendezvous: Rendezvous): Seam {
        val chosen = rendezvous.selfId
        require(chosen == null || chosen == mux.selfId) {
            "a channel presents its seam's id ${mux.selfId.value}, so a weave cannot choose ${chosen?.value}"
        }
        return mux.openChannel(nameOf(rendezvous))
    }

    /** The seam's verdict now: a channel is carried by the seam it is a view of. */
    override fun capability(): TransportCapability = mux.baseCapability.value
}
