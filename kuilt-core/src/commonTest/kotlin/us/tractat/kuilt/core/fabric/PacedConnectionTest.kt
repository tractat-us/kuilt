@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.HoldableConnection
import us.tractat.kuilt.test.fabric.SteppedConnection
import us.tractat.kuilt.test.fabric.steppedConnectionPair
import us.tractat.kuilt.test.fabric.testLinkTraits
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val KIB = 1024
private const val ROOM = 64 * KIB
private val BOUND = 10.seconds

/** The page's row names are kept where a test is one of the model's rows. */
class PacedConnectionTest {

    // ── the rules ──────────────────────────────────────────────────────────

    /** Closed before any of its coroutines has run. */
    @Test
    fun aLinkClosedAtOnceEndsWhoeverReadsIt(): TestResult = link { near, _ ->
        near.link.close()
        near.read()
        runCurrent()
        assertTrue(near.readEnded?.isSuccess == true)
    }

    /** Each of these ends the link by name. */
    @Test
    fun aFarEndThatBreaksTheRulesCostsItsLink(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val full = PacedFrame.piece(ByteArray(MAX_PIECE_BYTES), 0, MAX_PIECE_BYTES)
        val bad = mapOf(
            "an unknown tag" to listOf(byteArrayOf(0x15)),
            "an empty frame" to listOf(ByteArray(0)),
            "a second Open" to listOf(byteArrayOf(0x11, 0, 4, 0, 0, 1, 0, 0, 0)),
            "a report of more than was sent" to listOf(PacedFrame.report(1)),
            "a report below zero" to listOf(PacedFrame.report(-1)),
            "a short report" to listOf(PacedFrame.report(0).copyOf(8)),
            "an empty piece with more to come" to listOf(byteArrayOf(0x14)),
            "a piece too large" to listOf(ByteArray(MAX_PIECE_BYTES + 2).also { it[0] = 0x12 }),
            "more than the window" to List(5) { full },
        )
        val outcomes = bad.mapValues { (_, frames) ->
            val (nearRaw, farRaw) = steppedConnectionPair(roomBytes = 1024 * KIB)
            val far = Far(farRaw).also { it.collectIn(this) }
            val near = Near(this, nearRaw)
            // The app takes one frame and no more, until the link is lost. The joiner has to run for two of these cases.
            val readsOn = CompletableDeferred<Unit>()
            near.read { readsOn.await() }
            frames.forEach { farRaw.send(it) }
            runCurrent()
            val told = near.losses.singleOrNull()
            readsOn.complete(Unit)
            runCurrent()
            Triple(told, (near.readEnded?.exceptionOrNull() as? PacedLinkException)?.loss, far.ended)
        }
        assertAll(
            *outcomes.map { (name, outcome) ->
                val (told, read, ended) = outcome
                { assertTrue(told is LinkLoss.BrokenRules && read == told && ended, "$name: $outcome") }
            }.toTypedArray(),
        )
    }

    @Test
    fun aReportCarriesAllEightBytes() {
        val counts = listOf(0L, 1L, 0xffff_ffffL, 0x1_0000_0000L, Long.MAX_VALUE)
        assertEquals(counts.map { PacedFrame.Report(it) }, counts.map { PacedFrame.decode(PacedFrame.report(it)) })
    }

    // ── frames ─────────────────────────────────────────────────────────────

    @Test
    fun framesArriveOnceWholeAndInOrderBothWays(): TestResult = pair { a, b ->
        val sizes = listOf(0, 1, MAX_PIECE_BYTES, MAX_PIECE_BYTES + 1, 0, 1024 * KIB, 5)
        val random = Random(4546)
        val sent = sizes.map { random.nextBytes(it) }
        listOf(a, b).forEach { end ->
            end.read()
            launch { sent.forEach { end.link.send(it) } }
        }
        advanceTimeBy(5.seconds)
        listOf(a, b).forEach { end ->
            assertEquals(sizes, end.got.map { it.size })
            sent.zip(end.got).forEach { (theirs, ours) -> assertContentEquals(theirs, ours) }
        }
        keptBoth(a, b)
    }

    /** One caller's frame never mixes with another's, and calls that start in an order go out in it. */
    @Test
    fun framesOfManyCallersGoInTheOrderOfTheirCalls(): TestResult = pair { a, b ->
        b.read()
        repeat(20) { n ->
            launch(start = CoroutineStart.UNDISPATCHED) { a.link.send(ByteArray(100 * KIB + n) { n.toByte() }) }
        }
        advanceTimeBy(5.seconds)
        assertAll(
            { assertEquals(List(20) { 100 * KIB + it }, b.got.map { it.size }) },
            { assertTrue(b.got.withIndex().all { (n, frame) -> frame.all { it == n.toByte() } }, "whole") },
        )
    }

