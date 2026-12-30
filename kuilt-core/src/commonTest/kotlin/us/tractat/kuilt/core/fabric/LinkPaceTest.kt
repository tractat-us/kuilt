package us.tractat.kuilt.core.fabric

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val FULL = MAX_PIECE_BYTES

/** One end's counts, window and clock, with time given by hand. */
class LinkPaceTest {
    private val pace = LinkPace(LinkWindow.DEFAULT, LinkWindow.DEFAULT, stallBound = 10.seconds)
    private var now = 5.hours

    @Test
    fun aWindowIsFourFullPiecesAndNeverLessThanOne() {
        assertAll(
            { assertEquals(262_144, LinkWindow.DEFAULT.bytes) },
            { assertEquals(65_536, LinkWindow(65_536).bytes) },
            { assertFailsWith<IllegalArgumentException> { LinkWindow(65_535) } },
        )
    }

    @Test
    fun aFullWindowTakesNothingUntilAReportMakesRoom() {
        val first = List(5) { send(FULL) }
        val fault = pace.reportArrived(1, now)
        val then = List(2) { send(FULL) }
        assertAll(
            { assertEquals(listOf(true, true, true, true, false), first) },
            { assertNull(fault) },
            { assertEquals(listOf(true, false), then) },
        )
    }

    /** 65 bytes each: 4,032 of them are 262,080, and one more would pass the window. */
    @Test
    fun aTinyFrameCountsForSixtyFourBytesMore() {
        assertEquals(4_032, generateSequence { send(1) }.takeWhile { it }.count())
    }

    @Test
    fun aPieceSentJustNowHasItsFullBoundHoweverLongTheLinkWasIdle() {
        val idle = pace.clock(now)
        now += 1.hours + 370.milliseconds
        send(1)
        assertAll({ assertEquals(StallClock.Still, idle) }, { assertEquals(10.seconds, timeToRunOut()) })
    }

    @Test
    fun aHigherCountStartsTheClockAgainAndALowerOneDoesNot() {
        repeat(3) { send(1) }
        pass(6.seconds)
        pace.reportArrived(1, now)
        pass(6.seconds)
        pace.reportArrived(0, now)
        assertEquals(4.seconds, timeToRunOut())
    }

    /** The far app goes on, and has no room yet for the piece that is unreported. */
    @Test
    fun theSameCountAgainStartsTheClockAgain() {
        repeat(2) { send(1) }
        pace.reportArrived(1, now)
        repeat(5) {
            pass(9.seconds)
            assertNull(pace.reportArrived(1, now))
        }
        assertAll({ assertEquals(10.seconds, timeToRunOut()) }, { assertEquals(45.seconds, pace.wasGoodFor()) })
    }

    @Test
    fun aCountOfZeroIsASignToo() {
        send(1)
        pass(9.seconds)
        pace.reportArrived(0, now)
        assertEquals(10.seconds, timeToRunOut())
    }

    @Test
    fun theSameCountMakesNoRoomAndLeavesALinkAsBusyAsItWas() {
        repeat(5) { send(FULL) }
        pace.reportArrived(1, now)
        send(FULL)
        pace.reportArrived(1, now)
        assertAll({ assertFalse(send(1)) }, { assertFalse(pace.isQuiet()) })
    }

    /** The far end owes no report, so its app says nothing about what this end waits for. */
    @Test
    fun theSameCountChangesNothingWhileNothingIsUnreported() {
        val idle = pace.reportArrived(0, now) to pace.clock(now)
        pace.offerOther(now)
        pass(6.seconds)
        pace.reportArrived(0, now)
        val handOver = timeToRunOut()
        assertAll({ assertEquals(null to StallClock.Still, idle) }, { assertEquals(4.seconds, handOver) })
    }

    @Test
    fun theSameCountDoesNotMakeAnOutageShorterOrLonger() {
        send(1)
        pace.path(out = true, now)
        pass(29.seconds)
        pace.reportArrived(0, now)
        val before = pace.clock(now)
        pass(1.seconds)
        assertAll({ assertEquals(StallClock.Running(1.seconds), before) }, { assertEquals(StallClock.PathGone, pace.clock(now)) })
    }

    @Test
    fun theSameCountEndsADoubt() {
        send(1)
        pace.doubt(2.seconds, now)
        pass(1.seconds)
        pace.reportArrived(0, now)
        assertEquals(10.seconds, timeToRunOut())
    }

