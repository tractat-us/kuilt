package us.tractat.kuilt.core.composite

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PlyId

/**
 * One life of the composite called [id], as this end knows it: the count of what is sent to it, and of what has come from
 * it. It is kept for as long as [PlyLinkTable] remembers a link to it. Guarded by the seam's lock.
 *
 * @param run made up by the far end at its start, so a device that restarts under its old id is another run.
 */
internal class FarRun(val id: PeerId, val run: Long) {
    // ── what we send it ───────────────────────────────────────────────────────
    /** Whether a link to it has come into use, and so [lastSent] means something. */
    var counted = false

    /** The last number used for it. */
    var lastSent = 0L

    /** The number its count began with, or 0 if we may have sent to this run before that and have forgotten. */
    var firstSent = 0L

    // ── what we hear from it ──────────────────────────────────────────────────
    /** The last number that the app was given, or that we gave up. */
    var lastHeard = 0L

    /** Later frames that wait for an earlier one. */
    val held = HeldFrames()
}

/** What the far end of a link last said of itself: which run it is, and its own name for the link. */
internal class Far(val run: FarRun, val name: Long) {
    val id: PeerId get() = run.id
}

/**
 * Every link of a composite, over all its plies: the handshake that brings each into use, the numbers of the frames, and
 * when to stop waiting for one (#4518). The rules are in `docs/architecture/composite-order.md`. Each was needed to keep
 * the TLA+ model beside it clean, and this class is that model's two ends, written once.
 *
 * A link is known by its ply and its transport id. Each end makes up its own name for it, and a new one each time the ply
 * lists the peer again. An end uses the link once it hears its own name come back: the peer is listening then, and no
 * answer from an earlier life can pass for a new one.
 *
 * **Sending.** Each [FarRun] has its own count, and every link to it carries every number: as the frame, or passed over by
 * a [PlyFrame.Start]. **Hearing.** Frames are given to the app in order of number. A missing one is given up once every
 * link that could still bring it has gone past it or has ended, or once the later ones are too many.
 *
 * **How many may wait** is a limit in bytes: [maxHeldBytes] for each run, and [maxHeldInAll] for all of them. A run past its
 * own limit stops waiting for its lowest missing number, and goes on from there. Past the limit for all, the run that holds
 * the most does. So one that holds no more than its share, which is the limit divided by the runs that hold anything, never
 * pays for another. A frame that is over a limit alone is still held.
 *
 * What a link's far end said is kept after the link has gone, until it says something new or the ply is detached. Its last
 * frames may still be unread, and a peer that never saw the link go says no new [PlyFrame.Hello]. At most [maxHeard]
 * are kept, so a peer that comes back again and again under new transport ids cannot fill the memory.
 *
 * Guarded by the seam's lock, as [PlyLink] is.
 *
 * @param run one life of this composite.
 * @param newName makes up a name. Never 0, which stands for none.
 * @param lists whether a ply lists a transport id at this very moment, or has torn. Asked only of a link that this table
 *   has ended. Its own copy of the roster is late: the ply may list the peer again already, with frames still to read.
 */
