@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.HoldableConnection
import us.tractat.kuilt.test.fabric.steppedConnectionPair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val KIB = 1024
private val BOUND = 10.seconds

/**
 * The rows of the model in `docs/superpowers/formal/read-report/`, each over two [LinkPace]s and a transport whose
 * room comes back in steps. Each test has its row's name.
 *
 * The two ends are [End], a small driver that stands in for the `PacedConnection` of step 2. So these say that the
 * counts and the clock are enough, and not that any seam uses them well. Out of reach until then: `goodbye`,
 * `bigGoodbye`, `openLate` and `openNever`, which are about when a link opens and closes.
 */
class LinkPaceRowsTest {
    /** One end floods. The other takes a frame each 8 s, slower than the transport shows any room. */
    @Test
    fun oneWay(): TestResult = row { a, b ->
        a.sends(count = 40, bytes = 8 * KIB)
        b.takesOneEach(8.seconds)
        advanceTimeBy(400.seconds)
        assertAll({ kept(a, b) }, { assertEquals(40, b.taken) })
    }

    /**
     * The far app takes three frames of other peers before each of ours, one every 4 s. The row fails without the repeated
     * reports, and so does this one.
     */
    @Test
    fun behind(): TestResult = row { a, b ->
        a.sends(count = 10, bytes = 8 * KIB)
        b.takesOneAfter(others = 3, each = 4.seconds)
        advanceTimeBy(200.seconds)
        assertAll({ kept(a, b) }, { assertEquals(10, b.taken) })
    }

    @Test
    fun behindWithoutRepeatedReports(): TestResult = row { a, b ->
        a.sends(count = 10, bytes = 8 * KIB)
        b.takesOneAfter(others = 3, each = 4.seconds, repeats = false)
        advanceTimeBy(200.seconds)
        assertEquals(BOUND, a.cutAt)
    }

    /** The far app stops after a while, and its device goes on. */
    @Test
    fun behindHangs(): TestResult = row { a, b ->
        a.sends(count = 10, bytes = 8 * KIB)
        b.takesOneAfter(others = 100, each = 1.seconds)
        advanceTimeBy(40.seconds + 500.milliseconds)
        val kept = a.cutAt == null
        b.neverTakes()
        advanceTimeBy(60.seconds)
        val cutAt = checkNotNull(a.cutAt)
        assertAll({ assertTrue(kept, "rig") }, { assertTrue(cutAt in 40.seconds..41.seconds + BOUND + BOUND / 3, "cut at $cutAt") })
    }

    @Test
    fun bothWays(): TestResult = row { a, b ->
        listOf(a, b).forEach {
            it.sends(count = 80, bytes = 8 * KIB)
            it.takesOneEach(8.seconds)
        }
        advanceTimeBy(700.seconds)
        assertAll({ kept(a, b) }, { assertEquals(80, a.taken) }, { assertEquals(80, b.taken) })
    }

    @Test
    fun stops(): TestResult = row { a, b ->
        a.sends(count = 1_000, bytes = 8 * KIB)
        b.takesOneEach(1.seconds)
        advanceTimeBy(20.seconds + 500.milliseconds)
        b.freeze()
        advanceTimeBy(30.seconds)
        // The last frame was taken at 20 s, and its report was due 100 ms later.
        assertAll({ assertTrue(b.taken >= 20, "rig") }, { assertEquals(30.seconds + 100.milliseconds, a.cutAt) })
    }

    /** The far app sends and never reads: at the slowest pace that counts, a window of its data and one bound. */
    @Test
    fun deaf(): TestResult = row { a, b ->
        a.sends(count = 1, bytes = 1)
        b.sends(count = 100, bytes = MAX_PIECE_BYTES, each = 9.seconds + 900.milliseconds)
        b.neverTakes()
        advanceTimeBy(300.seconds)
        val cutAt = a.cutAt
        assertAll(
            { assertTrue(a.taken >= 4, "rig: b's data arrived") },
            { assertTrue(cutAt != null && cutAt > 30.seconds && cutAt <= 50.seconds, "cut at $cutAt") },
        )
    }

