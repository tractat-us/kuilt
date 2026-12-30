package us.tractat.kuilt.core.fabric

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** How long one outage of the path under a link may last, where nobody says otherwise: 30 seconds. See [LinkPace.pathBound]. */
internal val DEFAULT_PATH_BOUND: Duration = 30.seconds

/**
 * How much a sender may have on one link that the far end has not reported, in [pieceWeight].
 *
 * Never less than one full piece. With less, that piece would never fit, nothing would be unreported, and no clock
 * would run: a wait with no end.
 */
@JvmInline
internal value class LinkWindow(val bytes: Int) {
    init {
        require(bytes >= MIN_BYTES) { "a window must hold one full piece, $MIN_BYTES bytes, was $bytes" }
    }

    companion object {
        const val MIN_BYTES: Int = MAX_PIECE_BYTES + PIECE_OVERHEAD_BYTES

        /** Four full pieces. A starting value for traffic made of messages. */
        val DEFAULT: LinkWindow = LinkWindow(4 * MIN_BYTES)
    }
}

/** What the far end did that ends the link. */
internal sealed interface PaceFault {
    /** It reported pieces that it was never sent. */
    data class ReportsTooMany(val reported: Long, val handedOver: Long) : PaceFault

    /** It sent more than the window it was given. */
    data class OverWindow(val uncounted: Long, val window: Int) : PaceFault
}

/** What a [LinkPace]'s clock says. */
internal sealed interface StallClock {
    /** Nothing is waited for. Look again after the next event. */
    data object Still : StallClock

    /** It runs. Look again [after] this long, whatever happens in between. */
    data class Running(val after: Duration) : StallClock

    /** The far end has shown nothing for a whole bound. Cut the link. */
    data object RanOut : StallClock

    /** The path has been out for a whole [LinkPace.pathBound]. Cut the link. */
    data object PathGone : StallClock
}

/**
 * Tells a slow far end from one that has stopped, for one end of one link (#4546).
 *
 * It holds counts, a window and a clock. Each end counts the pieces it has taken, and reports the count. A sender
 * may have at most [farWindow] unreported, and lets the link go when nothing has come back for [stallBound].
 *
 * **It does no IO and reads no clock.** The owner calls it at each event with `now`, a reading of the owner's own
 * time source, from any starting point. A time source that stands still holds the clock. The owner calls [clock]
 * when an event may have started the clock, and then as often as [StallClock.Running] says.
 *
 * **What the clock counts.** It runs while a piece is unreported or any hand-over to the transport is out. It
 * counts in slices, ten to a bound. However late a slice comes, it counts as one, so a device that was suspended
 * does not blame the far end for its own sleep.
 *
 * What starts the clock again: a report that names a higher count, or the same one while a piece is unreported. The far end
 * repeats its last count to say that its app goes on, though it has no room for our next piece yet (#4903). What buys time on
 * the clock: anything that arrives, by its [pieceWeight], 64 KiB for one [stallBound]. A report can wait behind at most one
 * [ownWindow] of the far end's own data, so between two reports no more than that buys time.
 *
 * **When this end reports.** A timer may end after the far end has lost its patience: on a phone whose app computes on every core, nothing goes
 * on after a wait (#4978). So [reportDueIn] asks for a report at once wherever an event shows the need: a quarter window is untold, the
 * room is empty, or a piece is counted 100 ms or more after the last report. Of what is counted, the timer alone
 * tells nothing that the far end has to know. [repeatReport] is asked for by its caller, and that one does go by a timer.
 *
 * **While the path is out** ([path]) that clock stands still, and it goes on from there when the path is back. If it
 * began again, a path that comes and goes would keep a dead link for ever. A clock of its own times each outage, in the
 * same slices and on an idle link too, up to [pathBound].
 *
 * **A link that is being replaced** ([retire]) also has the clock run while the far end is in the middle of a frame and all
 * that has arrived of it is counted: then it is the far end's turn. On any other link nobody waits for the rest.
 *
 * **A link that may be dead** ([doubt]) has less than [stallBound] left, until the far end shows that it is there.
 *
 * Safe to call from several threads. One writer hands things to the transport, one at a time.
 *
 * @param farWindow what the far end said it has room for.
 * @param ownWindow what this end told the far end it has room for.
 * @param pathBound how long one outage of the path may last. 30 s is how long WebRTC goes on sending to a far end that
 *   does not answer (RFC 7675).
 */