    @Test
    fun theClockStopsWhenEverythingIsReported() {
        send(1)
        pass(9.seconds)
        pace.reportArrived(1, now)
        assertEquals(StallClock.Still, pace.clock(now))
    }

    /** 6 s of a working path are kept through two outages, each shorter than its own limit. */
    @Test
    fun theClockStandsStillWhileThePathIsOutAndThenGoesOn() {
        send(1)
        repeat(2) {
            pass(3.seconds)
            pace.path(out = true, now)
            pass(29.seconds)
            pace.path(out = false, now)
        }
        assertEquals(4.seconds, timeToRunOut())
    }

    /** With nothing on its way, too. To say again that it is out does not begin the time again. */
    @Test
    fun aPathThatStaysOutEndsTheLink() {
        pace.path(out = true, now)
        pass(20.seconds)
        pace.path(out = true, now)
        pass(9.seconds)
        val before = pace.clock(now)
        pass(1.seconds)
        assertAll({ assertEquals(StallClock.Running(1.seconds), before) }, { assertEquals(StallClock.PathGone, pace.clock(now)) })
    }

    /** Nobody waits for a link that is over, unless the transport still has something in hand. */
    @Test
    fun aLinkThatIsOverDoesNotTimeItsPath() {
        pace.path(out = true, now)
        pace.offerOther(now)
        pace.noMoreReports(now)
        val held = pace.clock(now)
        pace.handedOver(now)
        assertAll({ assertEquals(StallClock.Running(1.seconds), held) }, { assertEquals(StallClock.Still, pace.clock(now)) })
    }

    /** The far end can take a piece and say so before the transport's send returns here. That is no lie. */
    @Test
    fun aReportMayNameThePieceStillBeingHandedOver() {
        assertTrue(pace.offer(1, now))
        val early = pace.reportArrived(1, now)
        // But a report is no proof that the transport took it, so the clock goes on.
        val out = timeToRunOut()
        assertAll({ assertNull(early) }, { assertEquals(10.seconds, out) })
    }

    @Test
    fun aReportOfMoreThanWasSentEndsTheLink() {
        send(1)
        assertEquals(PaceFault.ReportsTooMany(2, 1), pace.reportArrived(2, now))
    }

    @Test
    fun aFarEndThatSendsPastTheWindowEndsTheLink() {
        val within = List(4) { pace.pieceArrived(FULL, now) }
        assertAll(
            { assertEquals(List(4) { null }, within) },
            { assertEquals(PaceFault.OverWindow(262_209, 262_144), pace.pieceArrived(1, now)) },
        )
    }

    /** A timer may end too late to matter (#4978), so what the far end waits for hangs on none. */
    @Test
    fun aReportIsOwedAtOnceWhenTheRoomIsEmpty() {
        val idle = pace.reportDueIn(now)
        arrive(3)
        repeat(2) { pace.pieceCounted(now) }
        val withOneLeft = pace.reportDueIn(now)
        pace.pieceCounted(now)
        val empty = pace.reportDueIn(now)
        val count = report()
        assertAll(
            { assertNull(idle) },
            { assertEquals(100.milliseconds, withOneLeft) },
            { assertEquals(ZERO, empty) },
            { assertEquals(3, count) },
            { assertNull(pace.reportDueIn(now)) },
        )
    }

    /** The app is slow and never catches up, so the room is never empty. */
    @Test
    fun aReportIsOwedAtOnceWhenTheLastIsAHundredMillisecondsOld() {
        arrive(6)
        val due = listOf(99, 1, 99, 1, 100).map { later ->
            now += later.milliseconds
            pace.pieceCounted(now)
            pace.reportDueIn(now).also { if (it == ZERO) report() }
        }
        assertEquals(listOf<Duration?>(100.milliseconds, ZERO, 100.milliseconds, ZERO, ZERO), due)
    }

    @Test
    fun aReportIsOwedAHundredMillisecondsAfterTheFirstPiece() {
        val idle = pace.reportDueIn(now)
        arrive(3)
        pace.pieceCounted(now)
        now += 60.milliseconds
        pace.pieceCounted(now)
        val later = pace.reportDueIn(now)
        now += 40.milliseconds
        val due = pace.reportDueIn(now)
        val count = report()
        assertAll(
            { assertNull(idle) },
            { assertEquals(40.milliseconds, later) },
            { assertEquals(ZERO, due) },
            { assertEquals(2, count) },
            { assertNull(pace.reportDueIn(now)) },
        )
    }