    /** It reports what it has not read, one piece at a time, as late as it can. It ends when it runs out of pieces. */
    @Test
    fun liar(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val pace = LinkPace(LinkWindow.DEFAULT, LinkWindow.DEFAULT, BOUND)
        var now = ZERO
        var sent = 0L
        fun fill() {
            while (sent < 8 && pace.offer(MAX_PIECE_BYTES, now)) {
                pace.handedOver(now)
                sent++
            }
        }
        fill()
        var claimed = 0L
        var fault: PaceFault? = null
        while (fault == null && now < 1.hours) {
            repeat(9) {
                now += 1.seconds
                assertTrue(pace.clock(now) !is StallClock.RanOut, "rig: each lie was in time")
            }
            fault = pace.reportArrived(++claimed, now)
            fill()
        }
        // The transport took eight pieces and then no more. The ninth claim was never sent.
        assertAll({ assertEquals(PaceFault.ReportsTooMany(9, 8), fault) }, { assertEquals(81.seconds, now) })
    }

    /** This end's device is suspended for an hour, with a report due from the far end just after. */
    @Test
    fun sleeps(): TestResult = row { a, b ->
        a.sends(count = 20, bytes = 8 * KIB)
        b.takesOneEach(8.seconds)
        advanceTimeBy(14.seconds)
        a.sleptFor = 1.hours
        advanceTimeBy(200.seconds)
        assertAll({ kept(a, b) }, { assertEquals(20, b.taken) })
    }

    /** A small message to a far end whose window of history is on its way at 16 KiB a second. */
    @Test
    fun slowNet(): TestResult = row(network = 16 * KIB) { a, b ->
        b.sends(count = 32, bytes = 32 * KIB)
        advanceTimeBy(1.seconds)
        a.sends(count = 1, bytes = 100)
        advanceTimeBy(5.seconds)
        val reported = a.lastReportAt
        advanceTimeBy(100.seconds)
        val lateBy = checkNotNull(a.lastReportAt) - 1.seconds
        assertAll(
            { kept(a, b) },
            { assertNull(reported, "rig: the report was behind b's data") },
            { assertTrue(lateBy > BOUND, "rig: the report took $lateBy, more than a bound") },
            { assertEquals(32, a.taken) },
        )
    }

    @Test
    fun slowBothWays(): TestResult = row(network = 16 * KIB) { a, b ->
        listOf(a, b).forEach { it.sends(count = 64, bytes = 16 * KIB) }
        advanceTimeBy(200.seconds)
        assertAll({ kept(a, b) }, { assertEquals(64, a.taken) }, { assertEquals(64, b.taken) })
    }

    @Test
    fun slowStops(): TestResult = row(network = 16 * KIB) { a, b ->
        listOf(a, b).forEach { it.sends(count = 640, bytes = 16 * KIB) }
        advanceTimeBy(40.seconds)
        b.freeze()
        advanceTimeBy(200.seconds)
        val cutAt = a.cutAt
        assertTrue(cutAt != null && cutAt >= 50.seconds && cutAt <= 40.seconds + BOUND * 5, "cut at $cutAt")
    }

    @Test
    fun slowDeaf(): TestResult = row(network = 16 * KIB) { a, b ->
        a.sends(count = 1, bytes = 1)
        b.sends(count = 640, bytes = 16 * KIB)
        b.neverTakes()
        advanceTimeBy(200.seconds)
        val cutAt = a.cutAt
        assertTrue(cutAt != null && cutAt > BOUND && cutAt <= BOUND * 5, "cut at $cutAt")
    }

    /** Sixteen windows in one frame. A piece counted only with its frame would leave the window full for ever. */
    @Test
    fun bigFrame(): TestResult = row { a, b ->
        a.sends(count = 1, bytes = 4 * KIB * KIB)
        advanceTimeBy(60.seconds)
        assertAll({ kept(a, b) }, { assertEquals(1, b.taken) })
    }

    /** A photo one way and a small message the other: the case that the first design cut. */
    @Test
    fun bigBothWays(): TestResult = row(network = 16 * KIB) { a, b ->
        b.sends(count = 1, bytes = KIB * KIB)
        advanceTimeBy(1.seconds)
        a.sends(count = 1, bytes = 100)
        advanceTimeBy(100.seconds)
        assertAll({ kept(a, b) }, { assertEquals(1, a.taken) }, { assertEquals(1, b.taken) })
    }

    @Test
    fun bigBoth(): TestResult = row(network = 16 * KIB) { a, b ->
        listOf(a, b).forEach { it.sends(count = 2, bytes = KIB * KIB) }
        advanceTimeBy(200.seconds)
        assertAll({ kept(a, b) }, { assertEquals(2, a.taken) }, { assertEquals(2, b.taken) })
    }

    /** 8 KiB a second, near the 6.5 KB that a link needs with one end sending. */
    @Test
    fun bigSlow(): TestResult = row(network = 8 * KIB) { a, b ->
        a.sends(count = 1, bytes = KIB * KIB)
        advanceTimeBy(200.seconds)
        assertAll({ kept(a, b) }, { assertEquals(1, b.taken) })
    }