    /** A transport with small messages has smaller pieces, and the frame may be as large as on any other (#3144). */
    @Test
    fun aSmallTransportLimitMakesSmallerPiecesAndNotSmallerFrames(): TestResult = link(maxFrameBytes = 100) { near, far ->
        launch { near.link.send(ByteArray(250)) }
        runCurrent()
        val pieces = far.pieces()
        val tooLarge = runCatchingCancellable { near.link.send(ByteArray(DEFAULT_PACED_FRAME_BYTES + 1)) }.exceptionOrNull()
        assertAll(
            { assertEquals(DEFAULT_PACED_FRAME_BYTES, near.link.traits.sends.bytesOrNull) },
            { assertEquals(listOf(99 to true, 99 to true, 52 to false), pieces.map { it.payload.size to it.more }) },
            { assertEquals(100, far.frames.maxOf { it.size }, "no message is over the transport's limit") },
            { assertIs<IllegalArgumentException>(tooLarge) },
        )
    }

    /** What the far end takes in limits the whole frame, and this end's transport each message. */
    @Test
    fun theTwoLimitsHoldForDifferentThings(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (nearRaw, farRaw) = steppedConnectionPair(1024 * KIB, maxFrameBytes = 1_000)
        val near = Near(this, nearRaw, farTakes = 5_000).link
        val far = Far(farRaw).also { it.collectIn(this) }
        near.send(ByteArray(5_000))
        runCurrent()
        val tooLarge = runCatchingCancellable { near.send(ByteArray(5_001)) }.exceptionOrNull()
        assertAll(
            { assertEquals(5_000, near.traits.sends.bytesOrNull) },
            { assertEquals(listOf(5_000), far.wholeFrames()) },
            { assertEquals(1_000, far.frames.maxOf { it.size }) },
            { assertIs<IllegalArgumentException>(tooLarge) },
        )
    }

    /** A transport that takes more than the usual limit in one message says so, and keeps it. */
    @Test
    fun aTransportWithLargerMessagesCarriesLargerFrames(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val large = DEFAULT_PACED_FRAME_BYTES + 1
        val (nearRaw, _) = steppedConnectionPair(ROOM, maxFrameBytes = large)
        assertAll(
            { assertEquals(large, Near(this, nearRaw, farTakes = Int.MAX_VALUE).link.traits.sends.bytesOrNull) },
            { assertEquals(DEFAULT_PACED_FRAME_BYTES, Near(this, nearRaw).link.traits.sends.bytesOrNull, "the far end takes in less") },
        )
    }

    @Test
    fun aTransportThatCannotCarryAReportIsRefused(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (small, _) = steppedConnectionPair(ROOM, maxFrameBytes = 8)
        val (enough, _) = steppedConnectionPair(ROOM, maxFrameBytes = 9)
        assertAll({ assertFailsWith<IllegalArgumentException> { Near(this, small) } }, { Near(this, enough) })
    }

    /** The far end's number holds for the whole frame and for each message on the wire. */
    @Test
    fun aFarEndThatTakesInLessGetsSmallerPiecesAndNoLargerFrame(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (nearRaw, farRaw) = steppedConnectionPair(1024 * KIB)
        val near = Near(this, nearRaw, farTakes = 40_000).link
        val far = Far(farRaw).also { it.collectIn(this) }
        near.send(ByteArray(40_000))
        runCurrent()
        val tooLarge = runCatchingCancellable { near.send(ByteArray(40_001)) }.exceptionOrNull()
        runCurrent()
        assertAll(
            { assertEquals(40_000, near.traits.sends.bytesOrNull) },
            { assertEquals(16 * KIB * KIB, near.traits.receives.bytesOrNull, "its own number does not move") },
            { assertEquals(listOf(40_000, 2), far.frames.map { it.size }, "the tag counts") },
            { assertEquals(listOf(40_000), far.wholeFrames()) },
            { assertIs<IllegalArgumentException>(tooLarge) },
        )
    }

    /** What an end says of itself: a host's limit as it is, and otherwise never less than it may send. */
    @Test
    fun theLargestFrameAnEndTakesIn() {
        fun said(sends: Int?, receives: Int?) = testLinkTraits(
            sends = sends?.let { FrameLimit.AtMost(it) } ?: FrameLimit.Unknown("the test says none"),
            receives = receives?.let { FrameLimit.AtMost(it) } ?: FrameLimit.Unknown("the test says none"),
        ).largestPacedFrame
        assertAll(
            { assertEquals(DEFAULT_PACED_FRAME_BYTES, said(sends = null, receives = null)) },
            { assertEquals(DEFAULT_PACED_FRAME_BYTES, said(sends = 100, receives = null)) },
            { assertEquals(64 * KIB * KIB, said(sends = 64 * KIB * KIB, receives = null)) },
            { assertEquals(100, said(sends = null, receives = 100)) },
            { assertEquals(64 * KIB * KIB, said(sends = 100, receives = 64 * KIB * KIB)) },
        )
    }

