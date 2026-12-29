package us.tractat.kuilt.liveness

import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

// Bytes show that the peer's device is sending. They do not show that its app still runs: what the app queued before it hung goes on
// arriving, and so does what other channels of the same link send. So bytes alone count only within the three limits below, each since the
// last whole frame ([areASign]).

/**
 * How many bytes may count with no whole frame among them: 32 MiB.
 *
 * A healthy peer answers a ping at once, but the answer waits behind all that came first: with the default settings one frame of 16 MiB on
 * its way and 4 MiB in the queue, and whatever the network itself holds.
 *
 * **It can be too little with the default settings too.** A send that waits for room is ahead of the answer as well. So when other
 * channels have three frames of 16 MiB to send at once, a healthy peer is taken for gone, as it was with one before #3620.
 */
internal const val MOST_BYTES_WITHOUT_A_FRAME: Long = 32L * 1024 * 1024

/**
 * For how long bytes may count with no whole frame among them: 10 minutes. It is for another channel that is busy all the time. 10 KB/s
 * take an hour for 32 MiB. A frame of 16 MiB at 40 KiB/s takes 6.8 minutes. At less than 27 KiB/s it does not get through in time.
 */
internal val LONGEST_WITHOUT_A_FRAME: Duration = 10.minutes

/**
 * How fast bytes must come, on average, once [NO_RATE_BEFORE] has passed: 3 KiB/s. It is about half of the slowest link that is kept, of
 * 6.5 KB/s while one end sends. While both do, a link needs 13 KB/s. A large frame fills its link, so it comes faster than that. The
 * heartbeats of another room come to a few bytes a second.
 */
internal const val LEAST_BYTES_PER_SECOND: Long = 3L * 1024

/**
 * For how long any growth counts before [LEAST_BYTES_PER_SECOND] is asked: 2 minutes. A frame on its way can stand still for a while, since
 * a link lets its far end go only after 10 s in which it takes nothing, and after 30 s if this device's own network is out. The average
 * starts from the end of this time, so that a few such pauses cost a healthy peer nothing.
 */
internal val NO_RATE_BEFORE: Duration = 120.seconds

/** Whether [bytes] that came in [time] with no whole frame among them can be a frame that is still on its way. */
internal fun areASign(bytes: Long, time: Duration, most: Long = MOST_BYTES_WITHOUT_A_FRAME): Boolean =
    bytes <= most && time <= LONGEST_WITHOUT_A_FRAME && bytes >= (time - NO_RATE_BEFORE).inWholeSeconds * LEAST_BYTES_PER_SECOND

/**
 * For how long in all this end's own full queue may excuse a silent peer: one hour.
 *
 * It is a backstop for one ping that waits that long, since a ping that has gone out ends the excuse ([Silence]). The excuse holds only
 * while some link counts what arrives, and such a link lets its far end go by itself after 10 s in which it takes nothing.
 *
 * An hour is what the default queue, a frame of 16 MiB and 4 MiB behind it, needs on the slowest link that is kept, of 6.5 KB/s while one end sends.
 */
internal val LONGEST_EXCUSE: Duration = 1.hours

/**
 * Whether a peer has shown itself by the bytes that come from it, while it cannot by a whole frame. It is looked at once an
 * interval, by one coroutine.
 *
 * @param most how much may count before a whole frame has to come.
 */
internal class ArrivingBytes(private val most: Long = MOST_BYTES_WITHOUT_A_FRAME) {
    private var arrived = 0L
    private var frames = 0L
    private var sinceFrame = 0L
    private var frameAt = Long.MIN_VALUE

    /**
     * Whether more has come since the last look, within the limits of [areASign].
     *
     * @param nowArrived the seam's count, or `null` if it has none. A lower one than last time has started again from zero.
     * @param nowFrames how many whole frames have come.
     * @param now the time of this look, in milliseconds.
     */
    fun grew(nowArrived: Long?, nowFrames: Long, now: Long): Boolean {
        val whole = nowFrames != frames || frameAt == Long.MIN_VALUE
        frames = nowFrames
        if (whole) {
            frameAt = now
            sinceFrame = 0
        }
        if (nowArrived == null) return false
        val more = moreThan(arrived, nowArrived)
        arrived = nowArrived
        if (!whole) sinceFrame += more
        return more > 0 && areASign(sinceFrame, (now - frameAt).milliseconds, most)
    }
}

/** How much a seam's count has grown from [before] to [now]. One that is lower than before has started again from zero. */
internal fun moreThan(before: Long, now: Long): Long = if (now < before) now else now - before

/**
 * How long a peer has been silent, without the time in which a ping of ours was still waiting on this device. A peer cannot answer
 * what has not been sent. In milliseconds, on the detector's clock. Used by one coroutine.
 *
 * **Only one wait is excused between two signs of life.** Once a ping that waited has gone out, the peer has something to answer. While
 * this end sends all the time, the next ping waits behind the next frame. If that were an excuse as well, a peer that has died would be
 * kept for the whole [longestExcuse].
 */
internal class Silence(private val longestExcuse: Duration = LONGEST_EXCUSE) {
    private var heardAt = Long.MIN_VALUE
    private var lookedAt = Long.MIN_VALUE
    private var excused = 0L
    private var waited = false

    /** A ping that waited has gone out since the last sign of life. */
    private var asked = false

    /**
     * Once a ping has stopped waiting, the silence starts again from there: the ping has only just gone, and its answer is still to come.
     *
     * @param heardAtNow when the peer last gave a sign of life. Each new one starts the excuse again.
     * @param pingWaits whether a ping has been waiting since the last look.
     * @param canTell whether the seam can still tell what arrives. If not, the ping may have stopped waiting because its link is gone.
     */
    fun at(now: Long, heardAtNow: Long, pingWaits: Boolean, canTell: Boolean): Long {
        val heard = heardAtNow != heardAt
        if (heard) {
            excused = 0
            asked = false
        }
        heardAt = heardAtNow
        val sinceLook = (now - maxOf(lookedAt, heardAt)).coerceAtLeast(0)
        val hasJustGone = !asked && !pingWaits && waited && canTell
        val more = when {
            asked -> 0
            pingWaits -> sinceLook
            hasJustGone -> now - heardAt - excused
            else -> 0
        }
        if (hasJustGone && !heard) asked = true
        excused = (excused + more).coerceAtMost(longestExcuse.inWholeMilliseconds)
        waited = pingWaits
        lookedAt = now
        return now - heardAt - excused
    }
}