    /** A frozen peer goes at the plain bound, with no allowance for the size of the frame. */
    @Test
    fun bigStops(): TestResult = row { a, b ->
        b.freeze()
        a.sends(count = 1, bytes = 16 * KIB * KIB)
        advanceTimeBy(600.seconds)
        assertEquals(BOUND, a.cutAt)
    }

    @Test
    fun bigDeaf(): TestResult = row(network = 16 * KIB) { a, b ->
        a.sends(count = 2, bytes = KIB * KIB)
        b.sends(count = 9, bytes = KIB * KIB)
        b.neverTakes()
        advanceTimeBy(600.seconds)
        // Its first frame takes 64 s to cross, all of it counted as it is joined, but for the last piece.
        val cutAt = a.cutAt
        assertTrue(cutAt != null && cutAt <= 64.seconds + BOUND * 5, "cut at $cutAt")
    }

    /** The transport takes nothing more, and all that waits for it is a report. */
    @Test
    fun refused(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (left, right) = steppedConnectionPair(roomBytes = 128 * KIB)
        val held = HoldableConnection(left)
        val a = End(this, held)
        val b = End(this, right)
        held.hold()
        b.sends(count = 1, bytes = 1)
        advanceTimeBy(5.seconds)
        val waiting = held.parkedSends
        // Its own clock, not b's: b would let a go at 10 s for the missing report.
        b.freeze()
        advanceTimeBy(20.seconds)
        assertAll(
            { assertEquals(1, waiting, "rig: the report was held") },
            { assertEquals(BOUND + 100.milliseconds, a.cutAt) },
        )
        a.freeze()
    }

    private fun kept(a: End, b: End) = assertEquals(listOf(null, null), listOf(a.cutAt, b.cutAt), "each end is kept")

    private fun row(network: Int? = null, body: suspend TestScope.(a: End, b: End) -> Unit): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            val (left, right) = if (network == null) steppedConnectionPair(roomBytes = 128 * KIB) else slowLink(network)
            val a = End(this, left)
            val b = End(this, right)
            body(a, b)
            a.freeze()
            b.freeze()
        }
}

private fun TestScope.advanceTimeBy(time: Duration) {
    testScheduler.advanceTimeBy(time)
    runCurrent()
}

/**
 * A network in the middle that carries [bytesPerSecond] each way, one frame of the link below after another. Its
 * buffers hold a whole window, so a report can wait behind that much.
 */
internal fun TestScope.slowLink(bytesPerSecond: Int): Pair<Connection, Connection> {
    val (left, nearLeft) = steppedConnectionPair(roomBytes = 256 * KIB)
    val (nearRight, right) = steppedConnectionPair(roomBytes = 256 * KIB)
    fun carry(from: Connection, to: Connection) = backgroundScope.launch {
        from.incoming.collect {
            delay(1.seconds * (it.size.toDouble() / bytesPerSecond))
            if (runCatchingCancellable { to.send(it) }.isFailure) from.abort()
        }
    }
    carry(nearLeft, nearRight)
    carry(nearRight, nearLeft)
    return left to right
}

/** One end of a paced link: one writer, one reader, one ticker, and an app that takes whole frames. */
private class End(private val test: TestScope, private val link: Connection) {
    private val job = Job(test.backgroundScope.coroutineContext[Job])
    private val scope = CoroutineScope(test.backgroundScope.coroutineContext + job)
    private val pace = LinkPace(LinkWindow.DEFAULT, LinkWindow.DEFAULT, BOUND)
    private val joiner = PieceJoiner(maxFrameBytes = 16 * KIB * KIB)
    private val outbox = Channel<ByteArray>(Channel.UNLIMITED)
    private val room = Channel<ByteArray>(Channel.UNLIMITED)
    private val inbox = Channel<ByteArray>(Channel.RENDEZVOUS)
    private val writerWake = Channel<Unit>(Channel.CONFLATED)
    private val tickerWake = Channel<Unit>(Channel.CONFLATED)
    private var app: Job

    /** A whole frame of ours waits for the app. */
    private var waits = false
    private var repeatOwed = false
    private var repeatedAt = ZERO

    /** How long this device was suspended: its clock leaps, and nothing here ran meanwhile. */
    var sleptFor = ZERO
    var taken = 0
        private set
    var cutAt: Duration? = null
        private set
    var lastReportAt: Duration? = null
        private set

    private val time get() = test.currentTime.milliseconds
    private val now get() = time + sleptFor