    /** This end's app goes on, and the piece that came is still not counted. */
    @Test
    fun aReportIsRepeatedAtOnceAndOnce() {
        assertNull(pace.pieceArrived(1, now))
        val before = pace.reportDueIn(now)
        pace.repeatReport()
        val due = pace.reportDueIn(now)
        val count = pace.offerReport(now)
        pace.repeatReport()
        val whileOneGoesOut = pace.reportDueIn(now)
        pace.handedOver(now)
        val again = pace.reportDueIn(now) to report()
        assertAll(
            { assertNull(before) },
            { assertEquals(ZERO to 0L, due to count) },
            { assertNull(whileOneGoesOut) },
            { assertEquals<Pair<Duration?, Long>>(ZERO to 0L, again) },
            { assertNull(pace.reportDueIn(now)) },
        )
    }

    @Test
    fun aReportIsOwedAtOnceForAQuarterWindow() {
        listOf(FULL - 65, 1, 1).forEach { assertNull(pace.pieceArrived(it, now), "rig: the piece was within the window") }
        pace.pieceCounted(now)
        val under = pace.reportDueIn(now)
        pace.pieceCounted(now)
        assertAll({ assertEquals(100.milliseconds, under) }, { assertEquals(ZERO, pace.reportDueIn(now)) })
    }

    @Test
    fun aPieceCountedWhileAReportGoesOutIsOwedAReportOfItsOwn() {
        take(FULL)
        arrive(1)
        val first = pace.offerReport(now)
        now += 30.milliseconds
        take(1)
        val meanwhile = pace.reportDueIn(now)
        now += 30.milliseconds
        pace.handedOver(now)
        assertAll(
            { assertEquals(1, first) },
            { assertNull(meanwhile) },
            { assertEquals(70.milliseconds, pace.reportDueIn(now)) },
        )
    }

    @Test
    fun whatArrivesBuysTimeByItsWeight() {
        send(1)
        pass(8.seconds)
        pace.pieceArrived(32_768 - 64, now)
        assertEquals(7.seconds, timeToRunOut())
    }

    @Test
    fun timeIsNeverBoughtAhead() {
        send(1)
        pass(1.seconds)
        pace.pieceArrived(FULL, now)
        assertEquals(10.seconds, timeToRunOut())
    }

    @Test
    fun noMoreThanAWindowBuysTimeBetweenTwoReports() {
        repeat(2) { send(1) }
        repeat(4) { pass(5.seconds); take(FULL) }
        pass(5.seconds)
        take(FULL)
        val spent = timeToRunOut()
        assertEquals(5.seconds, spent)
    }

    @Test
    fun aReportMakesTheWholeWindowBuyTimeAgain() {
        repeat(2) { send(1) }
        repeat(4) { pass(5.seconds); take(FULL) }
        pace.reportArrived(1, now)
        pass(5.seconds)
        take(FULL)
        assertEquals(10.seconds, timeToRunOut())
    }

    @Test
    fun aSuspensionCountsAsOneSlice() {
        send(1)
        pass(3.seconds)
        now += 8.hours
        assertEquals(6.seconds, timeToRunOut())
    }

    /** The reports that came meanwhile are unread when the clock is first asked. */
    @Test
    fun aDeviceThatWakesWithItsClockNearlyOutHasASliceToReadIn() {
        send(1)
        pass(9.seconds + 500.milliseconds)
        now += 8.hours
        assertEquals(1.seconds, timeToRunOut())
    }

    @Test
    fun aDeviceThatIsAlwaysLateStillLetsAStoppedPeerGo() {
        send(1)
        var asked = 0
        while (pace.clock(now) != StallClock.RanOut && asked < 100) {
            now += 3.seconds
            asked++
        }
        assertEquals(11, asked)
    }

    // ── a link that is being replaced ──

    /** On any other link nobody waits for the rest of a frame. */
    @Test
    fun theRestOfAFrameIsWaitedForOnlyOnALinkThatIsBeingReplaced() {
        pace.pieceArrived(FULL, now, more = true)
        pace.pieceCounted(now)
        val before = pace.clock(now)
        now += 1.hours
        pace.retire(now)
        val quiet = pace.isQuiet()
        val left = timeToRunOut()
        assertAll({ assertEquals(StallClock.Still, before) }, { assertEquals(false, quiet) }, { assertEquals(10.seconds, left) })
    }

