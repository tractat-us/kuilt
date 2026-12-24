package us.tractat.kuilt.session

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.PumpFailure
import us.tractat.kuilt.core.PumpVerdict
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.pumpIn
import kotlin.time.Duration

private val logger = KotlinLogging.logger("us.tractat.kuilt.session.SeamReader")

/** Where a [SeamReader] delivers: the lobby, or the room. Called by one coroutine at a time. */
internal fun interface FrameTarget {
    suspend fun receive(frame: Swatch)
}

/**
 * What a [SeamReader]'s lobby or room is told when the reader has stopped for good on an error, so nothing more
 * will be delivered to it. Called at most once per target, from the reader's own frame: it must not suspend
 * or block, so a target that has work to do launches it.
 */
internal fun interface ReaderFailed {
    fun failed(cause: Throwable)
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
 *
 * **An error ends the reader, and says so (#4340).** It reads through [pumpIn], so a throw out of a
 * delivery, or out of [Seam.incoming] itself, cannot end the process or leave the seam unread in silence.
 * A failed delivery stops the reader rather than going on: the lobby and the room build each frame on the
 * last, and the one that threw may have been half taken. Each target is told through its [ReaderFailed],
 * and one that registers after the failure is told as it does, and nothing is read again, even for a resume.
 */
internal class SeamReader(private val wire: Seam, private val scope: CoroutineScope) {
    val seam: SendOnlySeam = SendOnlySeam(wire)

    private val lobby = MutableStateFlow<Reading?>(null)
    private val room = MutableStateFlow<Reading?>(null)

    /** Why this reader stopped, once it has failed. Set once. */
    private val failure = MutableStateFlow<Throwable?>(null)
    private val job = MutableStateFlow<Job?>(null)
    private val stopped = MutableStateFlow(false)

    /** How many times this reader has been told to collect [Seam.incoming]. */
    private val collections = MutableStateFlow(1)
    private val collecting = MutableStateFlow<Job?>(null)

    /** Moves on as each delivery starts and as it ends, so it is odd while one is under way. */
    private val deliveries = MutableStateFlow(0L)

    /** A target, and what it is told if the reader fails. */
    private class Reading(val target: FrameTarget, private val onFailure: ReaderFailed) {
        private val told = MutableStateFlow(false)

        /** At most once: the reader's failure and a target arriving after it can both get here. */
        fun tell(cause: Throwable) {
            if (told.compareAndSet(expect = false, update = true)) onFailure.failed(cause)
        }
    }

    /** Start reading, for [lobby]. Called once, before [openRoom]. */
    fun readFor(onFailure: ReaderFailed, lobby: FrameTarget) {
        val reading = Reading(lobby, onFailure)
        this.lobby.value = reading
        // Set before reading starts, so a failure finds it.
        startReading()
    }

    /** The lobby needs no more frames. */
    fun dismissLobby() {
        lobby.value = null
    }

    /**
     * Give [room] every frame read from now on, and tell it through [onFailure] if the reader fails, at once
     * if it already has. Does nothing once [stop]ped.
     */
    fun openRoom(onFailure: ReaderFailed, room: FrameTarget) {
        if (stopped.value) return
        val reading = Reading(room, onFailure)
        check(this.room.compareAndSet(null, reading)) { "a seam is read for one room" }
        if (job.value == null) startReading()
        // [fail] sets the failure and then looks for the room; this sets the room and then looks at the failure.
        failure.value?.let(reading::tell)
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
     * Collect, and again each time [readingHealedStream] says so, until a collection fails. The count is read
     * before collecting, so being told while a stream was ending is not missed. On a seam that healed in place
     * that can collect an ended stream once more, which ends at once.
     *
     * A collection that [abandonHeldDeliveries] cancels is our own cancellation, which [pumpIn] passes on
     * rather than reporting, so it ends that one collection and nothing more.
     */
    private suspend fun readStreams() = coroutineScope {
        var collected = 0
        while (failure.value == null) {
            collected = collections.first { it > collected }
            wire.incoming
                // Set from inside, so it is there before the first delivery is.
                .onStart { collecting.value = currentCoroutineContext().job }
                .pumpIn(
                    scope = this,
                    onFailure = { half, cause ->
                        fail(half, cause)
                        PumpVerdict.STOP
                    },
                    name = "seam-reader[${wire.selfId.value}]#$collected",
                ) { deliver(it) }
                .join()
        }
    }

    /** Stop for good on [cause], and tell the lobby and the room. Never throws: it runs in [pumpIn]'s guard. */
    private fun fail(half: PumpFailure, cause: Throwable) {
        if (!failure.compareAndSet(null, cause)) return
        val what = when (half) {
            PumpFailure.ITEM -> "a delivery threw"
            PumpFailure.UPSTREAM -> "the seam's incoming stream failed"
        }
        logger.error(cause) { "seam.reader.failed self=${wire.selfId.value}: $what, so this seam is read no more" }
        lobby.value?.tell(cause)
        room.value?.tell(cause)
    }

    private suspend fun deliver(frame: Swatch) {
        deliveries.update { it + 1 }
        try {
            lobby.value?.target?.receive(frame)
            room.value?.target?.receive(frame)
        } finally {
            deliveries.update { it + 1 }
        }
    }
}
