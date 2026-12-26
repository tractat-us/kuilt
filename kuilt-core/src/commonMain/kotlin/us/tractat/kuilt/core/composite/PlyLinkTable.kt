package us.tractat.kuilt.core.composite

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PlyId

/** What the far end of a link last said of itself: its composite id, its run, and its own name for the link. */
internal class Far(val id: PeerId, val run: Long, val name: Long)

/**
 * Every link of a composite, over all its plies, and the handshake that brings each into use (#4518). The rules are in
 * `docs/architecture/composite-order.md`, and each was needed to keep the TLA+ model beside it clean.
 *
 * A link is known by its ply and its transport id. Each end makes up its own name for it, and a new one each time the ply
 * lists the peer again. An end uses the link once it hears its own name come back: the peer is listening then, and no
 * answer from an earlier life can pass for a new one.
 *
 * What a link's far end said is kept after the link has gone, until it says something new or the ply is detached. Its last
 * frames may still be unread, and a peer that never saw the link go says no new [PlyFrame.Hello]. At most [maxHeard]
 * are kept, so a peer that comes back again and again under new transport ids cannot fill the memory.
 *
 * Guarded by the seam's lock, as [PlyLink] is.
 *
 * @param run one life of this composite. A device that restarts under its old id is a new run.
 * @param newName makes up a name. Never 0, which stands for none.
 */
internal class PlyLinkTable(
    private val selfId: PeerId,
    private val run: Long,
    private val newName: () -> Long,
    private val maxHeard: Int = MAX_HEARD,
) {
    private class Entry(val ply: PlyId, val transportId: PeerId) {
        /** `null` once the ply has stopped listing the peer. */
        var link: PlyLink? = null
        var far: Far? = null
        var goneAt = 0L
        var refused: RefusedHello? = null
    }

    private val entries = LinkedHashMap<PlyId, LinkedHashMap<PeerId, Entry>>()
    private var departures = 0L

    /** Diagnostic only. Every [Hello][PlyFrame.Hello] refused so far. */
    var refusedCount = 0L
        private set

    /** Diagnostic only. The last refusal on each live link. */
    val refused: List<RefusedHello> get() = all().mapNotNull { it.refused }

    /** The composite peers whose links are in use, by link. */
    val inUse: Map<Pair<PlyId, PeerId>, PeerId>
        get() = buildMap { all().forEach { entry -> entry.link?.far?.let { put(entry.ply to entry.transportId, it.id) } } }

    /** Diagnostic only. How many far ends are remembered, and whether this is one. */
    val known: Int get() = all().count { it.far != null }

    fun knows(ply: PlyId, transportId: PeerId): Boolean = entries[ply]?.contains(transportId) == true

    private fun all(): List<Entry> = entries.values.flatMap { it.values }

    fun links(ply: PlyId): List<PlyLink> = entries[ply]?.values?.mapNotNull { it.link }.orEmpty()

    /**
     * Give [ply] a link for each of [listed], and end those whose peer has left. A new one starts by saying hello, and goes
     * to [opened].
     */
    fun update(ply: PlyId, listed: Set<PeerId>, wakes: Wakeups, opened: (PlyLink) -> Unit) {
        val known = entries.getOrPut(ply) { LinkedHashMap() }
        known.values.filter { it.link != null && it.transportId !in listed }.forEach { end(it, wakes) }
        for (transportId in listed) {
            val entry = known.getOrPut(transportId) { Entry(ply, transportId) }
            if (entry.link != null) continue
            val name = newName()
            val link = PlyLink(transportId, name, { asking -> hello(name, entry, asking) })
            entry.link = link
            link.greet(wakes)
            opened(link)
        }
    }

    private fun hello(name: Long, entry: Entry, asking: Boolean): ByteArray =
        PlyFrame.encode(PlyFrame.Hello(selfId, run, name, echo = if (asking) PlyFrame.NO_NAME else entry.far?.name ?: PlyFrame.NO_NAME))

    private fun end(entry: Entry, wakes: Wakeups) {
        entry.link?.end(wakes)
        entry.link = null
        entry.refused = null
        entry.goneAt = ++departures
        if (entry.far == null) entries[entry.ply]?.remove(entry.transportId)
    }

    /** The ply has left the composite, and everything about its links goes with it. */
    fun remove(ply: PlyId, wakes: Wakeups) {
        entries.remove(ply)?.values?.forEach { it.link?.end(wakes) }
    }

    /**
     * Take in [hello], heard on [ply] from [transportId]. It counts only from a peer that has a link. One that comes before
     * [update] has given it one is ignored: our first hello on that link brings another.
     *
     * The transport id is the fabric's word, and the rest is the peer's. So a peer can lie only about its own link. It
     * cannot change the id it gave there, nor its run while it keeps one name.
     *
     * @return why it was refused, if it was.
     */
    fun hear(ply: PlyId, transportId: PeerId, hello: PlyFrame.Hello, wakes: Wakeups): RefusedHello.Reason? {
        val entry = entries[ply]?.get(transportId) ?: return null
        val link = entry.link ?: return null
        val before = entry.far
        val reason = when {
            hello.id.value.isEmpty() -> RefusedHello.Reason.EMPTY
            hello.id == selfId -> RefusedHello.Reason.SELF
            before != null && before.id != hello.id -> RefusedHello.Reason.REBIND
            before != null && before.name == hello.name && before.run != hello.run -> RefusedHello.Reason.REBIND
            before == null && !makeRoom() -> RefusedHello.Reason.FULL
            else -> null
        }
        if (reason != null) {
            refusedCount++
            entry.refused = RefusedHello(ply, transportId, hello.id, reason)
            return reason
        }
        val renamed = before?.name != hello.name
        val far = if (renamed) Far(hello.id, hello.run, hello.name) else checkNotNull(before)
        entry.far = far
        val heardUs = hello.echo == link.name
        // A question says nothing of what the far end has heard, and does not take the link out of use.
        val asks = !renamed && hello.echo == PlyFrame.NO_NAME
        link.far = far.takeIf { heardUs || (asks && link.far != null) }
        if (renamed || !heardUs) link.greet(wakes)
        return null
    }

    /** Room for one more far end. The link that went first is forgotten first, and a live one never is. */
    private fun makeRoom(): Boolean {
        val heard = all().filter { it.far != null }
        if (heard.size < maxHeard) return true
        val oldest = heard.filter { it.link == null }.minByOrNull { it.goneAt } ?: return false
        entries[oldest.ply]?.remove(oldest.transportId)
        return true
    }

    internal companion object {
        /** As many as the origins that a composite kept a count for before (#1814). */
        const val MAX_HEARD: Int = 256
    }
}
