package us.tractat.kuilt.core.fabric

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import us.tractat.kuilt.core.FlushOutcome
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO

/** The largest frame a paced link carries when its transport names no limit of its own. */
internal const val DEFAULT_PACED_FRAME_BYTES: Int = 16 * 1024 * 1024

/** Why a [PacedConnection] says that its link is lost. */
internal sealed interface LinkLoss {
    /** The far end showed nothing for a whole bound. The link has been cut. */
    data object Stalled : LinkLoss

    /** The far end broke the rules of the link. The link has been cut. */
    data class BrokenRules(val reason: String) : LinkLoss

    /** The transport did not take a piece of data. The link has not been closed. */
    data class SendFailed(val cause: Throwable) : LinkLoss
}

/** A send on, or a read of, a paced link that is no more. */
internal class PacedLinkException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/**
 * A [Connection] on which each end tells the other how much it has read, so that a slow far end is kept and a
 * stopped one is let go (#4546). `docs/architecture/link-stall.md` has the design. [LinkPace] keeps the counts.
 *
 * **Forming a link** takes two calls, in order: [greet] swaps the first frames in the clear, then [open] says that
 * this end reads the link and waits for the far end to say the same. Neither has a time limit, and the caller
 * closes the link if it gives up. [send] and [incoming] work after both.
 *
 * **It cuts each frame into pieces,** and a report can go out between two of them. One coroutine writes, and one
 * reads into room of one [ownWindow]. The one that reads never waits for the app, so a report is never stuck behind
 * data nobody takes. A piece is counted when it is joined to its frame, and the last piece once the collector of
 * [incoming] has returned from the frame.
 *
 * **When the link is lost** ([LinkLoss]), [onLost] is called once and at once, from this link's own scope. It does
 * not wait for [incoming] to end, since the app may have stopped collecting. A link whose stream simply ends says
 * so through [incoming] alone, after the frames that came before.
 *
 * **A cancelled [send]** is withdrawn while the frame waits for its turn or for room. Once its first piece is
 * offered to the transport, nobody can know whether that piece went. So the link finishes the frame, and the caller
 * leaves at once.
 *
 * **How large a frame may be.** [LinkTraits.sends] is the transport's own limit, or [DEFAULT_PACED_FRAME_BYTES] when it
 * names none. Three things to know about small limits:
 *
 * - A transport that takes less than a full piece gets smaller pieces. One that cannot take a report is refused here.
 * - This end takes in no more than [LinkTraits.receives], which a host may have set lower. The far end is not told,
 *   so a frame between the two limits costs the link.
 * - A host that sets that limit below one full piece and its tag, 65,473 bytes, has a transport that refuses the
 *   piece itself. Ktor then closes the link with code 1009 at the first larger piece.
 *
 * @param dispatcher where the link's own coroutines run.
 * @param onLost must not suspend, and is not called after [close] or [abort].
 */