internal class LinkPace(
    private val farWindow: LinkWindow,
    private val ownWindow: LinkWindow,
    private val stallBound: Duration,
    val pathBound: Duration = DEFAULT_PATH_BOUND,
) {
    private val slice = stallBound / SLICES

    init {
        require(slice > ZERO) { "stallBound must be positive, was $stallBound" }
    }

    /** What the writer is giving the transport now. */
    private sealed interface HandOver {
        data object Piece : HandOver
        data class Report(val weight: Long) : HandOver
        data object Other : HandOver
    }

    private val lock = reentrantLock()

    // What this end sends.
    private var handOver: HandOver? = null
    private var offered = 0L
    private var reported = 0L
    private val unreported = ArrayDeque<Long>()
    private var unreportedWeight = 0L

    // For [wasGoodFor].
    private var start: Duration? = null
    private var lastGood = ZERO

    // What this end takes.
    private val uncounted = ArrayDeque<Long>()
    private var uncountedWeight = 0L
    private var took = 0L
    /** Counted here, and not in any report that the transport has taken. */
    private var untoldWeight = 0L
    private var owedSince: Duration? = null
    private var countedSinceReport: Duration? = null

    /** The next report goes out at once, and whether or not there is something new to say. */
    private var repeatOwed = false

    /** What has been counted is told at once, and waits for no timer. */
    private var tellAtOnce = false
    private var toldAt: Duration? = null

    // The clock.
    private var seen: Duration? = null
    private var elapsed = ZERO
    private var bought = 0L
    private var spared = false

    /** How long the clock gives from a fresh start. Less than [stallBound] while the link is in [doubt]. */
    private var patience = stallBound

    // The end of a link that is being replaced.
    private var retired = false

    /** How many pieces have to be reported before the link is quiet, once the last has been offered. */
    private var owed: Long? = null
    private var insideTheirFrame = false

    // The path.
    private var pathOut = false
    private var outFor = ZERO
    private var over = false

    /**
     * Start to hand over a piece of data, if the window has room for it. False means wait: a report will make room.
     *
     * [last] says that nothing follows, and that nobody minds whether it arrives ([isQuiet]).
     *
     * Call it straight before the transport's own send, and [handedOver] when that returns. A hand-over that fails
     * ends its link, so there is no way to take one back.
     */
    fun offer(payloadBytes: Int, now: Duration, last: Boolean = false): Boolean = lock.withLock {
        require(payloadBytes in 0..MAX_PIECE_BYTES) { "a piece carries at most $MAX_PIECE_BYTES bytes, was $payloadBytes" }
        val weight = pieceWeight(payloadBytes)
        if (unreportedWeight + weight > farWindow.bytes) return@withLock false
        begin(HandOver.Piece, now)
        offered++
        if (last) owed = offered - 1
        unreported.addLast(weight)
        unreportedWeight += weight
        true
    }

    /** How many pieces have been offered so far. Once a report names that count, the far end has them all. */
    fun offeredSoFar(): Long = lock.withLock { offered }

    /** Start to hand over something that no report covers and that is not a report: a hello, a goodbye. */
    fun offerOther(now: Duration): Unit = lock.withLock { begin(HandOver.Other, now) }

    /** Start to hand over a report. Returns the count to put in it. */
    fun offerReport(now: Duration): Long = lock.withLock {
        begin(HandOver.Report(untoldWeight), now)
        countedSinceReport = null
        repeatOwed = false
        tellAtOnce = false
        toldAt = now
        took
    }

    /** The transport has taken what was offered last. */
    fun handedOver(now: Duration): Unit = lock.withLock {
        passTo(now)
        val done = checkNotNull(handOver) { "nothing was offered" }
        handOver = null
        if (done is HandOver.Report) {
            untoldWeight -= done.weight
            owedSince = countedSinceReport
        }
    }

    /**
     * The far end reported that it has taken [count] pieces in all. A fault ends the link.
     *
     * The same count again makes no room, and leaves [isQuiet] as it is. It shows that the far app goes on. A lower one shows nothing.
     */
    fun reportArrived(count: Long, now: Duration): PaceFault? = lock.withLock {
        passTo(now)
        // The piece in hand counts as sent. The far end can take it, and say so, before the transport's send
        // returns here.
        if (count > offered) return@withLock PaceFault.ReportsTooMany(count, offered)
        if (count < reported || offered == reported) return@withLock null
        repeat((count - reported).toInt()) { unreportedWeight -= unreported.removeFirst() }
        reported = count
        lastGood = now
        patience = stallBound
        restart()
        null
    }

    /** A piece came off the link, into the room this end keeps for it. [more] of its frame is to come. A fault ends the link. */
    fun pieceArrived(payloadBytes: Int, now: Duration, more: Boolean = false): PaceFault? = lock.withLock {
        passTo(now)
        val weight = pieceWeight(payloadBytes)
        if (uncountedWeight + weight > ownWindow.bytes) {
            return@withLock PaceFault.OverWindow(uncountedWeight + weight, ownWindow.bytes)
        }
        uncounted.addLast(weight)
        uncountedWeight += weight
        insideTheirFrame = more
        // While a report is awaited, only that says that the far end reads. With none to come, this is the sign.
        if (!awaitsTheirReport()) patience = stallBound
        if (isCounting()) buyTime(weight)
        null
    }

    /**
     * The oldest piece that arrived has left the room: joined to a frame that has more to come, or, when it ended
     * its frame, in the inbox with that frame.
     */
    fun pieceCounted(now: Duration): Unit = lock.withLock {
        val weight = checkNotNull(uncounted.removeFirstOrNull()) { "no piece is waiting to be counted" }
        uncountedWeight -= weight
        untoldWeight += weight
        took++
        // From here on it is the far end's turn to go on with its frame.
        if (awaitsTheirPiece() && !awaitsTheirReport()) {
            passTo(now)
            restart()
        }
        if (owedSince == null) owedSince = now
        if (countedSinceReport == null) countedSinceReport = now
        val lastTold = toldAt ?: start ?: now
        if (uncounted.isEmpty() || now - lastTold >= REPORT_DELAY) tellAtOnce = true
    }

    /** This end's app goes on, though it has no room yet for what has arrived. The far end is to hear that ([reportArrived]). */
    fun repeatReport(): Unit = lock.withLock { repeatOwed = true }

    /** How long until a report has to go out: zero for now, null when none is owed or one is going out already. */
    fun reportDueIn(now: Duration): Duration? = lock.withLock {
        val since = owedSince
        when {
            handOver is HandOver.Report -> null
            repeatOwed || tellAtOnce -> ZERO
            since == null -> null
            untoldWeight >= ownWindow.bytes / REPORTS_PER_WINDOW -> ZERO
            else -> (since + REPORT_DELAY - now).coerceAtLeast(ZERO)
        }
    }

    /**
     * The far end's stream has ended, or this end has closed. No report can come, so the clock no longer waits for
     * one. It still runs while a hand-over is out.
     */
    fun noMoreReports(now: Duration): Unit = lock.withLock {
        passTo(now)
        over = true
        insideTheirFrame = false
        reported = offered
        unreported.clear()
        unreportedWeight = 0
    }

    /** The link is being replaced. Nothing but what is under way is still to come on it. */
    fun retire(now: Duration): Unit = lock.withLock {
        passTo(now)
        if (!isCounting()) restart()
        retired = true
    }

    /**
     * There is reason to think that this link is dead. The far end has [within] to show that it is not: with a report, or if
     * it owes none, with the next piece of its frame. Then it has the full [stallBound] again.
     */
    fun doubt(within: Duration, now: Duration): Unit = lock.withLock {
        passTo(now)
        patience = minOf(patience, within)
        elapsed = maxOf(elapsed, stallBound - patience)
    }

    /**
     * Whether nothing is under way. The far end has reported all that was offered, but for a last piece, and is not in the
     * middle of a frame. And all that it sent is counted here. Until then it may have more to send and no room for it.
     */
    fun isQuiet(): Boolean = lock.withLock { reported >= (owed ?: offered) && !insideTheirFrame && uncounted.isEmpty() }

    /**
     * How long the far end gave no cause for complaint: from the first event here, as the link opens, to when its silence began. That
     * is the last report that started the clock again, or the last hand-over that began when it owed no report.
     */
    fun wasGoodFor(): Duration = lock.withLock { start?.let { (lastGood - it).coerceAtLeast(ZERO) } ?: ZERO }

    /** The path under the link is [out], or it is back. Saying the same twice changes nothing. */
    fun path(out: Boolean, now: Duration): Unit = lock.withLock {
        passTo(now)
        if (out == pathOut) return@withLock
        pathOut = out
        outFor = ZERO
    }

    /** Move the clock to [now] and read it. */
    fun clock(now: Duration): StallClock = lock.withLock {
        passTo(now)
        when {
            pathOut && !(over && handOver == null) ->
                if (outFor >= pathBound) StallClock.PathGone else StallClock.Running(minOf(slice, pathBound - outFor))
            !isCounting() -> StallClock.Still
            elapsed >= stallBound -> StallClock.RanOut
            else -> StallClock.Running(minOf(slice, stallBound - elapsed))
        }
    }

    private fun isCounting(): Boolean = awaitsTheirReport() || awaitsTheirPiece()

    private fun awaitsTheirReport(): Boolean = handOver != null || offered > reported

    private fun awaitsTheirPiece(): Boolean = retired && insideTheirFrame && uncounted.isEmpty()

    private fun begin(what: HandOver, now: Duration) {
        check(handOver == null) { "$handOver is still being handed over" }
        passTo(now)
        if (!isCounting()) restart()
        if (!awaitsTheirReport()) lastGood = now
        handOver = what
    }

    private fun restart() {
        elapsed = stallBound - patience
        bought = 0
        spared = false
    }

    private fun buyTime(weight: Long) {
        val counts = minOf(weight, ownWindow.bytes - bought)
        bought += counts
        elapsed = (elapsed - stallBound * (counts.toDouble() / LinkWindow.MIN_BYTES)).coerceAtLeast(ZERO)
    }

    /** Count the time since the last event. Two threads may arrive out of order, so it never goes back. */
    private fun passTo(now: Duration) {
        val before = seen
        if (before != null && now <= before) return
        seen = now
        if (before == null) {
            start = now
            return
        }
        val step = now - before
        if (pathOut) {
            outFor += minOf(step, slice)
            return
        }
        if (!isCounting()) return
        elapsed += minOf(step, slice)
        // After a suspension the reports that came meanwhile are still unread. If that slice would be the last,
        // leave one more to read them in. Once only, so that a device that is always late has a limit too.
        if (step >= slice * LATE_SLICES && elapsed >= stallBound && !spared) {
            elapsed = stallBound - slice
            spared = true
        }
    }

    private companion object {
        const val SLICES = 10
        const val LATE_SLICES = 2
        const val REPORTS_PER_WINDOW = 4
        val REPORT_DELAY = 100.milliseconds
    }
}