    /** A transport with no limit still gets one, and a host's own lower limit counts for what it takes in. */
    @Test
    fun aFrameOverWhatThisEndTakesInEndsTheLink(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (nearRaw, farRaw) = steppedConnectionPair(ROOM)
        val limited = object : Connection by nearRaw {
            override val traits: LinkTraits = nearRaw.traits.copy(receives = FrameLimit.AtMost(100 * KIB))
        }
        val unlimited = Near(this, steppedConnectionPair(ROOM).first).link
        val near = Near(this, limited)
        val far = Far(farRaw).also { it.collectIn(this) }
        near.read()
        launch { far.sendFrame(ByteArray(100 * KIB)) }
        runCurrent()
        val taken = near.got.map { it.size }
        launch { runCatchingCancellable { far.sendFrame(ByteArray(100 * KIB + 1)) } }
        runCurrent()
        assertAll(
            { assertEquals(16 * KIB * KIB, unlimited.traits.sends.bytesOrNull) },
            { assertEquals(16 * KIB * KIB, unlimited.traits.receives.bytesOrNull) },
            { assertEquals(16 * KIB * KIB, near.link.traits.sends.bytesOrNull, "this far end said it takes more") },
            { assertEquals(listOf(100 * KIB), taken) },
            { assertIs<LinkLoss.BrokenRules>(near.losses.single()) },
            { assertIs<PacedLinkException>(near.readEnded?.exceptionOrNull()) },
        )
    }

    // ── counting ───────────────────────────────────────────────────────────

    /** The last piece of a frame counts when the collector has returned from it, and the ones before when joined. */
    @Test
    fun aPieceIsCountedWhenItIsJoinedAndTheLastWhenTheFrameIsTaken(): TestResult = link { near, far ->
        val hold = CompletableDeferred<Unit>()
        near.read { hold.await() }
        far.sendFrame(ByteArray(2 * MAX_PIECE_BYTES + 1))
        advanceTimeBy(1.seconds)
        val whileHeld = far.reports()
        hold.complete(Unit)
        advanceTimeBy(1.seconds)
        assertAll({ assertEquals(2, whileHeld.last()) }, { assertEquals(3, far.reports().last()) })
    }

    /** On a busy phone a timer may end after the far end has lost its patience (#4978). So the time stands still here. */
    @Test
    fun allOfABurstIsReportedThoughNoTimerEnds(): TestResult = link(room = 4 * ROOM) { near, far ->
        near.read()
        // The first hundred are more than a quarter window, and the last four are less.
        val reported = listOf(100, 4).map { frames ->
            repeat(frames) { far.sendFrame(ByteArray(KIB)) }
            runCurrent()
            far.reports().lastOrNull()
        }
        assertAll({ assertEquals(104, near.got.size, "rig") }, { assertEquals(listOf<Long?>(100, 104), reported) })
    }

    /** The app has taken two frames within 100 ms, and is still at the third. */
    @Test
    fun aReportWaitsForTheDelayWhileMoreIsInTheRoom(): TestResult = link(room = 4 * ROOM) { near, far ->
        val takes = Channel<Unit>()
        near.read { takes.receive() }
        repeat(3) { far.sendFrame(ByteArray(1)) }
        runCurrent()
        repeat(2) { takes.send(Unit) }
        runCurrent()
        val atOnce = far.reports()
        advanceTimeBy(120.milliseconds)
        assertAll({ assertEquals(emptyList(), atOnce) }, { assertEquals(listOf(2L), far.reports()) })
    }

    /** A full piece is reported at once, while the timer of the first frame runs. The app then takes one more, and is still at the next. */
    @Test
    fun aReportOwedWhileAnEarlierDelayRunsIsNotForgotten(): TestResult = link(room = 4 * ROOM) { near, far ->
        val takes = Channel<Unit>()
        near.read { takes.receive() }
        listOf(1, MAX_PIECE_BYTES, 1, 1).forEach { far.sendFrame(ByteArray(it)) }
        runCurrent()
        val reports = listOf(0, 50, 10).map { later ->
            advanceTimeBy(later.milliseconds)
            takes.send(Unit)
            runCurrent()
            far.reports()
        }
        advanceTimeBy(120.milliseconds)
        assertAll(
            { assertEquals(listOf(emptyList(), listOf(2L), listOf(2L)), reports, "rig") },
            { assertEquals(listOf(2L, 3L), far.reports()) },
        )
    }

    @Test
    fun whatIsCountedWhileAReportGoesOutIsReportedBehindItAtOnce(): TestResult = held { near, far, held ->
        near.read()
        held.hold()
        far.sendFrame(ByteArray(1))
        runCurrent()
        val parked = held.parkedSends
        far.sendFrame(ByteArray(1))
        runCurrent()
        held.releaseAll()
        runCurrent()
        assertAll({ assertEquals(1, parked, "rig: the first report is stuck") }, { assertEquals(listOf(1L, 2L), far.reports()) })
    }

