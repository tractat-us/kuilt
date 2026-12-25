package us.tractat.kuilt.presence

import us.tractat.kuilt.identity.DidKey
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The rows of a board and the timer on each. Plain: it launches nothing, and its owner guards it.
 *
 * **[hear] starts a timer every time, so its caller gives it each author's counter once, in rising
 * order.** That is what the relay does, and why no counter is kept here: this holds live rows only.
 *
 * Time since a row was heard is the larger of what [timeSource] and [wallClock] say has passed. The
 * first stops while some devices sleep, and the second can be set back.
 */
internal class PresenceBoard(
    private val maxLease: Duration,
    private val wallClock: Clock,
    private val timeSource: TimeSource,
) {
    private class Row(
        val device: PresentDevice,
        val lease: Duration,
        val heard: TimeMark,
        val heardAt: Instant,
    )

    private val rows = mutableMapOf<DidKey, Row>()

    /** Who is present, as of the last [dropLapsed]. */
    fun present(): Map<DidKey, PresentDevice> = rows.mapValues { (_, row) -> row.device }

    /** Shows [device] for [lease] from now, or takes it off the board when [lease] is zero. */
    fun hear(
        device: PresentDevice,
        lease: Duration,
    ) {
        if (lease == Duration.ZERO) {
            rows -= device.author
        } else {
            rows[device.author] = Row(device, minOf(lease, maxLease), timeSource.markNow(), wallClock.now())
        }
    }

    /** Drops every row whose time is up, and answers how long until the next one is, or `null` if none is left. */
    fun dropLapsed(): Duration? {
        val now = wallClock.now()
        val left = rows.mapValues { (_, row) -> row.lease - maxOf(row.heard.elapsedNow(), now - row.heardAt) }
        left.forEach { (author, remaining) -> if (remaining <= Duration.ZERO) rows -= author }
        return left.values.filter { it > Duration.ZERO }.minOrNull()
    }
}
