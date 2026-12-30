package us.tractat.kuilt.core.fabric

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.asksOnlyThisDevice
import us.tractat.kuilt.core.flushWithin
import us.tractat.kuilt.core.withStrictTimers
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.TimeSource

/** The largest frame a paced link carries, unless its transport takes more than this in one message or its far end takes in less. */
internal const val DEFAULT_PACED_FRAME_BYTES: Int = 16 * 1024 * 1024

/**
 * The largest frame that an end with this transport takes in when the link is paced: the host's own limit, where it
 * has one. Without one it is at least what this end may send, since the far end's transport may well be the same.
 */
internal val LinkTraits.largestPacedFrame: Int
    get() = receives.bytesOrNull ?: maxOf(DEFAULT_PACED_FRAME_BYTES, sends.bytesOrNull ?: 0)

/** Why a [PacedConnection] says that its link is lost. */
internal sealed interface LinkLoss {
    /** The far end showed nothing for a whole bound. The link has been cut. */
    data object Stalled : LinkLoss

    /** The path under the link stayed out for too long ([Path.Watched]). The link has been cut. */
    data object PathOut : LinkLoss

    /** The far end broke the rules of the link. The link has been cut. */
    data class BrokenRules(val reason: String) : LinkLoss

    /** The transport did not take a piece of data. The link has not been closed. */
    data class SendFailed(val cause: Throwable) : LinkLoss

    /** The transport itself says that the link is lost ([LossSignalled]). The link has not been cut. */
    data class Transport(val cause: Throwable) : LinkLoss
}

/** Whether to end the link with [Connection.abort]. A polite close could wait for the far end. */
internal val LinkLoss.needsCut: Boolean get() = this !is LinkLoss.SendFailed

/** What to give an app as the reason. */
internal fun LinkLoss.asThrowable(): Throwable = when (this) {
    is LinkLoss.Transport -> cause
    LinkLoss.Stalled, LinkLoss.PathOut, is LinkLoss.BrokenRules, is LinkLoss.SendFailed -> PacedLinkException("the link is lost: $this", loss = this)
}

/** A send on, or a read of, a paced link that is no more. */
internal class PacedLinkException(
    message: String,
    cause: Throwable? = null,
    /** Set where the link was lost, and not where a stream ended or this end closed. */
    val loss: LinkLoss? = null,
) : IllegalStateException(message, cause)

/**
 * A [Connection] on which each end tells the other how much it has read, so that a slow far end is kept and a
 * stopped one is let go (#4546). `docs/architecture/link-stall.md` has the design. [LinkPace] keeps the counts.
 *
 * **It wraps a link that both ends have opened.** Each has read the other's `Open`, which named its window and the
 * largest frame it takes in ([PacedSettings]). So the first frame here may already be data.
 *
 * **It cuts each frame into pieces,** and a report can go out between two of them. One coroutine writes, and one
 * reads into room of its own window. The one that reads never waits for the app, so a report is never stuck behind
 * data nobody takes. A piece is counted when it is joined to its frame, and the last piece once the collector of
 * [incoming] has returned from the frame.
 *
 * **When the link is lost** ([LinkLoss]), [onLost] is called once and at once, from this link's own scope. It does
 * not wait for [incoming] to end, since the app may have stopped collecting. A link whose stream simply ends says
 * so through [incoming] alone, after the frames that came before.
 *
 * **While the path is out the clock stands still,** if [LinkTraits.path] is watched and says so. The far end is not to
 * blame, and it may come back. A path that stays out for [LinkPace.pathBound] ends the link.
 *
 * **A cancelled [send]** is withdrawn while the frame waits for its turn or for room. Once its first piece is
 * offered to the transport, nobody can know whether that piece went. So the link finishes the frame, and the caller
 * leaves at once.
 *
 * **How large a frame may be.** What the far end said it takes in, and at most [DEFAULT_PACED_FRAME_BYTES], or what this
 * end's transport takes in one message if that is more. This link's [LinkTraits.sends] says so, and a larger frame is
 * refused here.
 *
 * **How large a piece may be.** With its tag, no larger than what this end's transport takes in one message, nor than what
 * the far end said it takes in. So a transport with small messages, as a browser's data channel is, has smaller pieces and
 * not smaller frames (#3144). A transport that cannot carry a report is refused.
 *
 * A far end that sends a larger frame than this end said it takes in broke the rules, and loses the link.
 *
 * @param far what the far end said.
 * @param own what this end told the far end.
 * @param dispatcher where the link's own coroutines run.
 * @param source what the link reads the time from.
 * @param onLost must not suspend, and is not called after [close] or [abort].
 */