    /** The transport takes longer over a report than the far end over its next frame, so another report is always due. */
    @Test
    fun reportsLeaveATurnToThisEndsOwnData(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (nearRaw, farRaw) = steppedConnectionPair(1024 * KIB)
        val slow = object : Connection by nearRaw {
            override suspend fun send(frame: ByteArray) {
                delay(5.milliseconds)
                nearRaw.send(frame)
            }
        }
        val near = Near(this, slow)
        val far = Far(farRaw).also { it.collectIn(this) }
        near.read()
        val flood = launch { repeat(200) { far.sendFrame(ByteArray(100)); delay(4.milliseconds) } }
        advanceTimeBy(100.milliseconds)
        val before = far.reports().size
        launch { near.link.send(ByteArray(1)) }
        advanceTimeBy(20.milliseconds)
        val arrived = far.wholeFrames()
        assertAll(
            { assertTrue(before >= 10 && flood.isActive, "rig: a flood of reports") },
            { assertEquals(listOf(1), arrived) },
        )
        far.report(1)
        flood.join()
    }

    /** `bigBoth`: a report does not wait for the end of a large frame going the other way. */
    @Test
    fun aReportGoesBetweenTwoPiecesOfALargeFrame(): TestResult = link(room = 4 * ROOM) { near, far ->
        near.read()
        // Never reported by this far end, so the link ends long after the assertions.
        launch { runCatchingCancellable { near.link.send(ByteArray(8 * MAX_PIECE_BYTES)) } }
        runCurrent()
        val before = far.pieces().size
        launch { far.sendFrame(ByteArray(3 * MAX_PIECE_BYTES)) }
        advanceTimeBy(1.seconds)
        assertAll(
            { assertEquals(4, before, "rig: the window is full part-way through the frame") },
            { assertEquals(3, far.reports().last()) },
            { assertTrue(far.pieces().none { !it.more }, "and the frame is not at its end") },
        )
    }

    // ── slow, and stopped ──────────────────────────────────────────────────

    /** `oneWay`, over a transport that shows no room for longer than the limit. */
    @Test
    fun aFarEndThatReadsSlowlyIsKept(): TestResult = pair { a, b ->
        b.read { delay(8.seconds) }
        launch { repeat(40) { a.link.send(ByteArray(16 * KIB)) } }
        advanceTimeBy(400.seconds)
        assertAll({ keptBoth(a, b) }, { assertEquals(40, b.got.size) })
    }

    @Test
    fun twoSlowEndsThatFloodEachOtherAreKept(): TestResult = pair { a, b ->
        listOf(a, b).forEach { end ->
            end.read { delay(8.seconds) }
            launch { repeat(60) { end.link.send(ByteArray(16 * KIB)) } }
        }
        advanceTimeBy(600.seconds)
        assertAll({ keptBoth(a, b) }, { assertEquals(60, a.got.size) }, { assertEquals(60, b.got.size) })
    }

    /** One small frame is on its way, and the app at the far end takes nothing. */
    @Test
    fun aFarEndThatNeverTakesTheFrameIsCutAtTheLimit(): TestResult = pair { a, b ->
        advanceTimeBy(3.seconds)
        a.link.send(ByteArray(1))
        val sentAt = now()
        advanceTimeBy(60.seconds)
        val after = runCatchingCancellable { a.link.send(ByteArray(1)) }.exceptionOrNull()
        assertAll(
            { assertEquals(listOf<LinkLoss>(LinkLoss.Stalled), a.losses) },
            { assertCloseTo(sentAt + BOUND, a.lostAt) },
            { assertIs<PacedLinkException>(after) },
            { assertEquals(emptyList(), b.losses, "b hears of it as the end of its stream") },
        )
    }

    /** The clock calls the seam itself: here the app reads nothing, a write is stuck, and the cut never returns. */
    @Test
    fun theClockTellsTheSeamThoughNothingElseMoves(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (nearRaw, farRaw) = steppedConnectionPair(ROOM)
        val held = HoldableConnection(nearRaw)
        var aborts = 0
        val stuck = object : Connection by held {
            override suspend fun abort() {
                aborts++
                awaitCancellation()
            }
        }
        val near = Near(this, stuck)
        val far = Far(farRaw).also { it.collectIn(this) }
        far.sendFrame(ByteArray(1))
        var inApp = false
        near.read { inApp = true; awaitCancellation() }
        runCurrent()
        held.hold()
        val sent = async { runCatchingCancellable { near.link.send(ByteArray(1)) } }
        val queued = async { runCatchingCancellable { near.link.send(ByteArray(1)) } }
        runCurrent()
        val parked = held.parkedSends
        advanceTimeBy(BOUND + 500.milliseconds)
        val ended = listOf(sent, queued).map { it.isCompleted }
        assertAll(
            { assertEquals(1, parked, "rig: the write is stuck") },
            { assertTrue(inApp, "rig: the app holds a frame") },
            { assertEquals(listOf<LinkLoss>(LinkLoss.Stalled), near.losses) },
            { assertCloseTo(BOUND, near.lostAt) },
            { assertEquals(1, aborts) },
            { assertEquals(listOf(true, true), ended, "both senders are told") },
        )
    }

