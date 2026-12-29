package us.tractat.kuilt.liveness

import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/**
 * How many bytes may come from a peer, with no whole frame among them, and still count as signs of life: 32 MiB.
 *
 * **Why there is a limit.** Bytes show that the peer's device is sending. They do not show that its app still runs, since what the app
 * queued before it hung goes on arriving. Another channel of the same link can go on for ever.
 *
 * **Why this much.** A healthy peer answers a ping at once, but the answer waits behind what the peer has queued. By default that is one
 * frame of 16 MiB on its way and 4 MiB behind it. The rest is room for what the network itself holds. A shared link that is
 * set up to queue more can run out of it, and is then judged by whole frames alone, as before #3620.
 *
 * **How long it can take.** 2.7 minutes at 200 KiB/s, and 85 minutes on the slowest link that is kept, of 6.5 KB/s.
 */
internal const val MOST_BYTES_WITHOUT_A_FRAME: Long = 32L * 1024 * 1024

/**
 * For how long in all this end's own full queue may excuse a silent peer: one hour.
 *
 * It is a backstop, and does not bound how long a peer that has gone is kept. The excuse holds only while some link counts what arrives, and
 * such a link lets its far end go by itself after 10 s in which it takes nothing. This is for a peer that goes on taking and says nothing.
 *
 * An hour is what the default queue, a frame of 16 MiB and 4 MiB behind it, needs on the slowest link that is kept, of 6.5 KB/s.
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

    /**
     * Whether more has come since the last look.
     *
     * @param nowArrived the seam's count, or `null` if it has none. A lower one than last time has started again from zero.
     * @param nowFrames how many whole frames have come.
     */
    fun grew(nowArrived: Long?, nowFrames: Long): Boolean {
        if (nowArrived == null) return false
        val more = if (nowArrived < arrived) nowArrived else nowArrived - arrived
        arrived = nowArrived
        sinceFrame = if (nowFrames == frames) sinceFrame + more else 0
        frames = nowFrames
        return more > 0 && sinceFrame <= most
    }
}

/**
 * How long a peer has been silent, without the time in which a ping of ours was still waiting on this device. A peer cannot answer
 * what has not been sent. In milliseconds, on the detector's clock. Used by one coroutine.
 */
internal class Silence(private val longestExcuse: Duration = LONGEST_EXCUSE) {
    private var heardAt = Long.MIN_VALUE
    private var lookedAt = Long.MIN_VALUE
    private var excused = 0L

    /**
     * @param heardAtNow when the peer last gave a sign of life. Each new one starts the excuse again.
     * @param pingWaits whether a ping has been waiting since the last look.
     */
    fun at(now: Long, heardAtNow: Long, pingWaits: Boolean): Long {
        if (heardAtNow != heardAt) excused = 0
        heardAt = heardAtNow
        if (pingWaits) excused = (excused + (now - maxOf(lookedAt, heardAt)).coerceAtLeast(0)).coerceAtMost(longestExcuse.inWholeMilliseconds)
        lookedAt = now
        return now - heardAt - excused
    }
}
