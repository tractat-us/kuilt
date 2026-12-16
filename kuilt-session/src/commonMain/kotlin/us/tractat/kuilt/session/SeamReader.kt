package us.tractat.kuilt.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.liveness.HeartbeatPartitionDetector

/** Where a [SeamReader] delivers: the lobby, or the room. Called by one coroutine at a time. */
internal fun interface FrameTarget {
    suspend fun receive(frame: Swatch)
}

/**
 * The one collector of a seam's [Seam.incoming], for as long as a session holds that seam: what changes
 * is where it delivers, so no frame falls between two readers (#4334). The lobby and the room use the
 * seam through [seam], which cannot be read.
 *
 * Before [openRoom] a frame goes to the lobby, if there is one, and an admission frame is also held for
 * the room ([HeldAdmissions]). From [openRoom] on, every frame goes to the room.
 *
 * **Heartbeats have a second rule.** An open room answers pings only from peers it has admitted, and a
 * member gives a silent host up while `Commit` is still on its way to it. So the lobby is given
 * heartbeats until [dismissLobby], whether or not the room is open.
 *
 * **Opening the room is one atomic step.** All that decides a frame's way is one immutable [Stage],
 * moved by compare-and-set, so a frame is either held before the room opens, and handed over, or
 * delivered to the room after. There is no lock, and nothing suspends inside a step.
 *
 * A reader that gets no room, or whose room could not open, goes on delivering to the lobby.
 */
internal class SeamReader(private val wire: Seam) {
    val seam: SendOnlySeam = SendOnlySeam(wire)

    private sealed interface Stage {
        class Waiting(val held: HeldAdmissions) : Stage

        /** [caughtUp] completes once [room] has had every held frame, and nothing newer reaches it before. */
        class Open(val room: FrameTarget) : Stage {
            val caughtUp = CompletableDeferred<Unit>()
        }

        data object Stopped : Stage
    }

    private val stage = MutableStateFlow<Stage>(Stage.Waiting(HeldAdmissions.None))
    private val lobby = MutableStateFlow<FrameTarget?>(null)
    private val reading = MutableStateFlow<Job?>(null)

    /** How many streams this reader has been told there are. A seam that heals in place only ever has one. */
    private val streams = MutableStateFlow(1)

    /** Start reading on [scope], for [lobby]. Called once, before [openRoom]. */
    fun readFor(lobby: FrameTarget, scope: CoroutineScope) {
        this.lobby.value = lobby
        read(scope)
    }

    /** The lobby needs no more frames, heartbeats included. */
    fun dismissLobby() {
        lobby.value = null
    }

    /**
     * Make [room] the place frames go, and return once it has been given those held for it, oldest
     * first. Starts reading on [scope] if no lobby did. Does nothing once [stop]ped.
     */
    suspend fun openRoom(room: FrameTarget, scope: CoroutineScope) {
        val open = Stage.Open(room)
        val before = stage.getAndUpdate { if (it is Stage.Waiting) open else it }
        check(before !is Stage.Open) { "a seam is read for one room" }
        if (before !is Stage.Waiting) return
        try {
            if (reading.value == null) read(scope)
            before.held.frames.forEach { room.receive(it) }
        } finally {
            // Also when cancelled, which only a room that is ending does: the reader must not wait on it.
            open.caughtUp.complete(Unit)
        }
    }

    /**
     * The seam was woven again, so a stream that ended with its connection has a successor: read it. A
     * stream that is still live is left alone, and one that is ending is read to its end first. Safe to
     * call for every attempt to resume.
     */
    fun readHealedStream() {
        streams.update { it + 1 }
    }

    /** Stop for good. A reader that has not started never will. */
    fun stop() {
        stage.value = Stage.Stopped
        dismissLobby()
        reading.value?.cancel()
    }

    private fun read(scope: CoroutineScope) {
        val job = scope.launch {
            launch { forgetLeavers() }
            readStreams()
        }
        reading.value = job
        // [stop] sets the stage and then looks for the job; this sets the job and then looks at the stage.
        if (stage.value is Stage.Stopped) job.cancel()
    }

    /**
     * Read each stream to its end, and the next once [readHealedStream] has said there may be one. The
     * count is read before collecting, so a stream announced while the last one was ending is not
     * missed. On a seam that healed in place that reads an ended stream once more, which ends at once.
     */
    private suspend fun readStreams() {
        var read = 0
        while (true) {
            read = streams.first { it > read }
            wire.incoming.collect { route(it) }
        }
    }

    private suspend fun route(frame: Swatch) {
        val now = stage.updateAndGet { if (it is Stage.Waiting) it.holding(frame) else it }
        when (now) {
            is Stage.Waiting -> lobby.value?.receive(frame)
            is Stage.Open -> {
                lobby.value?.let { if (HeartbeatPartitionDetector.isHeartbeatFrame(frame.toByteArray())) it.receive(frame) }
                now.caughtUp.join()
                now.room.receive(frame)
            }
            Stage.Stopped -> {}
        }
    }

    private fun Stage.Waiting.holding(frame: Swatch): Stage.Waiting {
        val sender = frame.sender
        if (sender == null || frame.payloadSize == 0 || frame.byteAt(0) != RoomFramePrefix.Admit.byte) return this
        return Stage.Waiting(held.plus(sender, frame, wire.peers.value))
    }

    /**
     * Drops a held frame when its sender leaves, until the room opens. Reads the roster inside the step,
     * after the frames, rather than using the one emitted: a peer that left and is back with a new
     * `Hello` is then never forgotten for the leave (#3610 is that race in the room).
     */
    private suspend fun forgetLeavers() = coroutineScope {
        val watching = launch {
            wire.peers.collect {
                stage.update { if (it is Stage.Waiting) Stage.Waiting(it.held.within(wire.peers.value)) else it }
            }
        }
        stage.first { it !is Stage.Waiting }
        watching.cancel()
    }
}

/**
 * The newest admission frame from each sender, in the order they arrived: all a room needs of what
 * reached its seam before it opened, because it ignores every other frame from a peer it has not
 * admitted, and a later admission frame from one sender replaces an earlier one.
 *
 * A frame can arrive before the fabric lists its sender, so one from a peer outside the roster is held
 * too, for at most [MAX_STRANGERS] such peers, the oldest giving way. A listed peer's frame never gives
 * way, and goes when the peer leaves. Immutable.
 */
internal class HeldAdmissions private constructor(private val entries: List<Entry>) {
    private class Entry(val sender: PeerId, val frame: Swatch, val listed: Boolean)

    val frames: List<Swatch> get() = entries.map { it.frame }

    /** With [frame] in place of any earlier one from [sender]. */
    fun plus(sender: PeerId, frame: Swatch, roster: Set<PeerId>): HeldAdmissions {
        val next = entries.filter { it.sender != sender } + Entry(sender, frame, listed = sender in roster)
        val oldestStranger = next.firstOrNull { !it.listed }
        return HeldAdmissions(if (next.count { !it.listed } > MAX_STRANGERS) next - listOfNotNull(oldestStranger).toSet() else next)
    }

    /** Without the frames of peers that were listed and are not in [roster] now. */
    fun within(roster: Set<PeerId>): HeldAdmissions = HeldAdmissions(
        entries.mapNotNull { entry ->
            when {
                entry.sender in roster -> Entry(entry.sender, entry.frame, listed = true)
                entry.listed -> null
                else -> entry
            }
        },
    )

    companion object {
        const val MAX_STRANGERS = 64
        val None = HeldAdmissions(emptyList())
    }
}