    /** `refused`: only a report is stuck. No data of ours is unreported. */
    @Test
    fun aReportThatTheTransportNeverTakesRunsTheClockToo(): TestResult = held { near, far, held ->
        near.read()
        held.hold()
        far.sendFrame(ByteArray(1))
        advanceTimeBy(BOUND + 1.seconds)
        assertAll(
            { assertEquals(listOf<LinkLoss>(LinkLoss.Stalled), near.losses) },
            { assertCloseTo(BOUND, near.lostAt) },
        )
    }

    // ── cancelling ─────────────────────────────────────────────────────────

    /** The first of the three has given the transport its first piece. The next waits for its turn. */
    @Test
    fun aCancelledSendIsWithdrawnWhileItWaitsAndFinishedOnceItHasBegun(): TestResult = held { near, far, held ->
        held.hold()
        val sends = listOf(100 * KIB, 7, 100 * KIB + 1).map { size ->
            launch(start = CoroutineStart.UNDISPATCHED) { near.link.send(ByteArray(size)) }
        }
        runCurrent()
        val parked = held.parkedSends
        sends[0].cancel()
        sends[1].cancel()
        runCurrent()
        val left = sends.map { it.isCompleted }
        held.releaseAll()
        runCurrent()
        assertAll(
            { assertEquals(1, parked, "rig: the first frame has begun and is stuck") },
            { assertEquals(listOf(true, true, false), left, "a cancelled caller leaves at once") },
            { assertEquals(listOf(100 * KIB, 100 * KIB + 1), far.wholeFrames()) },
            { assertEquals(emptyList(), near.losses) },
        )
        far.report(4)
        runCurrent()
        assertTrue(sends[2].isCompleted)
    }

    /** The one at the head waits for room in the window. The one behind it fits. */
    @Test
    fun aSendWithdrawnFromAFullWindowLetsASmallerOneGo(): TestResult = link(room = 1024 * KIB) { near, far ->
        repeat(4) { near.link.send(ByteArray(MAX_PIECE_BYTES - 100)) }
        val large = launch { near.link.send(ByteArray(MAX_PIECE_BYTES)) }
        runCurrent()
        val small = launch { near.link.send(ByteArray(7)) }
        runCurrent()
        val before = far.wholeFrames().size
        large.cancel()
        runCurrent()
        assertAll(
            { assertEquals(4, before, "rig: the window is full") },
            { assertTrue(small.isCompleted) },
            { assertEquals(7, far.wholeFrames().last()) },
        )
    }

    /** The caller has left, and the frame in hand still ends: here by the clock. */
    @Test
    fun aFrameWhoseCallerHasLeftIsStillOnTheClock(): TestResult = held { near, _, held ->
        held.hold()
        val send = launch { near.link.send(ByteArray(1)) }
        runCurrent()
        send.cancel()
        advanceTimeBy(BOUND + 1.seconds)
        assertAll({ assertTrue(send.isCompleted) }, { assertEquals(listOf<LinkLoss>(LinkLoss.Stalled), near.losses) })
    }

    // ── the end of a link ──────────────────────────────────────────────────

    /** The far end sent all it had and went. Our report to it fails, and its last frames are still read. */
    @Test
    fun aReportThatCannotBeSentCostsNoPeer(): TestResult = failing { near, far, failSends ->
        near.read { delay(1.seconds) }
        repeat(3) { far.sendFrame(ByteArray(it + 1)) }
        failSends()
        advanceTimeBy(60.seconds)
        assertAll(
            { assertEquals(listOf(1, 2, 3), near.got.map { it.size }) },
            { assertEquals(emptyList(), near.losses) },
        )
    }

    @Test
    fun aPieceThatCannotBeSentCostsTheLink(): TestResult = failing { near, _, failSends ->
        failSends()
        val failure = runCatchingCancellable { near.link.send(ByteArray(1)) }.exceptionOrNull()
        assertAll(
            { assertEquals("refused", (near.losses.single() as? LinkLoss.SendFailed)?.cause?.message) },
            { assertIs<PacedLinkException>(failure) },
        )
    }

