package us.tractat.kuilt.session

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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

    /** How many times this reader has been told to collect [Seam.incoming]. */
    private val collections = MutableStateFlow(1)
    private val collecting = MutableStateFlow<Job?>(null)

    /** Moves on as each delivery starts and as it ends, so it is odd while one is under way. */
    private val deliveries = MutableStateFlow(0L)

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
     * The seam was woven again: run [attempt], which waits for an answer from the far side, and read the
     * stream that answer comes on.
     *
     * A stream that ended with its connection has a successor, which is read once this one is read out. A
     * link that healed in place goes on with the stream it had. Nothing here can tell which it was, because
     * a seam can tear and be woven again without anyone seeing [SeamState.Torn][us.tractat.kuilt.core.SeamState.Torn].
     *
     * So a subscriber that has stopped collecting would hide the answer behind one delivery for good. While
     * [attempt] runs, a delivery held for [holdLimit] is abandoned and the seam is collected afresh. On a
     * new connection that leaves the old one's unread frames behind. On a link that healed in place it loses
     * the one frame that was held.
     */
    suspend fun <T> readingHealedStream(holdLimit: Duration, attempt: suspend () -> T): T = coroutineScope {
        collections.update { it + 1 }
        val abandoning = launch { abandonHeldDeliveries(holdLimit) }
        try {
            attempt()
        } finally {
            abandoning.cancel()
        }
    }

    private suspend fun abandonHeldDeliveries(holdLimit: Duration) {
        while (true) {
            val held = deliveries.first { it.isUnderWay() }
            // Read while [held] is under way, so it is the collection that made it.
            val collection = collecting.value
            if (withTimeoutOrNull(holdLimit) { deliveries.first { it != held } } != null) continue
            // The frame can be taken as the limit runs out, and the reader is then busy with the next one.
            if (deliveries.value != held) continue
            collections.update { it + 1 }
            collection?.cancel()
            // After the cancel: whatever runs between the check and the cancel gives the reader time to move on.
            logger.warn { "seam.reader.delivery-abandoned self=${wire.selfId.value}: a consumer held one frame for $holdLimit while a resume waited to read the host's answer" }
            deliveries.first { it != held }
        }
    }

    private fun Long.isUnderWay(): Boolean = this % 2 == 1L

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
     * Collect, and again each time [readingHealedStream] says so. The count is read before collecting, so
     * being told while a stream was ending is not missed. On a seam that healed in place that can collect an
     * ended stream once more, which ends at once.
     */
    private suspend fun readStreams() = coroutineScope {
        var collected = 0
        while (true) {
            collected = collections.first { it > collected }
            launch {
                // Set from inside, so it is there before the first delivery is.
                collecting.value = coroutineContext.job
                wire.incoming.collect { deliver(it) }
            }.join()
        }
    }

    private suspend fun deliver(frame: Swatch) {
        deliveries.update { it + 1 }
        try {
            lobby.value?.receive(frame)
            room.value?.receive(frame)
        } finally {
            deliveries.update { it + 1 }
        }
    }
}
