package us.tractat.kuilt.session

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import kotlin.time.Duration

private val logger = KotlinLogging.logger("us.tractat.kuilt.session.SeamReader")

/** Where a [SeamReader] delivers: the lobby, or the room. Called by one coroutine at a time. */
internal fun interface FrameTarget {
    suspend fun receive(frame: Swatch)
}

/**
 * The one collector of a seam's [Seam.incoming], for as long as a session holds that seam: what changes
 * is where it delivers, so no frame falls between two readers (#4334). The lobby and the room use the
 * seam through [seam], which cannot be read. It reads on [scope], from the first of [readFor] and
 * [openRoom].
 *
 * **Two switches, and neither looks at the other.** The lobby is given every frame from [readFor] until
 * [dismissLobby], and the room every frame from [openRoom]. Each ignores what is not for it. The two
 * overlap while a host's `Commit` is going out, because only the lobby answers pings from a peer the
 * room has not admitted.
 *
 * **Nothing is held for a room that is not open.** A room opens before it sends the frame that invites
 * an answer, the host's `Commit` or a joiner's `Hello`, so no answer can be early.
 */
internal class SeamReader(private val wire: Seam, private val scope: CoroutineScope) {
    val seam: SendOnlySeam = SendOnlySeam(wire)

    private val lobby = MutableStateFlow<FrameTarget?>(null)
    private val room = MutableStateFlow<Room?>(null)
    private val job = MutableStateFlow<Job?>(null)
    private val stopped = MutableStateFlow(false)

    /** How many streams this reader has been told there may be. */
    private val streams = MutableStateFlow(1)

    private class Room(val target: FrameTarget, val readOut: Duration)

    /** Start reading, for [lobby]. Called once, before [openRoom]. */
    fun readFor(lobby: FrameTarget) {
        this.lobby.value = lobby
        startReading()
    }

    /** The lobby needs no more frames. */
    fun dismissLobby() {
        lobby.value = null
    }

    /**
     * Give [room] every frame read from now on. Does nothing once [stop]ped.
     *
     * When the seam comes back over a new connection, the old connection's stream is read out for
     * [readOut] at most, and then abandoned for the new one.
     */
    fun openRoom(room: FrameTarget, readOut: Duration) {
        if (stopped.value) return
        check(this.room.compareAndSet(null, Room(room, readOut))) { "a seam is read for one room" }
        if (job.value == null) startReading()
    }

    /**
     * The seam was woven again, so a stream that ended with its connection has a successor: read it. A
     * stream that is still live is left alone, and one that is ending is read out first. Safe to call for
     * every attempt to resume.
     */
    fun readHealedStream() {
        streams.update { it + 1 }
    }

    /** Stop for good. A reader that has not started never will. */
    fun stop() {
        stopped.value = true
        dismissLobby()
        job.value?.cancel()
    }

    private fun startReading() {
        val started = scope.launch { readStreams() }
        job.value = started
        // [stop] sets the flag and then looks for the job; this sets the job and then looks at the flag.
        if (stopped.value) started.cancel()
    }

    /**
     * Read each stream, and the next once [readHealedStream] has said there may be one. The count is read
     * before collecting, so a stream announced while the last one was ending is not missed. On a seam that
     * healed in place that reads an ended stream once more, which ends at once.
     */
    private suspend fun readStreams() {
        var read = 0
        while (true) {
            read = streams.first { it > read }
            readStream()
        }
    }

    private suspend fun readStream() = coroutineScope {
        val collecting = launch { wire.incoming.collect { deliver(it) } }
        val limit = launch {
            awaitOverdue()
            collecting.cancel()
        }
        collecting.join()
        limit.cancel()
    }

    /**
     * Return once the stream being read has had long enough to be read out: its connection has gone, the
     * seam has another, and [Room.readOut] has passed since. A subscriber that has stopped collecting can
     * hold one delivery for good, and the host's answer to a resume is on the new connection's stream.
     *
     * Only a seam that was [SeamState.Torn] has a new stream, so one that heals in place is never cut
     * short, and neither is a torn seam that stays torn. A tear that another room on the same base heals
     * before this coroutine sees it goes unnoticed, and then the old stream is waited for.
     */
    private suspend fun awaitOverdue() {
        wire.state.first { it is SeamState.Torn }
        wire.state.first { it !is SeamState.Torn }
        val readOut = room.filterNotNull().first().readOut
        delay(readOut)
        logger.warn { "seam.reader.stream-abandoned self=${wire.selfId.value}: a new connection is up and the old one was not read out in $readOut, so a consumer has stopped collecting" }
    }

    private suspend fun deliver(frame: Swatch) {
        lobby.value?.receive(frame)
        room.value?.target?.receive(frame)
    }
}