    /** What is in the room is read at the app's own pace, and the clock does not run over it. */
    @Test
    fun aFarStreamThatEndsFailsTheSendsAndKeepsItsFrames(): TestResult = link(room = 1024 * KIB) { near, far ->
        repeat(4) { near.link.send(ByteArray(MAX_PIECE_BYTES)) }
        val waiting = async { runCatchingCancellable { near.link.send(ByteArray(1)) } }
        near.read { delay(9.seconds) }
        repeat(5) { far.sendFrame(ByteArray(it)) }
        runCurrent()
        val waited = waiting.isActive
        far.raw.close()
        runCurrent()
        val endedAtOnce = waiting.isCompleted
        val late = runCatchingCancellable { near.link.send(ByteArray(1)) }.exceptionOrNull()
        advanceTimeBy(100.seconds)
        assertAll(
            { assertTrue(waited, "rig: it waited for room") },
            { assertTrue(endedAtOnce) },
            { assertIs<PacedLinkException>(waiting.getCompleted().exceptionOrNull()) },
            { assertIs<PacedLinkException>(late) },
            { assertEquals(List(5) { it }, near.got.map { it.size }) },
            { assertTrue(near.readEnded?.isSuccess == true, "a clean end") },
            { assertEquals(emptyList(), near.losses) },
        )
    }

    @Test
    fun aStreamCutOffBetweenTwoPiecesIsNotACleanEnd(): TestResult = link { near, far ->
        near.read()
        far.raw.send(PacedFrame.piece(ByteArray(10), 0, 5))
        far.raw.close()
        runCurrent()
        assertAll({ assertEquals(0, near.got.size) }, { assertIs<PacedLinkException>(near.readEnded?.exceptionOrNull()) })
    }

    /** The write outlives the seam that started it, and the limit still ends it. Nobody is told: this end has closed. */
    @Test
    fun aStuckWriteEndsAtTheLimitAfterThisEndHasClosed(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (nearRaw, farRaw) = steppedConnectionPair(ROOM)
        val held = HoldableConnection(nearRaw)
        var cutAt: Duration? = null
        // A transport whose close does not free a write, as TCP's does not.
        val raw = object : Connection by held {
            override suspend fun close() = Unit
            override suspend fun abort() {
                cutAt = now()
                held.abort()
            }
        }
        val near = Near(this, raw)
        Far(farRaw).collectIn(this)
        held.hold()
        val send = async { runCatchingCancellable { near.link.send(ByteArray(1)) } }
        runCurrent()
        advanceTimeBy(1.seconds)
        near.link.close()
        runCurrent()
        val told = send.isCompleted
        val stillStuck = held.parkedSends
        advanceTimeBy(BOUND)
        assertAll(
            { assertTrue(told, "the caller is told by the close") },
            { assertEquals(1, stillStuck, "rig: the write outlives the close") },
            { assertCloseTo(BOUND, cutAt) },
            { assertEquals(0, held.parkedSends) },
            { assertEquals(emptyList(), near.losses) },
        )
    }

    // ── a retired link ─────────────────────────────────────────────────────

    /**
     * Each end sends what it had begun and then a goodbye, as a mesh does on a link it lets go. Both ends read slowly,
     * and each closes when it has read the far goodbye and its own is through. Every frame arrives.
     */
    @Test
    fun goodbye(): TestResult = retired(frames = 40, bytes = 16 * KIB)

    @Test
    fun bigGoodbye(): TestResult = retired(frames = 3, bytes = 12 * MAX_PIECE_BYTES)

    /** The far app goes on for a minute without coming to our frame, and then it stops. */
    @Test
    fun aFarEndThatRepeatsItsReportIsKeptUntilItStops(): TestResult = link { near, far ->
        near.link.send(byteArrayOf(1))
        repeat(20) {
            delay(3.seconds)
            far.report(0)
        }
        runCurrent()
        val kept = near.losses.toList()
        delay(10.seconds)
        runCurrent()
        assertAll({ assertEquals(emptyList(), kept) }, { assertEquals(listOf<LinkLoss>(LinkLoss.Stalled), near.losses) }, { assertEquals(70.seconds, now()) })
    }

    /** The first frame keeps the far app busy, and the second waits. */
    @Test
    fun aSlowAppKeepsItsPeerAsLongAsItsEndSaysThatItGoesOn(): TestResult = pair { a, b ->
        b.read { awaitCancellation() }
        repeat(2) { a.link.send(byteArrayOf(1)) }
        repeat(20) {
            delay(3.seconds)
            b.link.appGoesOn()
        }
        runCurrent()
        val kept = a.losses.toList()
        delay(11.seconds)
        assertAll({ assertEquals(emptyList(), kept) }, { assertEquals(listOf<LinkLoss>(LinkLoss.Stalled), a.losses) })
    }

    /** One end has said goodbye long ago. Its reports keep the other's data moving. */
    @Test
    fun reportsGoOnAfterAGoodbye(): TestResult = pair { a, b ->
        b.read { delay(8.seconds) }
        a.read()
        b.link.send(GOODBYE)
        launch {
            repeat(40) { a.link.send(ByteArray(16 * KIB)) }
        }
        advanceTimeBy(400.seconds)
        assertAll({ keptBoth(a, b) }, { assertEquals(40, b.got.size) }, { assertContentEquals(GOODBYE, a.got.single()) })
    }