internal class PacedConnection(
    private val delegate: Connection,
    far: PacedSettings,
    own: PacedSettings,
    dispatcher: CoroutineContext,
    stallBound: Duration,
    pathBound: Duration = DEFAULT_PATH_BOUND,
    source: TimeSource = TimeSource.Monotonic,
    private val onLost: (LinkLoss) -> Unit,
) : Connection {
    init {
        val limit = delegate.traits.sends.bytesOrNull
        require(limit == null || limit >= PacedFrame.REPORT_BYTES) {
            "a link that carries $limit bytes at most cannot be paced: a report takes ${PacedFrame.REPORT_BYTES}"
        }
    }

    /** What this link carries, whole. Its transport sees only pieces, and [pieceBytes] is what fits its messages. */
    private val maxFrameBytes: Int =
        minOf(maxOf(DEFAULT_PACED_FRAME_BYTES, delegate.traits.sends.bytesOrNull ?: 0), far.largestFrame)

    private val maxReceivedFrameBytes: Int = own.largestFrame

    // A `send` that has returned has given the transport its last piece, so where the transport can answer a flush, that is
    // the whole answer. Where it cannot, the far end's reports do.
    @OptIn(CoreInternalApi::class)
    override val traits: LinkTraits = delegate.traits.copy(
        sends = FrameLimit.AtMost(maxFrameBytes),
        receives = FrameLimit.AtMost(maxReceivedFrameBytes),
        flush = when (val below = delegate.traits.flush) {
            is Flush.Confirms -> below
            is Flush.No -> Flush.Confirms { timeout ->
                if (asksOnlyThisDevice()) FlushOutcome.Unsupported else flushWithin(timeout) { awaitReports() }
            }
        },
    )

    private val pieceBytes: Int =
        minOf(MAX_PIECE_BYTES, minOf(delegate.traits.sends.bytesOrNull ?: Int.MAX_VALUE, far.largestFrame) - PacedFrame.TAG_BYTES)
    private val time = LinkClock(source)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    /** A frame on its way out. Guarded by [lock], but for [done]. */
    private inner class Outgoing(val frame: ByteArray, val last: Boolean) : ToldFrame() {
        var next = 0
        var begun = false
        val lastPieceOffered: Boolean get() = begun && next == frame.size

        override fun start() {
            writerWake.trySend(Unit)
        }

        override fun withdraw() {
            if (!lock.withLock { !begun && outbox.remove(this) }) return
            done.complete(Handover.Withdrawn)
            lookWhetherQuiet()
            // The frame behind it may be small enough to go now.
            writerWake.trySend(Unit)
        }
    }

    private val arrivedBytes = atomic(0L)

    /** How many bytes of the far end's frames have come, unfinished ones included. Its reports do not count ([us.tractat.kuilt.core.Seam.arrivedFrom]). */
    val arrived: Long get() = arrivedBytes.value

    private val lock = reentrantLock()
    private val outbox = ArrayDeque<Outgoing>()
    private val pace = LinkPace(far.window, own.window, stallBound, pathBound = pathBound)

    /** Why nothing more can be sent, once that is so. */
    private var sendsOver: PacedLinkException? = null

    /** How many pieces the frames had whose [send] has returned, for [awaitReports]. Guarded by [lock]. */
    private var sentPieces = 0L

    /** What the far end's reports have named, for [awaitReports]. Written under [lock]. */
    private val confirmed = MutableStateFlow(Confirmed(pieces = 0, why = null))
    private var reportsOver = false
    private var lossTold = false
    private var closed = false
    private var reportTimerSet = false

    /** What has arrived and is not counted. [LinkPace] refuses more than a window, so it needs no limit of its own. */
    private val room = Channel<PacedFrame.Piece>(Channel.UNLIMITED)
    private val writerWake = Channel<Unit>(Channel.CONFLATED)
    private val tickerWake = Channel<Unit>(Channel.CONFLATED)
    private val reader: Job
    private val writer: Job

    override suspend fun send(frame: ByteArray) {
        val given = give(frame)
        given.start()
        val handover = try {
            given.await()
        } catch (cancelled: CancellationException) {
            given.withdraw()
            throw cancelled
        }
        if (handover is Handover.Failed) throw handover.why
    }

    /**
     * Give [frame] its place on this link, behind all that was given before. It suspends nobody and wakes nobody, so it may be
     * called under the caller's lock. The caller then calls [GivenFrame.start] outside it.
     *
     * @param last nothing follows it on this link, and it is of one piece. Neither [awaitQuiet] nor a flush waits for it: the far end learns
     *   as much from the end of the link.
     */
    fun give(frame: ByteArray, last: Boolean = false): GivenFrame {
        require(frame.size <= maxFrameBytes) { "a frame of ${frame.size} bytes is over this link's $maxFrameBytes" }
        val outgoing = Outgoing(frame, last)
        val over = lock.withLock { sendsOver.also { if (it == null) outbox.addLast(outgoing) } }
        // Nobody waits for it yet, so this wakes nobody.
        over?.let { outgoing.done.complete(Handover.Failed(PacedLinkException(it.message.orEmpty(), it.cause, it.loss), mayHaveArrived = false)) }
        return outgoing
    }

    override val incoming: Flow<ByteArray> = flow {
        val joiner = PieceJoiner(maxReceivedFrameBytes)
        for (piece in room) {
            when (val joined = joiner.join(piece.payload, piece.more)) {
                JoinedPiece.Partial -> Unit
                is JoinedPiece.Whole -> emit(joined.frame)
                is JoinedPiece.Refused -> {
                    val loss = LinkLoss.BrokenRules(joined.reason.toString())
                    lose(loss)
                    throw PacedLinkException("the far end sent a bad piece: ${joined.reason}", loss = loss)
                }
            }
            counted()
        }
        readFailure()?.let { throw it }
        joiner.end()?.let { throw PacedLinkException("the link ended inside a frame: $it") }
    }

    override suspend fun close() {
        finish()
        bestEffort { delegate.close() }
    }

    override suspend fun abort() {
        finish()
        scope.cancel()
        bestEffort { delegate.abort() }
    }

    // ── reading ────────────────────────────────────────────────────────────

    /** Why the far end's stream ended, if it did not simply end. Guarded by [lock]. */
    private var failure: Throwable? = null
    private fun readFailure(): Throwable? = lock.withLock { failure }

    /** Suspends until the far end's stream has ended, and returns why, or `null` for a good end. What has arrived may still wait for the app. */
    suspend fun awaitEnd(): Throwable? {
        reader.join()
        return readFailure()
    }

    private suspend fun read() {
        try {
            delegate.incoming.collect { bytes ->
                take(PacedFrame.decode(bytes))?.let { reason ->
                    lose(LinkLoss.BrokenRules(reason))
                    throw PacedLinkException("the far end broke the rules of the link: $reason")
                }
            }
        } catch (cause: CancellationException) {
            currentCoroutineContext().ensureActive()
            // The transport's own way of saying that it ended.
            lock.withLock { failure = failure ?: PacedLinkException("the link ended", cause) }
        } catch (cause: Throwable) {
            // What [lose] has said already is the reason, and this only what came of it.
            lock.withLock { failure = failure ?: cause }
        }
    }

    /** Act on one frame. Returns what was wrong with it, or null. */
    private fun take(frame: PacedFrame): String? = when (frame) {
        is PacedFrame.Refused -> frame.reason
        is PacedFrame.Piece -> pace.pieceArrived(frame.payload.size, time.now(), frame.more)?.toString() ?: run {
            arrivedBytes.addAndGet((PacedFrame.TAG_BYTES + frame.payload.size).toLong())
            room.trySend(frame)
            lookWhetherQuiet()
            null
        }
        is PacedFrame.Report -> {
            val fault = pace.reportArrived(frame.count, time.now())
            if (fault == null) lock.withLock { confirmed.value = confirmed.value.upTo(frame.count) }
            lookWhetherQuiet()
            writerWake.trySend(Unit)
            tickerWake.trySend(Unit)
            fault?.toString()
        }
    }

    /**
     * The far end's stream has ended. No report can come, so the clock no longer waits for one, and neither may a
     * send. What is in the room is still the app's to read.
     */
    private fun streamEnded() {
        endSends(PacedLinkException("the far end's stream has ended", readFailure()))
        room.close()
    }

    private fun counted() {
        pace.pieceCounted(time.now())
        remindToReport()
        writerWake.trySend(Unit)
        lookWhetherQuiet()
        // On a link that is being replaced it may now be the far end's turn to go on.
        if (quiet.value != null) tickerWake.trySend(Unit)
    }

    /** Wake the writer when the report that is now owed falls due. One timer at a time. */
    private fun remindToReport() {
        val due = pace.reportDueIn(time.now()) ?: return
        val mine = due > ZERO && lock.withLock { !reportTimerSet.also { reportTimerSet = true } }
        if (!mine) return
        scope.launch {
            time.await(due) { awaitCancellation() }
            lock.withLock { reportTimerSet = false }
            writerWake.trySend(Unit)
        }
    }

    // ── writing ────────────────────────────────────────────────────────────

    /** The one coroutine that gives the transport anything. */
    private suspend fun write() {
        while (true) {
            val reported = reportIsDue()
            if (reported) report()
            // After each report a piece has its turn. The next report may be due already, and this end's data would wait for as long as the
            // far end sends.
            if (!sendNextPiece() && !reported) {
                if (lock.withLock { closed }) return
                // The timer that woke this may have been set for a report that has gone out since.
                remindToReport()
                // It may have fallen due since it was looked at above. Then no timer was set, and nothing would wake this.
                if (!reportIsDue()) writerWake.receive()
            }
        }
    }

    private fun reportIsDue(): Boolean =
        !lock.withLock { reportsOver } && pace.reportDueIn(time.now()) == ZERO

    private suspend fun report() {
        val report = PacedFrame.report(pace.offerReport(time.now()))
        val refusal = handOver(report)
        // Not a lost link: the far end may have sent all it had and closed, and its last frames are in the room.
        if (refusal != null) lock.withLock { reportsOver = true }
        // Pieces counted while it went out are owed a report of their own.
        remindToReport()
    }

    /** Hand over the next piece, if there is one and the window has room. Returns whether it did. */
    private suspend fun sendNextPiece(): Boolean {
        var from = 0
        var to = 0
        val outgoing = lock.withLock {
            val head = outbox.firstOrNull() ?: return@withLock null
            from = head.next
            to = minOf(from + pieceBytes, head.frame.size)
            if (!pace.offer(to - from, time.now(), last = head.last)) return@withLock null
            head.begun = true
            head.next = to
            head
        } ?: return false
        val refusal = handOver(PacedFrame.piece(outgoing.frame, from, to))
        when {
            refusal != null -> lose(LinkLoss.SendFailed(refusal))
            to == outgoing.frame.size -> {
                lock.withLock {
                    outbox.remove(outgoing)
                    // Only this coroutine offers pieces, so the last one so far is this frame's. A mesh's goodbye is nothing an app sent, and
                    // on the dead link that it usually ends nobody will report it.
                    if (!outgoing.last) sentPieces = pace.offeredSoFar()
                }
                lookWhetherQuiet()
                outgoing.done.complete(Handover.Whole)
            }
        }
        return true
    }

    /** Give the transport [bytes], which [pace] knows of. Returns why it did not take them, or null. */
    private suspend fun handOver(bytes: ByteArray): Throwable? {
        tickerWake.trySend(Unit)
        return try {
            delegate.send(bytes)
            null
        } catch (refusal: Throwable) {
            currentCoroutineContext().ensureActive()
            refusal
        } finally {
            pace.handedOver(time.now())
            lookWhetherQuiet()
        }
    }

    // ── a flush ────────────────────────────────────────────────────────────

    /** @param why why no report can come any more, once that is so. */
    private data class Confirmed(val pieces: Long, val why: PacedLinkException?) {
        fun upTo(count: Long): Confirmed = copy(pieces = maxOf(pieces, count))
        fun over(because: PacedLinkException): Confirmed = copy(why = why ?: because)
    }

    /**
     * Suspends until the far end has reported every piece of each frame whose [send] had returned before this call, but for a last one ([give]). Its kuilt has then
     * read them off the link, so nothing that a close does to the transport can lose one.
     *
     * It goes by the count that a report names. A frame behind them doesn't hold it up, begun or not, and a report that names the same
     * count again doesn't end it. It has no bound but the caller's and the link's: a far end that takes nothing loses the link after the stall bound.
     */
    private suspend fun awaitReports(): FlushOutcome {
        val before = lock.withLock { sentPieces }
        val last = confirmed.first { it.pieces >= before || it.why != null }
        return if (last.pieces >= before) FlushOutcome.Drained else FlushOutcome.Failed(checkNotNull(last.why))
    }

    // ── a link that is being replaced ──────────────────────────────────────

    /** Null until [awaitQuiet] is first called. What it holds is written under [lock]. */
    private val quiet = atomic<MutableStateFlow<Boolean>?>(null)

    /**
     * Suspends until nothing is under way on this link, which another has replaced ([LinkPace.isQuiet]). It also returns once
     * nothing more can be sent here and what had arrived is read.
     *
     * From the first call on, a far end that stops in the middle of a frame is let go like one that stops reading.
     */
    suspend fun awaitQuiet() {
        val said = lock.withLock { quiet.value ?: MutableStateFlow(false).also { quiet.value = it; pace.retire(time.now()) } }
        lookWhetherQuiet()
        tickerWake.trySend(Unit)
        said.first { it }
    }

    /**
     * The far end's next frame waits for this end's app, and the app goes on taking others. The far end is told so by the last report once more,
     * and starts its clock again (#4903). There has to be some time between two of these, a third of the stall bound say.
     */
    fun appGoesOn() {
        pace.repeatReport()
        writerWake.trySend(Unit)
    }

    /** This link may be dead: its far end has [within] to show that it is not ([LinkPace.doubt]). */
    fun doubt(within: Duration) {
        pace.doubt(within, time.now())
        tickerWake.trySend(Unit)
    }

    /** How long the far end gave no cause for complaint ([LinkPace.wasGoodFor]). */
    val wasGoodFor: Duration get() = pace.wasGoodFor()

    private fun lookWhetherQuiet() {
        val said = quiet.value ?: return
        lock.withLock { said.value = outbox.all { it.last } && pace.isQuiet() }
    }

    // ── the clock, and the end ─────────────────────────────────────────────

    private suspend fun watchClock() {
        while (true) {
            when (val clock = pace.clock(time.now())) {
                StallClock.Still -> {
                    if (lock.withLock { closed }) return
                    tickerWake.receive()
                }
                is StallClock.Running -> time.await(clock.after) { tickerWake.receive() }
                StallClock.RanOut -> return lose(LinkLoss.Stalled)
                StallClock.PathGone -> return lose(LinkLoss.PathOut)
            }
        }
    }

    private suspend fun watchPath(path: Path.Watched) {
        path.availability.collect { availability ->
            pace.path(out = availability is FabricAvailability.Unavailable, time.now())
            tickerWake.trySend(Unit)
        }
    }

    /**
     * The link is lost. Say so straight away, whatever the app or the transport is doing. Unless the transport
     * merely refused a piece, cut the link too.
     */
    private fun lose(loss: LinkLoss) {
        // After the stream has ended or this end has closed, a stuck hand-over is still cut, but it is no news.
        val news = lock.withLock { (!lossTold && !closed && sendsOver == null).also { if (it) lossTold = true } }
        val cause = (loss as? LinkLoss.SendFailed)?.cause
        endSends(PacedLinkException("the link is lost: $loss", cause, loss))
        if (loss !is LinkLoss.SendFailed) {
            lock.withLock { if (failure == null && !closed) failure = PacedLinkException("the link is lost: $loss", loss = loss) }
            // Its own coroutine: nobody is to wait for whatever this transport does in `abort`. First, so that a
            // write stuck on another thread is freed too. On Apple there is none ([us.tractat.kuilt.core.keepingTime]): a transport
            // whose `send` blocks its thread stops the clock as well, and this is never reached.
            scope.launch { bestEffort { delegate.abort() } }
            writer.cancel()
            reader.cancel()
        }
        if (news) onLost(loss)
    }

    /** Nothing more can be sent. Every caller that waits is told, the one whose frame is in hand included. */
    private fun endSends(why: PacedLinkException) {
        val waiting = lock.withLock {
            if (sendsOver == null) sendsOver = why
            reportsOver = true
            confirmed.value = confirmed.value.over(why)
            pace.noMoreReports(time.now())
            outbox.map { it to Handover.Failed(why, mayHaveArrived = it.lastPieceOffered) }.also { outbox.clear() }
        }
        waiting.forEach { (outgoing, handover) -> outgoing.done.complete(handover) }
        lookWhetherQuiet()
        writerWake.trySend(Unit)
        tickerWake.trySend(Unit)
    }

    /** This end is done with the link. A hand-over that is out keeps its clock until the transport lets it go. */
    private fun finish() {
        lock.withLock { closed = true }
        endSends(PacedLinkException("this end has closed the link"))
        reader.cancel()
    }

    private suspend inline fun bestEffort(end: () -> Unit) {
        try {
            end()
        } catch (_: Throwable) {
            // The caller's own cancellation still counts. Anything else is the transport's trouble.
            currentCoroutineContext().ensureActive()
        }
    }

    // Last in the class, so that they find every property set. They start once each of the two jobs is set as well.
    init {
        reader = scope.launch(start = CoroutineStart.LAZY) { read() }
        writer = scope.launch(start = CoroutineStart.LAZY) { write() }
        // Not a `finally` in `read`: a link closed before its reader has run once has to end its room as well.
        reader.invokeOnCompletion { streamEnded() }
        reader.start()
        writer.start()
        // Neither outlives the link: a watch on a path has no end of its own.
        // The clock counts a late slice as one ([LinkPace]), so a stopped peer would be kept longer by as much as its timers are late (#4978).
        @OptIn(CoreInternalApi::class)
        scope.launch(dispatcher.withStrictTimers().minusKey(Job)) {
            val path = (delegate.traits.path as? Path.Watched)?.let { launch { watchPath(it) } }
            watchClock()
            path?.cancel()
        }
    }
}