internal class PacedConnection(
    private val delegate: Connection,
    dispatcher: CoroutineContext,
    private val stallBound: Duration,
    private val ownWindow: LinkWindow = LinkWindow.DEFAULT,
    private val onLost: (LinkLoss) -> Unit,
) : Connection {
    init {
        val limit = delegate.traits.sends.bytesOrNull
        require(limit == null || limit >= PacedFrame.REPORT_BYTES) {
            "a link that carries $limit bytes at most cannot be paced: a report takes ${PacedFrame.REPORT_BYTES}"
        }
    }

    /** What this link carries, whole. Its transport sees only pieces, which are smaller. */
    private val maxFrameBytes: Int = delegate.traits.sends.bytesOrNull ?: DEFAULT_PACED_FRAME_BYTES

    private val maxReceivedFrameBytes: Int = minOf(maxFrameBytes, delegate.traits.receives.bytesOrNull ?: maxFrameBytes)

    // A `send` that has returned has given the transport its last piece, so the transport's answer to a flush is
    // the whole answer.
    override val traits: LinkTraits = delegate.traits.copy(
        sends = FrameLimit.AtMost(maxFrameBytes),
        receives = FrameLimit.AtMost(maxReceivedFrameBytes),
    )

    private val pieceBytes = minOf(MAX_PIECE_BYTES, maxFrameBytes - PacedFrame.TAG_BYTES)
    private val time = LinkClock()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    /** A frame on its way out. Guarded by [lock], but for [done]. */
    private class Outgoing(val frame: ByteArray) {
        val done = CompletableDeferred<Unit>()
        var next = 0
        var begun = false
    }

    private val lock = reentrantLock()
    private val outbox = ArrayDeque<Outgoing>()
    private var pace: LinkPace? = null
    private var openSent = false

    /** Why nothing more can be sent, once that is so. */
    private var sendsOver: PacedLinkException? = null
    private var reportsOver = false
    private var lossTold = false
    private var closed = false
    private var reportTimerSet = false

    private val hello = CompletableDeferred<ByteArray>()
    private val farOpen = CompletableDeferred<Unit>()

    /** What has arrived and is not counted. [LinkPace] refuses more than a window, so it needs no limit of its own. */
    private val room = Channel<PacedFrame.Piece>(Channel.UNLIMITED)
    private val writerWake = Channel<Unit>(Channel.CONFLATED)
    private val tickerWake = Channel<Unit>(Channel.CONFLATED)
    private val reader: Job
    private var writer: Job? = null

    /** Send [mine] in the clear and return the far end's first frame. */
    suspend fun greet(mine: ByteArray): ByteArray {
        delegate.send(mine)
        return hello.await()
    }

    /**
     * Say that this end has let the link in, and wait until the far end says so.
     *
     * @throws PacedLinkException when the far end closes the link in place of opening it.
     */
    suspend fun open() {
        lock.withLock { openSent = true }
        delegate.send(PacedFrame.open(ownWindow))
        farOpen.await()
        lock.withLock {
            if (closed || writer != null) return@withLock
            writer = scope.launch { write() }
            scope.launch { watchClock() }
        }
    }

    override suspend fun send(frame: ByteArray) {
        require(frame.size <= maxFrameBytes) { "a frame of ${frame.size} bytes is over this link's $maxFrameBytes" }
        val outgoing = Outgoing(frame)
        lock.withLock {
            sendsOver?.let { throw PacedLinkException(it.message.orEmpty(), it.cause) }
            check(pace != null) { "the link is not open yet" }
            outbox.addLast(outgoing)
        }
        writerWake.trySend(Unit)
        try {
            outgoing.done.await()
        } catch (cancelled: CancellationException) {
            lock.withLock { if (!outgoing.begun) outbox.remove(outgoing) }
            // The frame behind it may be small enough to go now.
            writerWake.trySend(Unit)
            throw cancelled
        }
    }

    override val incoming: Flow<ByteArray> = flow {
        val joiner = PieceJoiner(maxReceivedFrameBytes)
        for (piece in room) {
            when (val joined = joiner.join(piece.payload, piece.more)) {
                JoinedPiece.Partial -> Unit
                is JoinedPiece.Whole -> emit(joined.frame)
                is JoinedPiece.Refused -> {
                    lose(LinkLoss.BrokenRules(joined.reason.toString()))
                    throw PacedLinkException("the far end sent a bad piece: ${joined.reason}")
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

    private suspend fun read() {
        try {
            delegate.incoming.collect { bytes ->
                if (!hello.isCompleted) {
                    hello.complete(bytes)
                } else {
                    take(PacedFrame.decode(bytes))?.let { reason ->
                        lose(LinkLoss.BrokenRules(reason))
                        throw PacedLinkException("the far end broke the rules of the link: $reason")
                    }
                }
            }
        } catch (cause: CancellationException) {
            currentCoroutineContext().ensureActive()
            // The transport's own way of saying that it ended.
            lock.withLock { failure = PacedLinkException("the link ended", cause) }
        } catch (cause: Throwable) {
            lock.withLock { failure = cause }
        }
    }

    /** Act on one frame. Returns what was wrong with it, or null. */
    private fun take(frame: PacedFrame): String? {
        val known = lock.withLock { pace }
        return when (frame) {
            is PacedFrame.Refused -> frame.reason
            is PacedFrame.Open -> {
                if (known != null) return "a second Open"
                lock.withLock { pace = LinkPace(frame.window, ownWindow, stallBound) }
                farOpen.complete(Unit)
                null
            }
            is PacedFrame.Piece -> {
                if (known == null || !lock.withLock { openSent }) return "data before both ends were open"
                known.pieceArrived(frame.payload.size, time.now())?.toString() ?: run {
                    room.trySend(frame)
                    null
                }
            }
            is PacedFrame.Report -> {
                if (known == null) return "a report before its Open"
                val fault = known.reportArrived(frame.count, time.now())
                writerWake.trySend(Unit)
                tickerWake.trySend(Unit)
                fault?.toString()
            }
        }
    }

    /**
     * The far end's stream has ended. No report can come, so the clock no longer waits for one, and neither may a
     * send. What is in the room is still the app's to read.
     */
    private fun streamEnded() {
        val ended = readFailure()
        val gone = ended ?: PacedLinkException("the link ended before the far end opened it")
        hello.completeExceptionally(gone)
        farOpen.completeExceptionally(gone)
        endSends(PacedLinkException("the far end's stream has ended", ended))
        room.close()
    }

    private fun counted() {
        val pace = lock.withLock { pace } ?: return
        pace.pieceCounted(time.now())
        remindToReport(pace)
        writerWake.trySend(Unit)
    }

    /** Wake the writer when the report that is now owed falls due. One timer at a time. */
    private fun remindToReport(pace: LinkPace) {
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

    /** The one coroutine that gives the transport anything once the link is open. */
    private suspend fun write() {
        val pace = lock.withLock { pace } ?: return
        while (true) {
            if (reportIsDue(pace)) {
                report(pace)
                continue
            }
            if (!sendNextPiece(pace)) {
                if (lock.withLock { closed }) return
                // The timer that woke this may have been set for a report that has gone out since.
                remindToReport(pace)
                // It may have fallen due since it was looked at above. Then no timer was set, and nothing would wake this.
                if (!reportIsDue(pace)) writerWake.receive()
            }
        }
    }

    private fun reportIsDue(pace: LinkPace): Boolean =
        !lock.withLock { reportsOver } && pace.reportDueIn(time.now()) == ZERO

    private suspend fun report(pace: LinkPace) {
        val report = PacedFrame.report(pace.offerReport(time.now()))
        val refusal = handOver(pace, report)
        // Not a lost link: the far end may have sent all it had and closed, and its last frames are in the room.
        if (refusal != null) lock.withLock { reportsOver = true }
        // Pieces counted while it went out are owed a report of their own.
        remindToReport(pace)
    }

    /** Hand over the next piece, if there is one and the window has room. Returns whether it did. */
    private suspend fun sendNextPiece(pace: LinkPace): Boolean {
        var from = 0
        var to = 0
        val outgoing = lock.withLock {
            val head = outbox.firstOrNull() ?: return@withLock null
            from = head.next
            to = minOf(from + pieceBytes, head.frame.size)
            if (!pace.offer(to - from, time.now())) return@withLock null
            head.begun = true
            head.next = to
            head
        } ?: return false
        val refusal = handOver(pace, PacedFrame.piece(outgoing.frame, from, to))
        when {
            refusal != null -> lose(LinkLoss.SendFailed(refusal))
            to == outgoing.frame.size -> {
                lock.withLock { outbox.remove(outgoing) }
                outgoing.done.complete(Unit)
            }
        }
        return true
    }

    /** Give the transport [bytes], which [pace] knows of. Returns why it did not take them, or null. */
    private suspend fun handOver(pace: LinkPace, bytes: ByteArray): Throwable? {
        tickerWake.trySend(Unit)
        return try {
            delegate.send(bytes)
            null
        } catch (refusal: Throwable) {
            currentCoroutineContext().ensureActive()
            refusal
        } finally {
            pace.handedOver(time.now())
        }
    }

    // ── the clock, and the end ─────────────────────────────────────────────

    private suspend fun watchClock() {
        val pace = lock.withLock { pace } ?: return
        while (true) {
            when (val clock = pace.clock(time.now())) {
                StallClock.Still -> {
                    if (lock.withLock { closed }) return
                    tickerWake.receive()
                }
                is StallClock.Running -> time.await(clock.after) { tickerWake.receive() }
                StallClock.RanOut -> return lose(LinkLoss.Stalled)
            }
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
        endSends(PacedLinkException("the link is lost: $loss", cause))
        if (loss !is LinkLoss.SendFailed) {
            lock.withLock { if (failure == null && !closed) failure = PacedLinkException("the link is lost: $loss") }
            // Its own coroutine: nobody is to wait for whatever this transport does in `abort`. First, so that a
            // write stuck on another thread is freed too.
            scope.launch { bestEffort { delegate.abort() } }
            lock.withLock { writer }?.cancel()
            reader.cancel()
        }
        if (news) onLost(loss)
    }

    /** Nothing more can be sent. Every caller that waits is told, the one whose frame is in hand included. */
    private fun endSends(why: PacedLinkException) {
        val waiting = lock.withLock {
            if (sendsOver == null) sendsOver = why
            reportsOver = true
            pace?.noMoreReports(time.now())
            outbox.toList().also { outbox.clear() }
        }
        waiting.forEach { it.done.completeExceptionally(why) }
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

    // Last in the class, so that the reader finds every property set. It starts once `reader` is set too.
    init {
        reader = scope.launch(start = CoroutineStart.LAZY) { read() }
        // Not a `finally` in `read`: a link closed before its reader has run once has to end its room as well.
        reader.invokeOnCompletion { streamEnded() }
        reader.start()
    }
}