    private fun retired(frames: Int, bytes: Int): TestResult = pair { a, b ->
        listOf(a, b).forEach { end ->
            val farSaid = CompletableDeferred<Unit>()
            end.read {
                delay(8.seconds)
                if (it.contentEquals(GOODBYE)) farSaid.complete(Unit)
            }
            launch {
                repeat(frames) { end.link.send(ByteArray(bytes)) }
                end.link.send(GOODBYE)
                farSaid.await()
                end.link.close()
            }
        }
        advanceTimeBy(600.seconds)
        val expected = List(frames) { bytes } + GOODBYE.size
        assertAll(
            { keptBoth(a, b) },
            { assertEquals(expected, a.got.map { it.size }) },
            { assertEquals(expected, b.got.map { it.size }) },
        )
    }

    // ── a flush over a transport that cannot tell ──────────────────────────

    /** Reports go by the count: neither one that repeats itself nor a frame sent later matters. */
    @Test
    fun aFlushWaitsForWhatHadBeenSentWhenItBegan(): TestResult = link(room = 1024 * KIB) { near, far ->
        repeat(3) { near.link.send(byteArrayOf(it.toByte())) }
        val flushing = async { near.link.flush(Duration.INFINITE) }
        runCurrent()
        repeat(2) { near.link.send(byteArrayOf(9)) }
        val after = listOf(2L, 2L, 3L).map { count ->
            far.report(count)
            runCurrent()
            flushing.isCompleted
        }
        assertAll(
            { assertEquals(5, far.pieces().size, "rig: two more are still unreported") },
            { assertEquals(listOf(false, false, true), after) },
        )
        assertEquals(FlushOutcome.Drained, flushing.await())
    }

    /** A frame counts once the far end has its last piece. */
    @Test
    fun aFlushWaitsForEveryPieceOfAFrame(): TestResult = link(room = 1024 * KIB) { near, far ->
        launch { near.link.send(ByteArray(3 * MAX_PIECE_BYTES)) }
        runCurrent()
        val flushing = async { near.link.flush(Duration.INFINITE) }
        val after = listOf(1L, 2L, 3L).map { count ->
            far.report(count)
            runCurrent()
            flushing.isCompleted
        }
        assertEquals(listOf(false, false, true), after)
    }

    @Test
    fun aFlushWithNothingSentReturnsAtOnce(): TestResult = link { near, _ ->
        assertEquals(FlushOutcome.Drained, near.link.flush(Duration.INFINITE))
        assertEquals(0, currentTime)
    }

    /** However the link ends, a flush that waits is told, and one whose frames had been reported says so. */
    @Test
    fun aFlushEndsWithItsLink(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        suspend fun outcome(end: suspend (Near, Far) -> Unit): FlushOutcome {
            val (nearRaw, farRaw) = steppedConnectionPair(ROOM)
            val (near, far) = Near(this, nearRaw) to Far(farRaw).also { it.collectIn(this) }
            near.link.send(byteArrayOf(1))
            val flushing = async { near.link.flush(Duration.INFINITE) }
            runCurrent()
            end(near, far)
            return flushing.await()
        }
        val lost = mapOf(
            "this end closes" to outcome { near, _ -> near.link.close() },
            "the far end closes" to outcome { _, far -> far.raw.close() },
            "the far end stops reading" to outcome { _, _ -> },
        )
        val told = outcome { near, far ->
            far.report(1)
            // Queued behind the link's reader and ahead of the flush that it wakes. So the flush finds frames that were reported, and a link that is over.
            launch { near.link.close() }
        }
        assertAll(
            *lost.map { (how, said) -> { assertIs<PacedLinkException>(assertIs<FlushOutcome.Failed>(said, how).cause, how); Unit } }.toTypedArray(),
            { assertCloseTo(BOUND, now()) },
            { assertEquals(FlushOutcome.Drained, told) },
        )
    }

    @Test
    fun aFlushHasTheCallersLimit(): TestResult = link { near, _ ->
        near.link.send(byteArrayOf(1))
        assertEquals(FlushOutcome.TimedOut, near.link.flush(2.seconds))
        assertAll({ assertEquals(2.seconds, now()) }, { assertEquals(emptyList(), near.losses, "the link stays") })
    }

    /** What the transport can say itself is quicker, and is what a flush there has always meant. */
    @Test
    fun aTransportThatCanTellIsBelieved(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (nearRaw, _) = steppedConnectionPair(ROOM)
        val tells = object : Connection by nearRaw {
            override val traits = nearRaw.traits.copy(flush = Flush.Confirms { FlushOutcome.Drained })
        }
        val near = Near(this, tells)
        near.link.send(byteArrayOf(1))
        assertEquals(FlushOutcome.Drained, near.link.flush(Duration.INFINITE))
        assertEquals(0, currentTime, "nothing was reported")
    }