    init {
        scope.launch { write() }
        scope.launch { read() }
        scope.launch { fillInbox() }
        scope.launch { watchClock() }
        app = scope.launch { for (frame in inbox) taken++ }
    }

    fun sends(count: Int, bytes: Int, each: Duration = ZERO) {
        scope.launch {
            repeat(count) {
                outbox.send(ByteArray(bytes))
                writerWake.send(Unit)
                delay(each)
            }
        }
    }

    fun takesOneEach(period: Duration) = appIs {
        while (true) {
            delay(period)
            inbox.receive()
            taken++
        }
    }

    /** The app takes a frame [each], and of these one in [others] + 1 is ours. For the others this end repeats its report. */
    fun takesOneAfter(others: Int, each: Duration, repeats: Boolean = true) = appIs {
        while (true) {
            repeat(others) {
                delay(each)
                if (repeats && waits && time - repeatedAt >= BOUND / 3) {
                    repeatedAt = time
                    repeatOwed = true
                    writerWake.send(Unit)
                }
            }
            delay(each)
            inbox.receive()
            taken++
        }
    }

    fun neverTakes() = appIs { awaitCancellation() }

    /** The process stops, and the link stays up. */
    fun freeze() = job.cancel()

    private fun appIs(what: suspend () -> Unit) {
        app.cancel()
        app = scope.launch { what() }
    }

    private suspend fun write() {
        var pieces = ArrayDeque<ByteArray>()
        while (true) {
            if (pieces.isEmpty()) outbox.tryReceive().getOrNull()?.let { pieces = cut(it) }
            val piece = pieces.firstOrNull()
            when {
                repeatOwed || pace.reportDueIn(now) == ZERO -> hand(report(pace.offerReport(now).also { repeatOwed = false }))
                piece != null && pace.offer(piece.size - 1, now) -> hand(pieces.removeFirst())
                else -> withTimeoutOrNull(pace.reportDueIn(now) ?: Duration.INFINITE) { writerWake.receive() }
            }
        }
    }

    private suspend fun hand(frame: ByteArray) {
        tickerWake.send(Unit)
        val failure = runCatchingCancellable { link.send(frame) }.exceptionOrNull()
        if (failure != null) {
            // The far end cut the link. This end is done too, and [cutAt] stays null: it was not the one.
            job.cancel()
            awaitCancellation()
        }
        pace.handedOver(now)
    }

    private suspend fun read() = link.incoming.collect { frame ->
        val fault = if (frame[0] == REPORT) {
            lastReportAt = time
            pace.reportArrived(frame.drop(1).fold(0L) { count, byte -> count shl 8 or (byte.toLong() and 0xff) }, now)
        } else {
            room.send(frame)
            pace.pieceArrived(frame.size - 1, now)
        }
        check(fault == null) { "an honest far end broke the rules: $fault" }
        writerWake.send(Unit)
    }

    private suspend fun fillInbox() {
        for (piece in room) {
            when (val joined = joiner.join(piece.copyOfRange(1, piece.size), more = piece[0] == MORE)) {
                JoinedPiece.Partial -> Unit
                is JoinedPiece.Whole -> {
                    waits = true
                    inbox.send(joined.frame)
                    waits = false
                }
                is JoinedPiece.Refused -> error("an honest far end broke the rules: ${joined.reason}")
            }
            pace.pieceCounted(now)
            writerWake.send(Unit)
        }
    }

    private suspend fun watchClock() {
        while (true) {
            when (val clock = pace.clock(now)) {
                StallClock.Still -> tickerWake.receive()
                StallClock.PathGone -> error("no path goes out here")
                is StallClock.Running -> delay(clock.after)
                StallClock.RanOut -> {
                    cutAt = time
                    link.abort()
                    job.cancel()
                    awaitCancellation()
                }
            }
        }
    }

    private fun cut(frame: ByteArray): ArrayDeque<ByteArray> {
        val pieces = ArrayDeque<ByteArray>()
        var from = 0
        do {
            val to = minOf(from + MAX_PIECE_BYTES, frame.size)
            pieces += byteArrayOf(if (to < frame.size) MORE else DATA) + frame.copyOfRange(from, to)
            from = to
        } while (from < frame.size)
        return pieces
    }

    private fun report(count: Long) = byteArrayOf(REPORT) + ByteArray(8) { (count shr (56 - 8 * it)).toByte() }

    private companion object {
        const val DATA: Byte = 0x12
        const val REPORT: Byte = 0x13
        const val MORE: Byte = 0x14
    }
}