    /** What has arrived and is not counted may be all that the far end has room for. */
    @Test
    fun theFarEndHasItsFullBoundFromWhenAllThatArrivedIsCounted() {
        pace.retire(now)
        pace.pieceArrived(FULL, now, more = true)
        pass(9.seconds)
        val uncounted = pace.clock(now)
        pace.pieceCounted(now)
        assertAll({ assertEquals(StallClock.Still, uncounted) }, { assertEquals(10.seconds, timeToRunOut()) })
    }

    @Test
    fun aLinkIsQuietOnceAllButALastPieceIsReported() {
        send(1)
        pace.offer(1, now, last = true)
        pace.retire(now)
        val before = pace.isQuiet()
        pace.reportArrived(1, now)
        assertAll({ assertEquals(false, before) }, { assertTrue(pace.isQuiet()) })
    }

    /** The far end's goodbye may be behind it, with no room to come in. */
    @Test
    fun aLinkIsNotQuietWhileWhatArrivedIsNotCounted() {
        assertNull(pace.pieceArrived(1, now), "rig: the piece was within the window")
        val before = pace.isQuiet()
        pace.pieceCounted(now)
        assertAll({ assertEquals(false, before) }, { assertTrue(pace.isQuiet()) })
    }

    @Test
    fun aLinkInDoubtHasLittleTimeLeftUntilAReport() {
        send(1)
        send(1)
        pace.doubt(2.seconds, now)
        pass(1.seconds)
        pace.doubt(2.seconds, now)
        val stillInDoubt = pace.clock(now)
        pace.reportArrived(1, now)
        assertAll({ assertEquals(StallClock.Running(1.seconds), stillInDoubt) }, { assertEquals(10.seconds, timeToRunOut()) })
    }

    /** The far end owes no report. It is in the middle of a frame. */
    @Test
    fun aLinkInDoubtIsAsGoodAsAnyOtherOnceTheNextPieceComes() {
        pace.pieceArrived(FULL, now, more = true)
        pace.retire(now)
        pace.doubt(2.seconds, now)
        pace.pieceCounted(now)
        pass(1.seconds)
        pace.pieceArrived(FULL, now, more = true)
        pace.pieceCounted(now)
        assertEquals(10.seconds, timeToRunOut())
    }

    /** What had arrived before says nothing of now. */
    @Test
    fun aLinkInDoubtHasLittleTimeForTheRestOfAFrame() {
        pace.pieceArrived(FULL, now, more = true)
        pace.retire(now)
        pace.doubt(2.seconds, now)
        pace.pieceCounted(now)
        assertEquals(2.seconds, timeToRunOut())
    }

    @Test
    fun oneHandOverAtATime() {
        assertTrue(pace.offer(1, now))
        assertAll(
            { assertFailsWith<IllegalStateException> { pace.offer(1, now) } },
            { assertFailsWith<IllegalStateException> { pace.offerOther(now) } },
        )
    }

    private fun send(bytes: Int): Boolean = pace.offer(bytes, now).also { if (it) pace.handedOver(now) }

    private fun take(bytes: Int) {
        assertNull(pace.pieceArrived(bytes, now), "rig: the piece was within the window")
        pace.pieceCounted(now)
    }

    /** They wait for the app. */
    private fun arrive(pieces: Int): Unit = repeat(pieces) { assertNull(pace.pieceArrived(1, now), "rig: the piece was within the window") }

    private fun report(): Long = pace.offerReport(now).also { pace.handedOver(now) }

    /** Let time go by as a ticker sees it: it looks whenever the clock says. */
    private fun pass(time: Duration) {
        val end = now + time
        while (now < end) {
            val clock = pace.clock(now)
            assertFalse(clock == StallClock.RanOut || clock == StallClock.PathGone, "rig: it ended early: $clock")
            now = if (clock is StallClock.Running) minOf(end, now + clock.after) else end
        }
        pace.clock(now)
    }

    private fun timeToRunOut(): Duration {
        val start = now
        while (true) {
            when (val clock = pace.clock(now)) {
                StallClock.RanOut -> return now - start
                StallClock.Still -> error("the clock does not run")
                StallClock.PathGone -> error("rig: the path is out")
                is StallClock.Running -> now += clock.after
            }
        }
    }
}