    // ── the rig ────────────────────────────────────────────────────────────

    /** One paced end, and what its seam would be told. */
    private class Near(private val scope: TestScope, raw: Connection, farTakes: Int = DEFAULT_PACED_FRAME_BYTES) {
        val losses = mutableListOf<LinkLoss>()
        var lostAt: Duration? = null
        val got = mutableListOf<ByteArray>()
        var readEnded: Result<Unit>? = null
        val link = PacedConnection(
            delegate = raw,
            far = PacedSettings(LinkWindow.DEFAULT, farTakes),
            own = PacedSettings(LinkWindow.DEFAULT, raw.traits.largestPacedFrame),
            dispatcher = StandardTestDispatcher(scope.testScheduler),
            stallBound = BOUND,
            source = scope.testScheduler.timeSource,
        ) {
            losses += it
            lostAt = scope.now()
        }

        /** Take every frame, and spend [take] on each. */
        fun read(take: suspend (ByteArray) -> Unit = {}) {
            scope.backgroundScope.launch {
                readEnded = runCatchingCancellable {
                    link.incoming.collect {
                        take(it)
                        got += it
                    }
                }
            }
        }
    }

    /** The far end of a [Near], written by hand frame by frame. It reads all the time, and reports when told to. */
    private class Far(val raw: Connection) {
        val frames = mutableListOf<ByteArray>()
        var ended = false

        fun collectIn(scope: TestScope) {
            scope.backgroundScope.launch {
                runCatchingCancellable { raw.incoming.collect { frames += it } }
                ended = true
            }
        }

        suspend fun sendFrame(frame: ByteArray) {
            var from = 0
            do {
                val to = minOf(from + MAX_PIECE_BYTES, frame.size)
                raw.send(PacedFrame.piece(frame, from, to))
                from = to
            } while (from < frame.size)
        }

        suspend fun report(count: Long) = raw.send(PacedFrame.report(count))

        private fun paced() = frames.map { PacedFrame.decode(it) }
        fun pieces() = paced().filterIsInstance<PacedFrame.Piece>()
        fun reports() = paced().filterIsInstance<PacedFrame.Report>().map { it.count }
        fun wholeFrames(): List<Int> {
            val joiner = PieceJoiner(Int.MAX_VALUE)
            return pieces().mapNotNull { (joiner.join(it.payload, it.more) as? JoinedPiece.Whole)?.frame?.size }
        }
    }

    private fun link(
        room: Int = ROOM,
        maxFrameBytes: Int? = null,
        body: suspend TestScope.(Near, Far) -> Unit,
    ): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (nearRaw, farRaw) = steppedConnectionPair(room, maxFrameBytes = maxFrameBytes)
        body(Near(this, nearRaw), Far(farRaw).also { it.collectIn(this) })
    }

    /** A [Near] whose writes can be held at the transport. */
    private fun held(body: suspend TestScope.(Near, Far, HoldableConnection) -> Unit): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            val (nearRaw, farRaw) = steppedConnectionPair(1024 * KIB)
            val held = HoldableConnection(nearRaw)
            val near = Near(this, held)
            val far = Far(farRaw).also { it.collectIn(this) }
            body(near, far, held)
        }

    /** A [Near] whose transport can be told to refuse every write from now on, and goes on reading. */
    private fun failing(body: suspend TestScope.(Near, Far, () -> Unit) -> Unit): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            val (nearRaw, farRaw) = steppedConnectionPair(ROOM)
            var refuses = false
            val raw = object : Connection by nearRaw {
                override suspend fun send(frame: ByteArray) {
                    check(!refuses) { "refused" }
                    nearRaw.send(frame)
                }
            }
            val near = Near(this, raw)
            val far = Far(farRaw).also { it.collectIn(this) }
            body(near, far) { refuses = true }
        }

    /** Two paced ends. */
    private fun pair(body: suspend TestScope.(Near, Near) -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (left, right) = steppedConnectionPair(ROOM)
        val ends = listOf(left, right).map { raw: SteppedConnection -> Near(this, raw) }
        body(ends[0], ends[1])
        ends.forEach { it.link.abort() }
    }

    private fun keptBoth(a: Near, b: Near) = assertEquals(emptyList(), a.losses + b.losses)

    private fun assertCloseTo(expected: Duration, actual: Duration?) {
        // The link's clock also counts the real time that a test takes.
        assertTrue(actual != null && (actual - expected).absoluteValue <= 300.milliseconds, "$actual, not $expected")
    }

    private companion object {
        val GOODBYE = byteArrayOf(0x03)
    }
}

private fun TestScope.now(): Duration = currentTime.milliseconds
