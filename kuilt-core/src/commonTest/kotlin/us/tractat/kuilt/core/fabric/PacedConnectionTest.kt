@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.HoldableConnection
import us.tractat.kuilt.test.fabric.SteppedConnection
import us.tractat.kuilt.test.fabric.steppedConnectionPair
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

    // ── forming ────────────────────────────────────────────────────────────

    @Test
    fun theHelloGoesInTheClearAndTheOpenNext(): TestResult = link { near, far ->
        val greeted = async { near.link.greet(byteArrayOf(1, 2)) }
        runCurrent()
        val seenBeforeOurs = far.frames.toList()
        far.raw.send(byteArrayOf(3))
        runCurrent()
        val theirs = greeted.await()
        val opened = async { near.link.open() }
        runCurrent()
        val waited = opened.isActive
        far.raw.send(PacedFrame.open(LinkWindow.DEFAULT))
        runCurrent()
        assertAll(
            { assertContentEquals(byteArrayOf(1, 2), seenBeforeOurs.single()) },
            { assertContentEquals(byteArrayOf(3), theirs) },
            { assertContentEquals(byteArrayOf(0x11, 1, 0, 4, 0, 0), far.frames.last()) },
            { assertTrue(waited, "it waits for the far Open") },
            { assertTrue(opened.isCompleted) },
        )
    }

    @Test
    fun aFarEndThatClosesInPlaceOfOpeningFailsTheOpen(): TestResult = link { near, far ->
        val greeted = async { near.link.greet(byteArrayOf(1)) }
        far.raw.send(byteArrayOf(3))
        greeted.await()
        val opened = async { runCatchingCancellable { near.link.open() } }
        runCurrent()
        far.raw.close()
        runCurrent()
        val failure = opened.await().exceptionOrNull()
        assertAll({ assertIs<PacedLinkException>(failure) }, { assertEquals(emptyList(), near.losses) })
    }

    /** Closed before any of its coroutines has run. */
    @Test
    fun aLinkClosedAtOnceEndsWhoeverWaitsOnIt(): TestResult = link { near, _ ->
        near.link.close()
        near.read()
        val greeted = async { runCatchingCancellable { near.link.greet(byteArrayOf(1)) } }
        runCurrent()
        assertAll({ assertTrue(greeted.isCompleted) }, { assertTrue(near.readEnded?.isSuccess == true) })
    }

    @Test
    fun nothingIsSentBeforeTheLinkIsOpen(): TestResult = link { near, _ ->
        assertFailsWith<IllegalStateException> { near.link.send(byteArrayOf(1)) }
    }

    /** Each of these ends the link by name, however much of the handshake is through. */
    @Test
    fun aFarEndThatBreaksTheRulesCostsItsLink(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val open = PacedFrame.open(LinkWindow.DEFAULT)
        val whole = PacedFrame.piece(ByteArray(3), 0, 3)
        val full = PacedFrame.piece(ByteArray(MAX_PIECE_BYTES), 0, MAX_PIECE_BYTES)
        val bad = mapOf(
            "an unknown tag" to listOf(open, byteArrayOf(0x15)),
            "an empty frame" to listOf(open, ByteArray(0)),
            "an Open of another version" to listOf(open.copyOf().also { it[1] = 2 }),
            "a short Open" to listOf(open.copyOf(5)),
            "a window under one piece" to listOf(open.copyOf().also { it.writeInt(65_535, 2) }),
            "a second Open" to listOf(open, open),
            "data before the Open" to listOf(whole),
            "a report before the Open" to listOf(PacedFrame.report(0)),
            "a report of more than was sent" to listOf(open, PacedFrame.report(1)),
            "a report below zero" to listOf(open, PacedFrame.report(-1)),
            "a short report" to listOf(open, PacedFrame.report(0).copyOf(8)),
            "an empty piece with more to come" to listOf(open, byteArrayOf(0x14)),
            "a piece too large" to listOf(open, ByteArray(MAX_PIECE_BYTES + 2).also { it[0] = 0x12 }),
            "more than the window" to listOf(open) + List(5) { full },
        )
        val outcomes = bad.mapValues { (_, frames) ->
            val (nearRaw, farRaw) = steppedConnectionPair(roomBytes = 1024 * KIB)
            val far = Far(farRaw).also { it.collectIn(this) }
            val near = Near(this, nearRaw)
            val greeted = async { near.link.greet(byteArrayOf(1)) }
            farRaw.send(byteArrayOf(3))
            greeted.await()
            val opened = async { runCatchingCancellable { near.link.open() } }
            runCurrent()
            // The app takes one frame and no more. The joiner has to run for two of these cases.
            near.read { awaitCancellation() }
            frames.forEach { farRaw.send(it) }
            runCurrent()
            opened.await()
            near.losses.singleOrNull() to far.ended
        }
        assertAll(
            *outcomes.map { (name, outcome) ->
                { assertTrue(outcome.first is LinkLoss.BrokenRules && outcome.second, "$name: $outcome") }
            }.toTypedArray(),
        )
    }

    @Test
    fun aWindowOfTwoGigabytesOrMoreIsReadAsAVeryLargeOne() {
        val open = PacedFrame.open(LinkWindow.DEFAULT).also { it.writeInt(-1, 2) }
        assertEquals(PacedFrame.Open(LinkWindow(Int.MAX_VALUE)), PacedFrame.decode(open))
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

    /** A transport with a small limit gets smaller pieces, and the caller is told the limit of the whole. */
    @Test
    fun aSmallTransportLimitMakesSmallerPieces(): TestResult = link(maxFrameBytes = 100) { near, far ->
        far.opens(near)
        launch { near.link.send(ByteArray(100)) }
        runCurrent()
        val pieces = far.pieces()
        val tooLarge = runCatchingCancellable { near.link.send(ByteArray(101)) }.exceptionOrNull()
        assertAll(
            { assertEquals(100, near.link.maxFrameBytes) },
            { assertEquals(listOf(99 to true, 1 to false), pieces.map { it.payload.size to it.more }) },
            { assertTrue(far.frames.all { it.size <= 100 }) },
            { assertIs<IllegalArgumentException>(tooLarge) },
        )
    }

    @Test
    fun aTransportThatCannotCarryAReportIsRefused(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (small, _) = steppedConnectionPair(ROOM, maxFrameBytes = 8)
        val (enough, _) = steppedConnectionPair(ROOM, maxFrameBytes = 9)
        assertAll({ assertFailsWith<IllegalArgumentException> { Near(this, small) } }, { Near(this, enough) })
    }

    /** A transport with no limit still gets one, and a host's own lower limit counts for what it takes in. */
    @Test
    fun aFrameOverWhatThisEndTakesInEndsTheLink(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (nearRaw, farRaw) = steppedConnectionPair(ROOM)
        val limited = object : Connection by nearRaw {
            override val maxReceivedFrameBytes: Int = 100 * KIB
        }
        val unlimited = Near(this, steppedConnectionPair(ROOM).first).link
        val near = Near(this, limited)
        val far = Far(farRaw).also { it.collectIn(this) }
        far.opens(near)
        near.read()
        launch { far.sendFrame(ByteArray(100 * KIB)) }
        runCurrent()
        val taken = near.got.map { it.size }
        launch { runCatchingCancellable { far.sendFrame(ByteArray(100 * KIB + 1)) } }
        runCurrent()
        assertAll(
            { assertEquals(16 * KIB * KIB, unlimited.maxFrameBytes) },
            { assertEquals(16 * KIB * KIB, unlimited.maxReceivedFrameBytes) },
            { assertEquals(16 * KIB * KIB, near.link.maxFrameBytes, "what a sender is told does not change") },
            { assertEquals(listOf(100 * KIB), taken) },
            { assertIs<LinkLoss.BrokenRules>(near.losses.single()) },
            { assertIs<PacedLinkException>(near.readEnded?.exceptionOrNull()) },
        )
    }

    // ── counting ───────────────────────────────────────────────────────────

    /** The last piece of a frame counts when the collector has returned from it, and the ones before when joined. */
    @Test
    fun aPieceIsCountedWhenItIsJoinedAndTheLastWhenTheFrameIsTaken(): TestResult = link { near, far ->
        far.opens(near)
        val hold = CompletableDeferred<Unit>()
        near.read { hold.await() }
        far.sendFrame(ByteArray(2 * MAX_PIECE_BYTES + 1))
        advanceTimeBy(1.seconds)
        val whileHeld = far.reports()
        hold.complete(Unit)
        advanceTimeBy(1.seconds)
        assertAll({ assertEquals(2, whileHeld.last()) }, { assertEquals(3, far.reports().last()) })
    }

    @Test
    fun aLoneFrameIsReportedAfterTheDelayAndNotBefore(): TestResult = link { near, far ->
        far.opens(near)
        near.read()
        far.sendFrame(ByteArray(1))
        advanceTimeBy(90.milliseconds)
        val early = far.reports()
        advanceTimeBy(20.milliseconds)
        assertAll({ assertEquals(emptyList(), early) }, { assertEquals(listOf(1L), far.reports()) })
    }

    /** The first frame's delay is running when a full piece is reported at once. The third frame gets its own delay. */
    @Test
    fun aReportOwedWhileAnEarlierDelayRunsIsNotForgotten(): TestResult = link(room = 4 * ROOM) { near, far ->
        far.opens(near)
        near.read()
        far.sendFrame(ByteArray(1))
        advanceTimeBy(50.milliseconds)
        far.sendFrame(ByteArray(MAX_PIECE_BYTES))
        advanceTimeBy(10.milliseconds)
        far.sendFrame(ByteArray(1))
        runCurrent()
        val atOnce = far.reports()
        advanceTimeBy(120.milliseconds)
        assertAll({ assertEquals(listOf(2L), atOnce, "rig") }, { assertEquals(listOf(2L, 3L), far.reports()) })
    }

    /** `bigBoth`: a report does not wait for the end of a large frame going the other way. */
    @Test
    fun aReportGoesBetweenTwoPiecesOfALargeFrame(): TestResult = link(room = 4 * ROOM) { near, far ->
        far.opens(near)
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
        far.opens(near)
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
            { assertCloseTo(BOUND + 100.milliseconds, near.lostAt) },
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
        far.opens(near)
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
        far.opens(near)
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
        far.opens(near)
        near.read()
        far.raw.send(PacedFrame.piece(ByteArray(10), 0, 5))
        far.raw.close()
        runCurrent()
        assertAll({ assertEquals(0, near.got.size) }, { assertIs<PacedLinkException>(near.readEnded?.exceptionOrNull()) })
    }

    /** The dispatcher runs the reader inside the constructor, and the stream has failed already. */
    @Test
    fun aStreamThatFailsWhileTheLinkIsBeingBuiltIsNotAnEmptyOne(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val raw = object : Connection by steppedConnectionPair(ROOM).first {
            override val incoming: Flow<ByteArray> = flow { error("reset") }
        }
        val link = PacedConnection(raw, UnconfinedTestDispatcher(testScheduler), BOUND) {}
        val read = runCatchingCancellable { link.incoming.collect {} }
        assertEquals("reset", read.exceptionOrNull()?.message)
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
        Far(farRaw).also { it.collectIn(this) }.opens(near)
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

    // ── the rig ────────────────────────────────────────────────────────────

    /** One paced end, and what its seam would be told. */
    private class Near(private val scope: TestScope, raw: Connection) {
        val losses = mutableListOf<LinkLoss>()
        var lostAt: Duration? = null
        val got = mutableListOf<ByteArray>()
        var readEnded: Result<Unit>? = null
        val link = PacedConnection(raw, StandardTestDispatcher(scope.testScheduler), BOUND) {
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

        suspend fun opens(near: Near) {
            raw.send(HELLO)
            raw.send(PacedFrame.open(LinkWindow.DEFAULT))
            near.link.greet(HELLO)
            near.link.open()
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

        private fun paced() = frames.drop(1).map { PacedFrame.decode(it) }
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
            far.opens(near)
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
            far.opens(near)
            body(near, far) { refuses = true }
        }

    /** Two paced ends, both open. */
    private fun pair(body: suspend TestScope.(Near, Near) -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (left, right) = steppedConnectionPair(ROOM)
        val ends = listOf(left, right).map { raw: SteppedConnection -> Near(this, raw) }
        ends.map { end ->
            async {
                end.link.greet(HELLO)
                end.link.open()
            }
        }.forEach { it.await() }
        body(ends[0], ends[1])
        ends.forEach { it.link.abort() }
    }

    private fun keptBoth(a: Near, b: Near) = assertEquals(emptyList(), a.losses + b.losses)

    private fun assertCloseTo(expected: Duration, actual: Duration?) {
        // The link's clock also counts the real time that a test takes.
        assertTrue(actual != null && (actual - expected).absoluteValue <= 300.milliseconds, "$actual, not $expected")
    }

    private companion object {
        val HELLO = byteArrayOf(9, 9)
        val GOODBYE = byteArrayOf(0x03)
    }
}

private fun TestScope.now(): Duration = currentTime.milliseconds
