package us.tractat.kuilt.session

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import us.tractat.kuilt.core.Seam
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
    private val room = MutableStateFlow<FrameTarget?>(null)
    private val job = MutableStateFlow<Job?>(null)
    private val stopped = MutableStateFlow(false)

    /** How many streams this reader has been told there may be. */
    private val streams = MutableStateFlow(1)

    /** The collection of [Seam.incoming] under way, or the last one. */
    private val reading = MutableStateFlow<Reading?>(null)

    private class Reading {
        /** Its connection has gone for good, so it has an end. */
        val ended = MutableStateFlow(false)

        /** Completed when an [ended] stream has a successor, with how long it may still take to be read out. */
        val succeeded = CompletableDeferred<Duration>()
    }

    /** Start reading, for [lobby]. Called once, before [openRoom]. */
    fun readFor(lobby: FrameTarget) {
        this.lobby.value = lobby
        startReading()
    }

    /** The lobby needs no more frames. */
    fun dismissLobby() {
        lobby.value = null
    }

    /** Give [room] every frame read from now on. Does nothing once [stop]ped. */
    fun openRoom(room: FrameTarget) {
        if (stopped.value) return
        check(this.room.compareAndSet(null, room)) { "a seam is read for one room" }
        if (job.value == null) startReading()
    }

    /**
     * The seam has torn, so the stream being read has an end. Said by the caller of [readHealedStream],
     * before it has the seam woven again.
     */
    fun streamEnded() {
        reading.value?.ended?.value = true
    }

    /**
     * The seam was woven again, so a stream that ended has a successor: read it. An [ended][streamEnded]
     * stream is read out first, for [readOut] at most. Any other is left alone, because a link that healed
     * in place goes on with the stream it had. Safe to call for every attempt to resume.
     */
    fun readHealedStream(readOut: Duration) {
        streams.update { it + 1 }
        reading.value?.takeIf { it.ended.value }?.succeeded?.complete(readOut)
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

    /**
     * Read one stream to its end, or until it is overdue. A subscriber that has stopped collecting can hold
     * one delivery for good, and the host's answer to a resume is on the new connection's stream, so a dead
     * connection's stream is not waited for without a limit. What is left of it then is lost.
     */
    private suspend fun readStream() = coroutineScope {
        val current = Reading()
        reading.value = current
        val collecting = launch { wire.incoming.collect { deliver(it) } }
        val limit = launch {
            val readOut = current.succeeded.await()
            delay(readOut)
            logger.warn { "seam.reader.stream-abandoned self=${wire.selfId.value}: a new connection is up and the old one was not read out in $readOut, so a consumer has stopped collecting" }
            collecting.cancel()
        }
        collecting.join()
        limit.cancel()
    }

    private suspend fun deliver(frame: Swatch) {
        lobby.value?.receive(frame)
        room.value?.receive(frame)
    }
}