internal class PlyLinkTable(
    private val selfId: PeerId,
    private val run: Long,
    private val newName: () -> Long,
    private val lists: (PlyId, PeerId) -> Boolean,
    private val maxHeard: Int = MAX_HEARD,
    private val maxHeldBytes: Long = MAX_HELD_BYTES,
    private val maxHeldInAll: Long = MAX_HELD_IN_ALL,
) {
    private class Entry(val ply: PlyId, val transportId: PeerId) {
        /** `null` once the ply has stopped listing the peer. */
        var link: PlyLink? = null
        var far: Far? = null
        var goneAt = 0L
        var refused: RefusedHello? = null

        /** Up to where [far]'s frames have come on this link, or never will. */
        var passed = 0L
    }

    private val entries = LinkedHashMap<PlyId, LinkedHashMap<PeerId, Entry>>()
    private val runs = LinkedHashMap<Pair<PeerId, Long>, FarRun>()
    private val readOut = mutableSetOf<PlyId>()
    private var departures = 0L

    /** The highest number used for anyone. A new count begins above it, so nothing need be kept of a peer that has gone. */
    private var high = 0L

    /** The runs whose count was dropped, the latest [MAX_DROPPED] of them. A new count for one of these is not its first. */
    private val dropped = LinkedHashSet<Pair<PeerId, Long>>()

    /** Whether [dropped] has lost one. From then on nobody can be told that a count is their first. */
    private var forgot = false

    private var released = mutableListOf<Released>()

    /** A frame for the app, from the composite called [sender]. */
    class Released(val sender: PeerId, val payload: ByteArray)

    /** The frames let go of since the last call, in order. */
    fun takeReleased(): List<Released> = released.also { if (it.isNotEmpty()) released = mutableListOf() }

    // ── for diagnosis and tests ───────────────────────────────────────────────

    /** Every [Hello][PlyFrame.Hello] refused so far. */
    var refusedCount = 0L
        private set

    /** The last refusal on each live link. */
    val refused: List<RefusedHello> get() = all().mapNotNull { it.refused }

    /** The composite peers whose links are in use, by link. */
    val inUse: Map<Pair<PlyId, PeerId>, PeerId>
        get() = buildMap { all().forEach { entry -> entry.link?.far?.let { put(entry.ply to entry.transportId, it.id) } } }

    /** How many far ends are remembered, and how many runs. */
    val known: Int get() = all().count { it.far != null }
    val knownRuns: Int get() = runs.size

    /** How many frames wait for an earlier one. */
    val heldCount: Int get() = runs.values.sumOf { it.held.size }

    /** What those count for. */
    val heldBytes: Long get() = runs.values.sumOf { it.held.bytes }

    /** How many of [heldCount] are from the run [run]. */
    fun heldFrom(run: Long): Int = runs.values.filter { it.run == run }.sumOf { it.held.size }

    /** All that decides whether a frame is sent or let go of, for the report of a test that hangs. */
    fun describe(): String = buildString {
        appendLine("run $run, read out: ${readOut.map { it.value }}")
        for (entry in all()) {
            val far = entry.far?.let { "${it.id.value} run ${it.run.run}, name ${it.name}" }
            val link = entry.link?.describe() ?: "gone, and the ply lists it: ${lists(entry.ply, entry.transportId)}"
            appendLine("  ${entry.ply.value}/${entry.transportId.value}: far end [$far], passed ${entry.passed}, $link")
        }
        for (far in runs.values) {
            appendLine("  ${far.id.value} run ${far.run}: sent ${far.firstSent}..${far.lastSent}, heard ${far.lastHeard}, holds ${far.held.numbers()}, ${far.held.bytes} bytes")
        }
    }

    fun knows(ply: PlyId, transportId: PeerId): Boolean = entries[ply]?.contains(transportId) == true

    // ── links ─────────────────────────────────────────────────────────────────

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
        val far = entry.far
        if (far == null) entries[entry.ply]?.remove(entry.transportId) else settle(far.run)
    }

    /** [ply] has brought its last frame, and holds up no number any more. */
    fun readOut(ply: PlyId) {
        readOut += ply
        runs.values.forEach(::settle)
    }

    /** The ply has left the composite, and everything about its links goes with it. */
    fun remove(ply: PlyId, wakes: Wakeups) {
        val gone = entries.remove(ply)?.values.orEmpty()
        readOut -= ply
        gone.forEach { it.link?.end(wakes) }
        gone.mapNotNull { it.far?.run }.distinct().forEach(::tidy)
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
            before != null && before.name == hello.name && before.run.run != hello.run -> RefusedHello.Reason.REBIND
            before == null && !makeRoom() -> RefusedHello.Reason.FULL
            else -> null
        }
        if (reason != null) {
            refusedCount++
            entry.refused = RefusedHello(ply, transportId, hello.id, reason)
            return reason
        }
        val renamed = before?.name != hello.name
        val far = if (renamed) meet(entry, hello) else checkNotNull(before)
        val heardUs = hello.echo == link.name
        // A question says nothing of what the far end has heard, and does not take the link out of use.
        val asks = !renamed && hello.echo == PlyFrame.NO_NAME
        val wasInUse = link.far != null
        link.far = far.takeIf { heardUs || (asks && wasInUse) }
        if (renamed || !heardUs) link.greet(wakes)
        // Also when it was in use: the far end may have seen the link replaced when we did not.
        if (link.far != null && (!wasInUse || renamed)) start(link, far.run, wakes)
        return null
    }

    /** The far end has a new name for the link, and may be a new run. Its frames count from here. */
    private fun meet(entry: Entry, hello: PlyFrame.Hello): Far {
        val before = entry.far?.run
        val far = Far(runs.getOrPut(hello.id to hello.run) { FarRun(hello.id, hello.run) }, hello.name)
        entry.far = far
        entry.passed = 0
        before?.let(::tidy)
        return far
    }

    /** Say where [link] joins the count of [far]. */
    private fun start(link: PlyLink, far: FarRun, wakes: Wakeups) {
        if (!far.counted) {
            far.counted = true
            far.lastSent = high
            far.firstSent = if (forgot || dropped.remove(far.id to far.run)) 0 else high + 1
        }
        link.start(from = far.lastSent + 1, first = far.firstSent, far = far.run, wakes)
    }

    /** Room for one more far end. The link that went first is forgotten first, and a live one never is. */
    private fun makeRoom(): Boolean {
        val heard = all().filter { it.far != null }
        if (heard.size < maxHeard) return true
        val oldest = heard.filter { it.link == null }.minByOrNull { it.goneAt } ?: return false
        entries[oldest.ply]?.remove(oldest.transportId)
        oldest.far?.let { tidy(it.run) }
        return true
    }

    // ── sending ───────────────────────────────────────────────────────────────

    /**
     * Queue [payload] for every peer, or for [to] alone, on every link in use that reaches it. Each run takes its own next
     * number, so a peer never sees a number that was not meant for it. An id has two runs for a while after a restart, and
     * both are sent to: which one lives is not known until the old one's links end.
     *
     * A link that has had no answer carries nothing. It could be anyone's, and nobody may be listening. It is asked again.
     */
    fun send(payload: ByteArray, to: PeerId?, call: SendCall, wakes: Wakeups): List<Pair<PlyLink, PlyLink.Copy>> {
        val numbers = HashMap<FarRun, Long>()
        val frames = HashMap<FarRun, ByteArray>()
        val recipients = HashMap<PeerId, SendCall.Recipient>()
        return buildList {
            for (entry in all()) {
                val link = entry.link ?: continue
                link.askSometimes(wakes)
                val far = link.far?.run?.takeIf { to == null || it.id == to } ?: continue
                val number = numbers.getOrPut(far) { ++far.lastSent }
                high = maxOf(high, number)
                val bytes = frames.getOrPut(far) { PlyFrame.encode(PlyFrame.Data(number, far.run, payload)) }
                val copy = PlyLink.Copy(bytes, number, far.run, recipients.getOrPut(far.id) { call.Recipient() })
                link.offer(copy, wakes)
                add(link to copy)
            }
        }
    }

    // ── hearing ───────────────────────────────────────────────────────────────

    /**
     * Take in [frame], which came on [ply] from [transportId]. What it lets go of is in [takeReleased]. One for another run
     * is ignored, and so is what it says of the link: this end's count on it begins with a [PlyFrame.Start] of its own.
     *
     * @return `false`, and nothing done, if the far end has not said who it is. An honest one always has: it sends on a link
     *   only once we have said its name back.
     */
    fun take(ply: PlyId, transportId: PeerId, frame: PlyFrame.Numbered): Boolean {
        if (frame.to != run) return true
        val entry = entries[ply]?.get(transportId) ?: return false
        val from = entry.far?.run ?: return false
        when (frame) {
            is PlyFrame.Start -> {
                entry.passed = maxOf(entry.passed, frame.from - 1)
                if (frame.first > 0) from.lastHeard = maxOf(from.lastHeard, frame.first - 1)
            }
            is PlyFrame.Data -> {
                entry.passed = maxOf(entry.passed, frame.number)
                from.held.add(frame.number, frame.payload)
            }
        }
        settle(from)
        makeRoomForAll()
        return true
    }

    /** Let go of what is next, of what no link can now bring anything ahead of, and of what is too much. */
    private fun settle(from: FarRun) {
        val held = from.held
        var behind: Long? = null
        while (true) {
            val next = held.next ?: return
            val due = next <= from.lastHeard + 1 || (held.bytes > maxHeldBytes && held.size > 1) ||
                next <= (behind ?: furthestBehind(from).also { behind = it })
            if (!due) return
            letGoOfNext(from)
        }
    }

    private fun letGoOfNext(from: FarRun) {
        val number = from.held.next ?: return
        val payload = from.held.removeFirst()
        // A second copy, or one that comes too late.
        if (number <= from.lastHeard) return
        from.lastHeard = number
        released += Released(from.id, payload)
    }

    /** While all runs together hold too much, the one that holds the most stops waiting for its lowest missing number. */
    private fun makeRoomForAll() {
        while (heldBytes > maxHeldInAll && heldCount > 1) {
            val most = runs.values.maxBy { it.held.bytes }
            letGoOfNext(most)
            settle(most)
        }
    }

    /**
     * The highest number that nothing can now come ahead of: the one after what the link that is furthest behind has
     * brought. A link may bring something from the moment its hello is read, since the far end uses it from our answer on.
     */
    private fun furthestBehind(from: FarRun): Long =
        all().filter { it.far?.run === from && mayStillBring(it) }.minOfOrNull { it.passed + 1 } ?: Long.MAX_VALUE

    private fun mayStillBring(entry: Entry): Boolean =
        entry.ply !in readOut && (entry.link != null || lists(entry.ply, entry.transportId))

    /** A link has let go of [far]. If it was the last, [far] is forgotten. */
    private fun tidy(far: FarRun) {
        settle(far)
        if (all().any { it.far?.run === far }) return
        runs.remove(far.id to far.run)
        if (!far.counted) return
        dropped += far.id to far.run
        if (dropped.size > MAX_DROPPED) {
            dropped.remove(dropped.first())
            forgot = true
        }
    }

    internal companion object {
        /** As many as the origins that a composite kept a count for before (#1814). */
        const val MAX_HEARD: Int = 256

        /** How many runs whose count was dropped are remembered, by id and run alone. */
        const val MAX_DROPPED: Int = 1024

        /** A link's queue ([PlyLink.MAX_QUEUED_BYTES]) and as much again that a ply such as `:kuilt-nw` queues itself. */
        const val MAX_HELD_BYTES: Long = 8L * 1024 * 1024

        const val MAX_HELD_IN_ALL: Long = 8 * MAX_HELD_BYTES
    }
}
